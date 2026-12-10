package com.scaleplex.service

import com.scaleplex.core.model.TradeRecord
import com.scaleplex.db.Database
import java.io.File
import kotlinx.datetime.LocalDateTime
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals

/**
 * 本地流水缓存回归测试：
 * 驱动每次回读的都是秤内全量流水，服务层必须「整批替换」而不是追加，
 * 否则同一个「读取流水」按钮点两次，列表里就会出现两份相同记录。
 */
class TradeLogServiceTest {

    private lateinit var dbFile: File
    private lateinit var service: TradeLogService

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-trade-", ".db").apply { delete() }
        service = TradeLogService(Database(dbFile))
    }

    @After
    fun tearDown() {
        dbFile.delete()
    }

    private fun record(no: Long, at: String) = TradeRecord(
        recordNo = no,
        timestamp = LocalDateTime.parse(at),
        pluNo = no.toInt(),
        pluName = "商品$no",
        weight = 25000,
        unitPrice = 100,
        amount = 2500,
    )

    @Test
    fun `repeat read replaces snapshot instead of duplicating`() {
        val batch = (1L..3L).map { record(it, "2026-11-30T10:0$it:00") }
        assertEquals(3, service.store(1, batch))
        assertEquals(3, service.store(1, batch))
        assertEquals(3, service.query(deviceId = 1).size)
    }

    @Test
    fun `store keeps other devices untouched`() {
        service.store(1, listOf(record(1, "2026-11-30T10:00:00")))
        service.store(2, listOf(record(2, "2026-11-30T11:00:00")))
        service.store(1, listOf(record(3, "2026-11-30T12:00:00")))

        assertEquals(listOf(3L), service.query(deviceId = 1).map { it.recordNo })
        assertEquals(listOf(2L), service.query(deviceId = 2).map { it.recordNo })
        assertEquals(2, service.query().size)
    }

    @Test
    fun `date range covers the whole end day`() {
        service.store(
            1,
            listOf(
                record(1, "2026-11-29T23:59:59"),
                record(2, "2026-11-30T00:00:00"),
                record(3, "2026-11-30T23:59:59"),
                record(4, "2026-12-01T00:00:00"),
            ),
        )

        // UI 把只填日期的下界补成 T00:00、上界补成 T23:59:59，当天记录必须全部命中
        // （记录 2 正好是 00:00:00，旧实现存成 T00:00 会被漏掉）
        val sameDay = service.query(deviceId = 1, from = "2026-11-30T00:00", to = "2026-11-30T23:59:59")
        assertEquals(listOf(3L, 2L), sameDay.map { it.recordNo }, "按 ts DESC 返回当天两条")
    }
}
