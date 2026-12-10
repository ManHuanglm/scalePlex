package com.scaleplex.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 抓包调试页的帧模型 / 解析 / 导入导出测试。 */
class CaptureFrameTest {

    private fun frame(bytes: ByteArray, note: String = "") = CaptureFrame(
        id = 7L, timestampMs = 123456789L,
        source = CaptureSource.UDP, direction = CaptureDir.RX,
        remote = "192.168.0.55:2305", localPort = 2305,
        data = bytes, note = note,
    )

    @Test
    fun hexAsciiAndDump() {
        val f = frame("Hello\r\n".toByteArray())
        assertEquals("48 65 6C 6C 6F 0D 0A", f.hex())
        assertEquals("Hello..", f.ascii())
        val dump = f.hexDump()
        assertTrue(dump.startsWith("00000000  48 65 6C 6C 6F 0D 0A"))
        assertTrue(dump.contains("|Hello..|"))
        assertEquals("(empty)", frame(ByteArray(0)).hexDump())
    }

    @Test
    fun parseHexAcceptsCommonFormats() {
        val expected = byteArrayOf(0x48, 0x65, 0x6C.toByte(), 0x6C.toByte(), 0x6F)
        assertEquals(expected.toList(), CaptureFrame.parseHex("48 65 6C 6C 6F")!!.toList())
        assertEquals(expected.toList(), CaptureFrame.parseHex("48656C6C6F")!!.toList())
        assertEquals(expected.toList(), CaptureFrame.parseHex("0x48,0x65:0x6C-0x6C;6F")!!.toList())
        assertEquals(0, CaptureFrame.parseHex("  \n ")!!.size)
        assertNull(CaptureFrame.parseHex("486"))
        assertNull(CaptureFrame.parseHex("GG"))
    }

    @Test
    fun classifyFrames() {
        assertEquals(
            FrameKind.ARTS_PUBLISH,
            frame(
                (
                    "<Message><ARTSCommonHeader MessageType=\"Publish\"/>" +
                        "<NetworkExploration ActionCode=\"Publish\"><DeviceMap>" +
                        "<ModelName>bComS</ModelName><IPAddress>192.168.0.231</IPAddress>" +
                        "</DeviceMap></NetworkExploration></Message>"
                ).toByteArray()
            ).kind(),
        )
        assertEquals(FrameKind.XML, frame("<Message><Foo>1</Foo></Message>".toByteArray()).kind())
        assertEquals(FrameKind.FTP_REPLY, frame("220 Welcome to rm60 FTP server!\r\n".toByteArray()).kind())
        assertEquals(FrameKind.FTP_REPLY, frame("553 File name not allowed.\r\n".toByteArray()).kind())
        assertEquals(FrameKind.FTP_COMMAND, frame("STOR <sm101>main/program6\r\n".toByteArray()).kind())
        assertEquals(FrameKind.BINARY, frame(byteArrayOf(0, 1, 2, 3, 0xFF.toByte(), 0x80.toByte(), 0, 0)).kind())
        assertEquals(FrameKind.TEXT, frame("PLU OK".toByteArray()).kind())
        assertEquals(FrameKind.CSV, frame("001,APPLE,12.5\n002,BANANA,3.0".toByteArray()).kind())
        assertEquals(FrameKind.EMPTY, frame(ByteArray(0)).kind())
    }

    @Test
    fun structuredFields() {
        val ftp = frame("553 File name not allowed.\r\n".toByteArray()).structured().toMap()
        assertEquals("553", ftp["应答码"])
        assertEquals("文件名不允许（白名单未命中）", ftp["含义"])

        val cmd = frame("STOR <sm101>main/program6\r\n".toByteArray()).structured().toMap()
        assertEquals("STOR", cmd["命令"])
        assertEquals("<sm101>main/program6", cmd["参数"])

        val arts = frame(
            (
                "<Message><ARTSCommonHeader MessageType=\"Publish\"/><NetworkExploration ActionCode=\"Publish\">" +
                    "<DeviceMap><ModelName>bComS</ModelName><DeviceNo>54</DeviceNo>" +
                    "<IPAddress>192.168.0.231</IPAddress><TCPPort>3001</TCPPort>" +
                    "</DeviceMap></NetworkExploration></Message>"
            ).toByteArray()
        ).structured().toMap()
        assertEquals("bComS", arts["modelname"])
        assertEquals("192.168.0.231", arts["ipaddress"])
        assertEquals("54", arts["deviceno"])
        assertEquals("Publish", arts["messagetype"])
    }

    @Test
    fun textFallsBackToGbk() {
        val gbk = "中文品名".toByteArray(java.nio.charset.Charset.forName("GBK"))
        assertEquals("中文品名", frame(gbk).text())
        assertEquals("Hello", frame("Hello".toByteArray()).text())
    }

    @Test
    fun jsonlRoundTripKeepsAllFields() {
        val src = frame("STOR <sm101>main/program6\r\n".toByteArray(), note = "现场\"抓包\"\n第二行")
        val line = src.toJsonl()
        val back = CaptureFrame.fromJsonl(line)
        checkNotNull(back)
        assertEquals(7L, back.id)
        assertEquals(123456789L, back.timestampMs)
        assertEquals(CaptureSource.UDP, back.source)
        assertEquals(CaptureDir.RX, back.direction)
        assertEquals("192.168.0.55:2305", back.remote)
        assertEquals(2305, back.localPort)
        assertEquals("现场\"抓包\"\n第二行", back.note)
        assertEquals(src.data.toList(), back.data.toList())
        assertNull(CaptureFrame.fromJsonl("not json"))
        assertNull(CaptureFrame.fromJsonl("""{"hex":"ZZ"}"""))
    }

    @Test
    fun summaryNeverBlankForNonEmptyFrames() {
        val samples = listOf(
            frame("220 Welcome\r\n".toByteArray()),
            frame(byteArrayOf(0x01, 0x02, 0x03, 0xFF.toByte())),
            frame("<Message><A>1</A></Message>".toByteArray()),
        )
        samples.forEach { assertTrue(it.summary().isNotBlank(), "帧应有摘要：${it.hex()}") }
    }
}
