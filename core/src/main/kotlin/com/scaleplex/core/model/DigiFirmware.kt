package com.scaleplex.core.model

/**
 * 寺冈 DIGI 秤内固件升级相关资料（来源：原厂 Mini Programmer 1.10 + 官方升级指南）。
 *
 * 原厂升级文件分三类：
 * - `.hey`：主程序 / 引导程序，实为 Motorola S-record 文本经「首尾反转 + 逐字节 XOR 0x4A」
 *   混淆（见 [DigiHeyCodec]），可还原并逐行校验；原厂发送前还会转成 1MB Fast Format 镜像；
 * - `.hex`：Motorola S-record 文本（S0 头带输出文件名，S2/S3 携带地址与数据）；
 * - `.bin` / `.txb` / `.bap`：字库 / 设置 / 位图，均带可解析的 58 字节容器头。
 *
 * 容器头（大写 ASCII + 小端整数，长度与地址可交叉校验）。实测存在三种变体：
 *
 * **变体 A/B（带型号，头 58 字节）**
 * ```
 * 偏移 0   32B  "SM101 UPDATESTARTADDENDADDLENVER" / "RM60UPDATESTARTADDRENDADDRLENVER"
 * 偏移 32   4B  起始地址（小端）
 * 偏移 36   4B  结束地址（小端）
 * 偏移 40   4B  文件长度（小端，等于整文件字节数）
 * 偏移 44   4B  版本 ASCII，如 "1.14"
 * 偏移 48   2B  保留 0x0000
 * 偏移 50   8B  标签 ASCII，如 "DESC01" / "CAEN" / "GB"
 * ```
 * A 为 SM 族（`SM101 UPDATE…`，字段 STARTADD/ENDADD），B 为 RM 族
 * （`RM60UPDATE…`，无空格且字段为 STARTADDR/ENDADDR）。
 *
 * **变体 C（无型号，头 128 字节）**：老 SM100 包，魔数
 * `STARTADDRESSENDADDRESSFILELENGTH`，同偏移 32/36/40 为起始/结束/长度，
 * 无版本与标签（版本只能从文件名取），文件大小 = 长度 + 128。
 *
 * 三种变体共同满足：`结束地址 - 起始地址 + 1 == 长度`。
 */
object DigiFirmwareSpec {

    /** 带型号容器头长度（A/B 变体）。 */
    const val HEADER_SIZE = 58

    /** 无型号容器头长度（C 变体，老 SM100 包）。 */
    const val HEADER_SIZE_LEGACY = 128

    /** A 变体容器头里的固定字段名。 */
    const val HEADER_FIELDS = "UPDATESTARTADDENDADDLENVER"

    /** B 变体容器头里的固定字段名（RM 族）。 */
    const val HEADER_FIELDS_RM = "UPDATESTARTADDRENDADDRLENVER"

    /** C 变体（无型号）魔数。 */
    const val HEADER_FIELDS_LEGACY = "STARTADDRESSENDADDRESSFILELENGTH"

    /** 原厂「Select model」对话框里的机型清单。 */
    val MODELS: List<String> = listOf("SM100", "SM101", "SM120", "RM40", "RM50", "RM60")

    /**
     * 110 系列的两种主板（用户确认，2026-12-02）：
     * - `STE47` → **单排显示**（8 位单行，包名带 `(SM101)`）；
     * - `STE48` → **双排显示**（两行，包名带 `(SM101+)`）。
     * 两者都是 110 秤的固件，但主板不同：刷错族会出现「秤显示 SCALE UPDATE OK、
     * 重启后版本仍是旧的」。判断方法：看秤屏是单排还是双排。
     */
    val FAMILIES: Map<String, String> = linkedMapOf(
        "STE47" to "单排显示",
        "STE48" to "双排显示",
        "SM100" to "SM100 单排",
        "SM100+" to "SM100+ 双排",
        "STE16" to "SM100/SM110/SM80CS 通用",
    )

