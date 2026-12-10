package com.scaleplex.driver.impl.mettler

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * bPlus 下位机固件刷写（ARTS / XML over TCP 3001）协议测试。
 *
 * 帧格式来自 2026-12-08 `192.168.0.233` 真机抓包（`bplus.pcap`）：
 * 一条 `SystemTransaction ActionCode="Write"` 里塞整片 `<Firmware>`（S-record 文本，CRLF→LF + XML 转义），
 * 秤回 `<Message><ARTSCommonHeader MessageType="Response"/></Message>`。
 */
class MettlerArtsFirmwareTest {

    private val motHead = "\$Firmware for LPSOne 30232593F, version \"AP1.3.2\"\n"

    private fun motText(records: Int = 3): String = buildString {
        append("\$Firmware for LPSOne 30232593F, version \"AP1.3.2 RB2.2.0\", approval \"TC839x_Rev0\"\n")
        append("\$(c) Copyright 2008-2016 Mettler-Toledo\n")
        repeat(records) { i -> append("S315%04X".format(i * 16)).append("0102030405060708\n") }
        append("S705800000007A\n")
    }

    @Test
    fun `recognizes bplus firmware by content not extension`() {
        val mot = motText().toByteArray(Charsets.ISO_8859_1)
        assertTrue(MettlerArtsFirmware.isFirmwareFile(mot), "S-record 文本应识别为 bPlus 固件")
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertTrue(
            MettlerArtsFirmware.isFirmwareFile(bom + motText().toByteArray(Charsets.ISO_8859_1)),
            "带 UTF-8 BOM 也要能识别",
        )
        // bCom/RL00 的二进制 .dat 不能被误判
        val binary = ByteArray(4096) { (it % 251).toByte() }
        assertFalse(MettlerArtsFirmware.isFirmwareFile(binary))
        assertFalse(MettlerArtsFirmware.isFirmwareFile(ByteArray(0)))
    }

    @Test
    fun `request wraps firmware in one write transaction and escapes xml`() {
        val req = MettlerArtsFirmware.buildRequest(motText())
        assertTrue(req.startsWith("<Message><ARTSCommonHeader MessageType=\"Request\"/>"))
        assertTrue(req.contains("<SystemTransaction ActionCode=\"Write\"><Firmware>"))
        assertTrue(req.endsWith("</Firmware></SystemTransaction></Message>"))
        assertTrue(req.contains("&quot;AP1.3.2 RB2.2.0&quot;"), "引号必须转义成 &quot;（抓包同款）")
        assertTrue(!req.contains("\r"), "换行统一成 LF，与抓包一致")
        // 转义不能破坏 S-record 行
        assertTrue(req.contains("S705800000007A"))
    }

    @Test
    fun `response success and rejection are told apart`() {
        assertTrue(
            MettlerArtsFirmware.isSuccessResponse(
                "<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>",
            ),
        )
        assertFalse(
            MettlerArtsFirmware.isSuccessResponse(
                "<Message><ARTSCommonHeader MessageType=\"Response\"><Response ResponseCode=\"Rejected\">" +
                    "<BusinessError><Code>1005</Code></BusinessError></Response></ARTSCommonHeader></Message>",
            ),
        )
        assertFalse(MettlerArtsFirmware.isSuccessResponse("<Message/>"), "没有 Response 头不能算成功")
    }

