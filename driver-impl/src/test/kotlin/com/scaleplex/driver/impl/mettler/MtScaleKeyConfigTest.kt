package com.scaleplex.driver.impl.mettler

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `MTScaleKey.config` 的「无服务直连」修补。
 *
 * 2026-12-10 现场（192.168.0.66 RL00）：下发 PLU 与同步时间全部失败，
 * `TaskResult.xml` 返回 `ReturnCode=ServiceError / ErrorMessage=CheckServerInfo Error`。
 * 原因是 MTScaleKey 运行时把配置改写成 923 字节，`ServerUsed` 被挪到 `<LogSettings>`，
 * `<GeneralSettings>` 里丢了这一项 → MTScaleAPI 取默认值 true → 去连 localhost:9898。
 */
class MtScaleKeyConfigTest {

    /** 复刻现场那份被改写过的配置（923 字节，GeneralSettings 里没有 ServerUsed）。 */
    private val broken = """
        <Configuration>
          <MTScaleKey>
            <GeneralSettings>
              <BackupDir>Backup</BackupDir>
              <DeviceID>MTScaleKey</DeviceID>
            </GeneralSettings>
            <LogSettings>
              <LogServerPort>8005</LogServerPort>
              <ServerUsed>false</ServerUsed>
            </LogSettings>
          </MTScaleKey>
        </Configuration>
    """.trimIndent()

    private fun dirWith(config: String): File {
        val dir = Files.createTempDirectory("mtcfg").toFile()
        File(dir, "MTScaleKey.config").writeText(config, Charsets.ISO_8859_1)
        return dir
    }

    @Test
    fun `injects ServerUsed into GeneralSettings`() {
        val dir = dirWith(broken)
        assertTrue(MtScaleKeyBridge.ensureDirectMode(dir), "缺 ServerUsed 时必须修补")
        val text = File(dir, "MTScaleKey.config").readText(Charsets.ISO_8859_1)
        val general = Regex("<GeneralSettings>(.*?)</GeneralSettings>", RegexOption.DOT_MATCHES_ALL)
            .find(text)!!.groupValues[1]
        assertTrue(
            "<ServerUsed>false</ServerUsed>" in general,
            "GeneralSettings 必须带上 ServerUsed=false（MTScaleAPI 只认这一段）",
        )
        // 其它段不能被破坏
        assertTrue("LogServerPort" in text && "DeviceID" in text, "其它配置项要保留")
        dir.deleteRecursively()
    }

    @Test
    fun `does not touch a config already in direct mode`() {
        val good = broken.replace(
            "<DeviceID>MTScaleKey</DeviceID>",
            "<DeviceID>MTScaleKey</DeviceID>\n      <ServerUsed>false</ServerUsed>",
        )
        val dir = dirWith(good)
        assertFalse(MtScaleKeyBridge.ensureDirectMode(dir), "已是 false 时不该重写文件")
        assertEquals(good, File(dir, "MTScaleKey.config").readText(Charsets.ISO_8859_1))
        dir.deleteRecursively()
    }

    @Test
    fun `forces true back to false`() {
        val wrong = broken.replace(
            "<DeviceID>MTScaleKey</DeviceID>",
            "<DeviceID>MTScaleKey</DeviceID>\n      <ServerUsed>true</ServerUsed>",
        )
        val dir = dirWith(wrong)
        assertTrue(MtScaleKeyBridge.ensureDirectMode(dir))
        val text = File(dir, "MTScaleKey.config").readText(Charsets.ISO_8859_1)
        val general = Regex("<GeneralSettings>(.*?)</GeneralSettings>", RegexOption.DOT_MATCHES_ALL)
            .find(text)!!.groupValues[1]
        assertTrue("<ServerUsed>false</ServerUsed>" in general)
        assertFalse("<ServerUsed>true</ServerUsed>" in general)
        dir.deleteRecursively()
    }

    @Test
    fun `ignores files without GeneralSettings`() {
        val dir = dirWith("<Configuration><Other/></Configuration>")
        assertFalse(MtScaleKeyBridge.ensureDirectMode(dir))
        dir.deleteRecursively()
    }
}
