package com.scaleplex.service

import com.scaleplex.core.model.TradeRecord
import com.scaleplex.db.Database
import com.scaleplex.db.exec
import com.scaleplex.db.insert
import com.scaleplex.db.query
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** 秤端推送的一帧原始报文（留档用于补齐私有协议）。 */
data class RawPush(
    val id: Long,
    val ts: Long,
    val sourceIp: String,
    val sourcePort: Int,
    val hex: String,
    val parsed: Boolean,
    /** TCP / UDP。现场实测托利多走 UDP 2305。 */
    val proto: String = "TCP",
    /** PUBLISH / TRADE / UNKNOWN。 */
    val frameType: String = "",
)

/** 设备发布帧的最近一次记录（每台秤只保留最新一条）。 */
data class DevicePublishRow(val info: ArtsDevicePublish, val ts: Long)

/**
 * 可插拔的推送帧解析器。返回 null = 该帧格式尚未识别（只留档，不写流水库）。
 *
 * 默认实例为 [CompositeTradePushParser]：先走依据现场真实抓包实现的
 * [MettlerArtsPushParser]（ARTS XML + 接口文档 Details 字段），失败再回退文本兜底。
 */
interface TradePushParser {
    fun parse(bytes: ByteArray, sourceIp: String): List<TradeRecord>?
}

/**
 * 托利多流水推送接收器：**TCP + UDP 双栈**监听，逐帧分类处理。
 *
 * 2026-12-01 现场真实抓包结论：秤端（bComS / bPlus）周期性把
 * `<Message><ARTSCommonHeader MessageType="Publish"/><NetworkExploration ActionCode="Publish">…`
 * 发往 PC 侧 **UDP 2305**（594 字节 UTF-8 XML）。旧实现只监听 TCP，因此
 * `trade_push_raw` 一直是空的。现按真实协议补齐：
 * - 同一端口同时开 TCP（新秤交易上传）与 UDP（老秤 / 设备发布）监听；
 * - `NetworkExploration Publish` 识别为设备发布，结构化落 `arts_device_publish`
 *   （每台只留最新一条，避免高频心跳淹没流水留档）；
 * - 交易明细帧按 ARTS XML + Details 字段解析后增量写入本地流水库；
 * - 无法识别的二进制帧仅留档，绝不猜测金额写库。
 *
 * 与「读流水」的区别：读流水是 PC 主动从秤拉取，托利多无服务直连 DLL 不含该组件；
 * 这里走秤端主动推送，不依赖 requireAdministrator 的 MTScaleKey 服务。
 */