    /** 端到端：本地 mock 秤收完整条 XML 后回 Response，刷写应成功并回报字节数。 */
    @Test
    fun `flashes against mock arts server`() {
        val server = ServerSocket(0)
        server.soTimeout = 20_000
        val received = ByteArrayOutputStream()
        val worker = thread(isDaemon = true, name = "mock-bplus") {
            runCatching {
                val c: Socket = server.accept()
                c.soTimeout = 10_000
                val buf = ByteArray(8192)
                val input = c.getInputStream()
                while (!received.toString(Charsets.ISO_8859_1).contains("</Message>")) {
                    val n = input.read(buf)
                    if (n < 0) break
                    received.write(buf, 0, n)
                    if (received.size() > 0 && received.toString(Charsets.ISO_8859_1).contains("</Message>")) break
                }
                val ack = "<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>"
                c.getOutputStream().apply {
                    write(ack.toByteArray(Charsets.ISO_8859_1)); flush()
                }
                Thread.sleep(200)
                c.close()
            }
        }

        val dir = kotlin.io.path.createTempDirectory("bplus").toFile()
        val fw = File(dir, "CaesarAppR38173.mot").apply {
            writeText(motText().replace("\n", "\r\n"), Charsets.ISO_8859_1)
        }
        val r = MettlerArtsFirmware.flash(
            "127.0.0.1", fw, server.localPort,
            verifyVersion = false,
        )
        worker.join(5_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(r.ok, "mock 秤回 Response 后应成功：${r.error}")
        assertTrue(r.bytes > 0)
        val text = received.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("<Firmware>"), "必须把固件塞进 <Firmware>")
        assertTrue(text.contains("S705800000007A"), "S-record 结尾记录必须原样发出")
        assertTrue(!text.contains("\r"), "CRLF 必须归一成 LF")
    }

    /** 秤回 Rejected 时必须判失败并带出业务错误码。 */
    @Test
    fun `reports rejection code from scale`() {
        val server = ServerSocket(0)
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true) {
            runCatching {
                val c = server.accept()
                c.soTimeout = 10_000
                val acc = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                val input = c.getInputStream()
                while (!acc.toString(Charsets.ISO_8859_1).contains("</Message>")) {
                    val n = input.read(buf)
                    if (n < 0) break
                    acc.write(buf, 0, n)
                }
                val rej = "<Message><ARTSCommonHeader MessageType=\"Response\">" +
                    "<Response ResponseCode=\"Rejected\"><BusinessError><Code>1005</Code>" +
                    "</BusinessError></Response></ARTSCommonHeader></Message>"
                c.getOutputStream().apply { write(rej.toByteArray(Charsets.ISO_8859_1)); flush() }
                Thread.sleep(200)
                c.close()
            }
        }
        val dir = kotlin.io.path.createTempDirectory("bplus").toFile()
        val fw = File(dir, "fw.mot").apply { writeText(motText(), Charsets.ISO_8859_1) }
        val r = MettlerArtsFirmware.flash("127.0.0.1", fw, server.localPort, verifyVersion = false)
        worker.join(5_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertFalse(r.ok)
        assertTrue(r.error.contains("1005"), "应把业务错误码带给界面：${r.error}")
    }

