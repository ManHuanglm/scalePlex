package com.scaleplex.driver.impl.digi

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 升级模式发现测试。
 *
 * 真机相关用例在「本机不在 10.10.10.x 或现场没有升级模式秤」时自动跳过，
 * 纯逻辑用例（OUI 识别、格式化）在任何环境都会执行。
 */
class DigiUpgradeDiscoveryTest {

    @Test
    fun `升级模式指纹端口覆盖 SM101 与 SM100`() {
        assertEquals(listOf(1321, 1021), DigiUpgradeDiscovery.FINGERPRINT_PORTS)
        assertEquals(1321, DigiFtpFlasher.PORT)
        assertEquals(1021, DigiFtpFlasher.SM100_PORT)
        // SM100 与 SM101 是两套 bootloader，端口不同（2026-12-03 真机确认）
        assertEquals(1021, DigiFtpFlasher.portFor("SM100"))
        assertEquals(1021, DigiFtpFlasher.portFor("sm100+"))
        assertEquals(1321, DigiFtpFlasher.portFor("SM101"))
        assertEquals(1321, DigiFtpFlasher.portFor("SM120"))
        assertEquals("10.10.10.", DigiUpgradeDiscovery.SUBNET_PREFIX)
    }

    @Test
    fun `端口与问候语齐全才算确认`() {
        val sm101 = DigiUpgradeDiscovery.UpgradeHost(
            "10.10.10.221", listOf(1321), greeting = "220 Welcome to rm60 FTP server!", ftpPort = 1321,
        )
        val sm100 = DigiUpgradeDiscovery.UpgradeHost(
            "10.10.10.241", listOf(1021), greeting = "220 Service ready for new user.", ftpPort = 1021,
        )
        val partial = DigiUpgradeDiscovery.UpgradeHost("10.10.10.221", listOf(1321))
        assertTrue(sm101.confirmed)
        assertTrue(sm100.confirmed)
        assertTrue(!partial.confirmed)
    }

    @Test
    fun `OUI 能识别常见网卡厂商`() {
        assertEquals("村田/嵌入式网卡", DigiUpgradeDiscovery.ouiVendor("00-60-03-78-D1-4C"))
        assertEquals("Siemens", DigiUpgradeDiscovery.ouiVendor("00-1B-1B-AA-BB-CC"))
        assertEquals("", DigiUpgradeDiscovery.ouiVendor(""))
        assertEquals("", DigiUpgradeDiscovery.ouiVendor("AA-BB-CC-DD-EE-FF"))
    }

    @Test
    fun `描述文本包含 IP 与端口告警`() {
        val hosts = listOf(
            DigiUpgradeDiscovery.UpgradeHost(
                "10.10.10.221", listOf(1321), mac = "00-60-03-78-D1-4C",
                greeting = "220 Welcome to rm60 FTP server!", ftpPort = 1321,
            ),
            DigiUpgradeDiscovery.UpgradeHost("10.10.10.9", listOf(1321)),
        )
        val text = DigiUpgradeDiscovery.describe(hosts)
        assertTrue(text.contains("10.10.10.221"))
        assertTrue(text.contains("00-60-03-78-D1-4C"))
        assertTrue(text.contains("端口不全"), "端口不全的主机应被标注：$text")
    }

    @Test
    fun `本机网段判定与地址列表一致`() {
        val ips = DigiUpgradeDiscovery.localUpgradeIps()
        assertTrue(ips.all { it.startsWith(DigiUpgradeDiscovery.SUBNET_PREFIX) })
        assertEquals(ips.isNotEmpty(), DigiUpgradeDiscovery.localReady() || ips.none { ip ->
            val last = ip.removePrefix(DigiUpgradeDiscovery.SUBNET_PREFIX).toIntOrNull() ?: -1
            last in 1..240
        })
    }

