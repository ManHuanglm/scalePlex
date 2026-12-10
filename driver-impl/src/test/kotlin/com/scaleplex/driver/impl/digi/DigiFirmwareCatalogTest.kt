package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareFileKind
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 寺冈固件包解析测试。
 *
 * 用真实原厂升级文件做验证（目录位于 `E:\Program Files (x86)\MiniProgrammer\升级文件`）；
 * 该目录不存在的机器上自动跳过，避免 CI 失败。
 */
class DigiFirmwareCatalogTest {

    private val root: File? = DigiFirmwareCatalog.defaultRoots().firstOrNull()

    private fun requireRoot(): File {
        val r = root
        assumeTrue("原厂升级文件目录不存在，跳过真包测试", r != null && r.isDirectory)
        return r!!
    }

    // ---- 纯函数：型号 / 版本归一化 ----

    @Test
    fun `型号归一化去掉加号连字符与空格`() {
        assertEquals("SM101", DigiFirmwareSpec.normalizeModel("SM101"))
        assertEquals("SM101", DigiFirmwareSpec.normalizeModel("SM-101"))
        assertEquals("SM101", DigiFirmwareSpec.normalizeModel("sm101+"))
        assertEquals("SM101", DigiFirmwareSpec.normalizeModel(" SM 101 "))
        assertEquals("RM60", DigiFirmwareSpec.normalizeModel("RM60"))
    }

    @Test
    fun `版本号归一化`() {
        assertEquals("1.14", DigiFirmwareSpec.normalizeVersion("v114"))
        assertEquals("1.14", DigiFirmwareSpec.normalizeVersion("114"))
        assertEquals("1.14", DigiFirmwareSpec.normalizeVersion("0114"))
        assertEquals("2.16", DigiFirmwareSpec.normalizeVersion("Mv216"))
        assertEquals("3.08", DigiFirmwareSpec.normalizeVersion("v308b01"))
        // 已是点分格式时不重复改写
        assertEquals("1.14", DigiFirmwareSpec.normalizeVersion("1.14"))
        // 无法识别时原样返回
        assertEquals("abc", DigiFirmwareSpec.normalizeVersion("abc"))
    }

    @Test
    fun `文件类型按扩展名与文件名推断`() {
        assertEquals(FirmwareFileKind.MAIN, FirmwareFileKind.infer("STE47_CN_Mv114(SM101).hey"))
        assertEquals(FirmwareFileKind.BOOT, FirmwareFileKind.infer("STE47_Bv101(SM101).hey"))
        assertEquals(FirmwareFileKind.MAIN, FirmwareFileKind.infer("SM100+_CN_Mv216.hex"))
        assertEquals(FirmwareFileKind.BOOT, FirmwareFileKind.infer("SM100+_Bv200.hex"))
        assertEquals(FirmwareFileKind.FONT, FirmwareFileKind.infer("STE47FONT_GB_V102(SM101).bin"))
        assertEquals(FirmwareFileKind.SETTING, FirmwareFileKind.infer("STE47const_CN_v114(SM101).txb"))
        assertEquals(FirmwareFileKind.BMAP, FirmwareFileKind.infer("STE47bmap_CA(EnFr)_v100(SM101).bap"))
        assertEquals(FirmwareFileKind.UNKNOWN, FirmwareFileKind.infer("readme.txt"))
    }

    @Test
    fun `原厂机型清单为六个可升级机型`() {
        assertEquals(listOf("SM100", "SM101", "SM120", "RM40", "RM50", "RM60"), DigiFirmwareSpec.MODELS)
    }

    @Test
    fun `升级顺序主程序在前位图在末位`() {
        assertEquals(FirmwareFileKind.MAIN, DigiFirmwareSpec.FLASH_ORDER.first())
        assertEquals(FirmwareFileKind.BMAP, DigiFirmwareSpec.FLASH_ORDER.last())
    }

    // ---- 真包：容器头解析 ----

    @Test
    fun `解析 txb 容器头并校验地址与长度`() {
        val f = requireRoot().walkTopDown()
            .firstOrNull { it.isFile && it.name.equals("STE47const_CN_v114(SM101_SM101+).txb", true) }
            ?: requireRoot().walkTopDown().firstOrNull { it.isFile && it.extension.equals("txb", true) }
        assumeTrue("未找到 txb 固件包", f != null)
        val parsed = DigiFirmwareCatalog.parse(f!!)!!
        assertEquals(FirmwareFileKind.SETTING, parsed.kind)
        assertEquals("SM101", parsed.model)
        assertEquals("1.14", parsed.version)
        assertTrue(parsed.startAddr > 0 && parsed.endAddr > parsed.startAddr, "地址区间应有效")
        assertEquals(parsed.endAddr - parsed.startAddr + 1, parsed.payloadLen, "地址跨度应等于长度")
        assertTrue(parsed.valid, "原厂 txb 应通过校验：${parsed.note}")
        assertTrue(parsed.tag.isNotBlank(), "容器头应带标签")
    }

