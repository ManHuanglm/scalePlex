package com.scaleplex.driver.impl.bailunsi

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.charset.Charset
import kotlin.concurrent.thread

/**
 * 佰伦斯 BLS 协议单测：锁定 2026-12-01 @192.168.0.75 TLB150A 现场抓包字节，
 * 并验证官方 SDK 输入文件（PLUData.txt / BLSConfig.ini）的编码与结果解析。
 * 所有网络测试只用本地 loopback 假秤，绝不接触实体秤。
 */
class BlsProtocolTest {

    private val gbk = Charset.forName("GBK")

    /** 真机抓到的 19B ACK（握手帧应答）。 */
    private val realAck = byteArrayOf(
        0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x90.toByte(), 0xA1.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x3B, 0x04, 0x00, 0x10,
    )

    @Test
    fun `handshake frame matches captured 275B layout`() {
        val f = BlsProtocol.handshakeFrame()
        assertEquals(275, f.size)
        assertArrayEquals(
            byteArrayOf(
                0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x90.toByte(), 0xA1.toByte(),
                0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x3E, 0x04, 0x00, 0x10, 0x01,
            ),
            f.copyOfRange(0, 20),
        )
        assertTrue("[20..272] 应为 0 填充", f.copyOfRange(20, 273).all { it == 0.toByte() })
        assertEquals(0x71.toByte(), f[273])
        assertEquals(0x18.toByte(), f[274])
    }

    @Test
    fun `real scale 19B ack accepted and malformed frames rejected`() {
        assertTrue(BlsProtocol.isAck(realAck, realAck.size))
        assertTrue("控制帧后续应答（cmd 3C）也应识别",
            BlsProtocol.isAck(realAck.copyOf().also { it[15] = 0x3C }, 19))
        assertFalse("太短", BlsProtocol.isAck(realAck.copyOf(10), 10))
        assertFalse("魔数错误", BlsProtocol.isAck(realAck.copyOf().also { it[8] = 0x00 }, 19))
        assertFalse("请求标志未清零", BlsProtocol.isAck(realAck.copyOf().also { it[13] = 0x01 }, 19))
        assertFalse(BlsProtocol.isAck(ByteArray(19), 19))
    }

    @Test
    fun `PLU file maps official 10 columns with GBK encoding`() {
        val plu = PluItem(
            pluNo = 1001,
            name = "番茄",
            eanCode = "123456",
            mainGroup = 2,
            unitPrice = 2080,          // 20.80 元/kg
            barcodeFormat = 22,
            usedByDate = 20,
            weightFlag = 0,
            tare = 2000,               // 2 kg
        )
        val text = String(BlsProtocol.encodePluFile(listOf(plu)), gbk)
        val cols = text.trimEnd('\r', '\n').split('\t')
        assertEquals(10, cols.size)
        assertEquals("1001", cols[0])
        assertEquals("123456", cols[1])
        assertEquals("2", cols[2])
        assertEquals("番茄", cols[3])
        assertEquals("20.8", cols[4])
        assertEquals("22", cols[5])
        assertEquals("20", cols[6])
        assertEquals("1", cols[7])
        assertEquals("0", cols[8])
        assertEquals("2", cols[9])
        assertTrue("行应以 CRLF 结尾", text.endsWith("\r\n"))

        // 品名中的 TAB/换行必须被替换，避免破坏列结构
        val evil = PluItem(pluNo = 1002, name = "A\tB\r\nC")
        assertEquals(10, String(BlsProtocol.encodePluFile(listOf(evil)), gbk)
            .trimEnd('\r', '\n').split('\t').size)
    }

    @Test
    fun `PLU file falls back to safe defaults`() {
        val plu = PluItem(pluNo = 7, name = "Apple", unitPrice = 1250, weightFlag = 1)
        val cols = String(BlsProtocol.encodePluFile(listOf(plu)), gbk)
            .trimEnd('\r', '\n').split('\t')
        assertEquals("货号回退为 PLU 号", "7", cols[1])
        assertEquals("部门号回退 2", "2", cols[2])
        assertEquals("12.5", cols[4])
        assertEquals("条码编号默认 22", "22", cols[5])
        assertEquals("计件标志", "1", cols[8])
    }

    @Test
    fun `config ini and result parsing`() {
        val ini = BlsProtocol.configIni("192.168.0.75")
        val text = String(ini, gbk)
        assertTrue(text.contains("IPAddress=192.168.0.75"))
        val (done0, _, _) = BlsProtocol.parseResult(ini)
        assertFalse("PENDING 尚未完成", done0)

        val success = "[SETTING]\r\nIPAddress=192.168.0.75\r\n[RESULT]\r\nResult =0\r\nMessage=下发成功!\r\n"
            .toByteArray(gbk)
        val (done1, ok1, msg1) = BlsProtocol.parseResult(success)
        assertTrue(done1); assertTrue(ok1); assertTrue(msg1.contains("成功"))

        val fail = "[RESULT]\r\nResult =1\r\nMessage=通讯超时下发商品失败!\r\n".toByteArray(gbk)
        val (done2, ok2, msg2) = BlsProtocol.parseResult(fail)
        assertTrue(done2); assertFalse(ok2); assertTrue(msg2.contains("失败"))
    }

    @Test
    fun `probe detects local fake scale that replies with real ack`() {
        val (port, server) = fakeAckServer(realAck)
        try {
            assertTrue(BlsProtocol.probe("127.0.0.1", port, 800))
        } finally {
            server.join(2000)
        }
    }

    @Test
    fun `probe reports offline when no reply`() {
        // 取一个本地空闲端口，不启动任何服务
        val port = DatagramSocket(0).use { it.localPort }
        assertFalse(BlsProtocol.probe("127.0.0.1", port, 150))
    }

    @Test
    fun `driver getStatus online via local fake scale and upload unsupported`() {
        val (port, server) = fakeAckServer(realAck)
        try {
            val driver = BailunsiDriver(
                ScaleDevice(
                    name = "TLB150A", brand = ScaleBrand.BAILUNSI, model = "TLB150A",
                    commType = CommType.UDP, ip = "127.0.0.1", port = port,
                ),
            )
            val status = runBlocking { driver.getStatus().getOrThrow() }
            assertTrue(status.online)
            assertEquals("TLB150A", status.model)
            assertEquals("UDP:$port", status.channel)
            assertFalse("官方 SDK 只下发，回收不可用", driver.supportsUpload)
            assertTrue("回收 PLU 应明确报不支持",
                runBlocking { driver.uploadPlu().exceptionOrNull() } is UnsupportedOperationException)
        } finally {
            server.join(2000)
        }
    }

    @Test
    fun `brand exposes TLB150A model and UDP 5002 default port`() {
        assertEquals(5002, ScaleBrand.BAILUNSI.defaultPort)
        assertTrue(ScaleBrand.BAILUNSI.models.contains("TLB150A"))
        assertEquals(ScaleBrand.BAILUNSI, ScaleBrand.fromId("bailunsi"))
    }

    /** 本地 UDP 假秤：收一帧并回真机 ACK。 */
    private fun fakeAckServer(ack: ByteArray): Pair<Int, Thread> {
        val socket = DatagramSocket(0)
        val port = socket.localPort
        val t = thread(start = true, name = "bls-fake-scale") {
            try {
                socket.soTimeout = 3000
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                socket.receive(pkt)
                socket.send(DatagramPacket(ack, ack.size, pkt.socketAddress))
            } catch (_: Exception) {
                // 测试结束
            } finally {
                socket.close()
            }
        }
        return port to t
    }
}
