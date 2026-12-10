package com.scaleplex.service

import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.PluTextLine
import com.scaleplex.db.Database
import com.scaleplex.db.PluSnapshotCodec
import com.scaleplex.db.dao.DeployTaskDao
import com.scaleplex.db.dao.SnapshotDao
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 写操作安全网回归：快照必须无损往返、差异预览必须准确、快照表只保留最近 N 份。
 * 2026-11-30 误清空 976 条 PLU 后，这一层是唯一能精确恢复秤端原状的保障。
 */
class WriteSafetyTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var dao: SnapshotDao

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-safety-", ".db").apply { delete() }
        db = Database(dbFile)
        dao = SnapshotDao(db)
    }

    @After
    fun tearDown() {
        db.close()
        dbFile.delete()
        File("$dbFile-wal").delete()
        File("$dbFile-shm").delete()
    }

    @Test
    fun `snapshot codec round-trips every field including chinese and tabs`() {
        val original = listOf(
            PluItem(
                pluNo = 250, name = "豌豆米(qzc)约 200g\t含\"引号\"", nameEn = "Pea | A&B",
                weightFlag = 1, unit = 3, mainGroup = 1, unitPrice = 1190, memberPrice = 990,
                specialPrice = 880, cost = 700, tare = 12, qty = 3,
                barcodeType = 9, barcodeFormat = 7, flagData = "22", barRightDataType = 2,
                eanCode = "2500001", multiBarcode = "A|B", usedByDate = 5, shelfLifeUnit = 1,
                sellByDate = 3, packedDate = 2, allowMarkdown = true, allowDiscount = true,
                tarePriceFlag = true, extraTextNo = 4, packedDatePrintFlag = true,
                packedDateUnit = 1, printPackedDate = true, shelfLifePrintFlag = true,
                printShelfLifeDate = true, label1Format = 1, label2Format = 2,
                placeNo = 3, taxRateNo = 4,
                commodityLines = listOf(PluTextLine(1, "第一行\n第二行")),
                ingredientLines = listOf(PluTextLine(2, "成分 A")),
                specialMsgLines = listOf(PluTextLine(3, "促销")),
                labelTemplateId = 7L, hotKey = 12, enabled = true,
            ),
            PluItem(pluNo = 9999, name = "测试商品", labelTemplateId = null, enabled = false),
        )
        val restored = PluSnapshotCodec.decode(PluSnapshotCodec.encode(original))
        assertEquals(2, restored.size)
        assertEquals(original[0], restored[0])
        assertEquals(original[1], restored[1])
    }

    @Test
    fun `snapshot codec tolerates shorter legacy rows`() {
        val payload = "SPLU1\n" + "123\t" + java.util.Base64.getEncoder()
            .encodeToString("苹果".toByteArray(Charsets.UTF_8)) + "\n"
        val items = PluSnapshotCodec.decode(payload)
        assertEquals(1, items.size)
        assertEquals(123, items[0].pluNo)
        assertEquals("苹果", items[0].name)
        assertEquals(997, items[0].mainGroup)
        assertNull(items[0].labelTemplateId)
    }

    @Test
    fun `diff separates added changed and unchanged`() {
        val onScale = listOf(
            PluItem(pluNo = 1, name = "苹果", unitPrice = 500),
            PluItem(pluNo = 2, name = "香蕉", unitPrice = 300),
            PluItem(pluNo = 3, name = "梨", unitPrice = 400),
        )
        val incoming = listOf(
            PluItem(pluNo = 1, name = "苹果", unitPrice = 500),
            PluItem(pluNo = 2, name = "香蕉(新)", unitPrice = 350),
            PluItem(pluNo = 9, name = "西瓜", unitPrice = 800),
        )
        val d = diffPlu(onScale, incoming)
        assertEquals(3, d.scaleTotal)
        assertEquals(listOf(9), d.added)
        assertEquals(1, d.changed.size)
        assertEquals(2, d.changed[0].pluNo)
        assertEquals("香蕉", d.changed[0].oldName)
        assertEquals(300L, d.changed[0].oldPrice)
        assertEquals(350L, d.changed[0].newPrice)
        assertEquals(1, d.unchanged)
        assertTrue(d.hasChanges)
    }

    @Test
    fun `snapshot dao keeps only the newest ten per device`() {
        repeat(14) { i ->
            dao.save(1L, "reason-$i", listOf(PluItem(pluNo = i + 1, name = "P$i", unitPrice = 100L * i)))
        }
        assertEquals(SnapshotDao.KEEP_PER_DEVICE, dao.list(1L, limit = 100).size)
        assertEquals(10, dao.count())
        val latest = dao.latest(1L)!!
        assertEquals(14, dao.get(latest.id)!!.items.first().pluNo)
        assertEquals(0, dao.list(2L).size) // 另一台设备无快照
    }

    @Test
    fun `deploy task history persists device ids and plu numbers for retry`() {
        val dao = DeployTaskDao(db)
        val id = dao.save(listOf(1L, 2L), listOf(250, 251), total = 4, success = 3, failed = 1)
        val row = dao.get(id)!!
        assertEquals(listOf(1L, 2L), row.deviceIds)
        assertEquals(listOf(250, 251), row.pluNos)
        assertTrue(row.hasFailures)
        assertEquals(1, dao.list().size)
        assertEquals(1, dao.list()[0].failed)
    }

    @Test
    fun `snapshot dao get delete and empty payload`() {
        val id = dao.save(3L, "manual", emptyList())
        val snap = dao.get(id)!!
        assertEquals(0, snap.pluCount)
        assertTrue(snap.items.isEmpty())
        assertEquals(1, dao.delete(id))
        assertNull(dao.get(id))
    }
}
