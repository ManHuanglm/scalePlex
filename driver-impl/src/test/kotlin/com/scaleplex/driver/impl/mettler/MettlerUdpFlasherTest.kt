package com.scaleplex.driver.impl.mettler

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 托利多 UDP 刷机驱动测试。
 *
 * 协议与帧映射都来自 2026-12-05 的真机抓包（`C:\temp\digi\mt.pcap`）：
 * 请求 `[seq LE16][84B]`、应答 `06 + seq LE16`；
 * 帧数据分别取自文件 `0x000` / `0x400` / `0x800+(n-2)*1024`。
 */
class MettlerUdpFlasherTest {

    @Test
    fun frameCountMatchesRealFirmware() {
        // 真机文件 3610E+\F72206396S = 2,016,256 字节 = 1969 个 1KB 块 → 1969 帧
        assertEquals(1969, MettlerUdpFlasher.frameCount(2_016_256L))
        assertEquals(2, MettlerUdpFlasher.frameCount(0x800L))
        assertEquals(3, MettlerUdpFlasher.frameCount(0xC00L))
        assertEquals(4, MettlerUdpFlasher.frameCount(0xC01L))  // 不足一整块也要多一帧
        assertEquals(0, MettlerUdpFlasher.frameCount(0L))
    }

    @Test
    fun frameDataUsesFull1kBlocks() {
        val size = 0x800 + 17 * 1024
        val bytes = ByteArray(size) { (it % 251).toByte() }

        // 每帧必须是完整 1KB：UDP 负载 1026 = 2B 序号 + 1024B 数据
        assertEquals(1024, MettlerUdpFlasher.FRAME_PAYLOAD)
        assertEquals(1024, MettlerUdpFlasher.frameData(bytes, 0).size)
        // seq n → file[n*1024 .. +1024]
        assertContentEquals(bytes.copyOfRange(0, 1024), MettlerUdpFlasher.frameData(bytes, 0))
        assertContentEquals(bytes.copyOfRange(0x400, 0x800), MettlerUdpFlasher.frameData(bytes, 1))
        assertContentEquals(bytes.copyOfRange(0x800, 0xC00), MettlerUdpFlasher.frameData(bytes, 2))
        assertContentEquals(bytes.copyOfRange(18 * 1024, 19 * 1024), MettlerUdpFlasher.frameData(bytes, 18))
        // 越界帧用 0xFF 补齐
        val tail = MettlerUdpFlasher.frameData(bytes, 999)
        assertEquals(1024, tail.size)
        assertTrue(tail.all { it == 0xFF.toByte() }, "越界应补 0xFF")
    }

    /** 端到端：本地 UDP 服务端按真实协议回 `06 + seq`，逐帧校验发送内容。 */
    @Test
    fun flashesAllFramesAgainstMockServer() {
        val blocks = 3
        val size = 0x800 + blocks * 1024
        val bytes = ByteArray(size) { ((it * 7) % 251).toByte() }
        val expectedFrames = MettlerUdpFlasher.frameCount(size.toLong())
        assertEquals(2 + blocks, expectedFrames)

        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val got = Collections.synchronizedList(mutableListOf<ByteArray>())
        val errors = Collections.synchronizedList(mutableListOf<String>())

        val worker = thread(isDaemon = true, name = "mock-mettler-udp") {
            try {
                val buf = ByteArray(2048)
                while (got.size < expectedFrames) {
                    val p = DatagramPacket(buf, buf.size)
                    server.receive(p)
                    // 开刷前会先发一个空包唤醒，这里忽略（真机对空包回 06 xx xx）
                    if (p.length < 2) continue
                    val payload = buf.copyOfRange(0, p.length)
                    got += payload
                    // 真实应答：06 + seq(LE16)
                    val ack = byteArrayOf(0x06, payload[0], payload[1])
                    server.send(DatagramPacket(ack, ack.size, p.address, p.port))
                }
            } catch (e: Exception) {
                errors += e.toString()
            }
        }

        val result = MettlerUdpFlasher.flash("127.0.0.1", bytes, server.localPort)
        worker.join(20_000)
        runCatching { server.close() }

        assertTrue(errors.isEmpty(), "mock 服务端异常：$errors")
        assertTrue(result.ok, "刷写应成功：error=${result.error}")
        assertEquals(expectedFrames, result.frames)
        assertEquals(expectedFrames, got.size, "应收到全部帧")

        // 逐帧比对内容与序号
        for (seq in 0 until expectedFrames) {
            val frame = got[seq]
            assertEquals(2 + MettlerUdpFlasher.FRAME_PAYLOAD, frame.size, "帧长度应为 86")
            val seqInFrame = (frame[0].toInt() and 0xFF) or ((frame[1].toInt() and 0xFF) shl 8)
            assertEquals(seq, seqInFrame, "第 $seq 帧序号不对")
            assertContentEquals(
                MettlerUdpFlasher.frameData(bytes, seq),
                frame.copyOfRange(2, frame.size),
                "第 $seq 帧数据不对",
            )
        }
    }