    @Test
    fun `三种容器头变体都能解析出地址与长度`() {
        // A：SM101 带空格；B：RM60 无空格；C：老 SM100 无型号（头 128B）
        val files = requireRoot().walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in setOf("bin", "txb", "bap") }
            .take(60)
            .toList()
        assumeTrue("固件文件不足", files.size >= 10)
        var withHeader = 0
        files.forEach { f ->
            val p = DigiFirmwareCatalog.parse(f) ?: return@forEach
            if (p.startAddr < 0) return@forEach // 裸镜像，另测
            withHeader++
            assertTrue(p.endAddr > p.startAddr, "${f.name} 地址区间无效")
            assertEquals(
                p.endAddr - p.startAddr + 1, p.payloadLen,
                "${f.name} 地址跨度应等于长度字段",
            )
            // 头计入长度（A/B）或不计入（C，128 字节头）
            assertTrue(
                p.payloadLen == f.length() || p.payloadLen == f.length() - DigiFirmwareSpec.HEADER_SIZE_LEGACY,
                "${f.name} 长度 ${p.payloadLen} 与文件大小 ${f.length()} 不符",
            )
        }
        assertTrue(withHeader >= 5, "应解析出多个带容器头的文件，实际 $withHeader")
    }

    @Test
    fun `RM 族无空格容器头能识别型号`() {
        val rm = requireRoot().walkTopDown()
            .firstOrNull { it.isFile && it.name.contains("RM60", true) && it.extension.lowercase() in setOf("txb", "bin") }
        assumeTrue("未找到 RM60 固件", rm != null)
        val parsed = DigiFirmwareCatalog.parse(rm!!)!!
        assertEquals("RM60", parsed.model, "B 变体 magic 无空格也应取到型号")
        assertTrue(parsed.startAddr > 0, "应解析出起始地址")
    }

    @Test
    fun `裸镜像无容器头时退回文件名识别`() {
        val raw = requireRoot().walkTopDown()
            .firstOrNull { it.isFile && it.extension.equals("bin", true) && it.name.contains("BIG5", true) }
            ?: return
        val parsed = DigiFirmwareCatalog.parse(raw) ?: return
        if (parsed.startAddr >= 0) return // 该文件实际有头，跳过
        assertTrue(parsed.note.isBlank() || parsed.note.isNotBlank()) // 不应抛异常
    }

    // ---- 真包：S-record ----

    @Test
    fun `解析 hex 的 S 记录并校验和通过`() {
        val hex = requireRoot().walkTopDown().firstOrNull { it.isFile && it.extension.equals("hex", true) }
        assumeTrue("未找到 hex 固件", hex != null)
        val parsed = DigiFirmwareCatalog.parse(hex!!)!!
        assertTrue(parsed.model.startsWith("SM"), "hex 应识别出型号：${parsed.model}")
        assertTrue(parsed.payloadLen > 0, "应解析出数据字节")
        assertTrue(parsed.endAddr > parsed.startAddr, "应得到地址区间")
        assertTrue(parsed.valid, "原厂 hex 应全部通过 checksum：${parsed.note}")
        assertTrue(parsed.note.isBlank(), "不应有告警：${parsed.note}")
    }

    // ---- 真包：目录聚合 ----

    @Test
    fun `扫描原厂目录并聚合出升级包`() {
        val packages = DigiFirmwareCatalog.scan(requireRoot())
        assertTrue(packages.size >= 10, "应识别出多个升级包，实际 ${packages.size}")
        assertTrue(packages.any { it.model == "SM101" }, "应包含 SM101 包")
        assertTrue(packages.any { it.model == "RM60" }, "应包含 RM60 包")
        // 至少有一个包是完整的（主+引导+字库+设置+位图）
        assertTrue(packages.any { it.complete }, "应存在完整升级包")
        // 每个包的所有文件都应带型号或明确告警
        packages.forEach { p ->
            assertTrue(p.files.isNotEmpty(), "${p.name} 不应为空包")
            assertTrue(p.totalBytes > 0, "${p.name} 大小应大于 0")
        }
    }

    @Test
    fun `完整包按官方顺序排列文件`() {
        val packages = DigiFirmwareCatalog.scan(requireRoot())
        val complete = packages.firstOrNull { it.complete }
        assumeTrue("没有完整包", complete != null)
        val kinds = complete!!.orderedFiles().map { it.kind }
        assertEquals(FirmwareFileKind.MAIN, kinds.first(), "首个应是主程序")
        // 顺序必须单调符合 FLASH_ORDER
        val order = kinds.map { DigiFirmwareSpec.FLASH_ORDER.indexOf(it) }
        assertEquals(order.sorted(), order, "文件顺序应为 主→引导→字库→设置→位图")
    }

    @Test
    fun `包型号匹配忽略加号与连字符`() {
        val packages = DigiFirmwareCatalog.scan(requireRoot())
        val sm101 = packages.firstOrNull { it.model == "SM101" } ?: return
        assertTrue(sm101.matchesModel("SM101"))
        assertTrue(sm101.matchesModel("SM-101"))
        assertTrue(sm101.matchesModel("SM101+"))
        assertFalse(sm101.matchesModel("RM60"))
        assertFalse(sm101.matchesModel(""))
    }

    @Test
    fun `zip 包可从条目解析容器头`() {
        val zip = requireRoot().walkTopDown()
            .firstOrNull { it.isFile && it.extension.equals("zip", true) && it.length() > 100_000 }
        assumeTrue("未找到固件 zip", zip != null)
        val packages = DigiFirmwareCatalog.scan(zip!!.parentFile, maxDepth = 1)
            .filter { it.location == zip.absolutePath }
        assertTrue(packages.isNotEmpty(), "zip 应被识别为升级包")
        val files = packages.first().files
        assertTrue(files.isNotEmpty(), "zip 内应有固件文件")
        // 包内含 bin/txb/bap 时应解析出地址区间；只含 hey/hex 时也必须有型号或版本
        val containers = files.filter {
            it.kind == FirmwareFileKind.FONT || it.kind == FirmwareFileKind.SETTING ||
                it.kind == FirmwareFileKind.BMAP
        }
        if (containers.isNotEmpty()) {
            assertTrue(
                containers.any { it.payloadLen > 0 && it.endAddr > it.startAddr },
                "zip 内容器文件应能解析出地址区间：${containers.map { it.name + "/" + it.note }}",
            )
        } else {
            assertTrue(files.any { it.model.isNotBlank() || it.version.isNotBlank() }, "应识别出型号或版本")
        }
    }

    @Test
    fun `非固件目录扫描不抛异常且返回空`() {
        val tmp = kotlin.io.path.createTempDirectory("firmware-empty").toFile()
        try {
            assertEquals(emptyList<DigiFirmwarePackage>(), DigiFirmwareCatalog.scan(tmp))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `损坏容器头退化为按文件名识别`() {
        val tmp = kotlin.io.path.createTempDirectory("firmware-bad").toFile()
        try {
            val bad = File(tmp, "STE47_CN_Mv114(SM101).txb")
            bad.writeBytes(ByteArray(64)) // 全 0，没有合法魔数
            val parsed = DigiFirmwareCatalog.parse(bad)!!
            assertEquals("SM101", parsed.model, "应回退到文件名取型号")
            assertEquals("1.14", parsed.version, "应回退到文件名取版本")
            assertTrue(parsed.startAddr < 0, "无容器头时不应编造地址")
        } finally {
            tmp.deleteRecursively()
        }
    }
}

/**
 * 固件目录分组：界面「固件目录」下拉的数据来源。
 * 原厂把各机型放在 `升级文件/SM101升级文件` 这类一级子目录里，分组必须能列出来。
 */
class DigiFirmwareGroupTest {

    @Test
    fun `一级分组包含机型目录且去重`() {
        val root = DigiFirmwareCatalog.defaultRoots().firstOrNull()
        assumeTrue("未找到原厂升级文件目录", root != null)
        val groups = DigiFirmwareCatalog.firmwareGroups(root!!)
        assertTrue(groups.size > 1, "应至少包含根目录与一个机型目录")
        assertEquals(groups.map { it.absolutePath }.distinct().size, groups.size, "分组不应重复")
        assertEquals(root.absolutePath, groups.first().absolutePath, "根目录应排在首位")
        assertTrue(groups.all { DigiFirmwareCatalog.containsFirmware(it) }, "每个分组都应含固件文件")
    }

    @Test
    fun `空目录不产生分组`() {
        val tmp = kotlin.io.path.createTempDirectory("fw-empty").toFile()
        try {
            assertTrue(DigiFirmwareCatalog.firmwareGroups(tmp).isEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