class TradePushReceiver(
    private val db: Database,
    private val tradeLog: TradeLogService,
    private val deviceResolver: (String) -> Long?,
    initialPort: Int = 2305,
    private val onDevicePublish: ((ArtsDevicePublish) -> Unit)? = null,
) {
    /** UI 单端口入口：赋值时同步 TCP/UDP 端口列表。 */
    @Volatile
    var port: Int = initialPort
        set(value) {
            field = value
            tcpPorts = listOf(value)
            udpPorts = listOf(value)
        }

    @Volatile var tcpPorts: List<Int> = listOf(initialPort)
    @Volatile var udpPorts: List<Int> = listOf(initialPort)

    @Volatile var running: Boolean = false
        private set

    /** 收到的总帧数（含设备发布帧）。 */
    @Volatile var received: Int = 0
        private set

    /** 成功写入流水库的明细条数。 */
    @Volatile var parsed: Int = 0
        private set

    /** 识别到的 ARTS 设备发布帧数。 */
    @Volatile var published: Int = 0
        private set

    @Volatile var lastPacketAt: Long = 0L
        private set
    @Volatile var lastError: String = ""
        private set

    @Volatile var parser: TradePushParser = CompositeTradePushParser()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tcpServers: List<Pair<Int, ServerSocket>> = emptyList()
    private var udpSockets: List<Pair<Int, DatagramSocket>> = emptyList()
    private var jobs: List<Job> = emptyList()

    fun start(): Result<Unit> = runCatching {
        if (running) return Result.success(Unit)
        val openedTcp = mutableListOf<Pair<Int, ServerSocket>>()
        val openedUdp = mutableListOf<Pair<Int, DatagramSocket>>()
        val errors = mutableListOf<String>()
        tcpPorts.distinct().forEach { p ->
            runCatching {
                ServerSocket(p).apply { reuseAddress = true; soTimeout = 1000 }
            }.onSuccess { openedTcp += p to it }
                .onFailure { errors += "TCP:$p ${it.message ?: it.javaClass.simpleName}" }
        }
        udpPorts.distinct().forEach { p ->
            runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(p))
                    soTimeout = 1000
                }
            }.onSuccess { openedUdp += p to it }
                .onFailure { errors += "UDP:$p ${it.message ?: it.javaClass.simpleName}" }
        }
        if (openedTcp.isEmpty() && openedUdp.isEmpty()) {
            error(errors.joinToString("; ").ifBlank { "no port available" })
        }
        tcpServers = openedTcp
        udpSockets = openedUdp
        running = true
        lastError = errors.joinToString("; ")
        val launched = mutableListOf<Job>()
        openedTcp.forEach { (p, s) -> launched += scope.launch { tcpAcceptLoop(s, p) } }
        openedUdp.forEach { (p, s) -> launched += scope.launch { udpLoop(s, p) } }
        jobs = launched
        Unit
    }.onFailure { lastError = it.message ?: "start failed" }

    fun stop() {
        running = false
        tcpServers.forEach { runCatching { it.second.close() } }
        udpSockets.forEach { runCatching { it.second.close() } }
        tcpServers = emptyList()
        udpSockets = emptyList()
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        lastError = ""
    }

    private fun CoroutineScope.tcpAcceptLoop(server: ServerSocket, bindPort: Int) {
        while (isActive && running) {
            try {
                val client = server.accept()
                launch { handleTcp(client, bindPort) }
            } catch (_: SocketTimeoutException) {
                // 超时只是为了让 stop() 能及时退出 accept 循环
            } catch (e: Exception) {
                if (running) lastError = e.message ?: e.javaClass.simpleName
                break
            }
        }
    }

    private fun handleTcp(client: Socket, bindPort: Int) {
        client.use { s ->
            s.soTimeout = 2000
            val buf = ByteArray(8192)
            val out = ByteArrayOutputStream()
            try {
                while (true) {
                    val n = s.getInputStream().read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 65536) break
                }
            } catch (_: SocketTimeoutException) {
                // 秤端发完一帧后不主动断连，超时即认为本帧结束
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) return
            handleFrame(bytes, s.inetAddress?.hostAddress ?: "", s.port, "TCP")
        }
    }

    private fun CoroutineScope.udpLoop(socket: DatagramSocket, bindPort: Int) {
        val buf = ByteArray(65535)
        while (isActive && running) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val bytes = buf.copyOfRange(packet.offset, packet.offset + packet.length)
                if (bytes.isEmpty()) continue
                handleFrame(bytes, packet.address?.hostAddress ?: "", packet.port, "UDP")
            } catch (_: SocketTimeoutException) {
                // 让 stop() 能及时退出
            } catch (e: Exception) {
                if (running) lastError = e.message ?: e.javaClass.simpleName
                break
            }
        }
    }

    private fun handleFrame(bytes: ByteArray, ip: String, sourcePort: Int, proto: String) {
        received++
        lastPacketAt = System.currentTimeMillis()
        when (val kind = ArtsPushFrames.classify(bytes, ip, sourcePort)) {
            is PushFrameKind.DevicePublish -> {
                published++
                runCatching { recordPublish(kind.info) }
                runCatching { onDevicePublish?.invoke(kind.info) }
                // 设备发布是高频心跳（实测 11~30s/台），只落结构化表，不占用流水留档
                return
            }
            PushFrameKind.Trade -> handleTrade(bytes, ip, sourcePort, proto, "TRADE")
            PushFrameKind.Unknown -> handleTrade(bytes, ip, sourcePort, proto, "UNKNOWN")
        }
    }

    private fun handleTrade(bytes: ByteArray, ip: String, sourcePort: Int, proto: String, frameType: String) {
        val records = runCatching { parser.parse(bytes, ip) }.getOrNull()
        val deviceId = deviceResolver(ip)
        val written = if (!records.isNullOrEmpty() && deviceId != null) {
            runCatching { tradeLog.append(deviceId, records.map { it.copy(deviceId = deviceId) }) }
                .getOrDefault(0)
        } else 0
        if (written > 0) parsed += written
        archive(bytes, ip, sourcePort, written > 0, proto, if (written > 0) "TRADE" else frameType)
    }

    private fun archive(
        bytes: ByteArray, ip: String, sourcePort: Int, ok: Boolean, proto: String, frameType: String,
    ) {
        runCatching {
            db.withDb { c ->
                c.insert(
                    """INSERT INTO trade_push_raw
                       (ts,source_ip,source_port,payload_hex,parsed,proto,frame_type)
                       VALUES (?,?,?,?,?,?,?)""",
                    System.currentTimeMillis(), ip, sourcePort, hex(bytes.take(4096)),
                    if (ok) 1 else 0, proto, frameType,
                )
                c.createStatement().use {
                    it.executeUpdate(
                        """DELETE FROM trade_push_raw WHERE id NOT IN
                           (SELECT id FROM trade_push_raw ORDER BY ts DESC, id DESC LIMIT 500)""",
                    )
                }
            }
        }
    }

    private fun recordPublish(info: ArtsDevicePublish) {
        db.withDb { c ->
            // 先删后插，避免依赖较新 SQLite 的 UPSERT 语法
            c.exec(
                "DELETE FROM arts_device_publish WHERE source_ip=? AND device_id=?",
                info.sourceIp, info.deviceId,
            )
            c.insert(
                """INSERT INTO arts_device_publish
                   (ts,source_ip,source_port,device_id,model_name,serial_number,firmware_version,
                    device_no,department_id,ip_address,tcp_port,device_time,time_since_set,raw_length)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                System.currentTimeMillis(), info.sourceIp, info.sourcePort, info.deviceId,
                info.modelName, info.serialNumber, info.firmwareVersion, info.deviceNo,
                info.departmentId, info.ipAddress, info.tcpPort, info.deviceTime,
                info.timeSinceSet, info.rawLength,
            )
        }
    }

    fun recentRaw(limit: Int = 20): List<RawPush> = runCatching {
        db.withDb { c ->
            c.query(
                "SELECT * FROM trade_push_raw ORDER BY ts DESC, id DESC LIMIT ?", limit,
            ) { rs ->
                RawPush(
                    id = rs.getLong("id"), ts = rs.getLong("ts"),
                    sourceIp = rs.getString("source_ip") ?: "", sourcePort = rs.getInt("source_port"),
                    hex = rs.getString("payload_hex") ?: "", parsed = rs.getInt("parsed") == 1,
                    proto = rs.getString("proto") ?: "TCP",
                    frameType = rs.getString("frame_type") ?: "",
                )
            }
        }
    }.getOrDefault(emptyList())

    fun recentPublish(limit: Int = 20): List<DevicePublishRow> = runCatching {
        db.withDb { c ->
            c.query(
                "SELECT * FROM arts_device_publish ORDER BY ts DESC LIMIT ?", limit,
            ) { rs ->
                DevicePublishRow(
                    ArtsDevicePublish(
                        sourceIp = rs.getString("source_ip") ?: "",
                        sourcePort = rs.getInt("source_port"),
                        deviceId = rs.getString("device_id") ?: "",
                        modelName = rs.getString("model_name") ?: "",
                        serialNumber = rs.getString("serial_number") ?: "",
                        firmwareVersion = rs.getString("firmware_version") ?: "",
                        deviceNo = rs.getInt("device_no"),
                        departmentId = rs.getInt("department_id"),
                        ipAddress = rs.getString("ip_address") ?: "",
                        tcpPort = rs.getInt("tcp_port"),
                        deviceTime = rs.getString("device_time") ?: "",
                        timeSinceSet = rs.getLong("time_since_set"),
                        rawLength = rs.getInt("raw_length"),
                    ),
                    ts = rs.getLong("ts"),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun hex(bytes: List<Byte>): String = bytes.joinToString(" ") { "%02X".format(it) }
}

/**
 * 文本 / XML 兜底解析：把 `<Key>Value</Key>`、`Key=Value`、`"Key":"Value"` 统一抽成键值表，
 * 再按接口文档 Details 表的字段名（中英别名）映射到 TradeRecord。
 * 二进制私有帧会返回 null —— 此时只留档，绝不猜测金额写入数据库。
 */
class TextTradePushParser : TradePushParser {

    private val kv = Regex(
        """(?:<([A-Za-z_]\w*)>\s*([^<]*)\s*</\1>)|([A-Za-z_]\w*)\s*[=:]\s*["']?([^"'<>,;\s}\]]+)|"([A-Za-z_]\w*)"\s*[:=]\s*"?([^",}\]]+)""",
    )

    private fun fields(block: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        kv.findAll(block).forEach { m ->
            val key = (m.groupValues[1].ifBlank { m.groupValues[3] }.ifBlank { m.groupValues[5] }).lowercase()
            val value = m.groupValues[2].ifBlank { m.groupValues[4] }.ifBlank { m.groupValues[6] }.trim()
            if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun pick(f: Map<String, String>, aliases: List<String>): String? =
        aliases.firstNotNullOfOrNull { f[it.lowercase()] }

    private fun minor(s: String?): Long {
        val v = s?.trim()?.replace(",", "")?.replace("¥", "")?.toDoubleOrNull() ?: return 0L
        return (v * 100).roundToLong()
    }

    private fun grams(s: String?): Int {
        val v = s?.trim()?.replace(",", "")?.replace("kg", "", true)?.trim()?.toDoubleOrNull() ?: return 0
        return (v * 1000).roundToInt()
    }

    private fun time(s: String?): LocalDateTime? = runCatching {
        val d = Regex("""(\d{4})-?(\d{2})-?(\d{2})[T\s]?(\d{2}):?(\d{2}):?(\d{2})""").find(s.orEmpty())
            ?: return null
        val (y, mo, da, h, mi, se) = d.destructured
        LocalDateTime(y.toInt(), mo.toInt(), da.toInt(), h.toInt(), mi.toInt(), se.toInt())
    }.getOrNull()

    override fun parse(bytes: ByteArray, sourceIp: String): List<TradeRecord>? {
        val raw = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        // 二进制帧（大量不可打印字节）不猜，留给抓包分析
        if (raw.count { it.code in 9..13 || it.code in 32..126 || it.code > 127 } < raw.length * 0.8) return null
        val blocks = Regex(
            """<(?:Detail|Record|Row|Trade|Item)\b[^>]*>.*?</(?:Detail|Record|Row|Trade|Item)>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(raw).map { it.value }.toList().ifEmpty { raw.lines().filter { it.isNotBlank() } }

        val records = blocks.mapNotNull { block ->
            val f = fields(block)
            val pluNo = pick(f, listOf("pluno", "plu_no", "itemno", "articleNo", "商品号", "货号"))
                ?.toIntOrNull() ?: return@mapNotNull null
            TradeRecord(
                recordNo = pick(f, listOf("flowno", "ticketno", "recordno", "交易编号", "收据号"))?.toLongOrNull() ?: 0L,
                timestamp = time(pick(f, listOf("tradetime", "datetime", "time", "交易时间"))),
                pluNo = pluNo,
                pluName = pick(f, listOf("pluname", "plu_name", "name", "品名", "商品名称")) ?: "",
                weight = grams(pick(f, listOf("weight", "重量"))),
                unitPrice = minor(pick(f, listOf("unitprice", "price", "单价"))),
                amount = minor(pick(f, listOf("amount", "total", "totalamount", "总价", "金额"))),
                operator = sourceIp,
            )
        }
        return records.ifEmpty { null }
    }
}
