package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.DigiHeyCodec
import com.scaleplex.core.model.FirmwareFileKind
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * 寺冈固件包目录解析（来源：原厂 Mini Programmer 1.10 的「升级文件」目录）。
 *
 * 一个升级包 = 同一目录（或同一个 zip）下的一组固件文件。解析只做只读校验，
 * 不修改、不落盘，供固件升级对话框选择与前置检查使用。
 *
 * - `.bin` / `.txb` / `.bap`：读 58 字节容器头，校验
 *   `结束地址 - 起始地址 + 1 == 长度 == 文件大小`（真机包全部成立）；
 * - `.hex`：Motorola S-record，S0 头带输出文件名（含型号与版本），
 *   S1/S2/S3 累加地址区间并逐行校验 checksum，S8/S9 结尾；
 * - `.hey`：`DigiHeyCodec` 还原为 Motorola S-record 并逐行校验 checksum，
 *   型号/版本优先取 S0 头里的原厂输出名，文件名兜底；
 */
object DigiFirmwareCatalog {

    private val log = LoggerFactory.getLogger(DigiFirmwareCatalog::class.java)

    /** 解析结果缓存（key = 绝对路径 + 大小 + 修改时间），避免反复读 1MB+ 的 hex。 */
    private val cache = ConcurrentHashMap<String, DigiFirmwareFile>()

    private val MODEL_IN_PARENS = Regex("""\((SM\s?-?\d{3}|RM\s?-?\d{2})[^)]*\)""", RegexOption.IGNORE_CASE)
    private val MODEL_PREFIX = Regex("""^(SM\s?-?\d{3}|RM\s?-?\d{2})""", RegexOption.IGNORE_CASE)
    private val MODEL_ANY = Regex("""(SM\s?-?\d{3}|RM\s?-?\d{2})""", RegexOption.IGNORE_CASE)
    /**
     * 版本号必须以 `v` 起头，否则会把 `SM100` 里的 `M100` 误当成版本（曾把所有 SM100+ 包
     * 判成 1.00）。原厂命名一律是 `Mv216` / `Bv200` / `v114` / `V201`。
     */
    private val VERSION_TAGGED = Regex("""[A-Za-z]v(\d{2,4})""", RegexOption.IGNORE_CASE)
    private val VERSION_BARE = Regex("""v(\d{2,4})""", RegexOption.IGNORE_CASE)

    /** 原厂安装位置的常见根目录（供设置页自动探测）。 */
    fun defaultRoots(): List<File> {
        val envRoots = listOfNotNull(
            System.getenv("ProgramFiles(x86)"),
            System.getenv("ProgramFiles"),
        ).map { File(it, "MiniProgrammer\\升级文件") }
        val driveRoots = runCatching {
            File.listRoots().flatMap { root ->
                listOf(
                    File(root, "Program Files (x86)\\MiniProgrammer\\升级文件"),
                    File(root, "Program Files\\MiniProgrammer\\升级文件"),
                )
            }
        }.getOrDefault(emptyList())
        return (envRoots + driveRoots).filter { it.isDirectory }
    }

