package com.scaleplex.driver.impl.bailunsi

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 佰伦斯 TLB150A **真机下发**回归（会向实体秤写入 1 条 PLU，仅用于现场验收）。
 *
 * 双重保险：
 * 1. 类名含 RealMachineIT，默认被 build.gradle.kts 排除；
 * 2. 即使显式 `-Dmt.liveTests=true` 运行，仍需额外 `-Dmt.bailunsi.writeTests=true` 才真正下发。
 *
 * 显式运行：
 * `./gradlew :driver-impl:test -Dmt.liveTests=true -Dmt.bailunsi.writeTests=true \
 *      --tests "*BailunsiDeployRealMachineIT"`
 *
 * ⚠️ 该测试会在 192.168.0.75 上写入 PLU 5900（TLB150A 容量 6000，样本仅用到 1~340，
 * 5900 大概率空闲），请确认该货号在秤上可覆盖后再运行。
 */
class BailunsiDeployRealMachineIT {

    @Test
    fun `official SDK deploys one PLU to TLB150A`() {
        assumeTrue(
            "需显式 -Dmt.bailunsi.writeTests=true 才会向实体秤下发",
            System.getProperty("mt.bailunsi.writeTests") == "true",
        )
        val device = ScaleDevice(
            id = 9,
            name = "TLB150A",
            brand = ScaleBrand.BAILUNSI,
            model = "TLB150A",
            commType = CommType.UDP,
            ip = "192.168.0.75",
            port = 5002,
        )
        val plu = PluItem(
            pluNo = 5900,
            name = "ScalePlex测试",
            eanCode = "5900",
            mainGroup = 2,
            unitPrice = 100,          // 1.00 元/kg
            usedByDate = 1,
        )
        val result = runBlocking { BailunsiDriver(device).downloadPluBatch(listOf(plu)).getOrThrow() }
        println("BLS deploy result: total=${result.total} success=${result.success} failed=${result.failed}")
        assertEquals(1, result.success)
        assertEquals(0, result.failed)
    }
}