    @Test
    fun `rejects non firmware file early`() {
        val dir = kotlin.io.path.createTempDirectory("bplus").toFile()
        val bad = File(dir, "x.dat").apply { writeBytes(ByteArray(2048) { 0x7F }) }
        val r = MettlerArtsFirmware.flash("127.0.0.1", bad, 1, verifyVersion = false)
        dir.deleteRecursively()
        assertFalse(r.ok)
        assertTrue(r.error.contains("不是 bPlus 固件"), r.error)
    }
    /** 造一个原厂整包：Firmware/CaesarAppR38173.mot + 别的配置项。 */
    private fun vendorZip(mot: String = motText()): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry(".Config/ImageVersion"))
            zos.write("bPlus_CN_SEG_190218".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("Firmware/CaesarAppR38173.mot"))
            zos.write(mot.replace("\n", "\r\n").toByteArray(Charsets.ISO_8859_1))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("C/CONFIG/DEFAULT.INI"))
            zos.write(";file: CONFIG/Default.ini\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("C/CONFIG/OPTIONS.INI"))
            zos.write(";file: CONFIG/Options.ini\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("C/CONFIG/COUNTRY/CN.INI"))
            zos.write("[Language]\r\nLanguageCN=Chinese\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("C/CONFIG/COUNTRY/BR.INI"))
            zos.write("[Language]\r\n".toByteArray())
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    /** 原厂工具直接选 zip：自动取 `Firmware/` 下 `.mot`，并按原厂顺序写配置与镜像版本。 */
    @Test
    fun `flashes whole vendor zip like the factory tool`() {
        val zip = vendorZip()
        assertTrue(MettlerArtsFirmware.looksLikeFirmware(zip), "原厂 zip 整包应被识别为 bPlus 固件")

        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = ServerSocket(0)
        server.soTimeout = 20_000
        val worker = thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val c = try { server.accept() } catch (_: Exception) { break }
                    c.soTimeout = 10_000
                    val acc = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    val input = c.getInputStream()
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        acc.write(buf, 0, n)
                        if (acc.toString(Charsets.ISO_8859_1).contains("</Message>")) break
                    }
                    val req = acc.toString(Charsets.ISO_8859_1)
                    requests += req
                    val resp = if (req.contains("ModuleInformation")) {
                        "<Message><ARTSCommonHeader MessageType=\"Response\"/><SystemTransaction>" +
                            "<ModuleInformation Type=\"LPSOne\" SoftwareVersion=\"30232593F| AP1.3.2\">" +
                            "DeviceType = bPlus\nCountryCode = CN\n</ModuleInformation>" +
                            "</SystemTransaction></Message>"
                    } else {
                        "<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>"
                    }
                    c.getOutputStream().apply { write(resp.toByteArray()); flush() }
                    Thread.sleep(30)
                    c.close()
                }
            }
        }
        val dir = kotlin.io.path.createTempDirectory("bplus").toFile()
        val f = File(dir, "bplus通用1.3.zip").apply { writeBytes(zip) }
        val r = MettlerArtsFirmware.flash("127.0.0.1", f, server.localPort, verifyVersion = false)
        worker.join(5_000)
        runCatching { server.close() }
        dir.deleteRecursively()

        assertTrue(r.ok, "zip 整包应能整包刷：${r.error}")
        assertEquals("bPlus_CN_SEG_190218", r.imageVersion)

        // 原厂顺序：DEFAULT.INI → OPTIONS.INI → 固件 → COUNTRY/CN.INI → ImageVersion
        val order = requests.map {
            when {
                it.contains("Name=\"C:/CONFIG/DEFAULT.INI\"") -> "DEFAULT"
                it.contains("Name=\"C:/CONFIG/OPTIONS.INI\"") -> "OPTIONS"
                it.contains("<Firmware>") -> "FIRMWARE"
                it.contains("Name=\"C:/CONFIG/COUNTRY/CN.INI\"") -> "CN"
                it.contains("Platform.ImageVersion") && it.contains("ActionCode=\"Update\"") -> "IMAGE"
                else -> "OTHER"
            }
        }.filter { it != "OTHER" }
        assertEquals(listOf("DEFAULT", "OPTIONS", "FIRMWARE", "CN", "IMAGE"), order, "写事务顺序应与原厂一致")

        // 固件仍是 zip 里 .mot 的内容；配置文件用 base64 原样发
        val fwReq = requests.first { it.contains("<Firmware>") }
        assertTrue(fwReq.contains("S705800000007A"))
        assertTrue(!fwReq.contains("ImageVersion"))
        val iniReq = requests.first { it.contains("C:/CONFIG/DEFAULT.INI") }
        val b64 = Regex("Name=\"C:/CONFIG/DEFAULT.INI\">([^<]+)</File>").find(iniReq)!!.groupValues[1]
        val expectedIni = ";file: CONFIG/Default.ini" + 13.toChar() + 10.toChar()
        assertEquals(expectedIni, String(java.util.Base64.getDecoder().decode(b64)))
    }

    @Test
    fun `zip without firmware mot is rejected`() {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("C/CONFIG/DEFAULT.INI"))
            zos.write("x".toByteArray()); zos.closeEntry()
        }
        assertFalse(MettlerArtsFirmware.looksLikeFirmware(out.toByteArray()))
        val dir = kotlin.io.path.createTempDirectory("bplus").toFile()
        val f = File(dir, "bad.zip").apply { writeBytes(out.toByteArray()) }
        val r = MettlerArtsFirmware.flash("127.0.0.1", f, 1, verifyVersion = false)
        dir.deleteRecursively()
        assertFalse(r.ok)
        assertTrue(r.error.contains("Firmware"), r.error)
    }
}
