package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.FirmwareFileKind
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * PORT 主动模式的两种秤端行为 + 数据端口策略。
 *
 * 2026-12-09 现场（`C:\temp\digi\set.pcap`，10.10.10.241）：
 * - 原厂那次秤对 `PORT` **不回任何应答**，8ms 后直接回 `150`；
 * - 我们那次秤回了 19 字节 `200 Command okay.`，旧代码把它当成 STOR 的应答读掉，
 *   白等 15s 超时；同时随机端口落到 `p1=251`，秤收下 PORT 后连 `STOR` 都不 ACK。
 */
class DigiPortStrategyTest {

    private fun pkg(dir: File): DigiFirmwarePackage {
        val f = File(dir, "SM100const_CN_v216.txb")
        // 128 字节地址头 + 8KB 数据区，够验证流程即可
        val payload = ByteArray(8192) { (it % 251).toByte() }
        val head = ByteArray(128)
        val magic = "STARTADDRESSENDADDRESSFILELENGTH".toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(magic, 0, head, 0, magic.size)
        fun le32(off: Int, v: Int) {
            head[off] = (v and 0xFF).toByte()
            head[off + 1] = ((v shr 8) and 0xFF).toByte()
            head[off + 2] = ((v shr 16) and 0xFF).toByte()
            head[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        le32(0x20, 0x1F0000)
        le32(0x24, 0x1F0000 + payload.size - 1)
        le32(0x28, payload.size)
        f.writeBytes(head + payload)
        val meta = DigiFirmwareFile(
            path = f.absolutePath, name = f.name, kind = FirmwareFileKind.SETTING,
            model = "SM100", version = "2.16", size = f.length(), valid = true,
        )
        return DigiFirmwarePackage(
            name = "SM100package_CN_v216_ftp", location = f.absolutePath,
            model = "SM100", version = "2.16", files = listOf(meta), complete = true,
        )
    }

    /**
     * 复刻一台「回 200 PORT command okay.」的秤（2026-12-09 抓包那台）。
     *
     * 旧代码会把这条 200 当成 STOR 的应答，导致 15s 超时失败；新代码必须先消费掉它。
     */
    @Test
    fun `scale replying to PORT still flashes`() {
        val dir = Files.createTempDirectory("digi-port").toFile()
        val p = pkg(dir)
        val payload = File(p.files.first().path).readBytes().copyOfRange(128, 128 + 8192)

        var received: ByteArray = byteArrayOf()
        var dataPort = -1
        var ctrlPort = -1
        val server = ServerSocket(DigiFtpFlasher.portFor("SM100"), 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-digi-reply-port") {
            runCatching {
                val ctrl = server.accept()
                ctrlPort = ctrl.localPort
                ctrl.soTimeout = 20_000
                val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val out = ctrl.getOutputStream()
                fun send(v: String) {
                    out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1)); out.flush()
                }
                send("220 Service ready for new user.")
                while (true) {
                    val line = input.readLine() ?: break
                    when {
                        line.startsWith("USER") -> send("331 User name okay, need password.")
                        line.startsWith("PASS") -> send("230 User logged in, proceed.")
                        line.startsWith("TYPE") -> send("200 Type set to I.")
                        line.startsWith("PORT") -> {
                            val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                            dataPort = v[4] * 256 + v[5]
                            send("200 Command okay.")   // ← 这台秤真的会回
                        }
                        line.startsWith("STOR") -> {
                            send("150 File status okay; about to open data connection.")
                            val ds = Socket("127.0.0.1", dataPort)
                            ds.soTimeout = 20_000
                            val acc = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(4096)
                            val din = ds.getInputStream()
                            while (true) {
                                val n = din.read(buf)
                                if (n < 0) break
                                acc.write(buf, 0, n)
                            }
                            ds.close()
                            received = acc.toByteArray()
                            send("226 Closing data connection.")
                        }
                        line.startsWith("QUIT") -> { send("221 Service closing control connection."); break }
                        else -> send("200 OK")
                    }
                }
                ctrl.close()
            }.onFailure { if (it !is java.net.SocketException) throw it }
        }

        val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", p)
        worker.join(15_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(r.ok, "秤回 200 时必须能继续刷完：${r.error} perFile=${r.perFile}")
        assertEquals(1, r.written)
        assertContentEquals(payload, received, "载荷应原样送达")
        assertTrue(dataPort > 0, "应收到 PORT 命令")
        assertEquals(1021, ctrlPort, "控制口应是 SM100 的 1021")
        assertTrue(
            dataPort <= DigiFtpFlasher.MAX_PORT_COMMAND_PORT,
            "PORT 的 p1 必须 ≤ 249（p1=251 时秤不 ACK STOR）：data=$dataPort",
        )
    }

    /**
     * 数据端口策略：**低位控制端口 → 紧邻端口**；控制端口已在高位（> 上限）→ 必须退回安全区间。
     *
     * 2026-12-09 现场就是随机端口落到 p1=251，秤收下 PORT 后连 STOR 都不 ACK。
     */
    @Test
    fun `data port prefers adjacent and stays under limit`() {
        val addr = InetAddress.getByName("127.0.0.1")
        // 低位：应拿到 ctrl+1
        DigiFtpFlasher.openDataServer(addr, 40000).use { srv ->
            assertEquals(40001, srv.localPort, "低位控制端口应优先用 +1 的相邻端口")
        }
        // 高位：相邻端口必然超限，必须退回 ≤ MAX 的安全区间
        DigiFtpFlasher.openDataServer(addr, 64130).use { srv ->
            assertTrue(
                srv.localPort <= DigiFtpFlasher.MAX_PORT_COMMAND_PORT,
                "高位控制端口必须退回安全端口：${srv.localPort}",
            )
        }
    }

    /** 原厂行为：秤**不回** PORT 应答，8~18ms 后直接回 `150`。 */
    @Test
    fun `scale silent on PORT still flashes`() {
        val dir = Files.createTempDirectory("digi-port2").toFile()
        val p = pkg(dir)
        val payload = File(p.files.first().path).readBytes().copyOfRange(128, 128 + 8192)

        var received: ByteArray = byteArrayOf()
        var dataPort = -1
        val server = ServerSocket(DigiFtpFlasher.portFor("SM100"), 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-digi-silent-port") {
            runCatching {
                val ctrl = server.accept()
                ctrl.soTimeout = 20_000
                val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val out = ctrl.getOutputStream()
                fun send(v: String) {
                    out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1)); out.flush()
                }
                send("220 Service ready for new user.")
                while (true) {
                    val line = input.readLine() ?: break
                    when {
                        line.startsWith("USER") -> send("331 User name okay, need password.")
                        line.startsWith("PASS") -> send("230 User logged in, proceed.")
                        line.startsWith("TYPE") -> send("200 Type set to I.")
                        // 关键：PORT 不回任何东西（原厂 pcap 就是这样）
                        line.startsWith("PORT") -> {
                            val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                            dataPort = v[4] * 256 + v[5]
                        }
                        line.startsWith("STOR") -> {
                            send("150 File status okay; about to open data connection.")
                            val ds = Socket("127.0.0.1", dataPort)
                            ds.soTimeout = 20_000
                            val acc = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(4096)
                            val din = ds.getInputStream()
                            while (true) {
                                val n = din.read(buf)
                                if (n < 0) break
                                acc.write(buf, 0, n)
                            }
                            ds.close()
                            received = acc.toByteArray()
                            send("226 Closing data connection.")
                        }
                        line.startsWith("QUIT") -> { send("221 Service closing control connection."); break }
                        else -> send("200 OK")
                    }
                }
                ctrl.close()
            }.onFailure { if (it !is java.net.SocketException) throw it }
        }

