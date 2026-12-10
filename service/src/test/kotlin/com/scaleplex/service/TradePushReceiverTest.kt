package com.scaleplex.service

import com.scaleplex.db.Database
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TradePushReceiverTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var receiver: TradePushReceiver
    private var port: Int = 0

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-push-", ".db").apply { delete() }
        db = Database(dbFile)
        port = ServerSocket(0).use { it.localPort }
        receiver = TradePushReceiver(
            db, TradeLogService(db),
            deviceResolver = { 7L },
            initialPort = port,
        )
    }

    @After
    fun tearDown() {
        receiver.stop()
        db.close()
        dbFile.delete()
        File("$dbFile-wal").delete()
        File("$dbFile-shm").delete()
    }

    @Test
    fun `text parser maps xml detail fields`() {
        val xml = """<Details><Detail><PluNo>250</PluNo><PluName>苹果</PluName>
            <Weight>1.25</Weight><UnitPrice>11.90</UnitPrice><Amount>14.88</Amount>
            <TradeTime>2026-12-01T10:20:30</TradeTime></Detail></Details>"""
        val list = TextTradePushParser().parse(xml.toByteArray(Charsets.UTF_8), "192.168.0.233")
        assertNotNull(list)
        assertEquals(1, list.size)
        assertEquals(250, list[0].pluNo)
        assertEquals("苹果", list[0].pluName)
        assertEquals(1250, list[0].weight)
        assertEquals(1190L, list[0].unitPrice)
        assertEquals(1488L, list[0].amount)
        assertNotNull(list[0].timestamp)
    }

    @Test
    fun `binary frame is not guessed`() {
        val binary = byteArrayOf(0x02, 0x00, 0xFF.toByte(), 0x00, 0x1A, 0x80.toByte(), 0x00)
        assertNull(TextTradePushParser().parse(binary, "192.168.0.233"))
    }

    @Test
    fun `receiver archives every frame and stores parsed records`() {
        assertTrue(receiver.start().isSuccess)
        val xml = "<Detail><PluNo>9</PluNo><PluName>梨</PluName><Weight>0.5</Weight>" +
            "<UnitPrice>8.00</UnitPrice><Amount>4.00</Amount></Detail>"
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write(xml.toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
        }
        // received++ 发生在留档之前，必须等原始报文真正落库再查
        repeat(30) { if (receiver.recentRaw(5).isNotEmpty()) return@repeat else Thread.sleep(100) }
        assertEquals(1, receiver.received)
        val raws = receiver.recentRaw(5)
        assertTrue(raws.isNotEmpty())
        assertTrue(raws[0].hex.isNotBlank())
        receiver.stop()
        assertTrue(!receiver.running)
    }
}
