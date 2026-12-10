package com.scaleplex.service

import com.scaleplex.core.model.TradeRecord
import kotlinx.datetime.LocalDateTime
import java.nio.charset.Charset
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 托利多秤端 ARTS `NetworkExploration Publish` 设备发布帧的解析结果。
 *
 * 来源：2026-12-01 现场真实抓包（tools/trade_push_capture.py，UDP 2305）。
 * 样例（594 字节，UTF-8 XML）：
 * ```
 * <Message><ARTSCommonHeader MessageType="Publish"/><NetworkExploration ActionCode="Publish">
 * <DeviceMap><DeviceID>00:10:52:D1:90:86</DeviceID><ModelName>bComS</ModelName>
 * <SerialNumber>C117646836</SerialNumber><FirmwareVersion>...</FirmwareVersion>
 * <DeviceNo>54</DeviceNo><DepartmentID>0</DepartmentID><IPAddress>192.168.0.231</IPAddress>
 * <TCPPort>3001</TCPPort><DeviceTime>2026-12-01T10:02:29</DeviceTime>
 * <TimeSinceSet>36462</TimeSinceSet><MappingPort>0</MappingPort><CWANID/>...
 * </DeviceMap></NetworkExploration></Message>
 * ```
 * 该帧由秤端周期性主动发往 PC 侧 2305 端口（实测 11~30 秒一次），
 * 证明秤端流水上传目标就是本机 2305，且**走 UDP**——旧接收器只监听 TCP，一帧都收不到。
 */
data class ArtsDevicePublish(
    val sourceIp: String,
    val sourcePort: Int,
    val deviceId: String,
    val modelName: String,
    val serialNumber: String,
    val firmwareVersion: String,
    val deviceNo: Int,
    val departmentId: Int,
    val ipAddress: String,
    val tcpPort: Int,
    val deviceTime: String,
    val timeSinceSet: Long,
    val rawLength: Int,
)

/** 一次推送帧的分类。 */
sealed interface PushFrameKind {
    /** 设备发布/注册帧：不写流水库，但可用于设备发现与在线佐证。 */
    data class DevicePublish(val info: ArtsDevicePublish) : PushFrameKind

    /** 疑似交易明细帧：交给 [TradePushParser] 解析。 */
    data object Trade : PushFrameKind

    /** 无法识别（含二进制私有帧）：只留档，绝不猜测金额写库。 */
    data object Unknown : PushFrameKind
}

/**
 * ARTS 报文的轻量解析工具。不引入 DOM 依赖，用正则抽元素/属性成键值表，
 * 既能解析已抓到的 Publish 帧，也能覆盖后续抓到的 Details 交易帧。
 */
object ArtsPushFrames {

    private val ELEM = Regex(
        """<([A-Za-z_][\w.:-]*)[^>]*?>([^<]*)</\1>""",
        RegexOption.IGNORE_CASE,
    )
    private val ATTR = Regex("""([A-Za-z_][\w.:-]*)\s*=\s*["']([^"']*)["']""")
    private val DETAIL_BLOCK = Regex(
        """<(Detail|Record|Row|Trade|Item)\b[^>]*>.*?</\1>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val ENTITY = Regex("""&(amp|lt|gt|quot|apos|#(\d+)|#x([0-9a-fA-F]+));""")

    /** 解码：UTF-8 优先，出现替换符时回退 GBK（部分秤固件品名用 GBK）。 */
    fun decode(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        if ('\uFFFD' !in utf8) return utf8
        return runCatching { String(bytes, Charset.forName("GBK")) }.getOrDefault(utf8)
    }

    fun looksLikeXml(raw: String): Boolean {
        val t = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!t.startsWith("<")) return false
        val printable = raw.count { it.code in 9..13 || it.code in 32..126 || it.code > 127 }
        return printable >= raw.length * 0.8
    }

    private fun unescape(s: String): String = ENTITY.replace(s) { m ->
        when (m.groupValues[1].lowercase()) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
            else -> m.groupValues[2].toIntOrNull()?.toChar()?.toString()
                ?: m.groupValues[3].toIntOrNull(16)?.toChar()?.toString()
                ?: m.value
        }
    }

