package com.scaleplex.driver.impl.bailunsi

import com.scaleplex.core.model.PluItem
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.Charset

/**
 * 佰伦斯 / 佰仕特 BLS 条码秤协议（UDP 5002）。
 *
 * 帧格式由 2026-12-01 现场真机 **192.168.0.75 TLB150A** + 官方 `MUABLS.exe` SDK
 * 双向抓包标定（`tools/bailunsi/probe/` 保留原始抓帧）：
 *
 * - 传输：**UDP，PC 与秤均使用 5002 端口**；SDK bind 本机 `0.0.0.0:5002` 后向秤 IP:5002
 *   发帧并等应答。TCP 5002 不开放，25/110/143/3001/4001 是该秤主板的其它服务端口。
 * - 会话开场控制帧 275B：
 *   ```
 *   [0]=03 [6]=0A [7]=90 [8]=A1 [13]=01 [14]=02 [15]=3E [16]=04 [18]=10 [19]=01
 *   [20..272]=00 [273..274]=CRC16(71 18)
 *   ```
 *   后续控制帧 `[5]` 为序号、`[15]` 命令字递增（3E→3F→40→41…）。
 * - 秤端应答固定 19B：`03 00 00 00 00 {seq} 0A 90 A1 00 00 00 00 00 00 {cmd-3} 04 00 10`。
 *   真机实测：发开场帧即回 `…3B 04 00 10`，可安全用于在线探测（只读，不改秤数据）。
 * - PLU 数据帧 531B：`[8]=00`、`[15]=02`、`[16]=9E`，其后为货号 ASCII、部门、品名、
 *   单价（元×100 的 16 位，如 20.80 → 0x0820）、条码编号、保质天数、标签号、皮重，
 *   帧尾 2B CRC16。完整 ACK 交互未公开，因此**批量下发走官方 MUABLS.exe 桥接**，
 *   不自行拼帧（见 [BailunsiDriver]）。
 *
 * 官方 SDK 的 PLU 输入为 ANSI(GBK) 的 TAB 分隔 `PLUData.txt`，10 列：
 * `PLU号 货号 部门号 品名 单价(元/kg) 条码编号 保质天数 标签号 称重方式 皮重(kg)`，
 * 见 `information/佰伦斯 MUABLS 使用说明`（SDK 包内 docx）。
 */
object BlsProtocol {

    /** 秤端 UDP 服务端口（官方 SDK 硬编码，配置里不填端口）。 */
    const val DEFAULT_PORT = 5002

    /** 开场控制帧长度。 */
    const val HANDSHAKE_SIZE = 275

    /** 秤端应答长度。 */
    const val ACK_SIZE = 19

    private val GBK: Charset = Charset.forName("GBK")

    /**
     * 会话开场帧（真机抓包原样）。
     * `[273..274]` 为官方 SDK 计算出的 CRC16，固定值即可用于握手/在线探测。
     */
    fun handshakeFrame(): ByteArray = ByteArray(HANDSHAKE_SIZE).also { f ->
        f[0] = 0x03
        f[6] = 0x0A
        f[7] = 0x90.toByte()
        f[8] = 0xA1.toByte()
        f[13] = 0x01
        f[14] = 0x02
        f[15] = 0x3E
        f[16] = 0x04
        f[18] = 0x10
        f[19] = 0x01
        f[273] = 0x71
        f[274] = 0x18
    }

    /** 校验秤端 19B 应答：`03 … 0A 90 A1 …`，且 [13]/[14] 为 0（应答标志）。 */
    fun isAck(bytes: ByteArray, length: Int): Boolean =
        length >= 16 &&
            bytes[0] == 0x03.toByte() &&
            bytes[6] == 0x0A.toByte() &&
            bytes[7] == 0x90.toByte() &&
            bytes[8] == 0xA1.toByte() &&
            bytes[13] == 0x00.toByte() &&
            bytes[14] == 0x00.toByte()

    /**
     * 只读在线探测：向秤 UDP 5002 发开场帧，等 19B 应答。
     * 使用随机本地端口即可（真机 2026-12-01 验证：秤按源端口回包）。
     */
    fun probe(ip: String, port: Int = DEFAULT_PORT, timeoutMs: Int = 1500): Boolean {
        val frame = handshakeFrame()
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(ip)
            repeat(2) {
                s.send(DatagramPacket(frame, frame.size, addr, port))
                val buf = ByteArray(256)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    s.receive(pkt)
                    if (isAck(buf, pkt.length)) return true
                } catch (_: SocketTimeoutException) {
                    // 无应答，重试一次
                }
            }
        }
        return false
    }

    /** SDK 配置文件（初始 Message 用哨兵值，便于轮询下发结果）。 */
    fun configIni(ip: String, pendingMessage: String = "PENDING"): ByteArray =
        "[SETTING]\r\nIPAddress=$ip\r\n[RESULT]\r\nResult =1\r\nMessage=$pendingMessage\r\n"
            .toByteArray(GBK)

    /** 解析 SDK 写回的 `[RESULT]`；返回 (是否完成, 是否成功, 消息)。 */
    fun parseResult(ini: ByteArray, pendingMessage: String = "PENDING"): Triple<Boolean, Boolean, String> {
        val text = String(ini, GBK)
        val message = Regex("""Message\s*=\s*(.*)""").find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (message == pendingMessage || message.isBlank()) return Triple(false, false, message)
        val result = Regex("""Result\s*=\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return Triple(true, result == 0, message)
    }

    /**
     * 生成官方 SDK 的 `PLUData.txt`（ANSI/GBK、CRLF、10 列 TAB 分隔）。
     * 品名中的 TAB/换行会被替换为空格，避免破坏列结构。
     */
    fun encodePluFile(list: List<PluItem>): ByteArray {
        val sb = StringBuilder()
        list.forEach { plu ->
            val code = plu.eanCode.filter { it.isDigit() }.takeIf { it.isNotBlank() }
                ?: plu.pluNo.toString()
            val dept = if (plu.mainGroup in 0..99) plu.mainGroup else 2
            val priceYuan = plu.unitPrice / 100.0
            val price = if (priceYuan % 1.0 == 0.0) priceYuan.toLong().toString()
            else String.format(java.util.Locale.ROOT, "%.2f", priceYuan)
                .trimEnd('0').trimEnd('.') // 与官方样本一致：20.80 → 20.8
            val barcodeType = if (plu.barcodeFormat in 1..50) plu.barcodeFormat else 22
            val shelfDays = plu.effectiveShelfLifeDays.coerceIn(0, 999)
            val labelNo = 1
            val mode = if (plu.weightFlag == 1) 1 else 0
            val tareKg = plu.tare / 1000.0
            val name = plu.displayName.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ')
            sb.append(plu.pluNo).append('\t')
                .append(code.take(16)).append('\t')
                .append(dept).append('\t')
                .append(name).append('\t')
                .append(price).append('\t')
                .append(barcodeType).append('\t')
                .append(shelfDays).append('\t')
                .append(labelNo).append('\t')
                .append(mode).append('\t')
                .append(if (tareKg % 1.0 == 0.0) tareKg.toLong().toString() else tareKg.toString())
                .append("\r\n")
        }
        return sb.toString().toByteArray(GBK)
    }

    /** 热键文件：SDK 允许空文件（0 行 = 不改热键），保守起见不生成热键。 */
    fun encodeHotKeys(@Suppress("UNUSED_PARAMETER") list: List<PluItem>): ByteArray = ByteArray(0)
}
