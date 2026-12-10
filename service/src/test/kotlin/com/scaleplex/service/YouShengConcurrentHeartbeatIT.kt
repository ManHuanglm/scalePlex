package com.scaleplex.service

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.db.Database
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 友声真机回归（192.168.3.189:33581，数据口；33571 只通 TCP 不认协议）。
 *
 * 1. 下发后回读：PLU 必须真的出现在秤里（修复前桥接只往 33571 发帧，返回成功但没落库）；
 * 2. 回收 + 流水可读（修复前 33571 上恒为空）；
 * 3. 心跳探测与下发并发时下发仍成功、且不误判离线。
 *
 * 秤不可达时自动跳过，不进入常规测试集。
 */
class YouShengConcurrentHeartbeatIT {

    init {
        System.setProperty("scaleplex.data.dir", File("../data").canonicalPath)
    }

    private fun yousheng() = ScaleDevice(
        id = 0,
        name = "友声 189",
        brand = ScaleBrand.YOUSHENG,
        model = "TM-xA",
        commType = CommType.TCP,
        ip = "192.168.3.189",
        port = 33581,
    )

    /** 测试商品（固定货号，重复下发幂等）。 */
    private fun testPlu() = PluItem(
        pluNo = 99,
        name = "测试商品A",
        mainGroup = 9,
        unitPrice = 1234,
    )

    private inline fun withService(block: (ScaleService, ScaleDevice) -> Unit) {
        val dbFile = File.createTempFile("scaleplex-yousheng-it-", ".db").apply { delete() }
        val db = Database(dbFile)
        try {
            val service = ScaleService(db)
            val device = assertNotNull(service.getDevice(service.addDevice(yousheng())))
            block(service, device)
        } finally {
            db.close()
            dbFile.delete()
        }
    }

    private suspend fun ScaleService.requireOnline(device: ScaleDevice) {
        val probe = probeStatus(device, force = true)
        org.junit.Assume.assumeTrue(
            "友声秤 192.168.3.189:33581 不可达，跳过: ${probe?.status}",
            probe?.status == DeviceStatus.ONLINE,
        )
    }

    @Test(timeout = 180_000)
    fun `downloaded PLU is really stored and can be read back`() = withService { service, device ->
        runBlocking {
            service.requireOnline(device)

            val batch = service.downloadToDevices(listOf(device), listOf(testPlu()), maxConcurrency = 1)
            val result = assertNotNull(batch[device.id])
            println("download: total=${result.total} success=${result.success} failed=${result.failed} ${result.errors}")
            assertEquals(0, result.failed, "下发应全部落库：${result.errors}")

            val onScale = service.uploadPlu(device).getOrThrow()
            println("recall: ${onScale.size} PLUs, sample=${onScale.take(3).map { "${it.pluNo}:${it.name}" }}")
            val hit = onScale.firstOrNull { it.pluNo == 99 }
            assertNotNull(hit, "秤内应能回收到刚下发的 PLU 99")
            assertEquals("测试商品A", hit.name, "品名应原样往返")
            assertEquals(1234, hit.unitPrice, "单价应原样往返")
            assertTrue(onScale.size > 1, "回收应拿到秤内全部商品，而不是空集")
        }
    }

    @Test(timeout = 180_000)
    fun `trade log and clock are readable`() = withService { service, device ->
        runBlocking {
            service.requireOnline(device)

            val reports = service.readTradeLog(device).getOrThrow()
            println("reports: ${reports.size}, latest=${reports.lastOrNull()}")
            assertTrue(reports.isNotEmpty(), "该秤有历史流水，读取不应为空")

            val clock = service.readTime(device).getOrThrow()
            println("scale clock: $clock")
            val drift = kotlin.math.abs(
                java.time.Duration.between(clock, java.time.LocalDateTime.now()).seconds,
            )
            assertTrue(drift < 120, "秤内时间与主机偏差过大：${drift}s")
        }
    }

    @Test(timeout = 240_000)
    fun `download succeeds while heartbeat probes run concurrently`() = withService { service, device ->
        runBlocking {
            service.requireOnline(device)

            val probes = mutableListOf<DeviceStatus?>()
            val results = coroutineScope {
                val download = async(Dispatchers.IO) {
                    service.downloadToDevices(listOf(device), listOf(testPlu()), maxConcurrency = 1)
                }
                // 模拟 60s 心跳被压缩成 500ms 一轮：修复前会抢单连接导致下发失败
                val probeLoop = async(Dispatchers.Default) {
                    repeat(10) {
                        probes.add(service.probeStatus(device)?.status)
                        delay(500)
                    }
                }
                probeLoop.await()
                download.await()
            }

            val batch = assertNotNull(results[device.id])
            println("download: failed=${batch.failed} errors=${batch.errors}")
            println("probes while busy: ${probes.map { it ?: "SKIPPED" }}")
            assertEquals(0, batch.failed, "并发心跳不应导致下发失败：${batch.errors}")
            assertTrue(
                probes.none { it == DeviceStatus.OFFLINE },
                "下发期间任何一轮探测都不得把设备判为离线：$probes",
            )
        }
    }
}