    /** 抽取元素文本与属性，键统一小写、去命名空间前缀；同名保留第一个值。 */
    fun elements(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        ELEM.findAll(raw).forEach { m ->
            val key = m.groupValues[1].substringAfter(':').lowercase()
            val value = unescape(m.groupValues[2].trim())
            if (key.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(key, value)
        }
        ATTR.findAll(raw).forEach { m ->
            val key = m.groupValues[1].substringAfter(':').lowercase()
            val value = unescape(m.groupValues[2])
            if (key.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(key, value)
        }
        return out
    }

    fun isDevicePublish(raw: String): Boolean =
        raw.contains("<NetworkExploration", ignoreCase = true) ||
            raw.contains("MessageType=\"Publish\"", ignoreCase = true)

    fun classify(bytes: ByteArray, sourceIp: String, sourcePort: Int): PushFrameKind {
        val raw = decode(bytes)
        if (!looksLikeXml(raw)) return PushFrameKind.Unknown
        if (isDevicePublish(raw)) {
            return PushFrameKind.DevicePublish(parsePublish(raw, sourceIp, sourcePort, bytes.size))
        }
        val f = elements(raw)
        val hasTradeField = listOf(
            "pluno", "pluname", "weight", "unitprice", "totalprice", "amount",
            "tradetime", "ticketno", "flowno", "articleno",
        ).any { it in f }
        return if (hasTradeField) PushFrameKind.Trade else PushFrameKind.Unknown
    }

    fun parsePublish(raw: String, sourceIp: String, sourcePort: Int, rawLength: Int = raw.length): ArtsDevicePublish {
        val f = elements(raw)
        fun s(vararg k: String) = k.firstNotNullOfOrNull { f[it] }.orEmpty()
        fun i(vararg k: String) = s(*k).trim().toIntOrNull() ?: 0
        return ArtsDevicePublish(
            sourceIp = sourceIp,
            sourcePort = sourcePort,
            deviceId = s("deviceid"),
            modelName = s("modelname"),
            serialNumber = s("serialnumber"),
            firmwareVersion = s("firmwareversion"),
            deviceNo = i("deviceno"),
            departmentId = i("departmentid"),
            ipAddress = s("ipaddress").ifBlank { sourceIp },
            tcpPort = i("tcpport"),
            deviceTime = s("devicetime"),
            timeSinceSet = s("timesinceset").toLongOrNull() ?: 0L,
            rawLength = rawLength,
        )
    }

    /** 把交易帧切成逐条明细块；没有明细标签时整帧当作一块。 */
    fun detailBlocks(raw: String): List<String> =
        DETAIL_BLOCK.findAll(raw).map { it.value }.toList().ifEmpty { listOf(raw) }

    fun pick(f: Map<String, String>, vararg aliases: String): String? =
        aliases.firstNotNullOfOrNull { f[it.lowercase()] }

    fun minor(s: String?): Long {
        val v = s?.trim()?.replace(",", "")?.replace("¥", "")?.replace("元", "")
            ?.toDoubleOrNull() ?: return 0L
        return (v * 100).roundToLong()
    }

    fun grams(s: String?): Int {
        val v = s?.trim()?.replace(",", "")?.replace("kg", "", true)?.trim()
            ?.toDoubleOrNull() ?: return 0
        return (v * 1000).roundToInt()
    }

    fun time(s: String?): LocalDateTime? = runCatching {
        val d = Regex("""(\d{4})-?(\d{2})-?(\d{2})[T\s]?(\d{2}):?(\d{2}):?(\d{2})""").find(s.orEmpty())
            ?: return null
        val (y, mo, da, h, mi, se) = d.destructured
        LocalDateTime(y.toInt(), mo.toInt(), da.toInt(), h.toInt(), mi.toInt(), se.toInt())
    }.getOrNull()
}

/**
 * 托利多专用推送帧解析器（默认解析器）。
 *
 * 依据：现场真实抓包的 ARTS XML 信封 + 接口开发文档 `Details` 交易明细表字段
 * （FlowNo/TicketNo/TradeTime/PluNo/PluName/Weight/UnitPrice/TotalPrice/OperatorNo…）。
 *
 * - `NetworkExploration Publish` 设备发布帧返回 null（由接收器单独处理，不写流水）。
 * - 交易帧按 `<Detail>` 等明细块逐条映射；字段名大小写/中英别名宽松匹配。
 * - 二进制私有帧返回 null —— 只留档，绝不猜测金额写入数据库。
 */
class MettlerArtsPushParser : TradePushParser {
    override fun parse(bytes: ByteArray, sourceIp: String): List<TradeRecord>? {
        val raw = ArtsPushFrames.decode(bytes)
        if (!ArtsPushFrames.looksLikeXml(raw)) return null
        if (ArtsPushFrames.isDevicePublish(raw)) return null
        val records = ArtsPushFrames.detailBlocks(raw).mapNotNull { block ->
            val f = ArtsPushFrames.elements(block)
            val pluNo = ArtsPushFrames.pick(
                f, "pluno", "plu_no", "itemno", "itemcode", "articleno", "商品号", "货号",
            )?.trim()?.toIntOrNull() ?: return@mapNotNull null
            TradeRecord(
                recordNo = ArtsPushFrames.pick(
                    f, "ticketno", "flowno", "tradeno", "recordno", "receiptno", "交易编号", "收据号",
                )?.trim()?.toLongOrNull() ?: 0L,
                timestamp = ArtsPushFrames.time(
                    ArtsPushFrames.pick(f, "tradetime", "printtime", "datetime", "time", "交易时间"),
                ),
                pluNo = pluNo,
                pluName = ArtsPushFrames.pick(
                    f, "pluname", "plu_name", "name", "itemname", "productname", "品名", "商品名称",
                ).orEmpty(),
                weight = ArtsPushFrames.grams(ArtsPushFrames.pick(f, "weight", "netweight", "重量")),
                unitPrice = ArtsPushFrames.minor(
                    ArtsPushFrames.pick(f, "unitprice", "effectiveprice", "price", "单价"),
                ),
                amount = ArtsPushFrames.minor(
                    ArtsPushFrames.pick(f, "totalprice", "amount", "total", "totalamount", "总价", "金额"),
                ),
                operator = ArtsPushFrames.pick(f, "operatorno", "operator", "操作员")
                    ?.takeIf { it.isNotBlank() } ?: sourceIp,
            )
        }
        return records.ifEmpty { null }
    }
}

/** 组合解析器：先专用 ARTS，失败再回退通用文本/XML 兜底。 */
class CompositeTradePushParser(
    private val primary: TradePushParser = MettlerArtsPushParser(),
    private val fallback: TradePushParser = TextTradePushParser(),
) : TradePushParser {
    override fun parse(bytes: ByteArray, sourceIp: String): List<TradeRecord>? =
        primary.parse(bytes, sourceIp) ?: fallback.parse(bytes, sourceIp)
}
