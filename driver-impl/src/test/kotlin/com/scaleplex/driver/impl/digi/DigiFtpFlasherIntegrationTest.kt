package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiHeyCodec
import com.scaleplex.core.model.FirmwareFileKind
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 用**本地模拟的升级模式 FTP 服务端**对 [DigiFtpFlasher] 做端到端字节验证。
 *
 * 不接触真秤：服务端在 127.0.0.1:1321 复刻秤端的
 * `220/331/230/200/PORT 200/STOR 150/226` 应答，并在 PORT 之后主动回连数据端口读取字节。
 * 这样能证明「我们自己的 PORT 数据连接代码」确实把完整字节写了出去，
 * 以及 `.hey → 1024K Fast Format` 转换后的镜像就是最终发送的内容。
 *
 * 2026-12-03 真机只读复验（10.10.10.221）已确认 `program5.hex` + PORT 回 `150`，
 * 本测试补足「实际写字节」这一侧，不依赖现场设备。
 */
class DigiFtpFlasherIntegrationTest {

    private class Session {
        val commands: MutableList<String> = mutableListOf()
        @Volatile var stor: String = ""
        @Volatile var received: ByteArray = byteArrayOf()
    }

    /** 构造一条合法 S-record 行（自动补校验和）。 */
    private fun srec(type: Int, addr: ByteArray = byteArrayOf(), data: ByteArray = byteArrayOf()): String {
        val body = mutableListOf<Int>()
        body += (addr.size + data.size + 1) and 0xFF
        addr.forEach { body += it.toInt() and 0xFF }
        data.forEach { body += it.toInt() and 0xFF }
        body += (0xFF - (body.sum() and 0xFF)) and 0xFF
        return "S$type" + body.joinToString("") { "%02X".format(it) }
    }