        val started = System.currentTimeMillis()
        val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", p)
        val elapsed = System.currentTimeMillis() - started
        worker.join(15_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(r.ok, "秤不回 PORT 应答时也要能刷完：${r.error} perFile=${r.perFile}")
        assertContentEquals(payload, received)
        assertTrue(elapsed < 10_000, "PORT 静默只该多等 400ms，不该拖到超时：${elapsed}ms")
    }
    /**
     * SM100 的命令行尾必须是**单字节 `\n`**（原厂 2026-12-09 抓包：PORT 25/26 字节、
     * STOR 28 字节，只有 `\n` 能同时对上）。带 `\r` 时秤会把 `\r` 当成名字/端口的一部分，
     * 表现为「不回连数据端口」+ 屏显 `EB01 ERROR LOAD FILE`。
     */
    @Test
    fun `sm100 commands all use crlf`() {
        val dir = Files.createTempDirectory("digi-eol").toFile()
        val p = pkg(dir)
        var dataPort = -1
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())

        val server = ServerSocket(DigiFtpFlasher.portFor("SM100"), 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-digi-eol") {
            runCatching {
                val ctrl = server.accept()
                ctrl.soTimeout = 20_000
                ctrl.getOutputStream().apply {
                    write("220 Service ready for new user.\r\n".toByteArray(Charsets.ISO_8859_1)); flush()
                }
                val input = ctrl.getInputStream()
                fun send(v: String) {
                    ctrl.getOutputStream().apply {
                        write((v + "\r\n").toByteArray(Charsets.ISO_8859_1)); flush()
                    }
                }
                while (true) {
                    // 按字节读到 '\n'，保留原始内容（含可能的 '\r'）
                    val sb = StringBuilder()
                    while (true) {
                        val b = input.read()
                        if (b < 0) break
                        sb.append(b.toChar())
                        if (b == '\n'.code) break
                    }
                    if (sb.isEmpty()) break
                    val raw = sb.toString()
                    lines += raw
                    val line = raw.trim()
                    when {
                        line.startsWith("USER") -> send("331 User name okay, need password.")
                        line.startsWith("PASS") -> send("230 User logged in, proceed.")
                        line.startsWith("TYPE") -> send("200 Type set to I.")
                        line.startsWith("PORT") -> {
                            val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                            dataPort = v[4] * 256 + v[5]
                        }
                        line.startsWith("STOR") -> {
                            send("150 File status okay; about to open data connection.")
                            val ds = Socket("127.0.0.1", dataPort)
                            ds.soTimeout = 20_000
                            val buf = ByteArray(4096)
                            val din = ds.getInputStream()
                            while (din.read(buf) >= 0) { /* 读空即结束 */ }
                            ds.close()
                            send("226 Closing data connection.")
                        }
                        line.startsWith("QUIT") -> { send("221 Service closing control connection."); break }
                        else -> send("200 OK")
                    }
                }
                ctrl.close()
            }.onFailure { if (it !is java.net.SocketException) throw it }
        }

        val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", p)
        worker.join(15_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(r.ok, "应刷写成功：${r.error}")
        assertTrue(lines.isNotEmpty(), "应收到命令")
        // 所有命令必须标准 CRLF。2026-12-09 真机两次教训：
        // - USER/PASS 用纯 LF → 被秤拼成一条 → `530 Not logged in`
        // - PORT 用纯 LF → `502 Command not implemented`
        // 原厂长度也支持 CRLF："PORT 10,10,10,33,203,59\r\n" = 25 字节（实测 25）。
        val noCr = lines.filter { !it.endsWith("\r\n") }
        assertTrue(noCr.isEmpty(), "所有命令都必须是 CRLF：${noCr.map { it.replace("\r", "<CR>").replace("\n", "<LF>") }}")
        assertTrue(lines.any { it.startsWith("PORT") }, "应收到 PORT")
        assertTrue(lines.any { it.startsWith("STOR") }, "应收到 STOR")
        val stor = lines.first { it.startsWith("STOR") }.trim()
        assertEquals(
            "STOR SM100const_CN_v216.txb",
            stor,
            "设置文件按本地文件名原样下发（原厂 28 字节 = \"STOR \" + 22 + \\n）",
        )
    }
}
