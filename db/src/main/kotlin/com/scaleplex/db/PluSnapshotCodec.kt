package com.scaleplex.db

import com.scaleplex.core.model.PluItem
import java.util.Base64

/**
 * 秤端 PLU 快照的无损编解码（存进 `scale_plu_snapshot.payload`）。
 *
 * 不用 Java 序列化：PluItem 未实现 Serializable，且类字段随版本演进会直接让旧快照失效。
 * 这里用「一行一条、TAB 分隔、字符串字段 Base64」的定长列格式，字段顺序由 [COLS] 固定，
 * 解析时对缺失列一律取默认值，保证未来新增字段后旧快照仍可读。
 */
object PluSnapshotCodec {

    private const val MAGIC = "SPLU1"
    private const val COLS = 41
    private val ENC = Base64.getEncoder()
    private val DEC = Base64.getDecoder()

    private fun b64(s: String): String = ENC.encodeToString(s.toByteArray(Charsets.UTF_8))
    private fun txt(v: String): String = if (v.isEmpty()) "" else String(DEC.decode(v), Charsets.UTF_8)
    private fun int(v: String?): Int = v?.toIntOrNull() ?: 0
    private fun long(v: String?): Long = v?.toLongOrNull() ?: 0L
    private fun bool(v: String?): Boolean = v == "1"
    private fun flag(v: Boolean): String = if (v) "1" else "0"

    fun encode(items: List<PluItem>): String = buildString {
        append(MAGIC).append('\n')
        items.forEach { p ->
            val cols = listOf(
                p.pluNo.toString(), b64(p.name), b64(p.nameEn),
                p.weightFlag.toString(), p.unit.toString(), p.mainGroup.toString(),
                p.unitPrice.toString(), p.memberPrice.toString(), p.specialPrice.toString(),
                p.cost.toString(), p.tare.toString(), p.qty.toString(),
                p.barcodeType.toString(), p.barcodeFormat.toString(), b64(p.flagData),
                p.barRightDataType.toString(), b64(p.eanCode), b64(p.multiBarcode),
                p.usedByDate.toString(), p.shelfLifeUnit.toString(), p.sellByDate.toString(),
                p.packedDate.toString(), flag(p.allowMarkdown), flag(p.allowDiscount),
                flag(p.tarePriceFlag), p.extraTextNo.toString(),
                flag(p.packedDatePrintFlag), p.packedDateUnit.toString(), flag(p.printPackedDate),
                flag(p.shelfLifePrintFlag), flag(p.printShelfLifeDate),
                p.label1Format.toString(), p.label2Format.toString(), p.placeNo.toString(),
                p.taxRateNo.toString(),
                b64(JsonCodec.writeTextLines(p.commodityLines)),
                b64(JsonCodec.writeTextLines(p.ingredientLines)),
                b64(JsonCodec.writeTextLines(p.specialMsgLines)),
                p.labelTemplateId?.toString() ?: "",
                p.hotKey.toString(), flag(p.enabled),
            )
            check(cols.size == COLS) { "snapshot column mismatch: ${cols.size}" }
            append(cols.joinToString("\t")).append('\n')
        }
    }

    fun decode(payload: String): List<PluItem> {
        if (payload.isBlank()) return emptyList()
        val lines = payload.lineSequence().toList()
        if (lines.isEmpty()) return emptyList()
        check(lines.first() == MAGIC) { "unsupported snapshot format: ${lines.first()}" }
        return lines.drop(1).filter { it.isNotEmpty() }.mapNotNull { line ->
            val c = line.split('\t', limit = COLS)
            runCatching {
                PluItem(
                    pluNo = int(c.getOrNull(0)),
                    name = txt(c.getOrNull(1).orEmpty()),
                    nameEn = txt(c.getOrNull(2).orEmpty()),
                    weightFlag = int(c.getOrNull(3)),
                    unit = int(c.getOrNull(4)),
                    mainGroup = c.getOrNull(5)?.toIntOrNull() ?: 997,
                    unitPrice = long(c.getOrNull(6)),
                    memberPrice = long(c.getOrNull(7)),
                    specialPrice = long(c.getOrNull(8)),
                    cost = long(c.getOrNull(9)),
                    tare = int(c.getOrNull(10)),
                    qty = int(c.getOrNull(11)),
                    barcodeType = int(c.getOrNull(12)),
                    barcodeFormat = int(c.getOrNull(13)),
                    flagData = txt(c.getOrNull(14).orEmpty()),
                    barRightDataType = int(c.getOrNull(15)),
                    eanCode = txt(c.getOrNull(16).orEmpty()),
                    multiBarcode = txt(c.getOrNull(17).orEmpty()),
                    usedByDate = int(c.getOrNull(18)),
                    shelfLifeUnit = int(c.getOrNull(19)),
                    sellByDate = int(c.getOrNull(20)),
                    packedDate = int(c.getOrNull(21)),
                    allowMarkdown = bool(c.getOrNull(22)),
                    allowDiscount = bool(c.getOrNull(23)),
                    tarePriceFlag = bool(c.getOrNull(24)),
                    extraTextNo = int(c.getOrNull(25)),
                    packedDatePrintFlag = bool(c.getOrNull(26)),
                    packedDateUnit = int(c.getOrNull(27)),
                    printPackedDate = bool(c.getOrNull(28)),
                    shelfLifePrintFlag = bool(c.getOrNull(29)),
                    printShelfLifeDate = bool(c.getOrNull(30)),
                    label1Format = int(c.getOrNull(31)),
                    label2Format = int(c.getOrNull(32)),
                    placeNo = int(c.getOrNull(33)),
                    taxRateNo = int(c.getOrNull(34)),
                    commodityLines = c.getOrNull(35).orEmpty().let { if (it.isEmpty()) emptyList() else JsonCodec.readTextLines(txt(it)) },
                    ingredientLines = c.getOrNull(36).orEmpty().let { if (it.isEmpty()) emptyList() else JsonCodec.readTextLines(txt(it)) },
                    specialMsgLines = c.getOrNull(37).orEmpty().let { if (it.isEmpty()) emptyList() else JsonCodec.readTextLines(txt(it)) },
                    labelTemplateId = c.getOrNull(38)?.toLongOrNull(),
                    hotKey = int(c.getOrNull(39)),
                    enabled = c.getOrNull(40) == null || bool(c.getOrNull(40)),
                )
            }.getOrNull()
        }
    }
}
