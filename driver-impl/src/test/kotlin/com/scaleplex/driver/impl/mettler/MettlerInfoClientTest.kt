package com.scaleplex.driver.impl.mettler

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 托利多 3001 信息查询测试。
 *
 * 应答样本取自 2026-12-05 `sm.pcap`（`Scale Manager` ↔ `192.168.0.66`），
 * 文本部分为 `scalenumber: 1 / department: 1 / bootsw: / applsw:F72206396S`。
 */
class MettlerInfoClientTest {

    /** 真实的 74 字节应答（含 16 字节二进制头 + 文本 + 1 字节）。 */
    private val sample = byteArrayOf(
        0x66, 0x02, 0xc4.toByte(), 0x02, 0x01, 0x00, 0xbc.toByte(), 0x02,
        0x01, 0xde.toByte(), 0x03, 0xc2.toByte(), 0xb3.toByte(), 0x01, 0x00, 0x00,
    ) + ("scalenumber: 1\r\ndepartment: 1\r\nbootsw: \r\napplsw:F72206396S\r\n" +
        "scaletype:RL00-X3610,<0>\r\nIP:192.168.00.66\r\nMac:00.10.52.c3.e5.58\r\n" +
        "builddate:2014-2-13\r\nbuildtime:08:39:22\r\nPlurecords: 8/6000\r\nlabel: 1/20").toByteArray(Charsets.ISO_8859_1)

    @Test
    fun parsesRealResponse() {
        val info = MettlerInfoClient.Info(
            scaleNumber = "1", department = "1", bootSw = "", applSw = "F72206396S",
        )
        assertEquals("F72206396S", info.version)
        assertTrue(info.summary.contains("秤号 1"))

        val text = MettlerInfoClient.extractText(sample)
        val kv = MettlerInfoClient.parseKv(text)
        assertEquals("1", kv["scalenumber"])
        assertEquals("1", kv["department"])
        assertEquals("", kv["bootsw"])
        assertEquals("F72206396S", kv["applsw"])
        assertEquals("RL00-X3610,<0>", kv["scaletype"])
    }

    @Test
    fun readsFromMockServer() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 10_000
        val got = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val worker = thread(isDaemon = true) {
            runCatching {
                val c = server.accept()
                c.soTimeout = 2_000
                val buf = ByteArray(64)
                val n = c.getInputStream().read(buf)
                if (n > 0) got += buf.copyOf(n)
                c.getOutputStream().write(sample)
                c.getOutputStream().flush()
                Thread.sleep(300)
                c.close()
            }
        }
        val r = MettlerInfoClient.read("127.0.0.1", server.localPort, 800)
        worker.join(3_000)
        runCatching { server.close() }

        assertTrue(r.isSuccess, "读取应成功：${r.exceptionOrNull()}")
        val info = r.getOrThrow()
        assertEquals("1", info.scaleNumber)
        assertEquals("F72206396S", info.applSw)
        assertEquals("F72206396S", info.version)
        assertEquals("RL00-X3610", info.model)
        assertEquals("192.168.0.66", info.ip)
        assertEquals("8/6000", info.pluRecords)
        assertTrue(info.summary.startsWith("RL00-X3610"), info.summary)
        // 发出的查询帧必须是抓包里那条 23 字节命令
        assertEquals(23, got.first().size)
        assertEquals(0x02, got.first()[0].toInt())
        assertEquals(0x8a, got.first()[22].toInt() and 0xFF)
    }

    @Test
    fun failsWhenNothingListening() {
        val r = MettlerInfoClient.read("127.0.0.1", 1, 400)
        assertTrue(r.isFailure)
    }

    /**
     * 「进入更新模式」命令按机型分三种，字节必须与抓包逐字节一致：
     *
     * - bCom230 点阵：`… e5 03 20 08 … 86 36`（tld2.pcap）
     * - bCom 数字版：`… e5 03 80 07 … 02 e7`（tld3.pcap）
     * - RL00 3610E+：`… e5 03 c0 03 … e1 f1`（mode.pcap，进串口）
     */
    @Test
    fun sendsEnterUpdateModeCommand() {
        assertEquals(
            "02 09 00 01 00 01 00 00 e5 03 20 08 01 00 01 00 86 36",
            captureEnterFrame(MettlerInfoClient.UpdateFrame.BCOM230_ETHERNET),
        )
        assertEquals(
            "02 09 00 01 00 01 00 00 e5 03 80 07 01 00 01 00 02 e7",
            captureEnterFrame(MettlerInfoClient.UpdateFrame.BCOM_DIGITAL_ETHERNET),
        )
        assertEquals(
            "02 09 00 01 00 01 00 00 e5 03 c0 03 01 00 01 00 e1 f1",
            captureEnterFrame(MettlerInfoClient.UpdateFrame.RL00_SERIAL),
        )
    }

    /** 默认帧必须是以太网（点阵版最常见），候选里也只放两条以太网帧。 */
    @Test
    fun defaultFrameIsEthernetAndCandidatesAreOrdered() {
        assertEquals(
            "02 09 00 01 00 01 00 00 e5 03 20 08 01 00 01 00 86 36",
            captureEnterFrame(null),
        )
        assertEquals(
            listOf(
                MettlerInfoClient.UpdateFrame.BCOM230_ETHERNET,
                MettlerInfoClient.UpdateFrame.BCOM_DIGITAL_ETHERNET,
            ),
            MettlerInfoClient.NETWORK_FRAMES,
            "串口帧不能混进网络刷写的自动尝试列表",
        )
    }

    private fun captureEnterFrame(frame: MettlerInfoClient.UpdateFrame?): String {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 10_000
        val got = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val worker = thread(isDaemon = true) {
            runCatching {
                val c = server.accept()
                c.soTimeout = 2_000
                val buf = ByteArray(64)
                val n = c.getInputStream().read(buf)
                if (n > 0) got += buf.copyOf(n)
                Thread.sleep(200)
                c.close()
            }
        }
        val r = if (frame == null) {
            MettlerInfoClient.enterUpdateMode("127.0.0.1", server.localPort, 600)
        } else {
            MettlerInfoClient.enterUpdateMode("127.0.0.1", server.localPort, 600, frame)
        }
        worker.join(3_000)
        runCatching { server.close() }
        assertTrue(r.isSuccess, "发送应成功：${r.exceptionOrNull()}")
        return got.first().joinToString(" ") { "%02x".format(it) }
    }
}
