package com.scaleplex.driver.impl.bailunsi

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 佰伦斯官方 COM 组件（`blcDevice.dll`，32 位）能力探针。
 *
 * 背景：官方 SDK（MUABLS.exe）只做下发；官方上位机 PLS30E 另带一个 Delphi 写的
 * COM 组件 `blcDevice.dll`，类型库里有完整接口（ITPLU/ITReceipt/ITDayRe/ITDanRe/
 * ITXcLabel… 以及 `Read`/`Write`/`SyncDateTime`），理论上覆盖回收、流水、校时。
 *
 * 2026-12-01 实测结论（详见 README「佰伦斯」一节）：
 * - 32 位 PowerShell 可 `New-Object -ComObject blcDevice.TPLU` 成功；
 * - PLU 数据字段（name1/price）可读写，`TDayRe.Clear()` 可调用；
 * - 但**连接类属性**（Host/Port/Mode/TimeOut）只在 `AddDevice(ip)` 之后偶发可写，
 *   多数情况抛 `E_UNEXPECTED (0x8000FFFF)`，且对象状态在多次调用间不一致
 *   （同一序列 `MacId` 一次返回 IP、一次返回空）；
 * - `CheckStatus`/`Ping`/`Read` 恒为 False。
 * 判断：该组件依赖上位机进程内的全局初始化状态，**无法在独立宿主进程中可靠驱动**，
 * 因此驱动层仍以「下发走 SDK、回收等明确报不支持」为准。
 *
 * 保留本探针与 `tools/bailunsi/probe/com_probe*.ps1` 的意义：若日后拿到厂商的初始化
 * 说明（或协议文档），可直接用同一套脚本复验，无需重新搭建环境。
 *
 * 运行：`gradlew :driver-impl:test -Dmt.liveTests=true --tests *BlsComProbeRealMachineIT*`
 * 可选：`-Dmt.bailunsi.probeScript=com_probe6.ps1`、`-Dmt.bailunsi.modes=1,0,2`
 */
class BlsComProbeRealMachineIT {

    private val ip = System.getProperty("mt.bailunsi.ip", "192.168.0.75")
    private val scriptName = System.getProperty("mt.bailunsi.probeScript", "com_probe6.ps1")
    private val modes = System.getProperty("mt.bailunsi.modes", "1,0,2").split(",").map(String::trim)

    @Test
    fun probeComCapabilities() {
        assumeTrue("需要 -Dmt.liveTests=true 才跑真机探针", System.getProperty("mt.liveTests") == "true")

        val ps = File("C:\\Windows\\SysWOW64\\WindowsPowerShell\\v1.0\\powershell.exe")
        assumeTrue("未找到 32 位 PowerShell", ps.exists())

        // Gradle 测试的工作目录是模块目录（driver-impl/），脚本在仓库根的 tools/ 下
        val script = listOf(
            File("tools/bailunsi/probe/$scriptName"),
            File("../tools/bailunsi/probe/$scriptName"),
        ).firstOrNull(File::exists)
        assumeTrue("探针脚本不存在: $scriptName (cwd=${File("").absolutePath})", script != null)

        for (mode in modes) {
            val out = runScript(ps, script!!, ip, mode)
            println("===== BLS COM PROBE script=$scriptName ip=$ip mode=$mode =====")
            out.lines().filter { it.isNotBlank() }.forEach { println("  $it") }
            println("===== END mode=$mode =====")
        }
    }

    private fun runScript(ps: File, script: File, ip: String, extra: String): String {
        val proc = ProcessBuilder(
            ps.absolutePath, "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass",
            "-File", script.absolutePath, ip, extra,
        ).redirectErrorStream(true).start()

        // 边读边等：先 waitFor 再 readBytes 会被未关闭的管道阻塞
        val out = StringBuilder()
        val reader = Thread {
            runCatching { proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { out.appendLine(it) } }
        }.apply { isDaemon = true; start() }

        val finished = proc.waitFor(90, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        reader.join(5_000)
        return out.toString() + if (finished) "" else "\n<<TIMEOUT after 90s>>"
    }
}
