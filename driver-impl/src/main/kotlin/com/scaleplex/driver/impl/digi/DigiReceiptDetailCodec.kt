package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.TradeRecord
import kotlinx.datetime.LocalDateTime
import java.nio.charset.Charset

/**
 * 寺冈 b 族（SM-110N STE57+ / SM-5100）交易流水记录解析。
 *
 * 数据来源：`SMScaleAPI.dll` 的 `ReadReceiptDetail(socket, recordNo, byte*)`（0x51 销售明细），
 * 结构体 `ReceiptDetail` 定义见官方 Delphi Demo
 * `information/寺冈/寺冈开发包(接口)/SM5100DLL&Demo/Delphi/SalesReceipt.pas`。
 * 该结构**按字节紧凑排列**（Delphi 里用 Integer 承载 1/2/3 字节字段，注释给的是真实宽度），
 * 逐字段累加总长 **366 字节**；记录号 1 起顺序读取，返回 0xE0/0xE2 表示读完/无数据。
 *
 * 数值编码（DIGI 惯例 + 本仓库既有 25H/PLU 解析校准）：
 * - `D_PLUNo`/`D_JINRecBStat`(日期)、时间等 BCD 字段按**大端 BCD** 解析；
 * - `D_Weight` 为小端整数、单位克；`D_UPrice`/`D_ACTPrice` 为小端整数、单位分；
 * - 日期 4 字节按 BCD `YYYYMMDD` 解析，不合法时回退 `YYMMDD`（3 字节 + 填充）。
 */
object DigiReceiptDetailCodec {

    /** 记录结构长度（字节），必须与 [DigiSm5100Bridge.RECEIPT_BUFFER_SIZE] 内的结构一致。 */
    const val SIZE = 366

    private data class Field(val name: String, val size: Int)

    /** SalesReceipt.pas 中 ReceiptDetail 字段顺序与真实字节宽度。 */
    private val FIELDS = listOf(
        Field("RecordNo", 4), Field("RecordSize", 2), Field("ItemStatus", 4), Field("PluNo", 4),
        Field("MG", 4), Field("QTY", 4), Field("Weight", 4), Field("Uprice", 4),
        Field("UpriceAfDisc", 4), Field("UPDiscAmt", 4), Field("NPrice", 4), Field("ActPrice", 4),
        Field("PriceAfDiscTax", 4), Field("PriceAfSTTLDisc", 4), Field("PriceAfUPOV", 4),
        Field("TTLPriceDiscAmt", 4), Field("ItPriceAFTTLRD", 4), Field("TaxRtNo", 1),
        Field("Dummy1", 1), Field("TaxRt", 2), Field("TaxVal", 4), Field("TaxValAfSTTLDisc", 4),
        Field("SPPriceNo", 1), Field("Dummy2", 1), Field("ScaleNo", 3), Field("Dummy3", 1),
        Field("ValOfPoint1", 4), Field("PriceOfPoint1", 4), Field("ValOfPoint2", 4),
        Field("PriceOfPoint2", 4), Field("TareVal", 4), Field("StPointDiscStat", 1),
        Field("MarkdStat", 1), Field("SaleDate", 4), Field("SaleTime", 2),
        Field("PublicFreeWT", 4), Field("PublicBonus", 4), Field("PublicFreeQTY", 4),
        Field("BornCountry", 2), Field("FatCountry", 2), Field("SlaugHouse", 2),
        Field("SlaugCountry", 2), Field("CutHall", 2), Field("CutCountry", 2),
        Field("ReferDate", 4), Field("OriginCountry", 2), Field("ReferCode", 20),
        Field("ReferType", 1), Field("ReferSet", 1), Field("PayTTLNo", 1), Field("Dummy4", 1),
        Field("PayNo1", 2), Field("PayQTY1", 4), Field("PayAmt1", 4), Field("PayAmtEuro1", 4),
        Field("Reserve1", 2),
        Field("PayNo2", 2), Field("PayQTY2", 4), Field("PayAmt2", 4), Field("PayAmtEuro2", 4),
        Field("Reserve2", 2),
        Field("PayNo3", 2), Field("PayQTY3", 4), Field("PayAmt3", 4), Field("PayAmtEuro3", 4),
        Field("Reserve3", 2),
        Field("Gtin", 14), Field("Kind", 2), Field("Category", 2), Field("Breed", 2),
        Field("LotNo", 30), Field("ContactRef", 10), Field("EatDate", 4), Field("TraceWT", 4),
        Field("TraceID", 4), Field("PriceBfDisc", 4), Field("ItemCode", 7), Field("IPAddrTail", 1),
        Field("ItemName", 50), Field("SellDate", 4), Field("PluEan", 7), Field("ScalePtNo", 1),
        Field("Dummy5", 2), Field("ClerkNo", 4),
    )

    /** 字段名 → 偏移（按定义顺序累加，避免手写魔数）。 */
    private val OFFSET: Map<String, Int> = buildMap {
        var offset = 0
        FIELDS.forEach { f ->
            put(f.name, offset)
            offset += f.size
        }
    }

    init {
        // 结构长度必须与官方定义一致，写死校验防止改表时漏改 Size
        val total = FIELDS.sumOf { it.size }
        require(total == SIZE) { "ReceiptDetail 结构长度应为 $SIZE，实际字段累加为 $total" }
    }

