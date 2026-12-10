package com.scaleplex.driver.impl.yousheng

import com.scaleplex.core.model.PluItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 友声原生 TXT 协议编解码回归。
 *
 * 所有样本行都直接取自 2026-11-30 真机 192.168.3.189:33581 的抓包，
 * 用来锁死两件事：**帧字段顺序**和 **`<整数>,<小数位数>` 数值编码**。
 */
class YouShengTxtProtocolTest {

    // ---- 数值编码（曾把 5.55 读成 555.2 的坑） ----

    @Test
    fun `scaled number treats comma suffix as decimal digits`() {
        assertEquals(5.55, YouShengTxtProtocol.parseScaled("555,2"), 1e-9)
        assertEquals(1.0, YouShengTxtProtocol.parseScaled("100,2"), 1e-9)
        assertEquals(0.025, YouShengTxtProtocol.parseScaled("25,3"), 1e-9)
        assertEquals(1.0, YouShengTxtProtocol.parseScaled("1,0"), 1e-9)
        assertEquals(0.0, YouShengTxtProtocol.parseScaled("0,0"), 1e-9)
        assertEquals(210.0, YouShengTxtProtocol.parseScaled("210,0"), 1e-9)
    }

    @Test
    fun `money encodes fen with two decimals and zero as 0,0`() {
        assertEquals("555,2", YouShengTxtProtocol.money(555))
        assertEquals("0,0", YouShengTxtProtocol.money(0))
        assertEquals("25100,2", YouShengTxtProtocol.money(25100))
    }

    @Test
    fun `grams encode as kilograms with three decimals`() {
        assertEquals("0,0", YouShengTxtProtocol.grams(0))
        assertEquals("25,3", YouShengTxtProtocol.grams(25))
    }

    // ---- 帧格式 ----

    @Test
    fun `command frame ends with tab crlf`() {
        assertEquals("UPL\tINF\t\r\n", YouShengTxtProtocol.frame("UPL", "INF"))
        assertEquals("CLR\tPLU\t77\t\r\n", YouShengTxtProtocol.frame("CLR", "PLU", "77"))
    }

    // ---- PLU 下发 ----

    @Test
    fun `encode plu produces exactly 63 tab fields like the real download frame`() {
        val line = YouShengTxtProtocol.encodePlu(
            PluItem(pluNo = 98, name = "测试商品", mainGroup = 9, unitPrice = 555),
        )
        assertTrue("数据行以 CRLF 结尾", line.endsWith("\r\n"))
        val fields = line.trimEnd('\r', '\n').split('\t')
        assertEquals(63, fields.size)
        assertEquals(listOf("PLU", "98", "0", "", "1", "555,2"), fields.take(6))
        assertEquals("1", fields[8])   // Label1
        assertEquals("9", fields[14])  // Class
        assertEquals("测试商品", fields[15]) // Text1
        assertEquals("1", fields[23])  // PS_SD
    }

    @Test
    fun `encode plu count item uses unit 0`() {
        val fields = YouShengTxtProtocol.encodePlu(PluItem(pluNo = 1, weightFlag = 1))
            .trimEnd('\r', '\n').split('\t')
        assertEquals("0", fields[4])
    }

    @Test
    fun `encode plu writes barcode into index field`() {
        val fields = YouShengTxtProtocol.encodePlu(PluItem(pluNo = 7, eanCode = "6920198"))
            .trimEnd('\r', '\n').split('\t')
        assertEquals("6920198", fields[3])
    }

    // ---- PLU 回收（真机帧） ----

    @Test
    fun `parse plu line from real capture`() {
        val line = listOf(
            "PLU", "98", "0", "", "1", "555,2", "0,0", "0,0", "1", "0", "0", "0", "0", "0", "9",
            "TEST98", "", "", "", "", "", "", "",
            "1", "0", "0", "0", "0", "0", "0", "0", "0", "0", "0", "0",
            "0,0", "0,0", "0", "0", "0,0", "0,0", "0,0", "0", "0", "0,0", "0,0", "0,0",
            "0", "0", "0,0", "0,0", "0,0", "0", "0", "0,0", "0,0", "0,0", "0", "0",
            "0", "0", "0", "0", "0", "", "0", "0", "0", "",
        ).joinToString("\t")

        val plu = YouShengTxtProtocol.parsePlu(line)!!
        assertEquals(98, plu.pluNo)
        assertEquals("TEST98", plu.name)
        assertEquals(555L, plu.unitPrice)   // 5.55 元
        assertEquals(9, plu.mainGroup)
        assertEquals(0, plu.weightFlag)
    }

