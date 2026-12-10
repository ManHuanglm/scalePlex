package com.scaleplex.service

import com.scaleplex.db.Database
import kotlinx.datetime.LocalDateTime
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 托利多流水推送接收器的端到端测试。
 *
 * 夹具 `arts/bcoms_publish.xml`、`arts/bplus_publish.xml` 是 2026-12-01 现场**真实抓包**
 * （`tools/trade_push_capture.py`，UDP 2305，各 594 字节），分别来自
 * 192.168.0.231 `bComS` 与 192.168.0.233 `bPlus`。
 *
 * 交易明细帧因当时现场未产生交易，按接口开发文档 `Details` 表字段构造；
 * 抓到真实交易帧后可直接替换 `tradeFrame(...)` 的模板，解析器无需改动。
 */
class ArtsPushReceiverTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var receiver: TradePushReceiver
    private var tcpPort: Int = 0
    private var udpPort: Int = 0

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-arts-", ".db").apply { delete() }
        db = Database(dbFile)
        tcpPort = ServerSocket(0).use { it.localPort }
        udpPort = DatagramSocket(0).use { it.localPort }
        receiver = TradePushReceiver(
            db, TradeLogService(db), deviceResolver = { 7L }, initialPort = 2305,
        )
        receiver.tcpPorts = listOf(tcpPort)
        receiver.udpPorts = listOf(udpPort)
    }

    @After
    fun tearDown() {
        receiver.stop()
        db.close()
        dbFile.delete()
        File("$dbFile-wal").delete()
        File("$dbFile-shm").delete()
    }

    private fun fixture(name: String): ByteArray =
        javaClass.getResourceAsStream("/arts/$name")?.use { it.readBytes() }
            ?: error("fixture not found: /arts/$name")

    private fun tradeFrame(
        pluNo: Int, name: String, weight: String, unit: String, total: String,
        time: String = "2026-12-01T10:20:30", ticket: Int = 1024,
    ): String = """<Message><ARTSCommonHeader MessageType="Trade"/><Details>
        <Detail><FlowNo>F$ticket</FlowNo><TicketNo>$ticket</TicketNo><TradeTime>$time</TradeTime>
        <PluNo>$pluNo</PluNo><PluName>$name</PluName><Weight>$weight</Weight>
        <UnitPrice>$unit</UnitPrice><TotalPrice>$total</TotalPrice><OperatorNo>3</OperatorNo></Detail>
        </Details></Message>"""

    private fun awaitTrue(message: String, timeoutMs: Long = 5000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(50)
        }
        assertTrue(cond(), message)
    }

    private fun sendUdp(bytes: ByteArray, port: Int) {
        DatagramSocket().use { s ->
            s.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName("127.0.0.1"), port))
        }
    }

    private fun sendTcp(bytes: ByteArray, port: Int) {
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write(bytes)
            s.getOutputStream().flush()
            Thread.sleep(60)
        }
    }

    // ---- 真实 Publish 帧 ----

    @Test
    fun `real bcoms publish frame parses device identity`() {
        val bytes = fixture("bcoms_publish.xml")
        assertEquals(594, bytes.size, "真实抓包帧应为 594 字节")
        val kind = ArtsPushFrames.classify(bytes, "192.168.0.231", 61951)
        assertTrue(kind is PushFrameKind.DevicePublish)
        val info = (kind as PushFrameKind.DevicePublish).info
        assertEquals("00:10:52:D1:90:86", info.deviceId)
        assertEquals("bComS", info.modelName)
        assertEquals("C117646836", info.serialNumber)
        assertEquals(54, info.deviceNo)
        assertEquals("192.168.0.231", info.ipAddress)
        assertEquals(3001, info.tcpPort)
        assertEquals("2026-12-01T10:02:29", info.deviceTime)
        assertEquals(594, info.rawLength)
    }

    @Test
    fun `real bplus publish frame parses device identity`() {
        val info = (ArtsPushFrames.classify(fixture("bplus_publish.xml"), "192.168.0.233", 61943)
            as PushFrameKind.DevicePublish).info
        assertEquals("00:10:52:CE:F5:CC", info.deviceId)
        assertEquals("bPlus", info.modelName)
        assertEquals(20, info.deviceNo)
        assertEquals("2026-12-01T10:02:41", info.deviceTime)
    }

    @Test
    fun `publish frame is never written as trade record`() {
        assertNull(MettlerArtsPushParser().parse(fixture("bcoms_publish.xml"), "192.168.0.231"))
    }

    // ---- 交易帧解析 ----

    @Test
    fun `trade frame maps details fields`() {
        val xml = tradeFrame(250, "红富士苹果", "1.256", "11.90", "14.95")
        val recs = MettlerArtsPushParser().parse(xml.toByteArray(Charsets.UTF_8), "192.168.0.231")
        assertNotNull(recs)
        assertEquals(1, recs.size)
        with(recs[0]) {
            assertEquals(250, pluNo)
            assertEquals("红富士苹果", pluName)
            assertEquals(1256, weight)
            assertEquals(1190L, unitPrice)
            assertEquals(1495L, amount)
            assertEquals(1024L, recordNo)
            assertEquals(LocalDateTime(2026, 12, 1, 10, 20, 30), timestamp)
            assertEquals("3", operator)
        }
    }

    @Test
    fun `trade frame decodes xml entities and multiple details`() {
        val xml = """<Message><ARTSCommonHeader MessageType="Trade"/><Details>
            <Detail><PluNo>1</PluNo><PluName>A&amp;B 苹果</PluName><Weight>0.5</Weight>
            <UnitPrice>8</UnitPrice><TotalPrice>4</TotalPrice></Detail>
            <Detail><PluNo>2</PluNo><PluName>香蕉</PluName><Weight>1</Weight>
            <UnitPrice>6</UnitPrice><TotalPrice>6</TotalPrice></Detail>
            </Details></Message>"""
        val recs = MettlerArtsPushParser().parse(xml.toByteArray(Charsets.UTF_8), "x")
        assertNotNull(recs)
        assertEquals(2, recs.size)
        assertEquals("A&B 苹果", recs[0].pluName)
        assertEquals(500, recs[0].weight)
        assertEquals("香蕉", recs[1].pluName)
    }

    @Test
    fun `binary frame is archived but not guessed`() {
        val binary = byteArrayOf(0x02, 0x00, 0xFF.toByte(), 0x00, 0x1A, 0x80.toByte(), 0x00)
        assertTrue(ArtsPushFrames.classify(binary, "192.168.0.231", 1) is PushFrameKind.Unknown)
        assertNull(MettlerArtsPushParser().parse(binary, "192.168.0.231"))
    }

    // ---- 接收器双栈 ----

    @Test
    fun `receiver accepts real publish over udp and upserts device`() {
        assertTrue(receiver.start().isSuccess)
        sendUdp(fixture("bcoms_publish.xml"), udpPort)
        awaitTrue("publish not received") { receiver.published >= 1 }
        val rows = receiver.recentPublish(10)
        assertEquals(1, rows.size)
        assertEquals("bComS", rows[0].info.modelName)
        assertEquals(54, rows[0].info.deviceNo)
        assertEquals("192.168.0.231", rows[0].info.ipAddress)
        // 同一台秤重复发布只保留最新一条，不堆积
        sendUdp(fixture("bcoms_publish.xml"), udpPort)
        awaitTrue("second publish not received") { receiver.published >= 2 }
        assertEquals(1, receiver.recentPublish(10).size)
        // 设备发布属于心跳，不占用流水留档
        assertTrue(receiver.recentRaw(10).isEmpty())
    }

    @Test
    fun `receiver writes trade from tcp and archives proto`() {
        assertTrue(receiver.start().isSuccess)
        sendTcp(tradeFrame(250, "苹果", "1.256", "11.90", "14.95").toByteArray(Charsets.UTF_8), tcpPort)
        awaitTrue("trade not written") { receiver.parsed >= 1 }
        assertEquals(1, receiver.parsed)
        val raws = receiver.recentRaw(5)
        assertTrue(raws.isNotEmpty())
        assertEquals("TCP", raws[0].proto)
        assertEquals("TRADE", raws[0].frameType)
        val trades = TradeLogService(db).query(7L)
        assertEquals(1, trades.size)
        assertEquals(250, trades[0].pluNo)
        assertEquals(1256, trades[0].weight)
    }

    @Test
    fun `receiver writes trade from udp and archives proto`() {
        assertTrue(receiver.start().isSuccess)
        sendUdp(tradeFrame(251, "香蕉", "0.5", "8.00", "4.00").toByteArray(Charsets.UTF_8), udpPort)
        awaitTrue("udp trade not written") { receiver.parsed >= 1 }
        val raws = receiver.recentRaw(5)
        assertTrue(raws.isNotEmpty())
        assertEquals("UDP", raws[0].proto)
        assertEquals("TRADE", raws[0].frameType)
        assertEquals(251, TradeLogService(db).query(7L)[0].pluNo)
    }

    @Test
    fun `unknown binary frame over udp is archived`() {
        assertTrue(receiver.start().isSuccess)
        sendUdp(byteArrayOf(0x7F, 0x00, 0xFF.toByte(), 0x10), udpPort)
        awaitTrue("raw not archived") { receiver.recentRaw(5).isNotEmpty() }
        val raw = receiver.recentRaw(5)[0]
        assertEquals("UDP", raw.proto)
        assertEquals("UNKNOWN", raw.frameType)
        assertTrue(!raw.parsed)
    }
}