    @Test
    fun `扫描能发现现场升级模式秤`() = runBlocking {
        assumeTrue("本机不在 10.10.10.x 网段，跳过真机发现", DigiUpgradeDiscovery.localUpgradeIps().isNotEmpty())
        val hosts = DigiUpgradeDiscovery.scan(timeoutMs = 500, concurrency = 64)
        // 现场没有升级模式秤时结果为空也合法，只有发现时校验指纹完整性
        hosts.forEach { h ->
            assertTrue(h.ip.startsWith("10.10.10."), "IP 应属于升级网段：${h.ip}")
            assertTrue(h.openPorts.isNotEmpty(), "发现的主机至少有一个开放端口")
            assertTrue(
                h.openPorts.all { it in DigiUpgradeDiscovery.FINGERPRINT_PORTS },
                "只应报告指纹端口：${h.openPorts}",
            )
        }
        println("upgrade-mode hosts = ${hosts.map { it.ip + "/" + it.openPorts + "/" + it.mac }}")
    }

    /**
     * 通用 IP 范围展开（多品牌连接能力）。
     *
     * 原厂托利多工具是「IP 起止 + 在线检测」，这里锁住解析边界：
     * 逆序 / 非法 / 超限都返回空，避免误输入导致长时间扫描。
     */
    @Test
    fun `IP 范围展开`() {
        assertEquals(
            listOf("10.10.10.1", "10.10.10.2", "10.10.10.3"),
            DigiUpgradeDiscovery.expandRange("10.10.10.1", "10.10.10.3"),
        )
        // 起止相同
        assertEquals(
            listOf("192.168.0.66"),
            DigiUpgradeDiscovery.expandRange("192.168.0.66", "192.168.0.66"),
        )
        // 只有起始
        assertEquals(
            listOf("192.168.0.66"),
            DigiUpgradeDiscovery.expandRange("192.168.0.66", ""),
        )
        // 跨网段
        assertEquals(
            listOf("10.0.0.254", "10.0.0.255", "10.0.1.0", "10.0.1.1"),
            DigiUpgradeDiscovery.expandRange("10.0.0.254", "10.0.1.1"),
        )
        // 逆序 / 非法 / 超限（>2048）一律拒绝
        assertEquals(emptyList(), DigiUpgradeDiscovery.expandRange("10.0.0.10", "10.0.0.1"))
        assertEquals(emptyList(), DigiUpgradeDiscovery.expandRange("bad", "10.0.0.1"))
        assertEquals(emptyList(), DigiUpgradeDiscovery.expandRange("10.0.0.1", "10.0.9.1"))
        assertEquals(emptyList(), DigiUpgradeDiscovery.expandRange("10.0.0.300", "10.0.0.301"))
    }

    @Test
    fun `通用端口覆盖多品牌刷机`() {
        // 寺冈两套 bootloader + 托利多 5001 + 佰伦斯 5002 都要在列表里
        assertTrue(DigiUpgradeDiscovery.UNIVERSAL_PORTS.contains(1321))
        assertTrue(DigiUpgradeDiscovery.UNIVERSAL_PORTS.contains(1021))
        assertTrue(DigiUpgradeDiscovery.UNIVERSAL_PORTS.contains(5001))
        assertTrue(DigiUpgradeDiscovery.UNIVERSAL_PORTS.contains(5002))
    }

    /**
     * 回归护栏：**禁止**对 5001/5002/2305 发盲发短包。
     * 2026-12-05 真机：1 字节 `0x00` 打到托利多 5001，秤回一包后栈溢出
     * （屏幕 `stack overflow`），之后连原厂工具都刷不进去，必须断电恢复。
     */
    @Test
    fun `UDP 短包探测端口必须为空`() {
        assertTrue(
            DigiUpgradeDiscovery.UDP_PROBE_PORTS.isEmpty(),
            "刷机端口不允许盲发短包探测：${'$'}{DigiUpgradeDiscovery.UDP_PROBE_PORTS}",
        )
    }
}