    @Test
    fun `parse plu keeps chinese name and barcode`() {
        // 真机帧：PLU 20198 的商品编码 9220198 位于 Remark 字段（Index 为空）
        val line = "PLU\t20198\t9220198\t\t1\t210,0\t0,0\t0,0\t0\t0\t0\t0\t0\t0\t9\t精选鱼鳅\t\t\t\t\t\t\t\t0"
        val plu = YouShengTxtProtocol.parsePlu(line)!!
        assertEquals("精选鱼鳅", plu.name)
        assertEquals("9220198", plu.eanCode)
        assertEquals(21000L, plu.unitPrice) // "210,0" = 210 元（小数位数 0），与官方 DLL 解析一致
    }

    @Test
    fun `parse plu skips non plu lines`() {
        assertNull(YouShengTxtProtocol.parsePlu("DWL\tPLU\t"))
        assertNull(YouShengTxtProtocol.parsePlu("END\tPLU\t"))
        assertNull(YouShengTxtProtocol.parsePlu("RES\t1\t100,2"))
    }

    // ---- 握手信息（真机帧） ----

    @Test
    fun `parse info block from real capture`() {
        val lines = listOf(
            "DWL\tINF\t",
            "INA\t\tUTF-8\t0\t8388608\t8388608\t7\t7\t",
            "INM\t0023F0175AFC\t0023F0175AFC\t0\t",
            "INF\tзавод\tЗаводское устройство\t0\tTM-xA UA006 V3.14E5\t",
        )
        val info = YouShengTxtProtocol.parseInfo(lines)
        assertEquals("UTF-8", info.charset)
        assertEquals("TM-xA UA006 V3.14E5", info.model)
        assertEquals("0023F0175AFC", info.serial)
        assertEquals(8388608, info.maxPlu)
        assertEquals(Charsets.UTF_8, info.textCharset)
    }

    @Test
    fun `legacy firmware without utf declaration falls back to gbk`() {
        val info = YouShengTxtProtocol.parseInfo(listOf("INA\t\tGBK\t0\t1000\t1000\t7\t7\t"))
        assertEquals(YouShengInfo.GBK, info.textCharset)
    }

    // ---- 时间 ----

    @Test
    fun `parse time line from real capture`() {
        val t = YouShengTxtProtocol.parseTime("TIM\t26\t11\t30\t12\t55\t55\t")!!
        assertEquals(listOf(2026, 11, 30, 12, 55, 55), t)
    }

    @Test
    fun `encode time uses two digit year`() {
        val line = YouShengTxtProtocol.encodeTime(java.time.LocalDateTime.of(2026, 11, 30, 12, 55, 55))
        assertEquals("校时数据行必须以制表符收尾（真机 .85 校准）", "TIM\t26\t11\t30\t12\t55\t55\t\r\n", line)
    }

    // ---- 流水（真机帧） ----

    @Test
    fun `parse piece trade record from real capture`() {
        val lines = listOf(
            "DWL\tREP\t",
            "REP\t26\t8\t14\t11\t0\t58\t104\t0\t0\t",
            "RES\t1\t100,2\t1\t9\t9\t0,2\t1,0\t2\t2\t0,2\t\t\t\t\t100,2\t0\tDJATHE I BARDHE LOPE\t",
            "REE\t",
        )
        val list = YouShengTxtProtocol.parseTradeRecords(lines)
        assertEquals(1, list.size)
        val r = list[0]
        assertEquals(104L, r.recordNo)
        assertEquals("2026-08-14T11:00:58", r.timestamp.toString())
        assertEquals(1, r.pluNo)
        assertEquals(100L, r.amount)     // 1.00 元
        assertEquals(100L, r.unitPrice)  // 1.00 元
        assertEquals(0, r.weight)        // 计件，不计重量
        assertEquals("0", r.operator)
    }

    @Test
    fun `parse weighted trade record converts kg to grams`() {
        val lines = listOf(
            "REP\t26\t8\t19\t17\t31\t12\t121\t2\t0\t",
            "RES\t1\t628,2\t4\t9\t9\t0,2\t25,3\t3\t0\t0,2\t\t\t\t\t25100,2\t0\tbanana\t",
        )
        val r = YouShengTxtProtocol.parseTradeRecords(lines).single()
        assertEquals(121L, r.recordNo)
        assertEquals("2", r.operator)
        assertEquals(4, r.pluNo)
        assertEquals(628L, r.amount)      // 6.28 元
        assertEquals(25100L, r.unitPrice) // 251.00 元/kg
        assertEquals(25, r.weight)        // 0.025kg = 25 克
    }

    @Test
    fun `trade parse ignores malformed pairs`() {
        assertTrue(YouShengTxtProtocol.parseTradeRecords(listOf("REP\t26\t8\t14\t11\t0\t58")).isEmpty())
        assertTrue(YouShengTxtProtocol.parseTradeRecords(listOf("RES\t1\t100,2")).isEmpty())
    }

    // ---- 字符集：中文品名 ----