    /** 服务端不回应答时必须超时失败，并带出失败的帧号。 */
    @Test
    fun reportsTimeoutWithFrameNumber() {
        val bytes = ByteArray(0x800 + 1024) { 0 }
        val silent = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        // 收包但不回，模拟秤无响应
        val worker = thread(isDaemon = true) {
            runCatching {
                val buf = ByteArray(2048)
                repeat(6) {
                    silent.receive(DatagramPacket(buf, buf.size))
                }
            }
        }
        // 默认阶梯要等 ~13s，单测里换成短阶梯（3 次共 150ms）
        val result = MettlerUdpFlasher.flash(
            "127.0.0.1", bytes, silent.localPort,
            timeoutSteps = intArrayOf(50, 50, 50),
            firstFrameSteps = intArrayOf(50, 50, 50),
        )
        worker.join(2_000)
        runCatching { silent.close() }
        assertTrue(!result.ok, "无应答时应失败")
        assertEquals(0, result.frames, "应停在第 0 帧")
        assertTrue(result.error.contains("超时") || result.error.contains("第 0 帧"), result.error)
    }

    /**
     * 2026-12-07 真机复盘：秤会整段停顿（原厂会话在 seq 49/2674 各卡 7.87/7.89 秒），
     * 原来的固定 250ms×12（≈3s）撑不过去，会在 40% 处整场放弃。
     * 默认阶梯必须能覆盖 8 秒级停顿，且中途卡顿后仍能刷完。
     */
    @Test
    fun survivesStalledBlock() {
        val steps = MettlerUdpFlasher.defaultTimeoutSteps()
        assertTrue(steps.sum() >= 15_000, "默认等待阶梯应 ≥15s，当前 ${steps.sum()}ms")

        val blocks = 6
        val size = blocks * 1024
        val bytes = ByteArray(size) { ((it * 3) % 251).toByte() }
        val expected = MettlerUdpFlasher.frameCount(size.toLong())

        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-bcom-stall") {
            runCatching {
                val buf = ByteArray(2048)
                val got = sortedSetOf<Int>()
                var stalled = false
                while (got.size < expected) {
                    val p = DatagramPacket(buf, buf.size)
                    server.receive(p)
                    if (p.length < 2) continue
                    val seq = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                    // 第一次收到第 3 块时模拟 Flash 擦除停顿：1.2 秒后才回 ACK
                    // （客户端 400ms 就会重发，重发块同样会收到应答）
                    if (seq == 3 && !stalled) {
                        stalled = true
                        Thread.sleep(1200)
                    }
                    got += seq
                    runCatching {
                        server.send(DatagramPacket(byteArrayOf(0x06), 1, p.address, p.port))
                    }
                }
            }
        }
        val r = MettlerUdpFlasher.flash("127.0.0.1", bytes, server.localPort)
        worker.join(20_000)
        runCatching { server.close() }

