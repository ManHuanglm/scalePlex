package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.PluItem
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 2026-12-07 现场：SM-110N 秤内有「1 号商品」，回收却只有 2/3/4。
 *
 * 官方 Demo（`ScaleAPI.pas` / `Unit1.pas`）注释写明 `RecordNo` **从 0 开始**，
 * 而桥接脚本原来从 1 开始读，0 号槽（第一条 PLU）永远读不到。
 */
class DigiSm5100RecordZeroTest {

    @Test
    fun `UP script reads record zero before the loop`() {
        val script = DigiSm5100Bridge.buildScript(
            "C:/tools/SMScaleAPI.dll", "192.168.0.55",
            DigiSm5100Bridge.Mode.UP, "C:/tmp/up.bin", 0,
        )
        assertTrue(
            script.contains("RDPluFAsLabel(\$s, 0, \$buf)"),
            "必须先单独读 0 号记录，否则 0 基机型的第 1 条 PLU 永远回收不到",
        )
        assertTrue(script.contains("\$recNo = 1"), "0 号之后仍按 1..N 顺序读")
        assertTrue(script.contains("\"plus\""), "要把读到的 PLU 号回传，便于排障")
    }

    @Test
    fun `parse dedupes records returned twice`() {
        // 0 基机型：0 号=PLU 1、1 号=PLU 2；1 基机型 0/1 号可能是同一条 → 必须去重
        val bytes = structOf(1) + structOf(2) + structOf(2)
        val items = parseUpRecords(bytes, 3)
        assertEquals(listOf(1, 2), items.map { it.pluNo })
    }

    @Test
    fun `parse skips empty slot markers`() {
        val bytes = structOf(999997) + structOf(3)
        val items = parseUpRecords(bytes, 2)
        assertEquals(listOf(3), items.map { it.pluNo }, "空槽标记不应入库")
    }

    /** 造一条最小可解析的 LabelPLU：PLU 号 + 品名。 */
    private fun structOf(pluNo: Int): ByteArray {
        val b = ByteArray(DigiSm5100PluCodec.STRUCT_SIZE)
        val base = DigiSm5100PluCodec.encode(PluItem(pluNo = pluNo, name = "item$pluNo"))
        System.arraycopy(base, 0, b, 0, b.size)
        return b
    }
}