    /** 模拟原厂 .hey：S-record 文本 → 首尾反转 → 逐字节 XOR 0x4A。 */
    private fun heyBytes(): ByteArray {
        val text = listOf(
            srec(0, data = "output\\final\\SM101_5_Mv308.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0, 0, 0), byteArrayOf(0x80.toByte(), 0x07, 0x38, 0x0C, 0x40, 0x56, 0x40, 0)),
            srec(2, byteArrayOf(0, 0, 0x10), byteArrayOf(1, 2, 3, 4)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n")
        val raw = text.toByteArray(Charsets.ISO_8859_1)
        return ByteArray(raw.size) { i ->
            (raw[raw.size - 1 - i].toInt() xor DigiHeyCodec.XOR_KEY).toByte()
        }
    }

    private fun fileMeta(file: File, kind: FirmwareFileKind, name: String = file.name) = DigiFirmwareFile(
        path = file.absolutePath, name = name, kind = kind, model = "SM101",
        version = "3.08", size = file.length(), valid = true,
    )

    private fun pkg(vararg files: DigiFirmwareFile) = DigiFirmwarePackage(
        name = "STE47package_CN_v308b01_ftp", location = files.first().path,
        model = "SM101", version = "3.08", files = files.toList(), complete = true,
    )

    @Test
    fun portDataConnectionAndHeyConversionAreByteExact() {
        val dir = Files.createTempDirectory("digi-flash-it").toFile()
        val fontBytes = ByteArray(4096) { (it * 7 and 0xFF).toByte() }
        val font = File(dir, "STE47FONT_GB_V100(SM101).bin").apply { writeBytes(fontBytes) }
        val hey = File(dir, "STE47_CN_Mv308b01(SM101).hey").apply { writeBytes(heyBytes()) }
        val expectedImage = DigiHeyCodec.toFastFormatImage(hey.readBytes())
        assertNotNull(expectedImage)

        val sessions = Collections.synchronizedList(mutableListOf<Session>())
        val server = ServerSocket(DigiFtpFlasher.PORT, 5, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val errors = Collections.synchronizedList(mutableListOf<String>())

        val worker = thread(isDaemon = true, name = "mock-digi-ftp-1321") {
            repeat(3) {
                try {
                    val ctrl = server.accept()
                    ctrl.soTimeout = 20_000
                    val session = Session()
                    val order = synchronized(sessions) { sessions.add(session); sessions.size - 1 }
                    val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val out = ctrl.getOutputStream()
                    fun send(v: String) {
                        out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                    send("220 Welcome to rm60 FTP server!")
                    var dataPort = -1
                    while (true) {
                        val line = input.readLine() ?: break
                        session.commands += line
                        when {
                            line.startsWith("USER") -> send("331 User name okay, need password.")
                            line.startsWith("PASS") -> send("230 User logged in, proceed.")
                            line.startsWith("TYPE") -> send("200 TYPE command okay.")
                            line.startsWith("PASV") -> send("502 PASV not implemented.")
                            line.startsWith("PORT") -> {
                                val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                                dataPort = v[4] * 256 + v[5]
                                send("200 PORT command okay.")
                            }
                            line.startsWith("STOR") -> {
                                session.stor = line.removePrefix("STOR ").trim()
                                send("150 open data connection.")
                                // 第 3 个会话是 probeStor 只读自检：不建立数据连接、不读字节。
                                if (order != 2) {
                                    val ds = Socket("127.0.0.1", dataPort)
                                    ds.soTimeout = 20_000
                                    session.received = ds.getInputStream().readBytes()
                                    ds.close()
                                    send("226 transfer complete.")
                                }
                            }
                            line.startsWith("QUIT") -> { send("221 Bye."); break }
                            else -> send("200 OK")
                        }
                    }
                    ctrl.close()
                } catch (e: Exception) {
                    errors += e.toString()
                }
            }
        }

        try {
            // ① 普通 .bin 文件：走 PORT 主动模式，字节完整到达数据连接。
            val r1 = DigiFtpFlasher.flash(
                "127.0.0.1", "SM101", pkg(fileMeta(font, FirmwareFileKind.FONT)),
            )
            assertTrue(r1.ok, "r1: ok=${r1.ok} error=${r1.error} perFile=${r1.perFile}")
            assertEquals(1, r1.written)

            // ② .hey 默认拒绝，且不建立任何连接。
            val r2 = DigiFtpFlasher.flash(
                "127.0.0.1", "SM101", pkg(fileMeta(hey, FirmwareFileKind.MAIN)),
            )
            assertFalse(r2.ok)
            assertTrue(r2.error.contains("内置刷写"), r2.error)

            // ③ 显式 allowHey=true：转 1024K Fast Format 镜像后发送。
            val r3 = DigiFtpFlasher.flash(
                "127.0.0.1", "SM101", pkg(fileMeta(hey, FirmwareFileKind.MAIN)),
                allowHey = true,
            )
            assertTrue(r3.ok, "r3: ok=${r3.ok} error=${r3.error} perFile=${r3.perFile}")
            assertEquals(1, r3.written)

            // ④ 连通自检：只登录，**不发 PORT/STOR**（旧实现发完 STOR 就断开，
            //    会让秤卡在「等待数据连接」，真机表现为 EB19，需断电才能清）。
            val probe = DigiFtpFlasher.probeStor("127.0.0.1", "SM101")

            worker.join(10_000)
            server.close()

            assertTrue(errors.isEmpty(), "模拟服务端异常：$errors")
            assertEquals(3, sessions.size, "应恰好建立 3 个控制会话（含默认拒绝不建连）")

            val s1 = sessions[0]
            assertEquals("sm101font.bin", s1.stor)
            assertTrue(s1.commands.any { it.startsWith("PORT 127,0,0,1,") },
                "应使用 PORT 主动模式：${s1.commands}")
            assertTrue(s1.commands.any { it == "USER ste" })
            assertTrue(fontBytes.contentEquals(s1.received),
                "字库字节不一致：期望 ${fontBytes.size}，实际 ${s1.received.size}")

            val s3 = sessions[1]
            assertEquals("<sm101>main/program5.hex", s3.stor)
            assertEquals(DigiHeyCodec.IMAGE_SIZE, s3.received.size,
                "应发送 1024K Fast Format 镜像")
            assertTrue(expectedImage.contentEquals(s3.received),
                "发送的镜像与 DigiHeyCodec.toFastFormatImage() 不一致")
            assertTrue(s3.commands.any { it == "TYPE I" })

            val s4 = sessions[2]
            assertTrue(probe.isSuccess, "probeStor 失败：${probe.exceptionOrNull()}")
            assertTrue(
                s4.commands.none { it.startsWith("PORT") || it.startsWith("STOR") },
                "连通自检绝不能发 PORT/STOR：${s4.commands}",
            )
            assertTrue(s4.commands.any { it == "USER ste" }, "连通自检应完成登录：${s4.commands}")
            assertEquals(0, s4.received.size, "连通自检不应写入任何字节")
        } finally {
            runCatching { server.close() }
            dir.deleteRecursively()
        }
    }

    /**
     * SM100 主程序端到端验证：本地模拟 FTP 服务端收到的必须是 **640K 减基址镜像**
     * （`DigiHeyCodec.hexToSm100Image()`，2026-12-03 原厂 dump 655360/655360 一致），
     * 且 SM100 的 BOOT 被跳过、字库仍原样发送。
     */
    @Test
    fun sm100MainSends640KImageAndSkipsBoot() {
        val dir = Files.createTempDirectory("digi-sm100-it").toFile()
        val mainBytes = listOf(
            srec(0, data = "SM100_4_Mv265.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(1, 0, 0), byteArrayOf(0x81.toByte(), 0x07, 0x24, 0x5F)),
            srec(2, byteArrayOf(1, 0, 0x10), byteArrayOf(0xA1.toByte(), 0xA2.toByte(), 0xA3.toByte())),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.ISO_8859_1)
        val bootBytes = listOf(
            srec(0, data = "SM100_2_Bv200.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0, 0, 0), byteArrayOf(1, 2, 3, 4)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.ISO_8859_1)
        val main = File(dir, "SM100+_CN_Mv265.hex").apply { writeBytes(mainBytes) }
        val boot = File(dir, "SM100+_Bv200.hex").apply { writeBytes(bootBytes) }
        val fontBytes = ByteArray(2048) { (it * 3 and 0xFF).toByte() }
        val font = File(dir, "SM100FONT_GB_V201.bin").apply { writeBytes(fontBytes) }
        val expected = DigiHeyCodec.hexToSm100Image(mainBytes)
        assertNotNull(expected)
        assertEquals(DigiHeyCodec.SM100_IMAGE_SIZE, expected.size)

        fun meta(f: File, kind: FirmwareFileKind) = DigiFirmwareFile(
            path = f.absolutePath, name = f.name, kind = kind, model = "SM100",
            version = "2.65", size = f.length(), valid = true,
        )
        val p = DigiFirmwarePackage(
            name = "SM100+package_CN_v265_ftp", location = main.path,
            model = "SM100", version = "2.65",
            files = listOf(
                meta(main, FirmwareFileKind.MAIN),
                meta(boot, FirmwareFileKind.BOOT),
                meta(font, FirmwareFileKind.FONT),
            ),
            complete = true,
        )

        val stors = Collections.synchronizedList(mutableListOf<Pair<String, ByteArray>>())
        val errors = Collections.synchronizedList(mutableListOf<String>())
        // SM100 的升级端口是 1021（SM101 才是 1321）。
        // 数据通道是标准 PORT 主动模式：秤从 1020 端口回连客户端 PORT 声明的监听端口。
        val server = ServerSocket(DigiFtpFlasher.portFor("SM100"), 5, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-digi-sm100-1021") {
            try {
                val ctrl = server.accept()
                ctrl.soTimeout = 20_000
                val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val out = ctrl.getOutputStream()
                fun send(v: String) {
                    out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                }
                send("220 Service ready for new user.")
                var dataPort = -1
                while (true) {
                    val line = input.readLine() ?: break
                    when {
                        line.startsWith("USER") -> send("331 User name okay, need password.")
                        line.startsWith("PASS") -> send("230 User logged in, proceed.")
                        line.startsWith("TYPE") -> send("200 TYPE command okay.")
                        line.startsWith("PASV") -> send("502 PASV not implemented.")
                        // SM100 真实行为：PORT 不回任何应答（原厂 pcap 逐包确认）
                        line.startsWith("PORT") -> {
                            val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                            dataPort = v[4] * 256 + v[5]
                        }
                        line.startsWith("STOR") -> {
                            val target = line.removePrefix("STOR ").trim()
                            send("150 File status okay; about to open data connection.")
                            // 秤回连客户端声明的端口（真实设备源端口固定 1020）
                            val ds = Socket("127.0.0.1", dataPort)
                            ds.soTimeout = 20_000
                            val bytes = ds.getInputStream().readBytes()
                            ds.close()
                            stors += target to bytes
                            send("226 Closing data connection.")
                        }
                        line.startsWith("QUIT") -> { send("221 Bye."); break }
                        else -> send("200 OK")
                    }
                }
                ctrl.close()
            } catch (e: Exception) {
                errors += e.toString()
            }
        }

        try {
            val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", p, allowHey = true)
            worker.join(10_000)
            server.close()
            assertTrue(errors.isEmpty(), "模拟服务端异常：$errors")
            assertTrue(r.ok, "sm100: ok=${r.ok} error=${r.error} perFile=${r.perFile}")
            assertEquals(2, r.written, "应发送主程序 + 字库，BOOT 被跳过")
            assertEquals(2, stors.size, "应恰好 2 次 STOR：$stors")

            val mainStor = stors.first { it.first.endsWith("/program4.hex") }
            assertEquals("<sm100>main/program4.hex", mainStor.first)
            assertEquals(DigiHeyCodec.SM100_IMAGE_SIZE, mainStor.second.size)
            assertTrue(expected.contentEquals(mainStor.second), "发送的 640K 与 hexToSm100Image() 不一致")

            val fontStor = stors.first { it.first.endsWith(".bin") }
            assertTrue(fontBytes.contentEquals(fontStor.second))
            assertTrue(r.perFile.any { it.second.startsWith("跳过") }, "BOOT 应有跳过提示：${r.perFile}")
            assertFalse(stors.any { it.first.contains("boot/") }, "BOOT 不应被发送")
        } finally {
            runCatching { server.close() }
            dir.deleteRecursively()
        }
    }

    /**
     * 秤回 5xx 后当前控制会话即失效，必须**断开重连**再试。
     *
     * 真机 2026-12-04 15:42 实测：`STOR sm100font_0B0000.bin` → `502 Command not implemented`，
     * 同一会话里换 `sm100font.bin` 也没有 `150`；重连后用同一名字立刻成功。
     */
    @Test
    fun reconnectsOnceAfter5xxAndThenSucceeds() {
        val dir = Files.createTempDirectory("digi-5xx").toFile()
        try {
            val payload = ByteArray(4096) { (it * 3 and 0xFF).toByte() }
            val font = File(dir, "SM100FONT_STD_V201.bin").apply { writeBytes(payload) }
            val p = DigiFirmwarePackage(
                name = "SM100package_CN_v216_ftp", location = font.path,
                model = "SM100", version = "2.01",
                files = listOf(fileMeta(font, FirmwareFileKind.FONT)),
                complete = true,
            )
            val stors = Collections.synchronizedList(mutableListOf<Pair<String, ByteArray>>())
            val errors = Collections.synchronizedList(mutableListOf<String>())
            val connections = java.util.concurrent.atomic.AtomicInteger(0)
            val server = ServerSocket(
                DigiFtpFlasher.portFor("SM100"), 5, InetAddress.getByName("127.0.0.1"),
            )
            server.soTimeout = 20_000
            val worker = thread(isDaemon = true, name = "mock-digi-5xx") {
                var done = false
                while (!done) {
                    try {
                        val ctrl = server.accept()
                        val nth = connections.incrementAndGet()
                        ctrl.soTimeout = 20_000
                        val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val out = ctrl.getOutputStream()
                        fun send(v: String) {
                            out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1))
                            out.flush()
                        }
                        send("220 Service ready for new user.")
                        var dataPort = -1
                        while (true) {
                            val line = input.readLine() ?: break
                            when {
                                line.startsWith("USER") -> send("331 User name okay, need password.")
                                line.startsWith("PASS") -> send("230 User logged in, proceed.")
                                line.startsWith("TYPE") -> send("200 TYPE command okay.")
                                line.startsWith("PORT") -> {
                                    val v = line.removePrefix("PORT ").split(",")
                                        .map { it.trim().toInt() }
                                    dataPort = v[4] * 256 + v[5]
                                }
                                line.startsWith("STOR") -> {
                                    if (nth == 1) {
                                        // 第一次会话：秤丢弃会话，后续 STOR 都拿不到 150
                                        send("502 Command not implemented.")
                                    } else {
                                        val target = line.removePrefix("STOR ").trim()
                                        send("150 File status okay; about to open data connection.")
                                        val ds = Socket("127.0.0.1", dataPort)
                                        ds.soTimeout = 20_000
                                        val bytes = ds.getInputStream().readBytes()
                                        ds.close()
                                        stors += target to bytes
                                        send("226 Closing data connection.")
                                        done = true
                                    }
                                }
                                line.startsWith("QUIT") -> { send("221 Bye."); break }
                                else -> send("200 OK")
                            }
                        }
                        ctrl.close()
                    } catch (e: java.net.SocketException) {
                        // 502 后客户端会主动断开重连，mock 侧读到 RST 属正常，继续 accept 下一次
                        continue
                    } catch (e: Exception) {
                        errors += e.toString()
                        break
                    }
                }
            }

            val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", p, allowHey = true)
            worker.join(20_000)
            runCatching { server.close() }

            assertTrue(errors.isEmpty(), "模拟服务端异常：$errors")
            assertTrue(r.ok, "5xx 后应重连成功：ok=${r.ok} error=${r.error} perFile=${r.perFile}")
            assertEquals(1, r.written)
            assertTrue(connections.get() >= 2, "应至少两次控制连接（502 一次 + 重连一次），实际 ${connections.get()}")
            assertEquals(1, stors.size, "最终应只成功写入一次：$stors")
            assertEquals("sm100font_0B0000.bin", stors[0].first)
            assertTrue(payload.contentEquals(stors[0].second), "重连后发送的字节应完整")
        } finally {
            dir.deleteRecursively()
        }
    }
}
