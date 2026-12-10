package com.scaleplex.driver.impl.mettler

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.driver.api.IScaleDriver
import com.scaleplex.driver.api.ScaleDriverFactory
import com.scaleplex.driver.impl.DriverRegistry
import com.scaleplex.driver.impl.digi.DigiToolsBridge
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File

/**
 * 现场 5 台秤端到端回归（2026-11-30）：在线 / 读时间 / 回收 / 读流水 / 写操作。
 * 真机不可达时逐台跳过，不阻断其它台。
 */
class FiveScalesRegressionIT {

    private data class Target(
        val id: Long, val name: String, val brand: ScaleBrand, val model: String,
        val ip: String, val port: Int, val write: Boolean = false, val skipUpload: Boolean = false,
    )

    private val targets = listOf(
        Target(6, "110p", ScaleBrand.DIGI, "SM-110N", "192.168.0.55", 55),
        Target(7, "rloo", ScaleBrand.METTLER_TOLEDO, "RL00", "192.168.0.66", 3001, write = true),
        Target(3, "bplus", ScaleBrand.METTLER_TOLEDO, "bplus", "192.168.0.233", 3001, skipUpload = true),
        Target(8, "bcoms", ScaleBrand.METTLER_TOLEDO, "bcoms", "192.168.0.231", 3001, write = true),
        Target(5, "cl5200", ScaleBrand.YOUSHENG, "TM-xA UA006 V3.12C", "192.168.3.85", 33581),
    )

    private fun setup() {
        listOf(
            "../app/data/tools/mettler/MTScaleAPI.dll",
            "app/data/tools/mettler/MTScaleAPI.dll",
        ).map { File(it) }.firstOrNull { it.exists() }?.let {
            System.setProperty(MtScaleKeyBridge.DLL_PATH_PROPERTY, it.absolutePath)
        }
        listOf(
            "D:\\Program Files\\ScalePlex\\data\\tools\\digi",
            "../app/data/tools/digi",
            "app/data/tools/digi",
        ).firstOrNull { File(it).exists() }?.let {
            System.setProperty(DigiToolsBridge.TOOLS_PATH_PROPERTY, it)
        }
        DriverRegistry.install()
    }

    private fun driver(t: Target): IScaleDriver = ScaleDriverFactory.create(
        ScaleDevice(
            id = t.id, name = t.name, brand = t.brand, model = t.model,
            commType = CommType.TCP, ip = t.ip, port = t.port,
        ),
    )

    @Test
    fun `five scales end to end regression`() = runBlocking {
        setup()
        val report = mutableListOf<String>()
        targets.forEach { t ->
            println("\n===== ${t.name} ${t.brand}/${t.model} @${t.ip}:${t.port} =====")
            val drv = driver(t)
            val status = drv.getStatus()
            println("status: $status")
            if (status.getOrNull()?.online != true) {
                report += "${t.name}: OFFLINE 跳过（$status）"
                return@forEach
            }
            val line = StringBuilder("${t.name}: ONLINE")
            val time = drv.readTime()
            println("readTime: $time")
            line.append(" | time=${time.getOrNull() ?: time.exceptionOrNull()?.message?.take(40)}")

            if (!t.skipUpload) {
                val plus = drv.uploadPlu()
                val list = plus.getOrElse { emptyList() }
                println("uploadPlu: ${list.size} 条 ${list.take(5).map { it.pluNo }}")
                line.append(" | PLU=${list.size}")
            }
            val trade = drv.readTradeLog()
            val logs = trade.getOrElse { emptyList() }
            println("readTradeLog: ${logs.size} 条 ${trade.exceptionOrNull()?.message?.take(70) ?: ""}")
            line.append(" | 流水=${logs.size}${if (trade.isFailure) "(不支持)" else ""}")

            if (t.write) {
                line.append(" | 写操作=${writeProbe(drv, t)}")
            }
            report += line.toString()
        }
        println("\n===== SUMMARY =====")
        report.forEach { println(it) }
        println("===== END =====")
    }

    /** 在一台托利多秤上跑「下发 → 回读 → 删除 → 校时 → 基线一致」，使用极高货号避免碰现场数据。 */
    private suspend fun writeProbe(drv: IScaleDriver, t: Target): String {
        val testNo = 9876
        val baseline = drv.uploadPlu().getOrElse { return "回收失败(${it.message?.take(30)})" }
        val baselineNums = baseline.map { it.pluNo }.toSet()
        if (testNo in baselineNums) return "跳过(秤上已有 $testNo)"
        val item = PluItem(pluNo = testNo, name = "回归测试$testNo", unitPrice = 1234L)
        val down = drv.downloadPluBatch(listOf(item))
        val b = down.getOrNull()
        println("  downloadPluBatch: total=${b?.total} success=${b?.success} failed=${b?.failed} err=${b?.errors}")
        if (b == null || b.failed > 0) return "下发失败"
        val landed = drv.uploadPlu().getOrDefault(emptyList()).any { it.pluNo == testNo && it.unitPrice == 1234L }
        println("  landed=$landed")
        if (!landed) return "回读未命中"
        val del = drv.deletePlu(testNo)
        println("  deletePlu($testNo): $del")
        if (del.isFailure) return "删除失败"
        val after = drv.uploadPlu().getOrDefault(emptyList()).map { it.pluNo }.toSet()
        val time = drv.syncTime()
        println("  syncTime: $time")
        val ok = testNo !in after && after == baselineNums && time.isSuccess
        println("  baseline unchanged=${after == baselineNums}, finalCount=${after.size}")
        return if (ok) "PASS" else "FAIL(after=${after.size}, baseline=${baselineNums.size})"
    }
}
