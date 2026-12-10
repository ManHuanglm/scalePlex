package com.scaleplex.driver.impl.mettler

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 托利多「Scale Manager」管理通道（TCP 3001）的**只读**信息查询。
 *
 * ## 协议来源
 * 2026-12-05 用 `pktmon --pkt-size 0` 抓 `Scale Manager` 与 `192.168.0.66` 的会话：
 *
 * ```
 * 请求（23 字节）：
 *   02 0e 00 01 00 06 00 00 ee 00 f2 0f 00 00 00 00 00 00 00 00 00 b2 8a
 *   02 | len(LE16)=0x000e | 0x0001 | cmd(LE16)=0x0006 | 13 字节参数 | CRC16
 * 应答（74 字节，头部 16 字节 + 文本 + 1）：
 *   scalenumber: 1
 *   department: 1
 *   bootsw:
 *   applsw:F72206396S        ← 应用固件版本，正是固件文件名
 * ```
 *
 * 只做「连接 → 发这条查询 → 读应答 → 解析文本」，不写任何配置。
 */
object MettlerInfoClient {

    private val log = LoggerFactory.getLogger(MettlerInfoClient::class.java)

    /** Scale Manager 管理通道端口。 */
    const val PORT = 3001

    /** 读取设备信息的查询帧（真机抓包原样）。 */
    private val QUERY = byteArrayOf(
        0x02, 0x0e, 0x00, 0x01, 0x00, 0x06, 0x00, 0x00,
        0xee.toByte(), 0x00, 0xf2.toByte(), 0x0f,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0xb2.toByte(), 0x8a.toByte(),
    )

    /**
     * 「进入更新模式」命令**按机型区分**——三种机型的帧只差 2 个字节 + 私有校验，
     * 秤只认自己那一条（2026-12-07 抓包逐台验证）：
     *
     * ```
     * … e5 03 20 08 … 86 36   bCom230 点阵     → 直接进网络刷机状态（tld2.pcap）
     * … e5 03 80 07 … 02 e7   bCom 数字版      → 直接进网络刷机状态（tld3.pcap）
     * … e5 03 c0 03 … e1 f1   RL00 3610E+      → RS232 串口更新模式（mode.pcap）
     * ```
     *
     * 末 2 字节是私有校验（CCITT/XMODEM/MODBUS/ARC/X25 都对不上），只能整条照抄。
     */
    private val ENTER_UPDATE_BCOM230 = byteArrayOf(
        0x02, 0x09, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xe5.toByte(), 0x03, 0x20, 0x08, 0x01, 0x00, 0x01, 0x00,
        0x86.toByte(), 0x36,
    )

    private val ENTER_UPDATE_BCOM_DIGITAL = byteArrayOf(
        0x02, 0x09, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xe5.toByte(), 0x03, 0x80.toByte(), 0x07, 0x01, 0x00, 0x01, 0x00,
        0x02, 0xe7.toByte(),
    )

    private val ENTER_UPDATE_RL00_SERIAL = byteArrayOf(
        0x02, 0x09, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xe5.toByte(), 0x03, 0xc0.toByte(), 0x03, 0x01, 0x00, 0x01, 0x00,
        0xe1.toByte(), 0xf1.toByte(),
    )

    /** 已知的「进入更新模式」命令变体。 */
    enum class UpdateFrame {
        /** bCom230 点阵：以太网更新模式。 */
        BCOM230_ETHERNET,

        /** bCom 数字版：以太网更新模式。 */
        BCOM_DIGITAL_ETHERNET,

        /** RL00 3610E+：RS232 串口更新模式（网络刷写用不到）。 */
        RL00_SERIAL,
    }

    /** 网络刷写要试的帧，按命中率排序（点阵版最常见）。 */
    val NETWORK_FRAMES: List<UpdateFrame> =
        listOf(UpdateFrame.BCOM230_ETHERNET, UpdateFrame.BCOM_DIGITAL_ETHERNET)

    private fun frameFor(frame: UpdateFrame): ByteArray = when (frame) {
        UpdateFrame.BCOM230_ETHERNET -> ENTER_UPDATE_BCOM230
        UpdateFrame.BCOM_DIGITAL_ETHERNET -> ENTER_UPDATE_BCOM_DIGITAL
        UpdateFrame.RL00_SERIAL -> ENTER_UPDATE_RL00_SERIAL
    }

