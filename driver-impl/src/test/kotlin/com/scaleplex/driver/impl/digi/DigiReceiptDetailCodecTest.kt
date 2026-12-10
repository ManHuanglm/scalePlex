package com.scaleplex.driver.impl.digi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 寺冈 b 族流水记录解析（ReceiptDetail 366 字节结构）单元测试。
 * 字节布局依据官方 Delphi Demo `SalesReceipt.pas` 的字段顺序与字节宽度注释。
 */
class DigiReceiptDetailCodecTest {

    private fun record(
        recordNo: Int = 7,
        pluNo: Int = 12,
        weight: Int = 1500,
        unitPrice: Int = 1234,
        actPrice: Int = 1851,
        date: ByteArray = bcd(20261130, 4),
        time: ByteArray = bcd(1834, 2),
        name: String = "苹果",
    ): ByteArray {
        val buf = ByteArray(DigiReceiptDetailCodec.SIZE)
        fun put(field: String, bytes: ByteArray) {
            val off = DigiReceiptDetailCodec.fieldOffset(field)
            bytes.copyInto(buf, off, 0, bytes.size)
        }
        put("RecordNo", bcd(recordNo, 4))
        put("RecordSize", bcd(366, 2))
        put("PluNo", bcd(pluNo, 4))
        put("Weight", le(weight, 4))
        put("Uprice", le(unitPrice, 4))
        put("ActPrice", le(actPrice, 4))
        put("SaleDate", date)
        put("SaleTime", time)
        put("ItemName", name.toByteArray(charset("GBK")))
        return buf
    }

    private fun bcd(value: Int, width: Int): ByteArray {
        val digits = value.toString().padStart(width * 2, '0')
        return ByteArray(width) { i ->
            val hi = digits[i * 2].digitToInt()
            val lo = digits[i * 2 + 1].digitToInt()
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun le(value: Int, width: Int): ByteArray = ByteArray(width) { i -> ((value ushr (8 * i)) and 0xFF).toByte() }

    @Test
    fun `structure is 366 bytes with expected offsets`() {
        assertEquals(366, DigiReceiptDetailCodec.SIZE)
        assertEquals(0, DigiReceiptDetailCodec.fieldOffset("RecordNo"))
        assertEquals(10, DigiReceiptDetailCodec.fieldOffset("PluNo"))
        assertEquals(22, DigiReceiptDetailCodec.fieldOffset("Weight"))
        assertEquals(26, DigiReceiptDetailCodec.fieldOffset("Uprice"))
        assertEquals(42, DigiReceiptDetailCodec.fieldOffset("ActPrice"))
        assertEquals(106, DigiReceiptDetailCodec.fieldOffset("SaleDate"))
        assertEquals(110, DigiReceiptDetailCodec.fieldOffset("SaleTime"))
        assertEquals(298, DigiReceiptDetailCodec.fieldOffset("ItemName"))
        assertEquals(362, DigiReceiptDetailCodec.fieldOffset("ClerkNo"))
    }

    @Test
    fun `parses one receipt detail record`() {
        val rec = DigiReceiptDetailCodec.parse(record(), deviceId = 55) ?: error("解析失败")
        assertEquals(55, rec.deviceId)
        assertEquals(7L, rec.recordNo)
        assertEquals(12, rec.pluNo)
        assertEquals(1500, rec.weight)
        assertEquals(1234L, rec.unitPrice)
        assertEquals(1851L, rec.amount)
        assertEquals("苹果", rec.pluName)
        assertEquals(2026, rec.timestamp?.year)
        assertEquals(11, rec.timestamp?.monthNumber)
        assertEquals(30, rec.timestamp?.dayOfMonth)
        assertEquals(18, rec.timestamp?.hour)
        assertEquals(34, rec.timestamp?.minute)
    }

    @Test
    fun `falls back to unit price times weight when no total`() {
        val rec = DigiReceiptDetailCodec.parse(record(actPrice = 0), deviceId = 1) ?: error("解析失败")
        // 1234 分/kg × 1500g = 1851 分
        assertEquals(1851L, rec.amount)
    }

    @Test
    fun `empty slot yields no record`() {
        assertNull(DigiReceiptDetailCodec.parse(ByteArray(DigiReceiptDetailCodec.SIZE), 1))
    }

    @Test
    fun `parseAll walks 512-byte stride and skips empty slots`() {
        val stride = DigiSm5100Bridge.RECEIPT_BUFFER_SIZE
        val bytes = ByteArray(stride * 3)
        record(recordNo = 1, pluNo = 11).copyInto(bytes, 0)
        // 第二块留空（0x00 空槽）
        record(recordNo = 3, pluNo = 33).copyInto(bytes, stride * 2)
        val list = DigiReceiptDetailCodec.parseAll(bytes, deviceId = 9)
        assertEquals(2, list.size)
        assertEquals(listOf(11, 33), list.map { it.pluNo })
        assertEquals(listOf(1L, 3L), list.map { it.recordNo })
        assertTrue(list.all { it.deviceId == 9L })
    }

    @Test
    fun `invalid date does not drop the record`() {
        val rec = DigiReceiptDetailCodec.parse(
            record(date = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())),
            deviceId = 1,
        ) ?: error("解析失败")
        assertNull(rec.timestamp)
        assertEquals(12, rec.pluNo)
    }
}
