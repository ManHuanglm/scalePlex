package com.scaleplex.driver.impl.yousheng

import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.TradeRecord
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.datetime.LocalDateTime as KxLocalDateTime

/**
 * 友声 JH 族 **原生 TXT 协议**编解码（纯函数，无 IO）。
 *
 * 协议来自 2026-11-30 的真机抓包（本地 TCP 代理 + 假秤服务端），帧格式：
 * ```
 * 一行 = 字段 TAB 分隔，命令帧以 "\t\r\n" 结尾
 * 请求：UPL \t INF \t \r\n           → 应答：\r\n DWL \t INF \t \r\n + 若干信息行 + END \t INF \t \r\n
 * ```
 * 命令全集（已全部真机/假秤验证）：
 *
 * | 操作 | 请求帧 | 应答 |
 * |---|---|---|
 * | 握手 | `UPL INF` | `DWL INF` + `INA`(字符集/容量) + `INM`(序列号) + `INF`(店名/机名/机型) + `END INF` |
 * | 读时间 | `UPL TIM` | `TIM yy MM dd HH mm ss` |
 * | 写时间 | `DWL TIM` + `TIM ...` + `END TIM` | 无 ACK（需回读校验） |
 * | 回收 PLU | `UPL PLU 0` | `PLU ...` 多条 + `END PLU` |
 * | 下发 PLU | `DWL PLU` + `PLU ...` 多条 + `END PLU` | 无 ACK（需回读校验） |
 * | 删除 PLU | `CLR PLU <id>` + `CLR END` | 无 ACK（需回读校验） |
 * | 回收流水 | `UPL REP 1` | `REP`+`RES` 成对多组 + `END REP` |
 * | 清空流水 | `CLR REP 0` + `CLR END` | 无 ACK（需回读校验） |
 *
 * 数值格式是 `<整数>,<小数位数>`（**逗号后不是小数部分，而是小数位数**）：
 * `555,2` = 5.55，`100,2` = 1.00，`25,3` = 0.025（kg），`1,0` = 1。这一条是抓包比对
 * `RES` 行与 DLL 输出后确认的——按"逗号=小数点"解析会把 5.55 读成 555.2。
 *
 * 字符集由握手 `INA` 字段声明（本机 192.168.3.189 为 UTF-8）；老机型回 GBK 时按 GBK 收发。
 * 原来的 32 位 JHScale.dll 桥接按 GBK 写中文，导致中文品名在秤面上是乱码，原生实现按声明的
 * 字符集编码，该问题一并消除。
 */
internal object YouShengTxtProtocol {

    const val VERSION = "1.0"

    // ---- 命令字 ----
    const val UPL = "UPL"
    const val DWL = "DWL"
    const val CLR = "CLR"
    const val END = "END"

    const val INF = "INF"
    const val TIM = "TIM"
    const val PLU = "PLU"
    const val REP = "REP"

    /** 计重 / 计件（真机：1 = 计重，0 = 计件；与 DLL 桥接一致）。 */
    const val UNIT_WEIGH = 1
    const val UNIT_COUNT = 0

    // ---- 帧 ----

    /** 命令帧：字段用 TAB 连接，并以 `TAB CRLF` 结尾（真机抓包一致）。 */
    fun frame(vararg fields: String): String = fields.joinToString("\t") + "\t\r\n"

    /** 数据帧（PLU/TIM 记录行）：字段用 TAB 连接，仅以 CRLF 结尾。 */
    fun dataLine(fields: List<String>): String = fields.joinToString("\t") + "\r\n"

    fun endFrame(type: String): String = frame(END, type)

    // ---- 文本解码 ----