    /**
     * 请求秤重启进入更新模式（替代「断电 + Re-Zero + Preset 22」组合键）。
     *
     * 命令本身不写 Flash、不改配置；哪条帧能让秤进网络模式取决于机型，
     * 调用方可以先发 [NETWORK_FRAMES] 里的候选，再用 UDP 探测确认是否就绪。
     */
    fun enterUpdateMode(
        ip: String,
        port: Int = PORT,
        timeoutMs: Int = 900,
        frame: UpdateFrame = UpdateFrame.BCOM230_ETHERNET,
    ): Result<Unit> = runCatching {
        val bytes = frameFor(frame)
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().apply { write(bytes); flush() }
            // 秤多数情况下不回包（会直接重启）；读不到也不算失败
            runCatching {
                val buf = ByteArray(64)
                s.getInputStream().read(buf)
            }
            log.info("METTLER {}:{} 已发送进入更新模式命令（{}，18B）", ip, port, frame)
        }
    }.onFailure { log.warn("METTLER {} 进入更新模式失败：{}", ip, it.message) }

    /** 解析后的设备信息。 */
    data class Info(
        val scaleNumber: String = "",
        val department: String = "",
        val bootSw: String = "",
        val applSw: String = "",
        /** 型号串，真机为 `RL00-X3610,<0>`。 */
        val scaleType: String = "",
        val ip: String = "",
        val mac: String = "",
        /** 固件编译日期/时间，如 `2014-2-13` / `08:39:22`。 */
        val buildDate: String = "",
        val buildTime: String = "",
        /** PLU 已用/总量，真机为 `8/6000`。 */
        val pluRecords: String = "",
        val labelRecords: String = "",
        val raw: String = "",
    ) {
        /** 应用固件版本（空则退回 Boot 版本）。 */
        val version: String get() = applSw.ifBlank { bootSw }

        /** 型号去掉 `,<0>` 之类的后缀。 */
        val model: String get() = scaleType.substringBefore(',').trim()

        val summary: String
            get() = buildString {
                if (model.isNotBlank()) append(model)
                if (scaleNumber.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append("秤号 ").append(scaleNumber)
                }
                if (department.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append("部门 ").append(department)
                }
                append(" · 应用 ").append(applSw.ifBlank { "-" })
                if (bootSw.isNotBlank()) append(" · Boot ").append(bootSw)
                if (ip.isNotBlank()) append(" · ").append(ip)
            }
    }

    /**
     * 读取一台托利多秤的信息。
     *
     * 只读：连接 3001、发一条查询、读应答后立刻断开，不修改秤内任何配置。
     */
    fun read(ip: String, port: Int = PORT, timeoutMs: Int = 1500): Result<Info> = runCatching {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().apply { write(QUERY); flush() }

            val out = ByteArrayOutputStream()
            val buf = ByteArray(512)
            val input = s.getInputStream()
            // 应答是一次性返回的；读到超时即认为结束（不会主动关连接）。
            while (out.size() < 8192) {
                val n = try {
                    input.read(buf)
                } catch (_: SocketTimeoutException) {
                    break
                }
                if (n < 0) break
                out.write(buf, 0, n)
                if (n < buf.size) break
            }
            val bytes = out.toByteArray()
            check(bytes.isNotEmpty()) { "3001 无应答（秤可能不在线）" }
            val text = extractText(bytes)
            val map = parseKv(text)
            Info(
                scaleNumber = map["scalenumber"].orEmpty(),
                department = map["department"].orEmpty(),
                bootSw = map["bootsw"].orEmpty(),
                applSw = map["applsw"].orEmpty(),
                scaleType = map["scaletype"].orEmpty(),
                ip = map["ip"].orEmpty().replace("00.", "0."),
                mac = map["mac"].orEmpty(),
                buildDate = map["builddate"].orEmpty(),
                buildTime = map["buildtime"].orEmpty(),
                pluRecords = map["plurecords"].orEmpty(),
                labelRecords = map["label"].orEmpty(),
                raw = text,
            )
        }
    }.onFailure { log.debug("METTLER info {}:{} 失败：{}", ip, port, it.message) }

    /**
     * 剥掉二进制头部，只留可读文本（`\r\n` 保留）。
     *
     * 应答头部是 16 字节二进制，且其中的 `0x66` 恰好是字母 `f`，直接过滤可打印字符会得到
     * `fscalenumber: 1`。因此从第一个形如 `key:` 的位置开始截取。
     */
    internal fun extractText(bytes: ByteArray): String {
        val latin = String(bytes, Charsets.ISO_8859_1)
        val m = Regex("[a-z][a-z0-9_]{2,}:").find(latin)
        val body = if (m != null) latin.substring(m.range.first) else latin
        return body.filter { it == '\r' || it == '\n' || it.code in 0x20..0x7E }
    }

    /** 解析 `key:value` 行（兼容行尾 `\r\n` 与空格）。 */
    internal fun parseKv(text: String): Map<String, String> =
        text.split("\r\n", "\n")
            .mapNotNull { raw ->
                val line = raw.trim()
                val i = line.indexOf(':')
                if (i <= 0) null
                else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
            }
            .toMap()
}
