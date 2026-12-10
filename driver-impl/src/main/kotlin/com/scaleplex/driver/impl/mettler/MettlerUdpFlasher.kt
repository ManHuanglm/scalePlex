package com.scaleplex.driver.impl.mettler

import org.slf4j.LoggerFactory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.math.ceil

/**
 * 托利多（METTLER TOLEDO）UDP 刷机驱动。
 *
 * ## 协议来源
 * 2026-12-05 用 `pktmon` 抓原厂 `UDPFlashCHS.exe`（`电子秤网络刷新程序 20070402_A022`）
 * 刷新 `192.168.0.66` 的完整会话，逐包还原（`C:\temp\digi\mt.pcap`）：
 *
 * ```
 * 请求帧：[seq 2 字节小端][84 字节数据]        固定 86 字节
 * 应答帧：[06][seq 2 字节小端]                 固定 3 字节（纯回显确认，无状态码）
 * ```
 *
 * ## 帧格式（2026-12-05 用 IP/UDP 长度字段还原，**不是**抓包截断后的 84B）
 *
 * ```
 * 请求帧：[seq 2 字节小端][1024 字节数据]      UDP 负载 1026，IP 总长 1054
 * 应答帧：SM100/RL00 系 = [06][seq LE16]（3 字节，回显序号）
 *         bCom 系       = [06]          （1 字节，无序号；2026-12-07 实测 192.168.0.223）
 * ```
 *
 * ⚠ 教训：`pktmon` 抓包做过 snaplen 截断，只保留了前 86 字节，早期误判为「每帧 84 字节」。
 * 秤期望 1026 字节，收到 86 字节的短帧会直接 **stack overflow**（屏幕报错、服务停摆，
 * 必须断电恢复）。任何长度不符的报文都不要发给托利多。
 *
 * ## 帧数据
 *
 * 固件按 1KB 整块切分，`seq n` → `file[n*1024 .. n*1024+1024]`：
 * `2,016,256 ÷ 1024 = 1969` 帧，与真机抓包完全一致。
 *
 * 实测节奏：串行「发一块等一块 ACK」，bCom 正常块 7~9ms、每 64KB 边界约 262ms，
 * 3.5MB（3467 帧）整片约 60~90 秒（秤中途停顿会拉长）。
 *
 * ⚠ 抓包注意：`pktmon` 会把**同一个 UDP 包重复记录 6 次**（IP ID、校验和、时间戳几乎相同）。
 * 统计帧数/块数必须按 IP ID 或唯一 seq 去重，否则会把 3467 块误读成 20814 包。
 */
object MettlerUdpFlasher {

    private val log = LoggerFactory.getLogger(MettlerUdpFlasher::class.java)

    /** 原厂「电子秤网络刷新程序」默认端口。 */
    const val PORT = 5001

    /** 每帧数据长度：**1024 字节（完整 1KB 块）**。 */
    const val FRAME_PAYLOAD = 1024

    /** 稀疏固件的块步长（与 [FRAME_PAYLOAD] 相同）。 */
    const val BLOCK_SIZE = 1024

    /** 应答首字节。 */
    private const val ACK_LEAD = 0x06

    /**
     * 首次等待应答的超时。
     *
     * 正常帧秤 7~9ms 就回 ACK；但每刷满 **64KB**（2026-12-07 `tld1.pcap` 实测 seq 49/115/179/243…）
     * 秤要擦除下一页，ACK 会晚到 ~262ms。原来取 250ms 刚好卡在临界值，导致每个 64KB 边界都
     * 白重发一帧；取 400ms 留出余量，边界不再误判。
     */
    private const val ACK_TIMEOUT_MS = 400

    /**
     * 重发后的等待阶梯（累计约 18 秒）。
     *
     * 2026-12-07 抓包发现秤会整段停顿：原厂会话在 seq 49、2674 各卡 **7.87 / 7.89 秒**，
     * 原厂工具等 7.9s 后重发一次即恢复。原来的固定 250ms×12（≈3s）撑不过这种停顿，
     * 会在 40% 处整场放弃。改成阶梯退避，慢但一定能等到秤回来。
     */
    private val ACK_TIMEOUT_STEPS = intArrayOf(400, 800, 1600, 3200, 4000, 4000, 4000)

    /** 同时在途的帧数（滑动窗口）。
     *
     * **必须是 1。** 2026-12-05 真机验证：窗口 2（2 帧在途）时秤在第 35 帧就停止应答，
     * 说明它要写完当前 1KB 块才会接收下一帧，多帧在途会被丢弃并让会话卡死。
     * 串行（窗口 1）已多次完整刷完 1969 帧，耗时约 195 秒。
     */
    private const val WINDOW = 1

    /** 头两帧（身份帧/Flash 参数帧）的等待时间阶梯。 */
    private val FIRST_FRAME_TIMEOUT_STEPS = intArrayOf(1200, 1200, 1500, 2000, 3000, 4000)

