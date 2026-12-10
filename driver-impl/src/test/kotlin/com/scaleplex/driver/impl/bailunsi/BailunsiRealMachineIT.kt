package com.scaleplex.driver.impl.bailunsi

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.driver.impl.detect.ScaleAutoDetector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 佰伦斯 TLB150A 真机只读回归（192.168.0.75）。
 * 默认被 build.gradle.kts 排除；显式运行：
 * `./gradlew :driver-impl:test -Dmt.liveTests=true --tests "*BailunsiRealMachineIT"`
 *
 * 只读：仅发 BLS 275B 握手帧并收 19B ACK，不改秤内任何数据。
 */
class BailunsiRealMachineIT {

    private val device = ScaleDevice(
        id = 9,
        name = "TLB150A",
        brand = ScaleBrand.BAILUNSI,
        model = "TLB150A",
        commType = CommType.UDP,
        ip = "192.168.0.75",
        port = 5002,
    )

    @Test
    fun `TLB150A online via BLS handshake`() {
        val status = runBlocking { BailunsiDriver(device).getStatus().getOrThrow() }
        println("BLS status: online=${status.online} channel=${status.channel} ${status.channelDetail}")
        assertTrue("192.168.0.75 应在线（UDP 5002 BLS 握手）", status.online)
        assertEquals("UDP:5002", status.channel)
    }

    @Test
    fun `auto detector recognizes BLS before Dahua 4001 fingerprint`() {
        val d = runBlocking { ScaleAutoDetector.detect("192.168.0.75") }
        println("BLS detection: $d")
        assertEquals("该秤开放 TCP 4001，必须优先识别为佰伦斯而非大华",
            ScaleBrand.BAILUNSI, d?.brand)
        assertEquals(5002, d?.port)
        assertEquals(CommType.UDP, d?.commType)
    }
}
