package com.scaleplex.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 「默认刷新程序文件名」历史记录（存 `ScaleConfig.mettlerFirmwareHistory`）。 */
class MettlerFirmwareHistoryTest {

    @Test
    fun roundTripsPaths() {
        val list = listOf(
            "D:\\电子秤软件\\托利多\\bCom230_dotmatrix.dat",
            "D:\\电子秤软件\\托利多\\F72206396S.dat",
        )
        assertEquals(list, MettlerFirmwareHistory.decode(MettlerFirmwareHistory.encode(list)))
    }

    @Test
    fun pushPutsNewestFirstAndDedups() {
        var list = emptyList<String>()
        list = MettlerFirmwareHistory.push(list, "a.dat")
        list = MettlerFirmwareHistory.push(list, "b.dat")
        assertEquals(listOf("b.dat", "a.dat"), list)

        // 再选一次老文件 → 提到最前，且不重复
        list = MettlerFirmwareHistory.push(list, "a.dat")
        assertEquals(listOf("a.dat", "b.dat"), list)

        // Windows 路径不区分大小写
        list = MettlerFirmwareHistory.push(list, "A.DAT")
        assertEquals(listOf("A.DAT", "b.dat"), list)
    }

    @Test
    fun ignoresBlankAndCapsLength() {
        var list = MettlerFirmwareHistory.push(emptyList(), "   ")
        assertTrue(list.isEmpty())

        repeat(MettlerFirmwareHistory.LIMIT + 5) { i ->
            list = MettlerFirmwareHistory.push(list, "fw$i.dat")
        }
        assertEquals(MettlerFirmwareHistory.LIMIT, list.size)
        assertEquals("fw16.dat", list.first())
    }

    @Test
    fun toleratesDirtyInput() {
        val back = MettlerFirmwareHistory.decode("\n\r  a.dat \r\n\nb.dat\nb.dat\n")
        assertEquals(listOf("a.dat", "b.dat"), back)
        assertEquals("", MettlerFirmwareHistory.encode(emptyList()))
    }
}
