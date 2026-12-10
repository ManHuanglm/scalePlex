package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareFileKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 固件族（主板）识别与 110 系列机型互认。
 *
 * 真机结论（用户 2026-12-02 确认）：原厂 110 秤有两种主板，
 * STE47 = 单排显示（包名带 `(SM101)`），STE48 = 双排显示（包名带 `(SM101+)`）。
 * 刷错族的表现是「秤显示 SCALE UPDATE OK，但重启后版本不变」。
 */
class DigiFirmwareFamilyTest {

    @Test
    fun `从包名识别两种主板族`() {
        assertEquals("STE47", DigiFirmwareSpec.familyOf("STE47package_CN_v308b01_ftp"))
        assertEquals("STE48", DigiFirmwareSpec.familyOf("STE48package_STD_v308_ftp(SM101+)"))
        assertEquals("STE47", DigiFirmwareSpec.familyOf("寺冈110P英文版STE47package_STD_v109_ftp(SM101)"))
        assertEquals("STE16", DigiFirmwareSpec.familyOf("STE16package_STD_v271_ftp(SM100_SM110_SM80CS)"))
        assertEquals("", DigiFirmwareSpec.familyOf("SM120 package"))
    }

    @Test
    fun `族文案带单排双排`() {
        assertTrue(DigiFirmwareSpec.familyLabel("STE47").contains("单排"))
        assertTrue(DigiFirmwareSpec.familyLabel("STE48").contains("双排"))
    }

    @Test
    fun `包名没有族时回落到文件名`() {
        val f = DigiFirmwareFile(
            path = "x", name = "STE48_STD_Mv308(SM101+).hey", kind = FirmwareFileKind.MAIN,
            model = "SM101", version = "3.08", size = 1, valid = true,
        )
        val pkg = DigiFirmwarePackage(
            name = "upgrade-folder", location = "x", model = "SM101", version = "3.08",
            files = listOf(f), complete = true,
        )
        assertEquals("STE48", pkg.family)
    }

    @Test
    fun `110 系列机型与 SM101 族包互认`() {
        val hey = DigiFirmwareFile(
            path = "x", name = "STE47_STD_Mv301(SM101).hey", kind = FirmwareFileKind.MAIN,
            model = "SM101", version = "3.01", size = 1, valid = true,
        )
        val pkg = DigiFirmwarePackage(
            name = "STE47package_STD_v301_ftp(SM101)", location = "x", model = "SM101",
            version = "3.01", files = listOf(hey), complete = true,
        )
        assertTrue(pkg.matchesModel("SM-110N"), "110 系列应能用 SM101 族的包")
        assertTrue(pkg.matchesModel("SM110"))
        assertFalse(pkg.matchesModel("SM120"), "不同机型不应互相匹配")
    }
}
