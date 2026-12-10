package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiHeyCodec
import com.scaleplex.core.model.FirmwareFileKind
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * SM100 / SM100+ 适配测试：明文 `.hex` 主程序、S0 槽号推导、目标名生成、
 * 以及 **640K 主程序镜像**（2026-12-03 真机 dump 逐字节确认）。
 *
 * 原厂 S0 输出名形如 `SM100_3_Mv216.out`，其中 `3` 就是 FTP 目标
 * `<sm100>main/program3.hex` 里的数字；SM100+ 双排用 2/4，SM101 STE47 用 5。
 */
class DigiFtpFlasherSm100Test {

    /** 构造一条合法 S-record 行（自动补校验和）。 */
    private fun srec(type: Int, addr: ByteArray = byteArrayOf(), data: ByteArray = byteArrayOf()): String {
        val body = mutableListOf<Int>()
        body += (addr.size + data.size + 1) and 0xFF
        addr.forEach { body += it.toInt() and 0xFF }
        data.forEach { body += it.toInt() and 0xFF }
        body += (0xFF - (body.sum() and 0xFF)) and 0xFF
        return "S$type" + body.joinToString("") { "%02X".format(it) }
    }

    /** 模拟 SM100 单排主程序 `.hex`：S0 头 + S2 数据（地址 0x010000）+ S8 结束。 */
    private fun sm100Hex(header: String = "output\\final\\SM100_3_Mv216.out"): ByteArray {
        val text = listOf(
            srec(0, data = header.toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(1, 0, 0), byteArrayOf(0x81.toByte(), 0x07, 0x24, 0x5F)),
            srec(2, byteArrayOf(1, 0, 0x10), byteArrayOf(1, 2, 3, 4)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n")
        return text.toByteArray(Charsets.ISO_8859_1)
    }

    private fun meta(file: File, kind: FirmwareFileKind) = DigiFirmwareFile(
        path = file.absolutePath, name = file.name, kind = kind, model = "SM100",
        version = "2.16", size = file.length(), valid = true,
    )

    private fun pkg(vararg files: DigiFirmwareFile) = DigiFirmwarePackage(
        name = "SM100package_CN_v216_ftp", location = files.first().path,
        model = "SM100", version = "2.16", files = files.toList(), complete = true,
    )

    @Test
    fun plainHexIsValidatedAndConvertedTo1024K() {
        val bytes = sm100Hex()
        val text = String(bytes, Charsets.ISO_8859_1)
        val decoded = DigiHeyCodec.decodeText(text)
        assertTrue(decoded.ok, decoded.reason)
        assertTrue(decoded.header.contains("SM100_3_Mv216.out"), decoded.header)
        assertEquals(0x10000L, decoded.startAddr)
        assertEquals(8L, decoded.payloadLen)

        val img = DigiHeyCodec.hexToFastFormatImage(bytes)
        assertNotNull(img)
        assertEquals(DigiHeyCodec.IMAGE_SIZE, img.size)
        assertEquals(0x81.toByte(), img[0x10000])
        assertEquals(0x5F.toByte(), img[0x10003])
        assertEquals(4.toByte(), img[0x10013])
        assertEquals(0xFF.toByte(), img[0])
        assertEquals(0xFF.toByte(), img[img.size - 1])
    }

    /**
     * SM100 主程序 640K 镜像：S-record 地址 `0x10000` 起，减基址后映射到 offset 0。
     * 2026-12-03 与原厂工具内存 dump 的 `imgdump_*_659456.bin`（`0x20..0xA0020`）
     * 比对 655360/655360 逐字节一致，故 `DigiFtpFlasher` 已按此放开内置刷写。
     */
    @Test
    fun sm100MainImageIs640KWithBaseOffset() {
        val bytes = sm100Hex()
        val img = DigiHeyCodec.hexToSm100Image(bytes)
        assertNotNull(img)
        assertEquals(DigiHeyCodec.SM100_IMAGE_SIZE, img.size)
        assertEquals(0xA0000, img.size)
        // 地址 0x010000 → 镜像 offset 0
        assertEquals(0x81.toByte(), img[0])
        assertEquals(0x07.toByte(), img[1])
        assertEquals(0x5F.toByte(), img[3])
        // 地址 0x010010 → 镜像 offset 0x10
        assertEquals(1.toByte(), img[0x10])
        assertEquals(4.toByte(), img[0x13])
        // 未覆盖区域仍是擦除态 0xFF
        assertEquals(0xFF.toByte(), img[4])
        assertEquals(0xFF.toByte(), img[img.size - 1])

        // 1MB 镜像切前 640K 与 640K 镜像不同（前者含 64K 全 FF 前缀），
        // 这也是当初必须做基址平移、不能沿用 1024K 的原因。
        val full = DigiHeyCodec.hexToFastFormatImage(bytes)
        assertNotNull(full)
        assertFalse(full.copyOf(0xA0000).contentEquals(img))
    }

    /** 地址低于基址 / 越过 640K 都必须拒绝，避免把越界数据写进秤。 */
    @Test
    fun sm100ImageRejectsOutOfRangeAddresses() {
        val tooHigh = listOf(
            srec(0, data = "SM100_3_Mv216.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0x0B, 0, 0), byteArrayOf(1, 2, 3, 4)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(null, DigiHeyCodec.hexToSm100Image(tooHigh))

        val belowBase = listOf(
            srec(0, data = "SM100_3_Mv216.out".toByteArray(Charsets.ISO_8859_1)),
            srec(2, byteArrayOf(0, 0, 0), byteArrayOf(1, 2, 3, 4)),
            srec(8, byteArrayOf(0, 0, 0)),
        ).joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(null, DigiHeyCodec.hexToSm100Image(belowBase))
    }

    @Test
    fun programSlotComesFromS0Header() {
        assertEquals(3, DigiHeyCodec.programSlot("output\\final\\SM100_3_Mv216.out"))
        assertEquals(1, DigiHeyCodec.programSlot("SM100_1_Bv200.out"))
        assertEquals(4, DigiHeyCodec.programSlot("SM100_4_Mv265.out"))
        assertEquals(5, DigiHeyCodec.programSlot("output\\final\\SM101_5_Mv308.out"))
        assertEquals(null, DigiHeyCodec.programSlot("no-slot-here.out"))
        assertEquals(3, DigiHeyCodec.slotOf(sm100Hex()))
    }

    @Test
    fun sm100TargetsUseExactSlot() {
        assertEquals(
            "<sm100>main/program3.hex",
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.MAIN, "SM100_CN_Mv216.hex", 3).first(),
        )
        assertEquals(
            "<sm100>boot/program1.hex",
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.BOOT, "SM100_Bv200.hex", 1).first(),
        )
        assertEquals(
            "<sm100>main/program4.hex",
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.MAIN, "SM100+_CN_Mv265.hex", 4).first(),
        )
        // 没传槽号时也要给 SM100 的默认槽（3/4），不能退回 SM101 的 5/6
        val defaults = DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.MAIN)
        assertEquals("<sm100>main/program3.hex", defaults.first())
        assertTrue(defaults.contains("<sm100>main/program4.hex"))
        assertFalse(defaults.contains("<sm100>main/program5.hex"))
        assertEquals(
            "<sm101>main/program5.hex",
            DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.MAIN, slot = 5).first(),
        )
    }

    @Test
    fun portCommandPortStaysWithinScaleSafeRange() {
        // 2026-12-09 真机：p1=251（端口 ≥ 64256）时秤收下 PORT 后连 STOR 都不 ACK，
        // 必须断电恢复；历史成功案例的 p1 全部 ≤ 249（原厂 63740 = 249,60）。
        assertEquals(63999, DigiFtpFlasher.MAX_PORT_COMMAND_PORT)
        assertEquals(249, DigiFtpFlasher.MAX_PORT_COMMAND_PORT / 256, "p1 上限是 249")
        assertTrue(DigiFtpFlasher.MAX_PORT_COMMAND_PORT < 250 * 256, "p1 不能到 250")
        // 原厂 pcap 的 PORT 63740 = (248, 252)，是这个格式的参照样本
        assertEquals(
            "PORT 10,10,10,33,248,252",
            DigiFtpFlasher.portCommand("10.10.10.33", 63740),
        )
    }

    private fun putLe32(buf: ByteArray, off: Int, v: Long) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v shr 8) and 0xFF).toByte()
        buf[off + 2] = ((v shr 16) and 0xFF).toByte()
        buf[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    /** 构造 SM100 带 128 字节地址头的文件（字库/设置的统一格式）。 */
    private fun addrHeaderFile(dir: File, name: String, dataStart: Long, payload: ByteArray): File {
        val f = File(dir, name)
        f.outputStream().use { out ->
            val head = ByteArray(128)
            "STARTADDRESSENDADDRESSFILELENGTH".toByteArray(Charsets.ISO_8859_1).copyInto(head, 0)
            putLe32(head, 0x20, dataStart)
            putLe32(head, 0x24, dataStart + payload.size - 1)
            putLe32(head, 0x28, payload.size.toLong())
            out.write(head)
            out.write(payload)
        }
        return f
    }

    /**
     * SM100 数据文件带 128 字节地址头：必须识别出起始地址与数据长度，
     * 发送时跳过头部。2026-12-04 原厂 TCP 序列号实测：字库文件 1,310,848 B，
     * 实际只传 1,310,720 B（=0x140000），差的正是这 128 字节。
     */
    @Test
    fun readsAddrHeaderAndKnowsPayloadLength() {
        val dir = Files.createTempDirectory("digi-hdr").toFile()
        try {
            val payload = ByteArray(0x400) { (it % 251).toByte() }
            val font = addrHeaderFile(dir, "SM100FONT_GB_V201.bin", 0x0B0000, payload)
            val hdr = DigiFtpFlasher.readAddrHeader(font)
            assertNotNull(hdr, "应识别出地址头")
            assertEquals(0x0B0000L, hdr.first)
            assertEquals(payload.size.toLong(), hdr.second)
            assertEquals(128L + payload.size, font.length(), "0x80 + LEN 应等于文件大小")

            // 无头文件（纯数据）必须返回 null，走原样发送
            val plain = File(dir, "STE48_STD_FLASHv300.bin")
            plain.writeBytes(ByteArray(512) { 0x80.toByte() })
            assertEquals(null, DigiFtpFlasher.readAddrHeader(plain))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sm100FontAndConstCandidatesIncludeLanguageTag() {
        // 原厂实名带 Flash 基址段（pcap: `STOR sm100font_0B0000.bin`）必须排首位
        assertEquals(
            "sm100font_0B0000.bin",
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.FONT, "SM100FONT_GB_V201.bin")
                .first(),
        )
        assertTrue(
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.FONT, "SM100FONT_GB_V201.bin")
                .contains("sm100font_GB.bin"),
        )
        // SM101 没有带地址段的实名，不能引入
        assertFalse(
            DigiFtpFlasher.candidateTargets("SM101", FirmwareFileKind.FONT, "STE47FONT_GB_V100.bin")
                .any { it.contains("_0B0000") },
        )
        assertTrue(
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.SETTING, "SM100const_CN_v216.txb")
                .contains("sm100const_CN.txb"),
        )
        assertEquals(
            "sm100bmap.bap",
            DigiFtpFlasher.candidateTargets("SM100", FirmwareFileKind.BMAP).first(),
        )
    }

    @Test
    fun hexPackageIsNotFilteredOutAndRequiresExplicitConversion() {
        val dir = Files.createTempDirectory("digi-sm100").toFile()
        try {
            val hex = File(dir, "SM100_CN_Mv216.hex").apply { writeBytes(sm100Hex()) }
            val f = meta(hex, FirmwareFileKind.MAIN)
            val p = pkg(f)

            // 旧逻辑把 .hex 全部过滤掉 → 「包内没有可下传的文件」；现在应进入转换守卫。
            val denied = DigiFtpFlasher.flash("127.0.0.1", "SM100", p)
            assertFalse(denied.ok)
            assertTrue(denied.error.contains("S-record 主程序"), denied.error)

            // 640K 镜像已真机 dump 逐字节确认 → 640K 守卫已移除。
            // 端到端「实际发送 640K 字节」由 DigiFtpFlasherIntegrationTest 覆盖，
            // 这里只验证转换门槛已解除、镜像可生成（不再做无谓的网络连接）。
            val img = DigiHeyCodec.hexToSm100Image(hex.readBytes())
            assertNotNull(img)
            assertEquals(DigiHeyCodec.SM100_IMAGE_SIZE, img.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
