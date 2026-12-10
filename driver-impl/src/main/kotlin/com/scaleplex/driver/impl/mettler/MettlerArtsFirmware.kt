package com.scaleplex.driver.impl.mettler

import org.slf4j.LoggerFactory
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64

/**
 * 托利多 **bPlus 下位机** 整包刷写（ARTS / XML over TCP 3001）。
 *
 * ## 协议来源
 * 2026-12-08 现场 `192.168.0.233` 抓包（`C:\temp\bplus\bplus.pcap`，原厂工具刷两次都成功）。
 * 原厂刷一个 zip 包会依次发 **5 条独立事务**（每条一个 TCP 连接，各自回一条 Response）：
 *
 * ```
 * 1 写 C:/CONFIG/DEFAULT.INI                    <SystemTransaction ActionCode="Write"><File … encoding="base64" …
 * 2 写 C:/CONFIG/OPTIONS.INI                    同上
 * 3 写固件                                      <SystemTransaction ActionCode="Write"><Firmware>S-record 文本</Firmware>
 * 4 写 C:/CONFIG/COUNTRY/CN.INI                 同上（国家配置，固件写完之后）
 * 5 改 Platform.ImageVersion                    <ConfigTransaction ActionCode="Update">…
 * ```
 *
 * 固件那一条是 `Firmware/` 下 `.mot` 的原样文本（CRLF→LF + XML 转义），约 5.8MB / 65 秒；
 * 其余 4 条都很小（1~7KB），各需 1~4 秒（秤在写 Flash）。
 *
 * 与 bCom / RL00 的 **UDP 5001 分块刷写完全不同**：bPlus 不需要「进入更新模式」。
 */
object MettlerArtsFirmware {

    private val log = LoggerFactory.getLogger(MettlerArtsFirmware::class.java)

    /** ARTS / SICS 服务端口（bPlus 的 TCPListenPort，抓包 `ModuleInformation` 确认）。 */
    const val PORT = 3001

    /** 发送分片（只影响进度回报粒度，不影响报文）。 */
    private const val CHUNK = 32 * 1024

    /** 固件首行标记。 */
    private const val HEADER_MARK = "\$Firmware for"

    private const val REQ_HEAD =
        "<Message><ARTSCommonHeader MessageType=\"Request\"/>" +
            "<SystemTransaction ActionCode=\"Write\"><Firmware>"
    private const val REQ_TAIL = "</Firmware></SystemTransaction></Message>"

    /** 进度分段：配置 0~6%，固件 6~96%，收尾 96~100%。 */
    private const val PC_CONFIG_END = 6
    private const val PC_FIRMWARE_END = 96

    data class Progress(val percent: Int, val phase: String)

    data class Result(
        val ok: Boolean,
        val error: String = "",
        val elapsedMs: Long = 0,
        val bytes: Long = 0,
        /** 刷完后回读到的固件版本（`AP1.3.2 RB2.2.0 …`）；回读失败为空。 */
        val version: String = "",
        /** 写入的镜像版本（zip 内 `.Config/ImageVersion`）；没有则空。 */
        val imageVersion: String = "",
    ) {
        val elapsedSec: Double get() = elapsedMs / 1000.0
    }

    /** 秤的模块信息（ARTS `ReadAll ModuleInformation` 的摘要）。 */
    data class Modules(
        /** `bPlus` / `LPSOne` … */
        val deviceType: String = "",
        /** `AP1.3.2 RB2.2.0 WP2.2.0 SP1.70.33 [38173]` */
        val softwareVersion: String = "",
        /** `bPlus_CN_SEG_190218` */
        val imageVersion: String = "",
        /** `CN` / `BR` …，用来挑对应的国家配置。 */
        val countryCode: String = "",
        val serial: String = "",
    ) {
        val summary: String
            get() = buildString {
                if (deviceType.isNotBlank()) append(deviceType)
                if (softwareVersion.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(softwareVersion)
                }
                if (imageVersion.isNotBlank()) append(" · ").append(imageVersion)
            }
    }