    /**
     * 单行字节 → 字符串，**按行容错解码**。
     *
     * 真机（`192.168.3.189`）实测同一台秤上并存三种数据：
     * 1. 我们写进去的中文 = UTF-8（`E5 A4 A7 E7 99 BD E8 8F 9C` = 大白菜）；
     * 2. 秤里原有的 500+ 条老记录 = GBK（`D4 AA C9 FA` = 元生），按 UTF-8 解会是 `▪▪▪▪` 豆腐块；
     * 3. 出厂国际模板的泰文/希伯来文 = UTF-8（`E0 B8 9C...` = ผลไม้），且**有的被固件按字节长度截断**，
     *    末字节残缺（`E0 B9 3F`）。
     *
     * 所以不能"整块一种编码"，也不能"只要有一个坏字节就退回 GBK"（那样泰文会变成 `喔涑弗`）。
     * 判据是**非 ASCII 字节里的非法占比**：UTF-8 校验几乎全过 → 按 UTF-8 解（容忍个别截断字节）；
     * 大面积非法（老 GBK 数据通常一半以上字节非法）→ 退回 GBK。
     * 用非 ASCII 字节做分母的原因：一行 63 个字段大半是 `0` / `0,0`，拿整行长度当分母会把
     * "只有品名是 GBK" 的行判成合法 UTF-8。
     */
    fun decodeLine(bytes: ByteArray, declared: Charset): String {
        if (declared != Charsets.UTF_8) return String(bytes, declared)
        val bad = invalidUtf8Bytes(bytes)
        if (bad == 0) return String(bytes, Charsets.UTF_8)
        val nonAscii = bytes.count { (it.toInt() and 0xff) >= 0x80 }
        if (bad * 5 <= nonAscii) return String(bytes, Charsets.UTF_8)
        val gbk = String(bytes, YouShengInfo.GBK)
        return if (gbk.contains('\uFFFD')) String(bytes, Charsets.UTF_8) else gbk
    }

