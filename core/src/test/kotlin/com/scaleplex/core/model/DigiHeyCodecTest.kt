package com.scaleplex.core.model

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `.hey` = S-record 文本「首尾反转 + XOR 0x4A」的解码与校验测试。 */
class DigiHeyCodecTest {

    /** 构造一条合法 S-record 行（自动补校验和）。 */
    private fun srec(type: Int, addr: ByteArray = byteArrayOf(), data: ByteArray = byteArrayOf()): String {
        val body = mutableListOf<Int>()
        body += (addr.size + data.size + 1) and 0xFF // count：地址 + 数据 + 校验和
        addr.forEach { body += it.toInt() and 0xFF }
        data.forEach { body += it.toInt() and 0xFF }
        body += (0xFF - (body.sum() and 0xFF)) and 0xFF
        return "S$type" + body.joinToString("") { "%02X".format(it) }
    }

    /** 模拟原厂：文本 → 首尾反转 → 逐字节 XOR 0x4A。 */
    private fun encode(text: String): ByteArray {
        val raw = text.toByteArray(Charsets.ISO_8859_1)
        return ByteArray(raw.size) { i ->
            (raw[raw.size - 1 - i].toInt() xor DigiHeyCodec.XOR_KEY).toByte()
        }
    }

    private fun sampleText(includeEnd: Boolean = true): String {
        val lines = mutableListOf(
            srec(0, data = "output\\final\\SM101_5_Mv308.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0, 0, 0), byteArrayOf(0x80.toByte(), 0x07, 0x38, 0x0C, 0x40, 0x56, 0x40, 0)),
            srec(2, byteArrayOf(0, 0, 0x10), byteArrayOf(1, 2, 3, 4)),
        )
        if (includeEnd) lines += srec(8, byteArrayOf(0, 0, 0))
        return lines.joinToString("\r\n", postfix = "\r\n")
    }

    @Test
    fun decodesObfuscatedSrecord() {
        val text = sampleText()
        val bytes = encode(text)
        assertTrue(DigiHeyCodec.isLikelyHey(bytes))

        val d = DigiHeyCodec.decode(bytes)
        assertTrue(d.ok, d.reason)
        assertEquals(4, d.recordCount)
        assertEquals(0, d.badLines)
        assertTrue(d.terminated)
        assertTrue(d.header.contains("SM101"), d.header)
        assertEquals(0L, d.startAddr)
        assertEquals(0x13L, d.endAddr)
        assertEquals(12L, d.payloadLen)
        assertEquals(text, d.srecord)
    }

    @Test
    fun rejectsPlainTextHex() {
        val d = DigiHeyCodec.decode(sampleText().toByteArray(Charsets.ISO_8859_1))
        assertFalse(d.ok)
        assertTrue(d.reason.contains("不是 .hey"), d.reason)
        assertFalse(DigiHeyCodec.isLikelyHey(sampleText().toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun detectsBrokenChecksum() {
        val text = sampleText().replace("8007380C", "8107380C")
        val d = DigiHeyCodec.decode(encode(text))
        assertFalse(d.ok)
        assertTrue(d.badLines > 0, "badLines=${d.badLines}")
    }

    @Test
    fun requiresTerminationRecord() {
        val d = DigiHeyCodec.decode(encode(sampleText(includeEnd = false)))
        assertFalse(d.ok)
        assertTrue(d.reason.contains("结束记录"), d.reason)
        assertFalse(d.terminated)
    }

    @Test
    fun rejectsEmptyAndShortInput() {
        assertFalse(DigiHeyCodec.decode(byteArrayOf()).ok)
        assertFalse(DigiHeyCodec.decode(ByteArray(16) { 0x7A }).ok)
    }

    @Test
    fun illegalByteSetRejected() {
        val bytes = encode(sampleText())
        bytes[5] = 0x00 // 不属于 19 种合法字节
        assertFalse(DigiHeyCodec.isLikelyHey(bytes))
        assertFalse(DigiHeyCodec.decode(bytes).ok)
    }

    @Test
    fun builds1024KFastFormatImage() {
        val img = DigiHeyCodec.toFastFormatImage(encode(sampleText()))
        checkNotNull(img)
        assertEquals(DigiHeyCodec.IMAGE_SIZE, img.size)
        assertEquals(0x80.toByte(), img[0])
        assertEquals(0x0C.toByte(), img[3])
        assertEquals(1.toByte(), img[0x10])
        assertEquals(4.toByte(), img[0x13])
        // 未被 S-record 覆盖的区域保持 Flash 擦除态 0xFF
        assertEquals(0xFF.toByte(), img[0x20])
        assertEquals(0xFF.toByte(), img[img.size - 1])
    }

    @Test
    fun invalidHeyCannotBuildImage() {
        assertEquals(null, DigiHeyCodec.toFastFormatImage(ByteArray(64)))
    }
    /**
     * SM100 主程序的厂商包同样是 `.hey`（`STE16_STD_Mv271(SM100_SM110_SM80CS).hey`），
     * 也必须展开成 **640K**（地址减 0x10000 基址）。按 1024K 发会在写满 640K 后被秤 RST
     * ——2026-12-07 现场 `704 KB / 1.0 MB` 处 `Connection reset by peer`。
     */
    @Test
    fun heyBuildsSm100SixFortyKImage() {
        val text = listOf(
            srec(0, data = "output\\final\\SM100_3_Mv271.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0x01, 0x00, 0x00), byteArrayOf(0x11, 0x22, 0x33, 0x44)),
            srec(2, byteArrayOf(0x0A, 0xFF.toByte(), 0xF0.toByte()), byteArrayOf(0x55, 0x66)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n")
        val hey = encode(text)

        val img = DigiHeyCodec.heyToSm100Image(hey)
        assertTrue(img != null, "SM100 的 .hey 应能生成镜像")
        assertEquals(DigiHeyCodec.SM100_IMAGE_SIZE, img!!.size)   // 655360 = 640K
        assertContentEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), img.copyOfRange(0, 4))
        assertContentEquals(
            byteArrayOf(0x55, 0x66),
            img.copyOfRange(0x9FFF0, 0x9FFF2),   // 0x0AFFF0 - 0x10000
        )

        // 对照：默认 1024K 路径出来的是 1MB，正是这次刷失败的原因
        assertEquals(DigiHeyCodec.IMAGE_SIZE, DigiHeyCodec.toFastFormatImage(hey)!!.size)
    }

    /** 越过 640K 的地址必须判失败，绝不能悄悄写进 1024K 缓冲区。 */
    @Test
    fun heyRejectsAddressesBeyondSm100Window() {
        val text = listOf(
            srec(0, data = "output\\final\\SM100_3_Mv271.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0x0B, 0x00, 0x00), byteArrayOf(0x01, 0x02)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n")
        assertTrue(DigiHeyCodec.heyToSm100Image(encode(text)) == null, "0x0B0000 已超出 640K")
    }
}
