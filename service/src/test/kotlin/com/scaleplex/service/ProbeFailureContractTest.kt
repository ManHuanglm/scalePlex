package com.scaleplex.service

import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.LabelTemplate
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.db.Database
import com.scaleplex.driver.api.IScaleDriver
import com.scaleplex.driver.api.ScaleDriverFactory
import com.scaleplex.driver.api.ScaleStatus
import com.scaleplex.driver.impl.DriverRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 在线判定契约测试（2026-12-01 长时日志复核后补）。
 *
 * 事故背景：GUI 跑 7 小时，`.55` 343 次 PROBE 0 次成功返回，界面却一直显示在线——
 * 因为 `withTimeout` 超时后只在 AppState 写退避时间戳、不累加失败、不更新状态，
 * 而离线退避又只在 `status==OFFLINE` 时生效，形成"永不判离线的假在线"。
 *
 * 这里把修复后的语义固化为断言：失败必须能收敛到离线、force 跳过容忍、
 * 成功清零、通道信息透传到 DeviceRuntime、慢探测超时也要计一次失败。
 */
class ProbeFailureContractTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var service: ScaleService
    private lateinit var device: ScaleDevice
    private lateinit var fake: ProbeFakeDriver

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-probe-", ".db").apply { delete() }
        db = Database(dbFile)
        service = ScaleService(db)
        val id = service.addDevice(
            ScaleDevice(
                name = "探测契约秤",
                brand = ScaleBrand.CAS,
                model = "fake",
                commType = CommType.TCP,
                ip = "127.0.0.1",
                port = 20304,
            ),
        )
        device = assertNotNull(service.getDevice(id))
        fake = ProbeFakeDriver()
        ScaleDriverFactory.register(ScaleBrand.CAS) { fake }
    }

    @After
    fun tearDown() {
        DriverRegistry.install()
        db.close()
        dbFile.delete()
        File("$dbFile-wal").delete()
        File("$dbFile-shm").delete()
    }

    /** 成功探测后，状态为在线且通道信息透传。 */
    @Test
    fun `successful probe is online and carries channel`() = runBlocking {
        fake.online = true
        fake.channel = "ARTS"
        fake.channelDetail = "ARTS 应答 (1002)"
        val rt = assertNotNull(service.probeStatus(device))
        assertEquals(DeviceStatus.ONLINE, rt.status)
        assertEquals("ARTS", rt.channel)
        assertEquals("ARTS 应答 (1002)", rt.channelDetail)
    }

    /** 连续失败必须真的转离线（抖动容忍只挡第 1 次），且离线态带失败原因。 */
    @Test
    fun `repeated failures eventually mark device offline`() = runBlocking {
        fake.online = true
        assertNotNull(service.probeStatus(device)) // 建立 ONLINE 基线

        fake.online = false
        fake.channelDetail = "端口不可达"
        val first = service.recordProbeFailure(device, "模拟超时")
        assertEquals(DeviceStatus.ONLINE, first.status, "第 1 次失败应抖动容忍")

        val second = service.recordProbeFailure(device, "模拟超时")
        assertEquals(DeviceStatus.OFFLINE, second.status, "连续第 2 次失败必须判离线")
        assertTrue(second.channelDetail.contains("模拟超时"))
    }

    /** 通过真实 probeStatus 路径：秤返回离线，连续两轮后应判离线。 */
    @Test
    fun `probeStatus path converges to offline`() = runBlocking {
        fake.online = true
        assertNotNull(service.probeStatus(device))
        fake.online = false
        assertNotNull(service.probeStatus(device)) // 第 1 轮容忍
        val rt = assertNotNull(service.probeStatus(device)) // 第 2 轮
        assertEquals(DeviceStatus.OFFLINE, rt.status)
    }

    /** force（手动扫描）跳过抖动容忍，一次失败即返回真实离线。 */
    @Test
    fun `force scan bypasses jitter tolerance`() = runBlocking {
        fake.online = true
        assertNotNull(service.probeStatus(device))
        fake.online = false
        val rt = assertNotNull(service.probeStatus(device, force = true))
        assertEquals(DeviceStatus.OFFLINE, rt.status)
    }

    /** 成功一次必须清零失败计数，避免"偶发抖动累积成假离线"。 */
    @Test
    fun `success resets failure streak`() = runBlocking {
        fake.online = true
        assertNotNull(service.probeStatus(device))
        fake.online = false
        assertEquals(DeviceStatus.ONLINE, service.recordProbeFailure(device, "抖动 1").status)
        fake.online = true
        assertEquals(DeviceStatus.ONLINE, assertNotNull(service.probeStatus(device)).status)
        // 清零后再失败，应重新从"容忍 1 次"开始
        fake.online = false
        assertEquals(DeviceStatus.ONLINE, service.recordProbeFailure(device, "抖动 2").status)
    }

    /**
     * 慢探测被外层 withTimeout 取消后：调用方统一调 recordProbeFailure 计一次失败，
     * 持续超时必须收敛到离线 —— 这正是 AppState 心跳的修复语义（不再假在线）。
     */
    @Test
    fun `slow probe timeout is counted as a failure`() = runBlocking {
        fake.online = true
        fake.delayMs = 0
        assertNotNull(service.probeStatus(device)) // 基线 ONLINE

        fake.delayMs = 5_000
        val outcome = runCatching { withTimeout(200) { service.probeStatus(device) } }
        assertTrue(outcome.isFailure, "慢探测应触发外层超时")
        // 模拟 AppState：超时计一次失败
        val first = service.recordProbeFailure(device, "心跳探测超时")
        assertEquals(DeviceStatus.ONLINE, first.status, "首次超时容忍")
        val second = service.recordProbeFailure(device, "心跳探测超时")
        assertEquals(DeviceStatus.OFFLINE, second.status, "持续超时必须判离线，不再假在线")
    }

    /**
     * 架构约束：心跳只走 `getStatus()` 快路径，慢速 `DeepStatusProbe.probeDeep()`
     * 仅在 force 手动扫描时调用。防止以后又把 20s 的 DLL 探测塞回 8s 心跳。
     */
    @Test
    fun `heartbeat never invokes slow deep probe`() = runBlocking {
        val deep = DeepFakeDriver()
        ScaleDriverFactory.register(ScaleBrand.CAS) { deep }
        // driverFor 按"连接参数签名"缓存实例；改 model 触发重建，换上 deep fake
        service.updateDevice(device.copy(model = "fake-deep"))

        assertEquals(DeviceStatus.ONLINE, assertNotNull(service.probeStatus(device)).status)
        assertEquals(0, deep.deepCalls, "心跳不得调用慢速深度探测")

        assertNotNull(service.probeStatus(device, force = true))
        assertEquals(1, deep.deepCalls, "手动扫描应走深度探测")
    }

    /** 可切换在线状态/通道/延迟的仿真驱动。 */
    private open class ProbeFakeDriver : IScaleDriver {
        @Volatile var online = true
        @Volatile var channel = ""
        @Volatile var channelDetail = ""
        @Volatile var delayMs = 0L
        override val brand = ScaleBrand.CAS
        override val supportsUpload = true
        override val transport: com.scaleplex.communication.Transport
            get() = throw UnsupportedOperationException("unused in fake driver")

        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override suspend fun getStatus(): Result<ScaleStatus> {
            if (delayMs > 0) delay(delayMs)
            return Result.success(
                ScaleStatus(
                    online = online,
                    model = "fake",
                    channel = if (online) channel else "",
                    channelDetail = channelDetail,
                ),
            )
        }
        override suspend fun downloadPlu(plu: PluItem) = Result.success(Unit)
        override suspend fun downloadPluBatch(list: List<PluItem>) = Result.success(BatchResult.ok(list.size))
        override suspend fun deletePlu(pluNo: Int) = Result.success(Unit)
        override suspend fun deleteAllPlu() = Result.success(Unit)
        override suspend fun uploadPlu(): Result<List<PluItem>> = Result.success(emptyList())
        override suspend fun readLabelFormats(): Result<List<LabelTemplate>> = Result.success(emptyList())
        override suspend fun syncTime() = Result.success(Unit)
        override suspend fun readTime(): Result<java.time.LocalDateTime> = Result.success(java.time.LocalDateTime.now())
        override suspend fun downloadLabelTemplate(template: LabelTemplate) = Result.success(Unit)
        override suspend fun readTradeLog(): Result<List<TradeRecord>> = Result.success(emptyList())
        override suspend fun clearTradeLog() = Result.success(Unit)
    }

    /** 同时实现快路径与慢速深度探测的仿真驱动，用于验证 service 的分流。 */
    private class DeepFakeDriver : ProbeFakeDriver(), com.scaleplex.driver.api.DeepStatusProbe {
        @Volatile var deepCalls = 0
        override suspend fun probeDeep(): Result<ScaleStatus> {
            deepCalls++
            return Result.success(ScaleStatus(online = true, model = "deep", channel = "DLL(CheckOnline)"))
        }
    }
}