    /**
     * 列出可作为扫描根的固件目录：`root` 自身 + 其一级子目录中（任意深度）含固件文件的那些。
     *
     * 原厂的「升级文件」下按机型分目录（`SM101升级文件`、`SM100升级文件`、`RM60` …），
     * 界面用它做下拉直选，避免用户手工敲路径。
     */
    fun firmwareGroups(root: File): List<File> {
        if (!root.isDirectory) return emptyList()
        val candidates = buildList {
            add(root)
            runCatching { root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } }
                .getOrNull()?.forEach { add(it) }
        }
        return candidates.filter { dir -> containsFirmware(dir) }
    }

    /** 目录（含子目录，深度受限）内是否存在固件文件。 */
    fun containsFirmware(dir: File, maxDepth: Int = 4): Boolean {
        if (!dir.isDirectory) return false
        return runCatching {
            dir.walkTopDown()
                .maxDepth(maxDepth)
                .onEnter { !it.name.startsWith(".") }
                .any { it.isFile && isFirmwareName(it.name) }
        }.getOrDefault(false)
    }

    private fun isFirmwareName(name: String): Boolean =
        name.endsWith(".zip", true) || FirmwareFileKind.infer(name) != FirmwareFileKind.UNKNOWN

    /**
     * 扫描根目录下的全部升级包（目录 + zip），按机型、版本倒序排列。
     * [maxDepth] 限制目录深度，避免误选整个磁盘导致长时间遍历。
     */
    fun scan(root: File, maxDepth: Int = 5): List<DigiFirmwarePackage> {
        if (!root.isDirectory) return emptyList()
        val packages = mutableListOf<DigiFirmwarePackage>()
        val byDir = LinkedHashMap<String, MutableList<DigiFirmwareFile>>()

        root.walkTopDown()
            .maxDepth(maxDepth)
            .onEnter { it.name != "node_modules" && !it.name.startsWith(".") }
            .forEach { f ->
                if (!f.isFile) return@forEach
                when {
                    f.extension.equals("zip", ignoreCase = true) -> {
                        parseZip(f)?.let { packages += it }
                    }
                    FirmwareFileKind.infer(f.name) != FirmwareFileKind.UNKNOWN -> {
                        parse(f)?.let { file ->
                            byDir.getOrPut(f.parentFile.absolutePath) { mutableListOf() }.add(file)
                        }
                    }
                }
            }

        byDir.forEach { (dir, files) -> packages += buildPackage(File(dir).name, dir, files) }

        // 原厂目录里同一套固件常有「解压目录 + 同名 zip」两份，按内容签名去重：
        // 优先保留目录版本（可读文件名更准确），zip 仅在无同名目录时保留。
        val deduped = packages
            .groupBy { p -> "${DigiFirmwareSpec.normalizeModel(p.model)}|${p.version}|${p.totalBytes}|${p.files.size}" }
            .map { (_, group) -> group.firstOrNull { !it.location.endsWith(".zip", true) } ?: group.first() }

        return deduped.sortedWith(
            compareByDescending<DigiFirmwarePackage> { it.complete }
                .thenBy { it.model }
                .thenByDescending { versionKey(it.version) }
                .thenBy { it.name },
        )
    }

    /** 解析单个固件文件；内容无法识别时返回 null（不抛异常，扫描不中断）。 */
    fun parse(file: File): DigiFirmwareFile? {
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        cache[key]?.let { return it }
        val parsed = runCatching { doParse(file) }.getOrNull() ?: return null
        cache[key] = parsed
        return parsed
    }

    private fun doParse(file: File): DigiFirmwareFile {
        val kind = FirmwareFileKind.infer(file.name)
        return when (kind) {
            FirmwareFileKind.FONT, FirmwareFileKind.SETTING, FirmwareFileKind.BMAP -> parseContainer(file)
            FirmwareFileKind.MAIN, FirmwareFileKind.BOOT -> when (file.extension.lowercase()) {
                "hex" -> parseSRecord(file)
                "hey" -> parseHey(file)
                else -> parseOpaque(file) // 裸镜像等：只能按文件名识别
            }
            FirmwareFileKind.UNKNOWN -> parseOpaque(file)
        }
    }

    /** `.bin` / `.txb` / `.bap`：容器头 + 数据（支持三种变体，见 [DigiFirmwareSpec]）。 */
    private fun parseContainer(file: File): DigiFirmwareFile {
        val head = ByteArray(DigiFirmwareSpec.HEADER_SIZE_LEGACY)
        val read = file.inputStream().use { it.read(head) }
        val meta = parseHeader(head, read, file.length())
            ?: return parseOpaque(file) // 无合法容器头：退化为按文件名识别（裸镜像）
        return DigiFirmwareFile(
            path = file.absolutePath,
            name = file.name,
            kind = FirmwareFileKind.infer(file.name),
            model = meta.model.ifBlank { findModel(file.name) ?: "" },
            version = DigiFirmwareSpec.normalizeVersion(
                meta.version.ifBlank { findVersion(file.name) ?: "" },
            ),
            size = file.length(),
            startAddr = meta.start,
            endAddr = meta.end,
            payloadLen = meta.len,
            tag = meta.tag,
            valid = meta.valid,
            note = meta.note,
        )
    }

    /** 容器头解析结果。[model] 为空表示 C 变体（老 SM100 无型号头）。 */
    private data class HeaderMeta(
        val model: String,
        val start: Long,
        val end: Long,
        val len: Long,
        val version: String,
        val tag: String,
        val valid: Boolean,
        val note: String,
    )

    /**
     * 解析三种容器头变体：
     * - A `SM101 UPDATESTARTADDENDADDLENVER`（带空格，头 58B，len == size）；
     * - B `RM60UPDATESTARTADDRENDADDRLENVER`（无空格，头 58B，len == size）；
     * - C `STARTADDRESSENDADDRESSFILELENGTH`（无型号，头 128B，len == size - 128）。
     *
     * 三者共同约束：`end - start + 1 == len`。都不满足时返回 null（视为裸镜像）。
     */
    private fun parseHeader(head: ByteArray, read: Int, size: Long): HeaderMeta? {
        if (read < 42) return null
        val magic = String(head, 0, 32, Charsets.ISO_8859_1)
        val trimmed = magic.trimEnd('\u0000', ' ')
        var model = ""
        var headerSize = DigiFirmwareSpec.HEADER_SIZE
        var fields = ""
        when {
            trimmed.equals(DigiFirmwareSpec.HEADER_FIELDS_LEGACY, ignoreCase = true) -> {
                headerSize = DigiFirmwareSpec.HEADER_SIZE_LEGACY
                fields = DigiFirmwareSpec.HEADER_FIELDS_LEGACY
            }
            trimmed.contains(DigiFirmwareSpec.HEADER_FIELDS, ignoreCase = true) -> {
                model = trimmed.substringBefore(' ').trim()
                fields = trimmed.substringAfter(' ', "").trim()
            }
            trimmed.contains(DigiFirmwareSpec.HEADER_FIELDS_RM, ignoreCase = true) -> {
                // B 变体：型号紧跟 UPDATE，没有空格
                val idx = trimmed.uppercase().indexOf("UPDATE")
                model = if (idx > 0) trimmed.substring(0, idx).trim() else ""
                fields = trimmed.substring(idx.coerceAtLeast(0))
            }
            else -> return null
        }
        if (fields.isBlank()) return null

        val start = leU32(head, 32)
        val end = leU32(head, 36)
        val len = leU32(head, 40)
        val hasVersion = headerSize == DigiFirmwareSpec.HEADER_SIZE
        val version = if (hasVersion) String(head, 44, 4, Charsets.ISO_8859_1).trim() else ""
        val tag = if (hasVersion) {
            String(head, 50, 8, Charsets.ISO_8859_1).trim().trimEnd('\u0000', ' ')
        } else {
            "LEGACY"
        }
        val spanOk = end >= start && (end - start + 1) == len
        // 头部是否计入文件长度：A/B 计入（len == size），C 不计入（len == size - 128）
        val sizeOk = if (headerSize == DigiFirmwareSpec.HEADER_SIZE) len == size else len == size - headerSize
        if (!spanOk && !sizeOk) return null // 连长度都对不上，交给文件名兜底
        val note = buildString {
            if (!spanOk) append("地址区间 0x%X-0x%X 与长度 %d 不一致".format(start, end, len))
            if (!sizeOk) {
                if (isNotEmpty()) append("；")
                append("长度 %d 与文件大小 %d 不符".format(len, size))
            }
        }
        return HeaderMeta(
            model = model,
            start = start,
            end = end,
            len = len,
            version = version,
            tag = tag,
            valid = spanOk && sizeOk,
            note = note,
        )
    }

    /** `.hex`：Motorola S-record。 */
    private fun parseSRecord(file: File): DigiFirmwareFile {
        var minAddr = Long.MAX_VALUE
        var maxAddr = -1L
        var payload = 0L
        var headerName = ""
        var badLines = 0
        var terminated = false
        file.useLines { lines ->
            lines.forEach { raw ->
                val line = raw.trim()
                if (line.length < 4 || !line.startsWith('S')) return@forEach
                val bytes = hexToBytes(line.substring(2)) ?: run { badLines++; return@forEach }
                // checksum：从长度字节到校验和的累加和低 8 位为 0xFF
                if ((bytes.sumOf { it.toInt() and 0xFF } and 0xFF) != 0xFF) badLines++
                val type = line[1].digitToIntOrNull() ?: return@forEach
                val addrLen = when (type) {
                    1 -> 2
                    2 -> 3
                    3 -> 4
                    else -> 0
                }
                if (type == 0 && bytes.size > 1) {
                    // S0：长度 + 数据 + 校验和（原厂文件不带地址字段）
                    headerName = String(bytes, 1, bytes.size - 2, Charsets.ISO_8859_1).trim()
                }
                // S8/S9 是结束记录（无地址段），必须在下面的 addrLen 提前返回之前判定
                if (type == 8 || type == 9) {
                    terminated = true
                    return@forEach
                }
                if (addrLen == 0 || bytes.size < addrLen + 2) return@forEach
                var addr = 0L
                for (i in 0 until addrLen) addr = (addr shl 8) or (bytes[1 + i].toLong() and 0xFF)
                val dataLen = bytes.size - addrLen - 2
                if (dataLen > 0) {
                    if (addr < minAddr) minAddr = addr
                    if (addr + dataLen > maxAddr) maxAddr = addr + dataLen
                    payload += dataLen
                }
            }
        }
        val source = headerName.ifBlank { file.name }
        val model = findModel(source) ?: findModel(file.name) ?: ""
        var version = findVersion(source) ?: findVersion(file.name) ?: ""
        version = DigiFirmwareSpec.normalizeVersion(version)
        return DigiFirmwareFile(
            path = file.absolutePath,
            name = file.name,
            kind = FirmwareFileKind.infer(file.name),
            model = model,
            version = version,
            size = file.length(),
            startAddr = if (maxAddr >= 0) minAddr else -1,
            endAddr = if (maxAddr >= 0) maxAddr - 1 else -1,
            payloadLen = payload,
            tag = "S-RECORD",
            valid = badLines == 0 && terminated && payload > 0,
            note = buildString {
                if (badLines > 0) append("$badLines 行校验和/格式异常")
                if (!terminated) {
                    if (isNotEmpty()) append("；")
                    append("缺少 S8/S9 结束记录")
                }
                if (payload <= 0) {
                    if (isNotEmpty()) append("；")
                    append("未解析到数据记录")
                }
            },
        )
    }

    /**
     * `.hey`：原厂把标准 Motorola S-record 文本「首尾反转 + 逐字节 XOR 0x4A」混淆。
     * [DigiHeyCodec] 还原后逐行校验 checksum，给出真实地址区间与数据长度，
     * 让「主文件校验通过才可刷」成为真校验（此前仅按文件名识别、valid 恒真）。
     *
     * 注意：这里只做识别与校验；1024K Fast Format 镜像由 `DigiHeyCodec` 生成，
     * 原生刷写在 `DigiFtpFlasher`（`.hey` / 明文 `.hex` 都支持，需 `allowHey=true`）。
     */
    private fun parseHey(file: File): DigiFirmwareFile {
        val decoded = runCatching { DigiHeyCodec.decode(file.readBytes()) }
            .getOrElse { DigiHeyCodec.Decoded(false, "读取失败：${it.message}") }
        val source = decoded.header.ifBlank { file.name }
        return DigiFirmwareFile(
            path = file.absolutePath,
            name = file.name,
            kind = FirmwareFileKind.infer(file.name),
            model = findModel(source) ?: findModel(file.name) ?: "",
            version = DigiFirmwareSpec.normalizeVersion(
                findVersion(source) ?: findVersion(file.name) ?: "",
            ),
            size = file.length(),
            startAddr = decoded.startAddr,
            endAddr = decoded.endAddr,
            payloadLen = decoded.payloadLen,
            tag = if (decoded.ok) "HEY/SREC" else "HEY",
            valid = decoded.ok,
            note = if (decoded.ok) {
                "S-record 校验通过：${decoded.recordCount} 条 / ${decoded.payloadLen} 字节"
            } else {
                "校验失败：${decoded.reason}"
            },
        )
    }

    /** 未知类型 / 裸镜像：只能按文件名识别。 */
    private fun parseOpaque(file: File): DigiFirmwareFile {
        var version = findVersion(file.name) ?: ""
        version = DigiFirmwareSpec.normalizeVersion(version)
        return DigiFirmwareFile(
            path = file.absolutePath,
            name = file.name,
            kind = FirmwareFileKind.infer(file.name),
            model = findModel(file.name) ?: "",
            version = version,
            size = file.length(),
            tag = file.extension.uppercase(),
            valid = file.length() > 0,
        )
    }

    /** 解析 zip：把包内固件条目聚合成一个升级包（只读，不解压到磁盘）。 */
    private fun parseZip(file: File): DigiFirmwarePackage? {
        val files = mutableListOf<DigiFirmwareFile>()
        // 原厂早期 zip 用 GBK 存中文条目名，按 UTF-8 解码会抛 "invalid CEN header"，
        // 因此先 UTF-8、失败再用 GBK 打开（ZipFile 的 charset 只影响条目名解码）。
        val zip = openZip(file) ?: return null
        runCatching {
            zip.use { z ->
                z.entries().asSequence()
                    .filter { !it.isDirectory && FirmwareFileKind.infer(it.name) != FirmwareFileKind.UNKNOWN }
                    .forEach { entry ->
                        val kind = FirmwareFileKind.infer(entry.name)
                        val baseName = entry.name.substringAfterLast('/')
                        val containerLike = kind == FirmwareFileKind.FONT ||
                            kind == FirmwareFileKind.SETTING || kind == FirmwareFileKind.BMAP
                        if (containerLike) {
                            z.getInputStream(entry).use { input ->
                                val head = ByteArray(DigiFirmwareSpec.HEADER_SIZE_LEGACY)
                                val n = input.read(head)
                                val meta = parseHeader(head, n, entry.size)
                                files += if (meta != null) {
                                    DigiFirmwareFile(
                                        path = "${file.absolutePath}!/${entry.name}",
                                        name = baseName,
                                        kind = kind,
                                        model = meta.model.ifBlank { findModel(entry.name) ?: "" },
                                        version = DigiFirmwareSpec.normalizeVersion(
                                            meta.version.ifBlank { findVersion(entry.name) ?: "" },
                                        ),
                                        size = entry.size,
                                        startAddr = meta.start,
                                        endAddr = meta.end,
                                        payloadLen = meta.len,
                                        tag = meta.tag,
                                        valid = meta.valid,
                                        note = (if (meta.note.isBlank()) "" else meta.note + "；") +
                                            "来自压缩包 ${file.name}",
                                    )
                                } else {
                                    DigiFirmwareFile(
                                        path = "${file.absolutePath}!/${entry.name}",
                                        name = baseName,
                                        kind = kind,
                                        model = findModel(entry.name) ?: "",
                                        version = DigiFirmwareSpec.normalizeVersion(
                                            findVersion(entry.name) ?: "",
                                        ),
                                        size = entry.size,
                                        tag = baseName.substringAfterLast('.', "").uppercase(),
                                        valid = entry.size > 0,
                                        note = "裸镜像（无容器头），来自压缩包 ${file.name}",
                                    )
                                }
                            }
                        } else {
                            // .hey（含 zip 内的）：还原 S-record 逐行校验，
                            // 与磁盘目录路径保持一致的「主文件校验通过」门槛。
                            val decoded = if (baseName.endsWith(".hey", true)) {
                                runCatching {
                                    z.getInputStream(entry).use { DigiHeyCodec.decode(it.readBytes()) }
                                }.getOrNull()
                            } else null
                            val source = decoded?.header?.takeIf { it.isNotBlank() } ?: baseName
                            files += DigiFirmwareFile(
                                path = "${file.absolutePath}!/${entry.name}",
                                name = baseName,
                                kind = kind,
                                model = findModel(source) ?: findModel(entry.name)
                                    ?: findModel(baseName) ?: "",
                                version = DigiFirmwareSpec.normalizeVersion(
                                    findVersion(source) ?: findVersion(entry.name)
                                        ?: findVersion(baseName) ?: "",
                                ),
                                size = entry.size,
                                startAddr = decoded?.startAddr ?: -1,
                                endAddr = decoded?.endAddr ?: -1,
                                payloadLen = decoded?.payloadLen ?: -1,
                                tag = if (decoded?.ok == true) "HEY/SREC"
                                else baseName.substringAfterLast('.', "").uppercase(),
                                valid = if (decoded != null) decoded.ok else entry.size > 0,
                                note = buildString {
                                    if (decoded != null) {
                                        append(
                                            if (decoded.ok) {
                                                "S-record 校验通过：${decoded.recordCount} 条 / ${decoded.payloadLen} 字节"
                                            } else {
                                                "校验失败：${decoded.reason}"
                                            },
                                        )
                                        append("；")
                                    }
                                    append("来自压缩包 ${file.name}")
                                },
                            )
                        }
                    }
            }
        }.onFailure { log.debug("zip {} 解析失败: {}", file.name, it.message) }
        if (files.isEmpty()) return null
        return buildPackage(file.nameWithoutExtension, file.absolutePath, files)
    }

    /** 打开 zip：优先 UTF-8，失败回退 GBK（原厂中文包名）；文件损坏返回 null。 */
    private fun openZip(file: File): ZipFile? {
        runCatching { return ZipFile(file) }
        return runCatching { ZipFile(file, Charset.forName("GBK")) }
            .onFailure { log.debug("zip {} 两种编码都打不开: {}", file.name, it.message) }
            .getOrNull()
    }

    /** 目录/压缩包 → 升级包（型号取多数票，版本取主程序，缺失项给 warnings）。 */
    /**
     * 目录/压缩包 → 升级包。
     *
     * 「完整」的判定按官方升级流程：主程序 + 字库 + 设置 + 位图四件套必须齐全且各一份，
     * 引导程序可选（官方文档：boot 版本已经是新的就不用再传）。
     * 同一类出现多份（如归档目录里堆了多个版本）视为不完整并给出告警，避免选错版本。
     */
    private fun buildPackage(name: String, location: String, files: List<DigiFirmwareFile>): DigiFirmwarePackage {
        val model = files.map { it.model }.filter { it.isNotBlank() }
            .groupingBy { DigiFirmwareSpec.normalizeModel(it) }.eachCount()
            .maxByOrNull { it.value }?.key ?: ""
        // 版本取主程序；主程序有多份时取最高版本（归档目录场景）
        val mains = files.filter { it.kind == FirmwareFileKind.MAIN && it.version.isNotBlank() }
        val version = mains.maxByOrNull { versionKey(it.version) }?.version
            ?: files.firstOrNull { it.version.isNotBlank() }?.version
            ?: ""
        val byKind = files.groupBy { it.kind }
        val required = listOf(
            FirmwareFileKind.MAIN,
            FirmwareFileKind.FONT,
            FirmwareFileKind.SETTING,
            FirmwareFileKind.BMAP,
        )
        val missing = required.filter { byKind[it].isNullOrEmpty() }
        val duplicated = required.filter { (byKind[it]?.size ?: 0) > 1 }
        val warnings = buildList {
            if (missing.isNotEmpty()) add("缺少：" + missing.joinToString("、") { it.name })
            duplicated.forEach { kind ->
                add("${kind.name} 有 ${byKind[kind]!!.size} 份，请核对版本")
            }
            if (byKind[FirmwareFileKind.BOOT].isNullOrEmpty()) {
                add("无引导程序（若秤端 boot 已是新版可忽略）")
            }
            files.filter { !it.valid }.forEach { add("${it.name}：${it.note.ifBlank { "校验未通过" }}") }
        }
        return DigiFirmwarePackage(
            name = name,
            location = location,
            model = model,
            version = version,
            files = files.sortedWith(compareBy({ DigiFirmwareSpec.FLASH_ORDER.indexOf(it.kind) }, { it.name })),
            complete = missing.isEmpty() && duplicated.isEmpty() && files.all { it.valid },
            warnings = warnings,
        )
    }

    private fun findModel(text: String): String? {
        val raw = MODEL_IN_PARENS.find(text)?.groupValues?.get(1)
            ?: MODEL_PREFIX.find(text)?.groupValues?.get(1)
            ?: MODEL_ANY.find(text)?.groupValues?.get(1)
            ?: return null
        return DigiFirmwareSpec.normalizeModel(raw)
    }

    private fun findVersion(text: String): String? =
        VERSION_TAGGED.find(text)?.groupValues?.get(1)
            ?: VERSION_BARE.find(text)?.groupValues?.get(1)

    private fun versionKey(v: String): Int =
        v.split('.').let { parts ->
            val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
            major * 100 + minor
        }

    private fun leU32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun hexToBytes(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
