package com.scaleplex.driver.impl.yousheng

import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.Charset

/**
 * 友声 TXT 协议的一次性会话（一个 TCP 连接 = 一次握手 + 若干操作）。
 *
 * 真机固件**只允许单连接**，所以这里不做连接复用：每次操作新建会话、用完立即关闭，
 * 由 `ScaleService` 的设备锁保证同一台秤不会有两个会话并行。
 *
 * 所有读取都以协议结束标记（如 `END\tPLU\t\r\n`）为准，不依赖"读到超时为止"——
 * 后者在秤端慢回包时会把半条记录当完整数据，正是早期"下发假成功"的温床。
 */
internal class YouShengTxtSession(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 3000,
) : Closeable {

    private var socket: Socket? = null
    private var pending = ByteArray(0)
    private val tmp = ByteArray(16 * 1024)

    var info: YouShengInfo = YouShengInfo()
        private set

    private val charset: Charset get() = info.textCharset

    /** 建连 + 协议握手（`UPL INF`），返回设备信息。 */
    fun open(): YouShengInfo {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket = s
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.UPL, YouShengTxtProtocol.INF))
        val block = readBlock("END\tINF\t\r\n", HANDSHAKE_TIMEOUT_MS)
        info = YouShengTxtProtocol.parseInfo(decodeLines(block))
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.INF))
        return info
    }

    // ---- 命令 ----

    fun readTime(timeoutMs: Int = READ_TIMEOUT_MS): List<Int>? {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.UPL, YouShengTxtProtocol.TIM))
        val block = readBlock("END\tTIM\t\r\n", timeoutMs)
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.TIM))
        return decodeLines(block).firstNotNullOfOrNull(YouShengTxtProtocol::parseTime)
    }

    fun writeTime(now: java.time.LocalDateTime) {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.DWL, YouShengTxtProtocol.TIM))
        send(YouShengTxtProtocol.encodeTime(now))
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.TIM))
    }

    /** 回收 PLU（`UPL PLU 0` = 全量，真机 500+ 条约 20s）。 */
    fun readPlus(timeoutMs: Int = BULK_TIMEOUT_MS): List<com.scaleplex.core.model.PluItem> = readPlu(0, timeoutMs)

    /**
     * 按货号读单条（`UPL PLU <id>`）。
     *
     * 真机验证：指定货号时秤端只回一条（~70ms），货号不存在则回空。下发/删除的校验
     * 因此做成逐条查询，而不是每次回读全量 500 条（后者要 20s）。
     */
    fun readPlu(pluNo: Int, timeoutMs: Int = READ_TIMEOUT_MS): List<com.scaleplex.core.model.PluItem> {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.UPL, YouShengTxtProtocol.PLU, pluNo.toString()))
        val block = readBlock("END\t${YouShengTxtProtocol.PLU}\t\r\n", timeoutMs)
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.PLU))
        return decodeLines(block).mapNotNull(YouShengTxtProtocol::parsePlu)
    }

    /** 下发 PLU 批量（无 ACK，必须由调用方回读校验）。 */
    fun writePlus(lines: List<String>) {
        if (lines.isEmpty()) return
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.DWL, YouShengTxtProtocol.PLU))
        lines.forEach { send(it) }
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.PLU))
    }

    /** 删除 PLU；[pluNo] = 0 表示清空全部。 */
    fun deletePlu(pluNo: Int) {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.CLR, YouShengTxtProtocol.PLU, pluNo.toString()))
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.CLR, YouShengTxtProtocol.END))
    }

    /** 回收流水（`UPL REP 1`）。 */
    fun readReports(timeoutMs: Int = BULK_TIMEOUT_MS): List<com.scaleplex.core.model.TradeRecord> {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.UPL, YouShengTxtProtocol.REP, "1"))
        val block = readBlock("END\t" + YouShengTxtProtocol.REP + "\t\r\n", timeoutMs)
        send(YouShengTxtProtocol.endFrame(YouShengTxtProtocol.REP))
        return YouShengTxtProtocol.parseTradeRecords(decodeLines(block))
    }

    /** 清空流水。 */
    fun clearReports() {
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.CLR, YouShengTxtProtocol.REP, "0"))
        send(YouShengTxtProtocol.frame(YouShengTxtProtocol.CLR, YouShengTxtProtocol.END))
    }

    // ---- IO ----

    private fun send(text: String) {
        val s = socket ?: error("友声会话未建立")
        val bytes = text.toByteArray(charset)
        s.getOutputStream().apply { write(bytes); flush() }
    }

    /** 读到 [marker] 为止（返回包含 marker 的整块字节）。 */
    private fun readBlock(marker: String, timeoutMs: Int): ByteArray {
        val mark = marker.toByteArray(Charsets.ISO_8859_1)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val idx = indexOf(pending, mark)
            if (idx >= 0) {
                val end = idx + mark.size
                val block = pending.copyOfRange(0, end)
                pending = pending.copyOfRange(end, pending.size)
                return block
            }
            if (System.currentTimeMillis() > deadline) {
                throw SocketTimeoutException("友声秤未在 ${timeoutMs}ms 内应答 $marker（已收 ${pending.size} 字节）")
            }
            readOnce(deadline)
        }
    }

    /** 读一次；超时/对端关闭都返回 false，由调用方按总 deadline 判断。 */
    private fun readOnce(deadline: Long) {
        val s = socket ?: error("友声会话未建立")
        val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
        s.soTimeout = minOf(remain, 500L).toInt()
        val n = try {
            s.getInputStream().read(tmp)
        } catch (_: SocketTimeoutException) {
            return
        }
        if (n <= 0) throw SocketTimeoutException("友声秤关闭了连接")
        pending += tmp.copyOf(n)
    }

    /**
     * 按会话字符集切行，且**逐行容错解码**（见 [YouShengTxtProtocol.decodeLine]）。
     *
     * 字符集只由握手 `INA` 声明，而 `PLU` / `REP` 应答块里本身没有 `INA` 行——
     * 早期版本对每个块都去块内找 INA，找不到就退回 GBK，结果中文全变乱码。
     * 现在：握手后一律用 [info] 里记下的字符集；且行内出现非法字节时按行退回 GBK，
     * 兼容秤里 GBK 编码的历史数据（真机 500+ 条老 PLU 就是 GBK）。
     */
    private fun decodeLines(block: ByteArray): List<String> {
        val cs = currentCharset(block)
        return splitCrLf(block)
            .map { YouShengTxtProtocol.decodeLine(it, cs) }
            .filter { it.isNotBlank() }
    }

    /** 按 `\r\n` 切分原始字节（不先转字符串，避免跨行的多字节字符被截断）。 */
    private fun splitCrLf(block: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var start = 0
        var i = 0
        while (i < block.size - 1) {
            if (block[i] == '\r'.code.toByte() && block[i + 1] == '\n'.code.toByte()) {
                if (i > start) out += block.copyOfRange(start, i)
                i += 2
                start = i
            } else {
                i++
            }
        }
        if (start < block.size) out += block.copyOfRange(start, block.size)
        return out
    }

    private fun currentCharset(block: ByteArray): Charset {
        if (info.charset.isNotBlank()) return info.textCharset
        val ascii = String(block, Charsets.ISO_8859_1)
        val declared = ascii.lineSequence()
            .firstOrNull { it.startsWith("INA\t") }
            ?.split('\t')?.getOrNull(2)?.trim()
            .orEmpty()
        return if (declared.contains("UTF", ignoreCase = true)) Charsets.UTF_8 else YouShengInfo.GBK
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 8000

        /** PLU/流水批量读取：真机 20 条流水约 1.5s，按数千条留量。 */
        private const val BULK_TIMEOUT_MS = 60_000
    }
}