    @Test
    fun `utf8 declared scale receives utf8 chinese name`() {
        val line = YouShengTxtProtocol.encodePlu(PluItem(pluNo = 11, name = "商品1"))
        val utf8 = line.toByteArray(Charsets.UTF_8)
        val gbk = line.toByteArray(YouShengInfo.GBK)
        // "商品1" = UTF-8 7 字节 / GBK 5 字节：必须按 UTF-8 写，否则秤面中文乱码
        assertTrue("UTF-8 编码应比 GBK 多出 2 字节", utf8.size == gbk.size + 2)
        assertTrue(String(utf8, Charsets.UTF_8).contains("商品1"))
        assertTrue("GBK 字节按 UTF-8 解不出原文", !String(gbk, Charsets.UTF_8).contains("商品1"))
    }

    // ---- 混合编码：秤里 GBK 老数据 + 我们写的 UTF-8 新数据 ----

    @Test
    fun `line decode keeps utf8 text written by us`() {
        val line = YouShengTxtProtocol.encodePlu(PluItem(pluNo = 1, name = "大白菜", unitPrice = 2000))
        val decoded = YouShengTxtProtocol.decodeLine(line.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
        assertEquals("大白菜", YouShengTxtProtocol.parsePlu(decoded)?.name)
    }

    @Test
    fun `line decode falls back to gbk for legacy records`() {
        // 真机 UPL PLU 27 的 Text1 原始字节：D4 AA C9 FA 20 B6 AC B9 CF 36 30 30 67 2F B7 DD
        // GBK = "元生 冬瓜600g/份"；按 UTF-8 解会变成替换符（UI 上的 ▪▪▪▪ 豆腐块）
        val line = YouShengTxtProtocol.encodePlu(PluItem(pluNo = 27, name = "元生 冬瓜600g/份"))
        val gbkBytes = line.toByteArray(YouShengInfo.GBK)
        assertEquals("元生 冬瓜600g/份", YouShengTxtProtocol.parsePlu(YouShengTxtProtocol.decodeLine(gbkBytes, Charsets.UTF_8))?.name)
        // 同一份字节按 UTF-8 严格解会失败，正因如此才需要逐行退回 GBK
        assertTrue("GBK 字节不应能按 UTF-8 解出原文", !String(gbkBytes, Charsets.UTF_8).contains("冬瓜"))
    }

    @Test
    fun `line decode leaves pure ascii untouched`() {
        val raw = "REP\t26\t8\t14\t11\t0\t58\t1\t1\t0".toByteArray(Charsets.UTF_8)
        assertEquals("REP\t26\t8\t14\t11\t0\t58\t1\t1\t0", YouShengTxtProtocol.decodeLine(raw, Charsets.UTF_8))
    }

    /** 真机出厂国际模板：泰文 "ผลไม้"（水果），末字节被固件按长度截断成 `E0 B9 3F`。 */
    @Test
    fun `line decode keeps truncated utf8 thai name`() {
        val raw = byteArrayOf(
            0xE0.toByte(), 0xB8.toByte(), 0x9C.toByte(),
            0xE0.toByte(), 0xB8.toByte(), 0xA5.toByte(),
            0xE0.toByte(), 0xB9.toByte(), 0x84.toByte(),
            0xE0.toByte(), 0xB8.toByte(), 0xA1.toByte(),
            0xE0.toByte(), 0xB9.toByte(), 0x3F,
        )
        val line = YouShengTxtProtocol.decodeLine(raw, Charsets.UTF_8)
        assertTrue("截断的泰文名应保留前 4 个音节，实际：$line", line.startsWith("ผลไม"))
        assertTrue("不应退回 GBK 变成汉字乱码", !line.any { it in '\u4e00'..'\u9fff' })
    }

    /** 真机出厂国际模板：希伯来文 "ירקות"（蔬菜），完整 UTF-8，不能被误判成 GBK。 */
    @Test
    fun `line decode keeps complete utf8 hebrew name`() {
        val raw = byteArrayOf(
            0xD7.toByte(), 0x99.toByte(), 0xD7.toByte(), 0xA8.toByte(),
            0xD7.toByte(), 0xA7.toByte(), 0xD7.toByte(), 0x95.toByte(),
            0xD7.toByte(), 0xAA.toByte(),
        )
        assertEquals("ירקות", YouShengTxtProtocol.decodeLine(raw, Charsets.UTF_8))
    }

    /**
     * 真机 192.168.3.85 回归：`DWL TIM` 的数据行缺结尾制表符时，秤端静默忽略校时，
     * 回读还是旧时间。数据行必须与命令帧一样以 `\t\r\n` 收尾。
     */
    @Test
    fun `time frame ends with tab so scale applies it`() {
        val line = YouShengTxtProtocol.encodeTime(java.time.LocalDateTime.of(2026, 11, 30, 18, 25, 0))
        assertEquals("TIM\t26\t11\t30\t18\t25\t00\t\r\n", line)
        assertTrue("校时行必须以制表符收尾", line.endsWith("\t\r\n"))
        assertEquals(listOf(2026, 11, 30, 18, 25, 0), YouShengTxtProtocol.parseTime(line.trimEnd()))
    }
}
