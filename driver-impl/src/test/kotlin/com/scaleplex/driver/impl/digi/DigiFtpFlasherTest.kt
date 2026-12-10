package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareFileKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 原生刷写路径映射测试。
 *
 * 路径规则来自三处来源（2026-12-02 逆向 + 2026-12-03 运行时抓包）：
 * - 原厂 MiniProgrammer.exe 的 Unicode 字符串表：`<sm101>main/program`、
 *   `sm101font.bin` / `sm101const.txb` / `sm101bmap.bap`；
 * - 秤端升级模式 boot 固件 STE48_STD_FLASHv300(SM101+).bin 的 FTP 服务端表：
 *   `<sm101>main/program6`、`sm101font` / `sm101const` / `sm101bmap`，
 *   以及后缀白名单 `.hex/.bin/.txb/.bap` 与 `553 File name not allowed.`；
 * - **2026-12-03 从工具运行时内存抓到真实命令 `STOR <sm101>main/program5.hex`**
 *   （STE47 单排现场）与 `PORT 10,10,10,33,209,193`（主动模式）。
 *
 * `program5`（单排 STE47）与 `program6`（双排 STE48）分别对应不同主板，
 * 运行时按候选名依次尝试，故这里验证候选集合而非单一硬编码值。
 */
class DigiFtpFlasherTest {

    @Test
    fun `型号前缀为小写尖括号`() {
        assertEquals("<sm101>", DigiFtpFlasher.pathPrefix("SM101"))
        assertEquals("<sm101>", DigiFtpFlasher.pathPrefix("SM-101"))
        assertEquals("<sm101>", DigiFtpFlasher.pathPrefix("SM101+"))
        assertEquals("<rm60>", DigiFtpFlasher.pathPrefix("rm60"))
    }

    @Test
    fun `主程序与引导程序首选运行时实测名并保留两种主板变体`() {
        assertEquals("<sm101>main/program5.hex", DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.MAIN))
        assertEquals("<sm101>boot/program5.hex", DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.BOOT))
        val main = DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.MAIN)
        assertTrue(main.contains("<sm101>main/program"), "应保留原厂字符串版")
        assertTrue(main.contains("<sm101>main/program6"), "应保留 STE48 双排白名单名")
        assertTrue(main.contains("<sm101>main/program5"), "应保留无后缀单排名")
        assertTrue(main.contains("<sm101>main/program6.hex"), "应包含 .hex 后缀变体")
        assertTrue(main.contains("<sm101>main/program.bin"), "应包含 .bin 后缀变体")
        val boot = DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.BOOT)
        assertTrue(boot.contains("<sm101>boot/program"))
        assertTrue(boot.contains("<sm101>boot/program6"))
        assertTrue(boot.contains("<sm101>boot/program6.hex"))
    }

    @Test
    fun `PORT 主动模式命令格式与原厂抓包一致`() {
        assertEquals("PORT 10,10,10,33,209,193", DigiFtpFlasher.portCommand("10.10.10.33", 53697))
        assertEquals("PORT 10,10,10,33,233,23", DigiFtpFlasher.portCommand("10.10.10.33", 59671))
    }

    @Test
    fun `字库设置位图使用 boot 白名单名而非 main 命名空间`() {
        assertEquals("sm101font.bin", DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.FONT))
        assertEquals("sm101const.txb", DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.SETTING))
        assertEquals("sm101bmap.bap", DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.BMAP))
        assertTrue(
            DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.FONT).contains("sm101font"),
            "应同时尝试无后缀白名单名",
        )
        assertTrue(
            DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.SETTING).contains("sm101const"),
        )
        assertTrue(
            DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.BMAP).contains("sm101bmap"),
        )
    }

    @Test
    fun `候选名带型号归一化且不含悬空点`() {
        val font = DigiFtpFlasher.candidateTargets("SM-101+", FirmwareFileKind.FONT, "STE47FONT_GB_V100.bin")
        assertTrue(font.all { it.startsWith("sm101font") })
        assertTrue(font.none { it.endsWith(".") })
        assertEquals(font.distinct(), font)
    }

    @Test
    fun `未知类型不产生目标路径`() {
        assertNull(DigiFtpFlasher.targetPath("SM101", FirmwareFileKind.UNKNOWN))
        assertTrue(DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.UNKNOWN).isEmpty())
    }

    @Test
    fun `PASV 227 端口解析`() {
        assertEquals(1322, DigiFtpFlasher.parsePassivePort("227 Entering Passive Mode (10,10,10,221,5,42)."))
        assertEquals(50000, DigiFtpFlasher.parsePassivePort("227 Entering Passive Mode (10,10,10,221,195,80)"))
        assertNull(DigiFtpFlasher.parsePassivePort("502 Command not implemented."))
        assertNull(DigiFtpFlasher.parsePassivePort("227 Entering Passive Mode (bad)"))
        assertNull(DigiFtpFlasher.parsePassivePort("227 (10,10,10,221,999,1)"))
    }

    @Test
    fun `凭据与原厂一致`() {
        assertEquals("ste", DigiFtpFlasher.USER)
        assertEquals("digiscale", DigiFtpFlasher.PASSWORD)
    }

    @Test
    fun `机型清单仍为原厂六个`() {
        assertEquals(listOf("SM100", "SM101", "SM120", "RM40", "RM50", "RM60"), DigiFirmwareSpec.MODELS)
    }

    @Test
    fun `hey 包被原生刷写拒绝并提示走原厂工具`() {
        val dir = kotlin.io.path.createTempDirectory("fw-hey").toFile()
        try {
            val hey = java.io.File(dir, "STE48_STD_Mv308(SM101+).hey").apply { writeBytes(ByteArray(64)) }
            val file = com.scaleplex.core.model.DigiFirmwareFile(
                path = hey.absolutePath,
                name = hey.name,
                kind = FirmwareFileKind.MAIN,
                model = "SM101",
                version = "3.08",
                size = hey.length(),
                valid = true,
            )
            val pkg = com.scaleplex.core.model.DigiFirmwarePackage(
                name = "hey-pkg",
                location = dir.absolutePath,
                model = "SM101",
                version = "3.08",
                files = listOf(file),
                complete = true,
            )
            // 不需要联网：守卫应在建连之前返回
            val r = DigiFtpFlasher.flash("127.0.0.1", "SM101", pkg)
            assertEquals(false, r.ok)
            assertEquals(0, r.written)
            assertTrue(r.error.contains(".hey"), "应说明 .hey 需原厂转换：${r.error}")
        } finally {
            dir.deleteRecursively()
        }
    }
}