    /**
     * 待刷写内容：固件 + 配置 + 镜像版本。
     *
     * 单个 `.mot` 只有 [firmwareText]；原厂 zip 整包还会带 [preFiles]（DEFAULT/OPTIONS）、
     * [countryFiles]（`COUNTRY/XX.INI`）和 [imageVersion]。
     */
    data class Package(
        val firmwareText: String,
        val firmwareBytes: Long,
        val preFiles: List<Pair<String, ByteArray>> = emptyList(),
        val countryFiles: Map<String, ByteArray> = emptyMap(),
        val imageVersion: String = "",
        val source: String = "",
    )

    /** 这个文件能不能当 bPlus 固件刷：S-record 文本，或含固件的原厂 zip 整包。 */
    fun looksLikeFirmware(bytes: ByteArray): Boolean =
        isFirmwareFile(bytes) || (isZip(bytes) && findFirmwareEntry(bytes) != null)

    /**
     * 判断一个文件是不是 bPlus 固件（`.mot` S-record 文本）。
     *
     * 只有 bPlus 用「整片 XML 写入」，bCom / RL00 是二进制 `.dat` + UDP 分块，
     * 因此刷写路径完全由文件内容区分，界面上不需要额外选项。
     */
    fun isFirmwareFile(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        // 跳过 UTF-8 BOM（0xEF 0xBB 0xBF）与空白
        val start = if (bytes.size > 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) 3 else 0
        val head = String(bytes, start, minOf(bytes.size - start, 256), Charsets.ISO_8859_1)
            .trimStart(' ', '\t', '\r', '\n')
        return head.startsWith(HEADER_MARK)
    }