    data class Progress(
        val seq: Int,
        val total: Int,
        val phase: String,
    ) {
        val percent: Int get() = if (total <= 0) 0 else (100 * (seq + 1) / total)
    }

    data class FlashResult(
        val ok: Boolean,
        val frames: Int,
        val error: String = "",
        /** 实际耗时（毫秒）。原厂整片约 91.7 秒（46.6ms/帧）。 */
        val elapsedMs: Long = 0,
        /** 重发帧次数（丢帧/应答慢的指标；原厂会话基本为 0）。 */
        val retransmits: Int = 0,
    ) {
        val elapsedSec: Double get() = elapsedMs / 1000.0
        val msPerFrame: Double get() = if (frames <= 0) 0.0 else elapsedMs.toDouble() / frames
    }

    /**
     * 总帧数：固件按 **1KB 整块** 切分。
     *
     * `2,016,256 ÷ 1024 = 1969`，与真机抓包的 1969 帧完全一致。
     */
    fun frameCount(fileSize: Long): Int {
        if (fileSize <= 0) return 0
        return ceil(fileSize.toDouble() / BLOCK_SIZE).toInt()
    }

    /** 默认等待阶梯（毫秒），供测试与界面说明「一块最多等多久」。 */
    fun defaultTimeoutSteps(): IntArray = ACK_TIMEOUT_STEPS.copyOf()

    /** 取第 [seq] 帧的 1024 字节（`file[seq*1024 .. +1024]`），越界补擦除态 `0xFF`。 */
    fun frameData(bytes: ByteArray, seq: Int): ByteArray {
        val offset = seq * BLOCK_SIZE
        val out = ByteArray(FRAME_PAYLOAD) { 0xFF.toByte() }
        if (offset >= bytes.size) return out
        val n = minOf(FRAME_PAYLOAD, bytes.size - offset)
        System.arraycopy(bytes, offset, out, 0, n)
        return out
    }

    /**
     * 执行一次刷机。
     *
     * @param bytes 固件文件内容（`.dat` / 无扩展名均可，只要符合上面的稀疏格式）
     * @param timeoutSteps 数据帧的等待阶梯（毫秒），长度 = 最大尝试次数；默认 [ACK_TIMEOUT_STEPS]
     * @return [FlashResult.ok] = 所有帧都收到对应 seq 的应答
     */
    fun flash(
        ip: String,
        bytes: ByteArray,
        port: Int = PORT,
        onProgress: (Progress) -> Unit = {},
        timeoutSteps: IntArray = ACK_TIMEOUT_STEPS,
        firstFrameSteps: IntArray = FIRST_FRAME_TIMEOUT_STEPS,
    ): FlashResult {
        val total = frameCount(bytes.size.toLong())
        if (total <= 0) return FlashResult(false, 0, "固件文件为空")
        log.info("METTLER flash {}:{} size={} frames={}", ip, port, bytes.size, total)
        val t0 = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - t0) / 1_000_000
        var retransmits = 0