    /** 从包名/文件名里取固件族（STE47 / STE48 / SM100 / SM100+ / STE16 …），取不到返回空串。 */
    fun familyOf(text: String): String =
        Regex("""STE\s?(\d{2})""", RegexOption.IGNORE_CASE).find(text)
            ?.let { "STE${it.groupValues[1]}" }
            ?: when {
                Regex("""SM\s?-?100\s?\+""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "SM100+"
                Regex("""SM\s?-?100""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "SM100"
                else -> ""
            }

    /** 族的显示文案（已知的两族带「单排/双排」，其它只回型号）。 */
    fun familyLabel(family: String): String =
        FAMILIES[family]?.let { "$family · $it" } ?: family

    /** 原厂要求：运行 Mini Programmer 前本机 IP 必须落在该网段（官方文档 1~240）。 */
    const val PC_IP_PREFIX = "10.10.10."
    const val PC_IP_FROM = 1
    const val PC_IP_TO = 240

    /** 官方升级顺序：主程序 → 引导程序 → 字库 → 设置 → 位图；`.hex` 无需下传。 */
    val FLASH_ORDER: List<FirmwareFileKind> = listOf(
        FirmwareFileKind.MAIN,
        FirmwareFileKind.BOOT,
        FirmwareFileKind.FONT,
        FirmwareFileKind.SETTING,
        FirmwareFileKind.BMAP,
    )

    /** 型号归一化：去掉 `+`、`-`、空格并转大写（SM-101 / SM101+ → SM101）。 */
    fun normalizeModel(raw: String): String =
        raw.uppercase().replace("+", "").replace("-", "").replace(" ", "").trim()

    /**
     * 版本号归一化：`v114` / `V114` / `0114` / `Mv114` → `1.14`。
     * 非数字或无法识别时原样返回（如厂商自定义后缀）。
     */
    fun normalizeVersion(raw: String): String {
        val digits = Regex("""(\d{2,4})""").find(raw)?.groupValues?.get(1) ?: return raw.trim()
        val trimmed = digits.trimStart('0').ifEmpty { "0" }
        if (trimmed.length < 3) return raw.trim()
        val major = trimmed.first()
        val minor = trimmed.drop(1).padEnd(2, '0').take(2)
        return "$major.$minor"
    }
}

/** 固件文件类型；[key] 用于 i18n（`firmware.kind.<key>`）。 */
enum class FirmwareFileKind(val key: String) {
    MAIN("main"),
    BOOT("boot"),
    FONT("font"),
    SETTING("setting"),
    BMAP("bmap"),
    UNKNOWN("unknown");

    companion object {
        /** 按扩展名与文件名推断类型（`_B`/`Bv` 为引导程序，`_M`/`Mv` 为主程序）。 */
        fun infer(name: String): FirmwareFileKind {
            val lower = name.lowercase()
            val ext = lower.substringAfterLast('.', "")
            return when (ext) {
                "bin" -> FONT
                "txb" -> SETTING
                "bap" -> BMAP
                "hex", "hey" -> if (isBootName(lower)) BOOT else MAIN
                else -> UNKNOWN
            }
        }

        private fun isBootName(lower: String): Boolean =
            Regex("""[_\-(]b(v|v?\d)|boot""").containsMatchIn(lower)
    }
}

/** 一个固件文件（可来自磁盘，也可来自 zip 条目）。 */
data class DigiFirmwareFile(
    val path: String,
    val name: String,
    val kind: FirmwareFileKind,
    val model: String,
    val version: String,
    val size: Long,
    val startAddr: Long = -1,
    val endAddr: Long = -1,
    val payloadLen: Long = -1,
    val tag: String = "",
    val valid: Boolean = true,
    val note: String = "",
) {
    /** 供 UI 展示的地址区间；无地址信息（.hey/.hex）显示 `-`。 */
    val addressRange: String
        get() = if (startAddr >= 0 && endAddr >= startAddr) {
            "0x%X-0x%X".format(startAddr, endAddr)
        } else {
            "-"
        }
}

/** 一个升级包：同一目录（或同一个 zip）下的一组固件文件。 */
data class DigiFirmwarePackage(
    val name: String,
    val location: String,
    val model: String,
    val version: String,
    val files: List<DigiFirmwareFile>,
    val complete: Boolean,
    val warnings: List<String> = emptyList(),
) {
    val totalBytes: Long get() = files.sumOf { it.size }

    /**
     * 固件族（STE47 单排 / STE48 双排 …）：先取包名，包名没有再看文件名。
     * 110 系列两种主板必须按族选包，刷错族会「UPDATE OK 但版本不变」。
     */
    val family: String get() = DigiFirmwareSpec.familyOf(name)
        .ifBlank {
            files.firstNotNullOfOrNull { f ->
                DigiFirmwareSpec.familyOf(f.name).ifBlank { null }
            } ?: ""
        }

    /** 按官方升级顺序排列的文件（同类型内保持原始顺序）。 */
    fun orderedFiles(): List<DigiFirmwareFile> =
        DigiFirmwareSpec.FLASH_ORDER.flatMap { kind -> files.filter { it.kind == kind } } +
            files.filter { it.kind == FirmwareFileKind.UNKNOWN }

    /** 该包是否适用于指定机型（型号归一化后比较）。 */
    fun matchesModel(deviceModel: String): Boolean {
        val want = DigiFirmwareSpec.normalizeModel(deviceModel)
        if (want.isBlank()) return false
        // 110 系列（SM-110P/N）没有独立固件：原厂用 SM101（STE47 单排）/
        // SM101+（STE48 双排）两族的包，包名里会写「寺冈110P…」。因此互认。
        val candidates = buildSet {
            add(want)
            if (want.startsWith("SM110")) add("SM101")
        }
        return files.any { DigiFirmwareSpec.normalizeModel(it.model) in candidates } ||
            DigiFirmwareSpec.normalizeModel(model) in candidates
    }
}

/** 前置检查项结果。[ok] 为 false 时 [detail] 给出可执行的修复建议。 */
data class FirmwareCheck(val key: String, val ok: Boolean, val detail: String = "")
