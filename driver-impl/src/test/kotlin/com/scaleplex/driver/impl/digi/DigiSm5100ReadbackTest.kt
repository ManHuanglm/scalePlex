package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.PluItem
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 寺冈 b 族「回读崩溃 → 下发结果误报」回归测试。
 *
 * 现场 2026-12-01：SM-110N 下发 8 条，UP 桥接读完 4 个有效槽位后 native 崩溃
 * （exit=-1073741819），旧实现把整次回读当空列表，弹窗显示「成功 0 / 失败 8」。
 * 实际秤上已有 PLU 2/3/4/5 共 4 条，另 4 条因秤端 PLU 文件记录数不足未落秤。
 */
class DigiSm5100ReadbackTest {

    private fun plus(vararg nos: Int): List<PluItem> = nos.map { PluItem(pluNo = it) }

    @Test
    fun `partial up count keeps only complete LabelPLU blocks`() {
        val f = File.createTempFile("scaleplex-up", ".bin")
        try {
            assertEquals(0, DigiSm5100Bridge.partialUpCount(f))
            f.writeBytes(ByteArray(DigiSm5100PluCodec.STRUCT_SIZE * 4))
            assertEquals(4, DigiSm5100Bridge.partialUpCount(f))
            // 崩溃时末尾可能残留半条结构，只取整块
            f.writeBytes(ByteArray(DigiSm5100PluCodec.STRUCT_SIZE * 4 + 17))
            assertEquals(4, DigiSm5100Bridge.partialUpCount(f))
        } finally {
            f.delete()
        }
        assertEquals(0, DigiSm5100Bridge.partialUpCount(null))
        assertEquals(0, DigiSm5100Bridge.partialUpCount(File("no-such-file")))
    }

    @Test
    fun `UP script flushes every record and guards the loop`() {
        val script = DigiSm5100Bridge.buildScript(
            "C:/tools/SMScaleAPI.dll", "192.168.0.55",
            DigiSm5100Bridge.Mode.UP, "C:/tmp/up.bin", 0,
        )
        assertTrue(script.contains("Flush()"), "每条记录必须立即落盘，崩溃前数据才不会丢")
        assertTrue(script.contains("BitConverter"), "应跳过空槽/系统标记记录，避免越界 native 调用")
        assertTrue(script.contains(DigiSm5100Bridge.MAX_UP_RECORDS.toString()), "循环应有上限")
    }

    @Test
    fun `all PLUs landed reports ok`() {
        val list = plus(1, 2, 3, 4, 5, 6, 7, 8)
        val r = classifyDownload5100(1, list, Sm5100Readback(list, complete = true, detail = "up"))
        assertEquals(8, r.success)
        assertEquals(0, r.failed)
        assertTrue(r.allOk)
    }

    @Test
    fun `partial readback keeps landed count instead of zero success`() {
        val list = plus(1, 2, 3, 4, 5, 6, 7, 8)
        val landed = plus(2, 3, 4, 5)
        val read = Sm5100Readback(landed, complete = false, detail = "up-partial(bridge crashed after 4 records)")
        val r = classifyDownload5100(1, list, read)
        assertEquals(8, r.total)
        assertEquals(4, r.success, "已确认落秤的 4 条不能再算失败")
        assertEquals(4, r.failed)
        assertEquals(setOf(1, 6, 7, 8), r.errors.map { it.pluNo }.toSet())
        assertTrue(r.errors.none { it.unverified }, "已遍历完有效槽位，缺号是已证实的未落秤")
        assertTrue(r.errors.first().message.contains("桥接崩溃"))
    }

    @Test
    fun `readback channel failure is unverified not a proven failure`() {
        val list = plus(1, 2, 3, 4, 5, 6, 7, 8)
        val r = classifyDownload5100(1, list, null)
        assertEquals(0, r.success)
        assertEquals(8, r.failed)
        assertTrue(r.errors.all { it.unverified }, "一条都没读到时只是「未能确认」")
        assertTrue(r.errors.first().message.contains("回读通道异常"))
        assertTrue(r.errors.first().message.contains("回收"))
    }

    @Test
    fun `complete readback with missing slots hints scale record count`() {
        val list = plus(1, 2, 3, 4, 5, 6, 7, 8)
        val r = classifyDownload5100(1, list, Sm5100Readback(plus(2, 3, 4, 5), complete = true, detail = "up"))
        assertEquals(4, r.success)
        assertEquals(4, r.failed)
        assertTrue(r.errors.none { it.unverified })
        assertTrue(r.errors.first().message.contains("记录数不足"))
    }

    @Test
    fun `empty batch is ok`() {
        val r = classifyDownload5100(1, emptyList(), null)
        assertEquals(0, r.total)
        assertEquals(0, r.failed)
        assertTrue(r.allOk)
    }
}
