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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 寺冈 SM100「64K 设置」刷写（`.txb`）端到端验证。
 *
 * 现场抓包（`C:\temp\digi\set.pcap`，10.10.10.241，pktmon 只抓到包头）确认：
 * - 控制口 1021：`USER/PASS/TYPE/PORT/STOR sm1…`，数据口 1020 传 **1024 字节块**，共约 64KB；
 * - 原厂**不发** `.txb` 的 128 字节地址头，只发后面的 **65,536 字节（64K）** 数据区。
 *
 * 本测试用本地 mock FTP 复刻该会话，逐字节核对「目标名 + 载荷」。
 */
class DigiSm100SettingFlashTest {

    /** 造一个原厂 `.txb`：128 字节地址头（start=0x1F0000，end=0x1FFFFF，len=0x10000）+ 64K 数据。 */
    private fun txbBytes(): Pair<ByteArray, ByteArray> {
        val payload = ByteArray(0x10000) { i ->
            // 与真机抓到的头部一致（`10 01 00 20 21 02 23 …`）+ 少量非零值，其余补 0
            val head16 = byteArrayOf(
                0x10, 0x01, 0x00, 0x20, 0x21, 0x02, 0x23, 0x10,
                0x01, 0x00, 0x24, 0x01, 0x00, 0x01, 0x01, 0x00,
            )
            when {
                i < head16.size -> head16[i]
                i < 64 -> (i % 4).toByte()
                else -> 0
            }
        }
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
        le32(0x24, 0x1FFFFF)
        le32(0x28, 0x10000)
        return head + payload to payload
    }

    @Test
    fun `reads address header of 64k setting`() {
        val dir = Files.createTempDirectory("digi-set").toFile()
        val f = File(dir, "SM100const_CN_v216.txb").apply { writeBytes(txbBytes().first) }
        val hdr = DigiFtpFlasher.readAddrHeader(f)
        dir.deleteRecursively()
        assertNotNull(hdr, "应识别 128 字节地址头")
        assertEquals(0x1F0000L, hdr.first, "设置区起始 = 0x1F0000")
        assertEquals(65536L, hdr.second, "设置区长度 = 64K")
    }

    @Test
    fun `setting flash sends 64k payload to sm100const`() {
        val (fileBytes, payload) = txbBytes()
        val dir = Files.createTempDirectory("digi-set").toFile()
        val f = File(dir, "SM100const_CN_v216.txb").apply { writeBytes(fileBytes) }

        val meta = DigiFirmwareFile(
            path = f.absolutePath, name = f.name, kind = FirmwareFileKind.SETTING,
            model = "SM100", version = "2.16", size = f.length(), valid = true,
        )
        val pkg = DigiFirmwarePackage(
            name = "SM100package_CN_v216_ftp", location = f.absolutePath,
            model = "SM100", version = "2.16", files = listOf(meta), complete = true,
        )

        var storName = ""
        var received: ByteArray = byteArrayOf()
        val errors = mutableListOf<String>()
        // SM100 的升级模式控制口是 1021（抓包 10.10.10.241:1021），不是 SM101 的 1321
        val server = ServerSocket(DigiFtpFlasher.portFor("SM100"), 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true, name = "mock-digi-setting") {
            runCatching {
                val ctrl = server.accept()
                ctrl.soTimeout = 20_000
                val input = ctrl.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val out = ctrl.getOutputStream()
                fun send(v: String) {
                    out.write((v + "\r\n").toByteArray(Charsets.ISO_8859_1)); out.flush()
                }
                send("220 Welcome to SM100 FTP server!")
                var dataPort = -1
                while (true) {
                    val line = input.readLine() ?: break
                    when {
                        line.startsWith("USER") -> send("331 User name okay, need password.")
                        line.startsWith("PASS") -> send("230 User logged in, proceed.")
                        line.startsWith("TYPE") -> send("200 TYPE command okay.")
                        line.startsWith("PORT") -> {
                            val v = line.removePrefix("PORT ").split(",").map { it.trim().toInt() }
                            dataPort = v[4] * 256 + v[5]
                            send("200 PORT command okay.")
                        }
                        line.startsWith("STOR") -> {
                            storName = line.removePrefix("STOR ").trim()
                            send("150 File status okay; about to open data connection.")
                            val ds = Socket("127.0.0.1", dataPort)
                            ds.soTimeout = 20_000
                            val acc = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(8192)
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
            }.onFailure {
                // 客户端发完 226 后直接关控制连接是正常行为，不算异常
                if (it !is java.net.SocketException) errors += it.toString()
            }
        }

        val r = DigiFtpFlasher.flash("127.0.0.1", "SM100", pkg)
        worker.join(10_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(errors.isEmpty(), "mock 服务端异常：$errors")
        assertTrue(r.ok, "64K 设置应能刷成功：${r.error} perFile=${r.perFile}")
        assertEquals(1, r.written)
        // 原厂 2026-12-09 抓包：`STOR SM100const_CN_v216.txb`（22 字符 = 28 字节命令），
        // 就是本地文件名原样下发；硬编码的 sm100const.txb 秤不认，会报 EB01 ERROR LOAD FILE。
        assertEquals("SM100const_CN_v216.txb", storName, "设置文件应按本地文件名原样下发")
        assertEquals(65536, received.size, "只发 64K 数据区（128 字节地址头必须跳过）")
        assertContentEquals(payload, received, "发出去的必须与 .txb 数据区逐字节一致")
    }
}