        DatagramSocket().use { sock ->
            sock.soTimeout = ACK_TIMEOUT_MS
            val addr = InetSocketAddress(ip, port)
            sock.connect(addr)
            val packet = ByteArray(2 + FRAME_PAYLOAD)

            // ---- 滑动窗口发送 ----
            // 串行「发一帧等一帧」时，秤每帧要约 100ms 才回 ACK（实测 102.3ms/帧、重发 0），
            // 整片要 194s；原厂整片 91.7s（46.6ms/帧），说明它把 Flash 写入与传输重叠了。
            // 这里允许 WINDOW 帧同时在路上：发 N、N+1，收到 N 的 ACK 再补发 N+2。
            val window = WINDOW
            val inflight = ArrayDeque<Int>()
            var nextSeq = 0
            var failedSeq = -1
            var lastError = ""

            fun sendFrame(sq: Int) {
                packet[0] = (sq and 0xFF).toByte()
                packet[1] = ((sq shr 8) and 0xFF).toByte()
                frameData(bytes, sq).copyInto(packet, 2)
                sock.send(DatagramPacket(packet, packet.size, addr))
            }

            // 预填窗口
            while (inflight.size < window && nextSeq < total) {
                sendFrame(nextSeq)
                inflight.addLast(nextSeq)
                nextSeq++
            }

            while (inflight.isNotEmpty()) {
                val head = inflight.first()
                val steps = if (head <= 1) firstFrameSteps else timeoutSteps
                var acked = false
                var attempt = 0
                var duplicates = 0
                while (!acked) {
                    sock.soTimeout = steps[attempt.coerceAtMost(steps.size - 1)]
                    val buf = ByteArray(16)
                    val resp = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(resp)
                        val len = resp.length
                        val lead = buf[0].toInt() and 0xFF
                        if (len >= 3 && lead == ACK_LEAD) {
                            val ackSeq = (buf[1].toInt() and 0xFF) or ((buf[2].toInt() and 0xFF) shl 8)
                            if (ackSeq == head) {
                                acked = true
                            } else if (ackSeq < head) {
                                // 重发留下的迟到应答，丢掉即可（不当作失败）
                                lastError = "丢弃迟到应答 seq=$ackSeq（当前 $head）"
                            } else {
                                lastError = "应答 seq=$ackSeq 与期望 $head 不匹配"
                            }
                        } else if (len == 1 && lead == ACK_LEAD) {
                            // bCom 系（如 bCom230 / 192.168.0.223）只回 1 字节 `06`，不带序号。
                            // 串行发送（窗口 1）下这一包必然对应当前帧。
                            acked = true
                        } else {
                            lastError = "非预期应答 ${len}B: " +
                                (0 until minOf(len, 8)).joinToString(" ") { "%02X".format(buf[it]) }
                        }
                    } catch (_: SocketTimeoutException) {
                        if (attempt >= steps.size - 1) {
                            lastError = "第 $head 帧等待应答超时：已重发 $attempt 次，" +
                                "累计 ${steps.sum()}ms 无响应"
                            failedSeq = head
                            break
                        }
                        attempt++
                        duplicates++
                        retransmits++
                        lastError = "第 $head 帧等待应答超时，第 $attempt 次重发"
                        sendFrame(head)
                    } catch (_: java.net.PortUnreachableException) {
                        lastError = "目标端口不可达（秤离线或未开启 UDP 5001）"
                        Thread.sleep(steps[attempt.coerceAtMost(steps.size - 1)].toLong())
                        if (attempt >= steps.size - 1) {
                            failedSeq = head
                            break
                        }
                        attempt++
                    }
                }
                if (failedSeq >= 0) break

                inflight.removeFirst()
                onProgress(Progress(head, total, "sending"))
                // 重发过的块会多出几个迟到应答；1 字节 ACK（bCom）分不清序号，
                // 必须先清掉，否则会被当成下一块的应答，导致整条流错位。
                if (duplicates > 0) drainStaleAcks(sock, duplicates)
                while (inflight.size < window && nextSeq < total) {
                    sendFrame(nextSeq)
                    inflight.addLast(nextSeq)
                    nextSeq++
                }
                if (head % 200 == 0 && head > 0) {
                    log.info(
                        "METTLER flash {} 进度 {}/{}，平均 {} ms/帧",
                        ip, head, total, elapsedMs() / head,
                    )
                }
            }

            if (failedSeq >= 0) {
                log.warn("METTLER flash {} 在 seq={} 中止: {}", ip, failedSeq, lastError)
                val hint = if (failedSeq <= 1) {
                    "；请先关闭原厂「电子秤网络刷新程序」与 MTScaleKey（都会绑定 UDP 5001），" +
                        "再给秤断电重启后重试"
                } else {
                    "；秤已 ${(failedSeq + 1) * BLOCK_SIZE / 1024}KB 处停止应答（累计等待 " +
                        "${timeoutSteps.sum()}ms），请断电重启秤后整片重刷"
                }
                return FlashResult(
                    false, failedSeq, "第 $failedSeq 帧失败：$lastError$hint",
                    elapsedMs(), retransmits,
                )
            }
        }
        log.info(
            "METTLER flash {} 完成，共 {} 帧，用时 {} ms（{} ms/帧，重发 {} 次）",
            ip, total, elapsedMs(), elapsedMs() / total, retransmits,
        )
        return FlashResult(true, total, elapsedMs = elapsedMs(), retransmits = retransmits)
    }

    /**
     * 清掉重发后迟到的重复应答（最多 [max] 个，每个最多等 5ms）。
     *
     * 只在「这一块重发过」时才调用，正常路径零额外开销。
     * bCom 的应答只有 1 字节、没有序号，不清掉就会被当成下一块的应答，整条流会错位。
     */
    private fun drainStaleAcks(sock: DatagramSocket, max: Int) {
        val old = sock.soTimeout
        sock.soTimeout = 5
        try {
            repeat(max) {
                try {
                    sock.receive(DatagramPacket(ByteArray(16), 16))
                } catch (_: Exception) {
                    return
                }
            }
        } finally {
            sock.soTimeout = old
        }
    }

    /**
     * 在线检测：发 seq=0 身份帧并等 `06 xx xx` 应答。
     *
     * **只发真实帧，不发空包**。2026-12-05 实测：空包虽然能拿到应答，但会让秤进入
     * 「笑脸」更新界面并停止应答后续帧，原厂工具随后也刷不进去，必须断电恢复。
     * 只读操作——seq0 不会让秤进入刷写状态。
     */
    fun probe(ip: String, port: Int = PORT, timeoutMs: Int = 800): Result<String> = runCatching {
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            val addr = InetSocketAddress(ip, port)
            val data = ByteArray(2 + FRAME_PAYLOAD)
            sock.send(DatagramPacket(data, data.size, addr))
            val buf = ByteArray(16)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            val hex = (0 until resp.length).joinToString(" ") { "%02X".format(buf[it]) }
            check(buf[0].toInt() and 0xFF == ACK_LEAD) { "非托利多应答：$hex" }
            "ACK $hex"
        }
    }
}