        assertTrue(r.ok, "卡顿块恢复后应刷完：${r.error}")
        assertEquals(expected, r.frames)
    }

    @Test
    fun rejectsEmptyFirmware() {
        val r = MettlerUdpFlasher.flash("127.0.0.1", ByteArray(0), 5001)
        assertTrue(!r.ok)
        assertTrue(r.error.contains("为空"), r.error)
    }

    private fun tempDirBytes(size: Int, fill: (Int) -> Byte): Pair<String, ByteArray> {
        val dir = Files.createTempDirectory("mettler").toFile()
        val f = java.io.File(dir, "F72206396S")
        val data = ByteArray(size, fill)
        f.writeBytes(data)
        dir.delete()
        return f.absolutePath to data
    }
}

/** 吞吐基准：本地 mock 即时应答，测客户端自身每帧开销（不含秤的处理时间）。 */
class MettlerUdpThroughputTest {
    @Test
    fun localLoopOverhead() {
        val size = 1969 * 1024
        val bytes = ByteArray(size) { (it % 251).toByte() }
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 30_000
        val worker = thread(isDaemon = true) {
            val buf = ByteArray(2048)
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                try { server.receive(p) } catch (_: Exception) { break }
                val ack = byteArrayOf(0x06, buf[0], buf[1])
                server.send(DatagramPacket(ack, ack.size, p.address, p.port))
            }
        }
        val t0 = System.nanoTime()
        val r = MettlerUdpFlasher.flash("127.0.0.1", bytes, server.localPort)
        val ms = (System.nanoTime() - t0) / 1_000_000
        worker.interrupt()
        runCatching { server.close() }
        println("LOCAL 1969 frames: ok=${r.ok} total=${ms}ms  ${ms.toDouble() / 1969}ms/frame")
        assertTrue(r.ok)
        // 回归护栏：成功路径必须带回耗时，否则 UI 会显示「用时 0.0 秒」
        assertTrue(r.elapsedMs > 0, "成功结果必须带 elapsedMs（当前 ${r.elapsedMs}）")
        assertTrue(r.elapsedSec > 0 && r.msPerFrame > 0)
    }

    /**
     * bCom 系（192.168.0.223 / bCom230）的应答只有 1 字节 `06`，不带序号。
     * 抓包 `tld.pcap`：3467 帧请求、3467 个 1 字节应答。
     */
    @Test
    fun acceptsSingleByteAckFromBcom() {
        // 真机文件 常用72203777_bCom230_dotmatrix.dat = 3,550,208 B → 3467 帧
        assertTrue(MettlerUdpFlasher.frameCount(3_550_208L) == 3467)

        val blocks = 4
        val size = blocks * 1024
        val bytes = ByteArray(size) { ((it * 13) % 251).toByte() }
        val expected = MettlerUdpFlasher.frameCount(size.toLong())

        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val got = Collections.synchronizedList(mutableListOf<Int>())
        val worker = thread(isDaemon = true, name = "mock-bcom") {
            runCatching {
                val buf = ByteArray(2048)
                while (got.size < expected) {
                    val p = DatagramPacket(buf, buf.size)
                    server.receive(p)
                    if (p.length < 2) continue
                    got += (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                    val ack = byteArrayOf(0x06) // bCom：只有 1 字节
                    server.send(DatagramPacket(ack, ack.size, p.address, p.port))
                }
            }
        }
        val r = MettlerUdpFlasher.flash("127.0.0.1", bytes, server.localPort)
        worker.join(20_000)
        runCatching { server.close() }

        assertTrue(r.ok, "1 字节 ACK 应被接受：${r.error}")
        assertEquals(expected, r.frames)
        assertEquals((0 until expected).toList(), got.toList())
    }
}