    /** UTF-8 严格校验，返回非法字节个数（非法序列只记 1，避免一处断裂触发整行回退）。 */
    fun invalidUtf8Bytes(bytes: ByteArray): Int {
        var i = 0
        var bad = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xff
            if (b < 0x80) { i++; continue }
            val need = when {
                b and 0xE0 == 0xC0 -> 1
                b and 0xF0 == 0xE0 -> 2
                b and 0xF8 == 0xF0 -> 3
                else -> -1
            }
            if (need < 0) { bad++; i++; continue }
            var ok = i + need < bytes.size
            if (ok) {
                for (k in 1..need) {
                    val c = bytes[i + k].toInt() and 0xff
                    if (c and 0xC0 != 0x80) { ok = false; break }
                }
            }
            if (ok) i += need + 1 else { bad++; i++ }
        }
        return bad
    }

    // ---- 数值 ----

    /**
     * 解析 `<整数>,<小数位数>` → Double。无逗号时按普通整数。
     * 例：`555,2` → 5.55；`25,3` → 0.025；`1,0` → 1.0。
     */
    fun parseScaled(raw: String): Double {
        val s = raw.trim()
        if (s.isEmpty()) return 0.0
        val i = s.lastIndexOf(',')
        if (i < 0) return s.replace(',', '.').toDoubleOrNull() ?: 0.0
        val intPart = s.substring(0, i).trim().ifEmpty { "0" }
        val decDigits = s.substring(i + 1).trim().toIntOrNull() ?: 0
        val base = intPart.toDoubleOrNull() ?: return 0.0
        if (decDigits <= 0) return base
        var div = 1.0
        repeat(decDigits) { div *= 10.0 }
        return base / div
    }

    /** `<整数>,<小数位数>` 中的小数位数（用于判断该值是不是重量，见 [parseTradeRecords]）。 */
    fun decimalsOf(raw: String): Int {
        val i = raw.lastIndexOf(',')
        return if (i < 0) 0 else raw.substring(i + 1).trim().toIntOrNull() ?: 0
    }

    /** 金额（分）→ 协议值。0 写 `0,0`（与抓包中 DLL 的写法一致），其余写 `<分>,2`。 */
    fun money(minor: Long): String = if (minor == 0L) "0,0" else "$minor,2"

    /** 克 → 千克协议值（`25` 克 → `25,3` = 0.025kg）；0 写 `0,0`。 */
    fun grams(grams: Int): String = if (grams == 0) "0,0" else "$grams,3"

    /** 协议值 → 分（金额）。 */
    fun toMinor(raw: String): Long = (parseScaled(raw) * 100).roundToLong()

    // ---- PLU ----

    /**
     * [PluItem] → `PLU` 数据行（63 个字段，与真机抓到的下发帧逐字段对齐）。
     *
     * 字段序：`PLU, ID, Remark, Index(条码), Unit, Price, Cost, Tare, Label1, BarT1, BarF1,
     * Label2, BarT2, BarF2, Class, Text1..Text8, PS_*(5), PC_*(5), DF_D, DF_U, DF_DN, DF_UN,
     * DA×4(Sort,Day,Dn,Up,Num), TaxSort, TaxData, Ssp×4`
     */
    fun encodePlu(plu: PluItem): String {
        val fields = ArrayList<String>(63)
        fields += PLU
        fields += plu.pluNo.toString()
        fields += "0"                                    // Remark
        fields += plu.eanCode.trim()                     // Index（条码）
        fields += if (plu.weightFlag == 1) "$UNIT_COUNT" else "$UNIT_WEIGH"
        fields += money(plu.unitPrice)
        fields += money(plu.cost)
        fields += grams(plu.tare)
        fields += "1"                                    // Label1
        fields += listOf("0", "0", "0", "0", "0")        // BarT1, BarF1, Label2, BarT2, BarF2
        fields += plu.mainGroup.toString()               // Class
        fields += plu.name                               // Text1
        repeat(7) { fields += "" }                       // Text2..Text8
        fields += "1"                                    // PS_SD（促销启用，与 DLL 默认一致）
        fields += listOf("0", "0", "0", "0")             // PS_ST, PS_PD, PS_PT, PS_UD
        repeat(5) { fields += "0" }                      // PC_SD..PC_UD
        fields += "0"                                    // DF_D
        fields += "0"                                    // DF_U
        fields += "0,0"                                  // DF_DN
        fields += "0,0"                                  // DF_UN
        repeat(4) {                                      // DA[0..3]
            fields += "0"                                // Sort
            fields += "0"                                // Day
            fields += "0,0"                              // Dn
            fields += "0,0"                              // Up
            fields += "0,0"                              // Num
        }
        fields += "0"                                    // TaxSort
        fields += "0"                                    // TaxData
        repeat(4) { fields += "0" }                      // SspValue[4]
        check(fields.size == 63) { "友声 PLU 帧字段数应为 63，实际 ${fields.size}" }
        return dataLine(fields)
    }

    /** `PLU` 数据行 → [PluItem]；非 PLU 行返回 null。 */
    fun parsePlu(line: String): PluItem? {
        if (!line.startsWith("$PLU\t")) return null
        val f = line.split('\t')
        if (f.size < 23) return null
        val id = f[1].trim().toIntOrNull() ?: return null
        val unit = f[4].trim().toIntOrNull() ?: UNIT_WEIGH
        // 商品编码位置因固件而异：秤内既有商品把编码放在 Remark（整型，如 20198 → 9220198），
        // 而官方 DLL 下发时写的是 Index 字符串。两处都认，Index 优先。
        val index = f[3].trim().ifBlank { f[2].trim().takeIf { it != "0" } ?: "" }
        return PluItem(
            pluNo = id,
            name = f[15],
            eanCode = index,
            weightFlag = if (unit == UNIT_COUNT) 1 else 0,
            mainGroup = f[14].trim().toIntOrNull() ?: 0,
            unitPrice = toMinor(f[5]),
            cost = toMinor(f[6]),
            tare = (parseScaled(f[7]) * 1000).roundToInt(),
        )
    }

    // ---- 信息 ----

    /** 握手应答行 → 设备信息。 */
    fun parseInfo(lines: List<String>): YouShengInfo {
        var info = YouShengInfo()
        for (line in lines) {
            val f = line.split('\t')
            when (f.firstOrNull()) {
                "INA" -> info = info.copy(
                    charset = f.getOrNull(2)?.trim().orEmpty(),
                    maxPlu = f.getOrNull(4)?.trim()?.toIntOrNull() ?: 0,
                    maxReport = f.getOrNull(5)?.trim()?.toIntOrNull() ?: 0,
                )
                "INM" -> info = info.copy(
                    serial = f.getOrNull(1)?.trim().orEmpty(),
                    machineNo = f.getOrNull(3)?.trim().orEmpty(),
                )
                INF -> info = info.copy(
                    shopName = f.getOrNull(1)?.trim().orEmpty(),
                    machineName = f.getOrNull(2)?.trim().orEmpty(),
                    machineNo = f.getOrNull(3)?.trim().orEmpty().ifBlank { info.machineNo },
                    model = f.getOrNull(4)?.trim().orEmpty(),
                )
            }
        }
        return info
    }

    // ---- 时间 ----

    /** `TIM` 行 → 年月日时分秒（7 个元素：TIM, yy, MM, dd, HH, mm, ss）。 */
    fun parseTime(line: String): List<Int>? {
        val f = line.split('\t')
        if (f.firstOrNull() != TIM || f.size < 7) return null
        val n = (1..6).map { f[it].trim().toIntOrNull() ?: return null }
        return listOf(2000 + n[0], n[1], n[2], n[3], n[4], n[5])
    }

    /** 当前时间 → `TIM` 数据行（两位年份，与真机抓包一致）。 */
    /**
     * 校时数据行：**必须以制表符结尾**（`TIM\t…\t\r\n`）。
     *
     * 真机 192.168.3.85 实测：少了结尾的 `\t` 时秤端对 `DWL TIM` 静默忽略——
     * 写完回读还是旧时间（旧固件 192.168.3.189 恰好容忍，才没暴露）。
     * 与命令帧 [frame] 保持一致。
     */
    fun encodeTime(now: java.time.LocalDateTime): String = frame(
        TIM,
        (now.year % 100).toString().padStart(2, '0'),
        now.monthValue.toString().padStart(2, '0'),
        now.dayOfMonth.toString().padStart(2, '0'),
        now.hour.toString().padStart(2, '0'),
        now.minute.toString().padStart(2, '0'),
        now.second.toString().padStart(2, '0'),
    )

    // ---- 流水 ----

    /**
     * `REP`（头）+ `RES`（明细）成对行 → [TradeRecord] 列表。
     *
     * `REP`：`REP, yy, MM, dd, HH, mm, ss, FID, SID, ?`
     * `RES`：`RES, SubID, 金额, PLU, Class, Dept, Cost, 数量, Unit, ?, Tax, Text1..4, 单价, ?, 品名`
     *
     * 数量用"小数位数"判断量纲：3 位小数 = 千克（`25,3` = 0.025kg = 25 克），1 位小数 = 件数。
     */
    fun parseTradeRecords(lines: List<String>): List<TradeRecord> {
        val out = ArrayList<TradeRecord>()
        var head: List<String>? = null
        for (line in lines) {
            val f = line.split('\t')
            when (f.firstOrNull()) {
                REP -> head = f
                "RES" -> {
                    val h = head ?: continue
                    out += buildTrade(h, f)
                    head = null
                }
            }
        }
        return out
    }

    private fun buildTrade(h: List<String>, r: List<String>): TradeRecord {
        val yy = h.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
        val mo = h.getOrNull(2)?.trim()?.toIntOrNull() ?: 1
        val dd = h.getOrNull(3)?.trim()?.toIntOrNull() ?: 1
        val hh = h.getOrNull(4)?.trim()?.toIntOrNull() ?: 0
        val mi = h.getOrNull(5)?.trim()?.toIntOrNull() ?: 0
        val ss = h.getOrNull(6)?.trim()?.toIntOrNull() ?: 0
        val countRaw = r.getOrNull(7).orEmpty()
        val weightGrams = if (decimalsOf(countRaw) >= 3) (parseScaled(countRaw) * 1000).roundToInt() else 0
        return TradeRecord(
            recordNo = h.getOrNull(7)?.trim()?.toLongOrNull() ?: 0L,
            timestamp = runCatching {
                KxLocalDateTime(2000 + yy, mo, dd, hh, mi, ss)
            }.getOrNull(),
            pluNo = r.getOrNull(3)?.trim()?.toIntOrNull() ?: 0,
            pluName = r.getOrNull(17)?.trim().orEmpty(),
            weight = weightGrams,
            unitPrice = toMinor(r.getOrNull(15).orEmpty()),
            amount = toMinor(r.getOrNull(2).orEmpty()),
            operator = h.getOrNull(8)?.trim().orEmpty(),
        )
    }

    /** 行内是否含该命令字（用于从应答块里挑数据行）。 */
    fun isDataLine(line: String, tag: String): Boolean = line.startsWith("$tag\t")

    /** 两个时间差是否在 [toleranceSec] 内（校时回读校验用）。 */
    fun closeEnough(a: java.time.LocalDateTime, b: java.time.LocalDateTime, toleranceSec: Long = 120): Boolean =
        abs(java.time.Duration.between(a, b).seconds) <= toleranceSec
}

/** 握手读到的设备信息。 */
internal data class YouShengInfo(
    val model: String = "",
    val firmware: String = "",
    val charset: String = "",
    val shopName: String = "",
    val machineName: String = "",
    val machineNo: String = "",
    val serial: String = "",
    val maxPlu: Int = 0,
    val maxReport: Int = 0,
) {
    /** 秤端字符集：声明 UTF-8 用 UTF-8，其余（老机型）按 GBK。 */
    val textCharset: java.nio.charset.Charset
        get() = if (charset.contains("UTF", ignoreCase = true)) Charsets.UTF_8 else GBK

    companion object {
        val GBK: java.nio.charset.Charset =
            runCatching { java.nio.charset.Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
    }
}