    fun fieldOffset(name: String): Int = OFFSET[name] ?: error("未知字段 $name")

    /** 解析一条记录（长度不足/记录号非法 → null）。 */
    fun parse(record: ByteArray, deviceId: Long): TradeRecord? {
        if (record.size < SIZE) return null
        val recordNo = bcd(record, "RecordNo") ?: 0
        val pluNo = bcd(record, "PluNo") ?: return null
        if (pluNo <= 0) return null
        val weight = leInt(record, "Weight", 4)
        val unitPrice = leInt(record, "Uprice", 4).toLong()
        val actPrice = leInt(record, "ActPrice", 4).toLong()
        val nominal = leInt(record, "NPrice", 4).toLong()
        val amount = when {
            actPrice > 0 -> actPrice
            nominal > 0 -> nominal
            else -> unitPrice * weight / 1000
        }
        val time = runCatching { buildTime(record) }.getOrNull()
        return TradeRecord(
            deviceId = deviceId,
            recordNo = recordNo.toLong(),
            timestamp = time,
            pluNo = pluNo,
            pluName = text(record, "ItemName", 50),
            weight = weight,
            unitPrice = unitPrice,
            amount = amount,
            operator = (bcd(record, "ClerkNo") ?: 0).toString().takeIf { it != "0" } ?: "",
        )
    }

    /** 解析文件内的全部记录（每 [DigiSm5100Bridge.RECEIPT_BUFFER_SIZE] 字节一条，跳过空槽）。 */
    fun parseAll(bytes: ByteArray, deviceId: Long): List<TradeRecord> {
        val out = mutableListOf<TradeRecord>()
        var off = 0
        val stride = DigiSm5100Bridge.RECEIPT_BUFFER_SIZE
        while (off + SIZE <= bytes.size) {
            val rec = bytes.copyOfRange(off, off + SIZE)
            if (rec.any { it != 0.toByte() }) parse(rec, deviceId)?.let { out += it }
            off += stride
        }
        return out
    }

    // ---- 编码辅助 ----

    private fun bcd(bytes: ByteArray, field: String): Int? {
        val off = OFFSET[field] ?: return null
        val size = FIELDS.first { it.name == field }.size
        var value = 0
        for (i in 0 until size) {
            val b = bytes[off + i].toInt() and 0xFF
            val hi = b ushr 4
            val lo = b and 0x0F
            if (hi > 9 || lo > 9) return null
            value = value * 100 + hi * 10 + lo
        }
        return value
    }

    private fun leInt(bytes: ByteArray, field: String, size: Int): Int {
        val off = OFFSET[field] ?: return 0
        var v = 0
        for (i in 0 until size) v = v or ((bytes[off + i].toInt() and 0xFF) shl (8 * i))
        return v
    }

    private fun text(bytes: ByteArray, field: String, size: Int): String {
        val off = OFFSET[field] ?: return ""
        val raw = bytes.copyOfRange(off, off + size).takeWhile { it != 0.toByte() }.toByteArray()
        if (raw.isEmpty()) return ""
        val gbk = runCatching { String(raw, Charset.forName("GBK")) }.getOrDefault("")
        val decoded = if (gbk.contains('\uFFFD')) {
            runCatching { String(raw, Charset.forName("windows-31j")) }.getOrDefault(gbk)
        } else {
            gbk
        }
        return decoded.trim().trim('\u0000')
    }

    /**
     * 交易时间：SaleDate(4B) + SaleTime(2B)。
     * 日期优先按 4 字节 BCD `YYYYMMDD`；不合法再试 3 字节 `YYMMDD`（第 4 字节为填充）。
     */
    private fun buildTime(rec: ByteArray): LocalDateTime? {
        val dateOff = OFFSET.getValue("SaleDate")
        val timeOff = OFFSET.getValue("SaleTime")
        val dateBytes = rec.copyOfRange(dateOff, dateOff + 4)
        val hhmm = bcd(rec, "SaleTime") ?: 0
        val hour = hhmm / 100
        val minute = hhmm % 100
        if (hour > 23 || minute > 59) return null

        val digits = buildString {
            dateBytes.forEach { b ->
                val hi = (b.toInt() and 0xFF) ushr 4
                val lo = b.toInt() and 0x0F
                if (hi > 9 || lo > 9) return@forEach
                append(hi).append(lo)
            }
        }
        val (year, month, day) = when {
            digits.length == 8 -> Triple(
                digits.substring(0, 4).toIntOrNull() ?: return null,
                digits.substring(4, 6).toIntOrNull() ?: return null,
                digits.substring(6, 8).toIntOrNull() ?: return null,
            )
            digits.length >= 6 -> Triple(
                2000 + (digits.substring(0, 2).toIntOrNull() ?: return null),
                digits.substring(2, 4).toIntOrNull() ?: return null,
                digits.substring(4, 6).toIntOrNull() ?: return null,
            )
            else -> return null
        }
        if (year !in 2000..2100 || month !in 1..12 || day !in 1..31) return null
        return runCatching { LocalDateTime(year, month, day, hour, minute) }.getOrNull()
    }
}