    internal fun isZip(bytes: ByteArray): Boolean =
        bytes.size > 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())

    /** zip 里所有条目名（目录不计）。 */
    private fun zipNames(zipBytes: ByteArray): List<String> = runCatching {
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(zipBytes)).use { zin ->
            val out = mutableListOf<String>()
            while (true) {
                val e = zin.nextEntry ?: break
                if (!e.isDirectory) out += e.name
            }
            out
        }
    }.getOrDefault(emptyList())

    /** 在 zip 里找固件（`Firmware/` 下的 `.mot`，优先首行是 `$Firmware for` 的那条）。 */
    internal fun findFirmwareEntry(zipBytes: ByteArray): String? {
        val cands = zipNames(zipBytes).filter {
            it.contains("Firmware/", ignoreCase = true) && it.endsWith(".mot", ignoreCase = true)
        }
        if (cands.isEmpty()) return null
        for (name in cands) {
            if (isFirmwareFile(readZipEntry(zipBytes, name))) return name
        }
        return cands.first()
    }

    internal fun readZipEntry(zipBytes: ByteArray, entry: String): ByteArray {
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(zipBytes)).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (!e.isDirectory && e.name == entry) return zin.readBytes()
            }
        }
        error("zip 内找不到 $entry")
    }

    /**
     * 读取刷写包：zip 整包 → 固件 + 配置 + 镜像版本；单个 `.mot` → 只有固件。
     *
     * 配置只取原厂会写的那些：`C/CONFIG/DEFAULT.INI`、`OPTIONS.INI` 和 `C/CONFIG/COUNTRY/` 下的
     * `.INI`（字体/标签/位图不下发，原厂抓包里也没写）。
     */
    internal fun loadPackage(file: File): Package {
        require(file.isFile) { "固件文件不存在：${file.absolutePath}" }
        val bytes = file.readBytes()
        if (!isZip(bytes)) {
            require(isFirmwareFile(bytes)) {
                "不是 bPlus 固件：需 S-record 文本（首行 `\$Firmware for …`）或原厂 zip 整包"
            }
            val text = String(bytes, Charsets.ISO_8859_1).replace("\r\n", "\n")
            return Package(text, bytes.size.toLong(), source = file.name)
        }

        val entry = findFirmwareEntry(bytes)
            ?: error("zip 里没有固件：应含 `Firmware/` 下的 `.mot`（如 CaesarAppR38173.mot）")
        val fwBytes = readZipEntry(bytes, entry)
        require(isFirmwareFile(fwBytes)) { "zip 内 $entry 不是 bPlus 固件（首行应为 `\$Firmware for …`）" }

        val pre = mutableListOf<Pair<String, ByteArray>>()
        val country = mutableMapOf<String, ByteArray>()
        var imageVersion = ""
        for (name in zipNames(bytes)) {
            val upper = name.uppercase()
            when {
                upper == ".CONFIG/IMAGEVERSION" ->
                    imageVersion = String(readZipEntry(bytes, name), Charsets.ISO_8859_1).trim()
                upper == "C/CONFIG/DEFAULT.INI" || upper == "C/CONFIG/OPTIONS.INI" ->
                    pre += "C:/" + name.removePrefix("C/") to readZipEntry(bytes, name)
                upper.startsWith("C/CONFIG/COUNTRY/") && upper.endsWith(".INI") -> {
                    val cc = name.substringAfterLast('/').substringBeforeLast('.').uppercase()
                    country[cc] = readZipEntry(bytes, name)
                }
            }
        }
        val text = String(fwBytes, Charsets.ISO_8859_1).replace("\r\n", "\n")
        log.info(
            "bPlus package {}: firmware={}({}B) pre={} country={} imageVersion={}",
            file.name, entry, fwBytes.size,
            pre.map { it.first.substringAfterLast('/') }, country.keys, imageVersion,
        )
        return Package(
            firmwareText = text,
            firmwareBytes = fwBytes.size.toLong(),
            preFiles = pre,
            countryFiles = country,
            imageVersion = imageVersion,
            source = file.name + "!/" + entry,
        )
    }

    /** XML 转义（与抓包一致：引号写成 `&quot;`，换行保留原样）。 */
    internal fun escapeXml(text: String): String = buildString(text.length + text.length / 64) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(c)
            }
        }
    }

    /** 组装整条 ARTS 写固件请求（测试用）。 */
    internal fun buildRequest(firmwareText: String): String =
        REQ_HEAD + escapeXml(firmwareText) + REQ_TAIL

    /** 写单个文件（base64），与抓包同款。 */
    internal fun buildFileRequest(scalePath: String, bytes: ByteArray): String =
        "<Message><ARTSCommonHeader MessageType=\"Request\"/>" +
            "<SystemTransaction ActionCode=\"Write\">" +
            "<File FileType=\"unknown\" encoding=\"base64\" Name=\"$scalePath\">" +
            Base64.getEncoder().encodeToString(bytes) +
            "</File></SystemTransaction></Message>"

    /** 改配置项（镜像版本）：注意**没有** SystemTransaction 包裹（抓包原样）。 */
    internal fun buildConfigUpdateRequest(name: String, value: String): String =
        "<Message><ARTSCommonHeader MessageType=\"Request\"/>" +
            "<ConfigTransaction ActionCode=\"Update\">" +
            "<ConfigValue><Name>$name</Name><Value>$value</Value></ConfigValue>" +
            "</ConfigTransaction></Message>"

    /** ARTS 应答是否成功（`MessageType="Response"` 且不是 `ResponseCode="Rejected"`）。 */
    internal fun isSuccessResponse(text: String): Boolean {
        if (!text.contains("MessageType=\"Response\"")) return false
        if (text.contains("ResponseCode=\"Rejected\"")) return false
        val code = Regex("<Code>(\\d+)</Code>").find(text)?.groupValues?.get(1)?.toIntOrNull()
        return code == null || code == 0
    }

    /**
     * 把固件（原厂 zip 整包时连同配置与镜像版本）写进 bPlus 秤。
     *
     * @param verifyVersion 刷成功后等待秤重启并用 ARTS 回读版本（默认开；回读失败不算刷写失败）
     */
    fun flash(
        ip: String,
        file: File,
        port: Int = PORT,
        onProgress: (Progress) -> Unit = {},
        verifyVersion: Boolean = true,
        rebootWaitMs: Long = 9000,
    ): Result {
        val t0 = System.nanoTime()
        fun elapsed() = (System.nanoTime() - t0) / 1_000_000

        val pkg = try {
            loadPackage(file)
        } catch (e: Exception) {
            return Result(false, e.message ?: "固件读取失败")
        }

        // ---- 1) 刷前配置：DEFAULT.INI / OPTIONS.INI（原厂在写固件之前发） ----
        val configSteps = pkg.preFiles.size + 1 /*国家*/ + 1 /*镜像版本*/
        var doneSteps = 0
        onProgress(Progress(0, "config"))
        for ((path, data) in pkg.preFiles) {
            val r = transaction(ip, port, buildFileRequest(path, data), timeoutMs = 30_000)
            if (r.isFailure) {
                return Result(
                    false, "写 ${path.substringAfterLast('/')} 失败：${r.exceptionOrNull()?.message}", elapsed(),
                )
            }
            doneSteps++
            onProgress(Progress(PC_CONFIG_END * doneSteps / configSteps, "config"))
            log.info("bPlus flash {} 已写 {}", ip, path)
        }

        // ---- 2) 固件（大块，秤边收边写 Flash） ----
        val payload = buildRequest(pkg.firmwareText).toByteArray(Charsets.ISO_8859_1)
        log.info("bPlus flash {}:{} source={} request={}B", ip, port, pkg.source, payload.size)
        var sent = 0L
        try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.sendBufferSize = 512 * 1024
                socket.connect(InetSocketAddress(ip, port), 3000)
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                var off = 0
                while (off < payload.size) {
                    val n = minOf(CHUNK, payload.size - off)
                    out.write(payload, off, n)
                    off += n
                    sent = off.toLong()
                    if (off % (CHUNK * 4) == 0 || off == payload.size) {
                        out.flush()
                        onProgress(
                            Progress(
                                PC_CONFIG_END + (PC_FIRMWARE_END - PC_CONFIG_END) * off / payload.size,
                                "firmware",
                            ),
                        )
                    }
                }
                out.flush()
                log.info("bPlus flash {} 已发送 {}B，等待应答（{}ms）", ip, payload.size, elapsed())

                val response = readResponse(socket, deadlineMs = 180_000)
                if (response.isBlank()) {
                    return Result(
                        false,
                        "已发送 ${payload.size}B 但 ${elapsed() / 1000}s 内没有收到 ARTS 应答" +
                            "（秤可能仍在写 Flash，请断电重启后重刷）",
                        elapsed(), sent,
                    )
                }
                if (!isSuccessResponse(response)) {
                    val code = Regex("<Code>(\\d+)</Code>").find(response)?.groupValues?.get(1)
                    return Result(
                        false,
                        "秤拒绝写入固件${code?.let { "（业务错误码 $it）" } ?: ""}：${response.take(200)}",
                        elapsed(), sent,
                    )
                }
            }
        } catch (e: Exception) {
            log.warn("bPlus flash {} 失败：{}", ip, e.message)
            return Result(false, e.message ?: "连接/发送失败", elapsed(), sent)
        }
        var progress = PC_FIRMWARE_END
        onProgress(Progress(progress, "final"))

        // ---- 3) 刷后：国家配置（按秤当前 CountryCode 挑）+ 镜像版本 ----
        if (pkg.countryFiles.isNotEmpty()) {
            val country = readModules(ip, port, timeoutMs = 4000).getOrNull()?.countryCode.orEmpty()
            val (name, data) = pickCountry(pkg.countryFiles, country)
            if (name != null && data != null) {
                val r = transaction(ip, port, buildFileRequest("C:/CONFIG/COUNTRY/$name.INI", data), 30_000)
                if (r.isFailure) {
                    return Result(
                        false, "写国家配置 $name.INI 失败：${r.exceptionOrNull()?.message}", elapsed(), sent,
                    )
                }
                log.info("bPlus flash {} 已写国家配置 {}.INI（秤 CountryCode={}）", ip, name, country)
            }
            doneSteps++
            progress = (PC_FIRMWARE_END + 2).coerceAtMost(99)
            onProgress(Progress(progress, "final"))
        }
        if (pkg.imageVersion.isNotBlank()) {
            val r = transaction(
                ip, port,
                buildConfigUpdateRequest("Platform.ImageVersion", pkg.imageVersion),
                timeoutMs = 15_000,
            )
            if (r.isFailure) {
                return Result(
                    false, "写镜像版本 ${pkg.imageVersion} 失败：${r.exceptionOrNull()?.message}", elapsed(), sent,
                )
            }
            log.info("bPlus flash {} 已写 Platform.ImageVersion={}", ip, pkg.imageVersion)
        }
        onProgress(Progress(100, "done"))

        val flashMs = elapsed()
        var version = ""
        if (verifyVersion) {
            runCatching { Thread.sleep(rebootWaitMs) }
            // 秤重启要几秒，回读最多试 4 次（每次 ARTS 读带 4s 超时）
            for (attempt in 0 until 4) {
                val m = readModules(ip, port, timeoutMs = 4000).getOrNull()
                if (m != null && m.softwareVersion.isNotBlank()) {
                    version = m.softwareVersion
                    break
                }
                if (attempt < 3) runCatching { Thread.sleep(3000) }
            }
        }
        log.info(
            "bPlus flash {} 完成：{}ms，固件 {}B，imageVersion={}，回读版本 {}",
            ip, flashMs, pkg.firmwareBytes, pkg.imageVersion, version,
        )
        return Result(
            ok = true,
            elapsedMs = flashMs,
            bytes = pkg.firmwareBytes,
            version = version,
            imageVersion = pkg.imageVersion,
        )
    }

    /** 按秤的 CountryCode 挑国家配置；找不到就退回包里第一个（按名称排序）。 */
    internal fun pickCountry(
        files: Map<String, ByteArray>,
        countryCode: String,
    ): Pair<String?, ByteArray?> {
        if (files.isEmpty()) return null to null
        val cc = countryCode.trim().uppercase()
        if (cc.isNotEmpty() && files.containsKey(cc)) return cc to files[cc]
        val first = files.keys.sorted().first()
        return first to files[first]
    }

    /** 一条 ARTS 事务：单独连接 → 发一条 XML → 读到 `</Message>`。 */
    internal fun transaction(
        ip: String,
        port: Int,
        xml: String,
        timeoutMs: Int = 10_000,
    ): kotlin.Result<String> = runCatching {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs.coerceAtMost(5000))
            socket.soTimeout = timeoutMs
            socket.getOutputStream().apply {
                write(xml.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val text = readResponse(socket, deadlineMs = timeoutMs.toLong())
            check(text.isNotBlank()) { "无 ARTS 应答" }
            check(isSuccessResponse(text)) { "秤返回失败：${text.take(200)}" }
            text
        }
    }

    /** 读到 `</Message>` 为止（ARTS 每事务一条 XML）。 */
    private fun readResponse(socket: Socket, deadlineMs: Long): String {
        val buf = StringBuilder()
        val chunk = ByteArray(8192)
        val end = System.currentTimeMillis() + deadlineMs
        val input = socket.getInputStream()
        while (System.currentTimeMillis() < end) {
            val n = try {
                input.read(chunk)
            } catch (_: SocketTimeoutException) {
                if (buf.isNotEmpty() && buf.contains("</Message>")) break
                continue
            }
            if (n < 0) break
            buf.append(String(chunk, 0, n, Charsets.ISO_8859_1))
            if (buf.contains("</Message>")) break
        }
        return buf.toString().trim()
    }

    /**
     * 读模块信息（`ReadAll ModuleInformation`）：确认机型 / 当前固件版本 / 镜像版本 / 国家。
     *
     * 也用于刷机后核对是否真的切到新版本。
     */
    fun readModules(ip: String, port: Int = PORT, timeoutMs: Int = 4000): kotlin.Result<Modules> = runCatching {
        val request = "<Message><ARTSCommonHeader MessageType=\"Request\"/>" +
            "<SystemTransaction ActionCode=\"ReadAll\"><ModuleInformation/></SystemTransaction></Message>"
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val text = readResponse(socket, deadlineMs = timeoutMs.toLong() * 2)
            check(text.contains("ModuleInformation")) { "非模块信息应答：${text.take(120)}" }
            Modules(
                deviceType = Regex("DeviceType\\s*=\\s*(\\S+)").find(text)?.groupValues?.get(1).orEmpty(),
                softwareVersion = Regex("SoftwareVersion=\"([^\"]+)\"")
                    .find(text)?.groupValues?.get(1)
                    ?.substringAfter('|')?.trim().orEmpty(),
                imageVersion = Regex("ImageVersion\\s*=\\s*(\\S+)").find(text)?.groupValues?.get(1).orEmpty(),
                countryCode = Regex("CountryCode\\s*=\\s*(\\S+)").find(text)?.groupValues?.get(1).orEmpty(),
                serial = Regex("(?:USID|SerialNumber)\\s*=?\\s*([A-Z0-9]{6,})", RegexOption.IGNORE_CASE)
                    .find(text)?.groupValues?.get(1).orEmpty(),
            )
        }
    }.onFailure { log.debug("bPlus modules {}:{} 失败：{}", ip, port, it.message) }
}
