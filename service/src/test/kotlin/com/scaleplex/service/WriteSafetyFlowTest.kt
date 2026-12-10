package com.scaleplex.service

import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.CommType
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 仿真秤契约测试：不连真机，把「误清空整张 PLU 表 → 快照回滚」以及
 * 「常规下发不得清空其它 PLU」固化成自动断言，防止 2026-11-30 的 ClearData 事故重演。
 *
 * 关键约束（接口文档 §3.3）：`ClearData=true` 会清空该命令字的全部数据；
 * 覆盖已有 PLU 必须 Delete+Update。这里用内存状态模拟秤，校验服务层不会破坏其它记录。
 */
class WriteSafetyFlowTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var service: ScaleService
    private lateinit var device: ScaleDevice
    private lateinit var fake: FakeScaleDriver

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-flow-", ".db").apply { delete() }
        db = Database(dbFile)
        service = ScaleService(db) // init 会注册真实驱动，之后用 fake 覆盖同一品牌
        val id = service.addDevice(
            ScaleDevice(
                name = "仿真秤", brand = ScaleBrand.CAS, model = "fake",
                commType = CommType.TCP, ip = "127.0.0.1", port = 20304,
            ),
        )
        device = assertNotNull(service.getDevice(id))
        fake = FakeScaleDriver()
        ScaleDriverFactory.register(ScaleBrand.CAS) { fake }
    }

    @After
    fun tearDown() {
        DriverRegistry.install() // 恢复全局注册表，避免影响其它测试类
        db.close()
        dbFile.delete()
        File("$dbFile-wal").delete()
        File("$dbFile-shm").delete()
    }

    @Test
    fun `prepare write produces diff and a protected snapshot`() = runBlocking {
        fake.plus[250] = PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1190)
        fake.plus[254] = PluItem(pluNo = 254, name = "刀豆", unitPrice = 990)
        val plans = service.prepareWrite(
            listOf(device),
            listOf(PluItem(pluNo = 250, name = "豌豆米改名", unitPrice = 1550), PluItem(pluNo = 999)),
        )
        val plan = assertNotNull(plans[device.id])
        assertTrue(plan.protected)
        assertEquals(2, plan.diff.scaleTotal)
        assertEquals(listOf(999), plan.diff.added)
        assertEquals(1, plan.diff.changed.size)
        assertEquals(1190L, plan.diff.changed[0].oldPrice)
        assertEquals(1550L, plan.diff.changed[0].newPrice)
        assertEquals(2, service.snapshots(device.id).first().items.size)
    }

    @Test
    fun `download must not wipe unrelated plus`() = runBlocking {
        fake.plus[250] = PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1190)
        fake.plus[254] = PluItem(pluNo = 254, name = "刀豆", unitPrice = 990)
        val r = service.downloadToDevices(listOf(device), listOf(PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1550)))
        assertEquals(0, r[device.id]!!.failed)
        assertEquals(2, fake.plus.size, "下发一条不得清空其余 PLU")
        assertEquals(990L, fake.plus[254]!!.unitPrice)
        assertEquals(1550L, fake.plus[250]!!.unitPrice)
    }

    /** 下发 PLU 后必须顺带把秤内时钟校到本机（2026-12-07 现场需求）。 */
    @Test
    fun `download also syncs scale clock`() = runBlocking {
        val r = service.downloadToDevices(
            listOf(device),
            listOf(PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1550)),
        )
        assertEquals(0, r[device.id]!!.failed)
        assertEquals(1, fake.syncCount, "下发后应顺带对时一次")
    }

    /** 机型不支持对时（syncTime 失败）不能影响 PLU 下发结果。 */
    @Test
    fun `clock sync failure does not break plu result`() = runBlocking {
        fake.syncResult = Result.failure(UnsupportedOperationException("syncTime not implemented"))
        val r = service.downloadToDevices(
            listOf(device),
            listOf(PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1550)),
        )
        assertEquals(0, r[device.id]!!.failed, "对时失败不应影响下发")
        assertEquals(1, fake.syncCount)
    }

    @Test
    fun `restore snapshot recovers after an accidental full wipe`() = runBlocking {
        fake.plus[250] = PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1190)
        fake.plus[254] = PluItem(pluNo = 254, name = "刀豆", unitPrice = 990)
        val plan = assertNotNull(service.prepareWrite(listOf(device), emptyList(), "before-clear")[device.id])
        assertTrue(plan.protected)

        // 模拟事故：整张 PLU 表被清空，随后又写入了脏数据
        fake.deleteAllPlu()
        fake.plus[9999] = PluItem(pluNo = 9999, name = "脏数据", unitPrice = 1)
        assertEquals(1, fake.plus.size)

        val report = service.restoreSnapshot(plan.snapshotId!!).getOrThrow()
        assertTrue(report.ok, "回滚后应逐条校验通过: $report")
        assertEquals(2, fake.plus.size)
        assertEquals("豌豆米", fake.plus[250]!!.name)
        assertEquals(990L, fake.plus[254]!!.unitPrice)
        assertTrue(service.snapshots(device.id).any { it.reason == "before-rollback" })
    }

    @Test
    fun `destructive clear is blocked when no snapshot can be taken`() = runBlocking {
        service.snapshotBeforeWrite = false
        fake.plus[250] = PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1190)
        val r = service.deleteAllPlu(device)
        assertTrue(r.isFailure, "无快照保护时必须拒绝清空")
        assertTrue(r.exceptionOrNull()!!.message!!.contains("已阻止清空"))
        assertEquals(1, fake.plus.size, "拒绝后秤端数据必须原封不动")
    }

    /** 内存态仿真秤：downloadPluBatch 覆盖指定货号，deleteAllPlu 清空整表。 */
    private class FakeScaleDriver : IScaleDriver {
        val plus = linkedMapOf<Int, PluItem>()
        var uploadSupported = true
        override val brand = ScaleBrand.CAS
        override val supportsUpload: Boolean get() = uploadSupported
        override val transport: com.scaleplex.communication.Transport
            get() = throw UnsupportedOperationException("unused in fake driver")

        override suspend fun connect() = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override suspend fun getStatus() = Result.success(ScaleStatus(online = true, model = "fake"))
        override suspend fun downloadPlu(plu: PluItem): Result<Unit> = downloadPluBatch(listOf(plu)).map { }
        override suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult> {
            list.forEach { plus[it.pluNo] = it }
            return Result.success(BatchResult.ok(list.size))
        }
        override suspend fun deletePlu(pluNo: Int): Result<Unit> {
            plus.remove(pluNo)
            return Result.success(Unit)
        }
        override suspend fun deleteAllPlu(): Result<Unit> {
            plus.clear()
            return Result.success(Unit)
        }
        override suspend fun uploadPlu(): Result<List<PluItem>> =
            if (!uploadSupported) Result.failure(IllegalStateException("upload not supported"))
            else Result.success(plus.values.toList())
        override suspend fun readLabelFormats(): Result<List<LabelTemplate>> = Result.success(emptyList())
        var syncCount = 0
        var syncResult: Result<Unit> = Result.success(Unit)
        override suspend fun syncTime(): Result<Unit> {
            syncCount++
            return syncResult
        }
        override suspend fun readTime(): Result<java.time.LocalDateTime> =
            Result.success(java.time.LocalDateTime.now())
        override suspend fun downloadLabelTemplate(template: LabelTemplate): Result<Unit> = Result.success(Unit)
        override suspend fun readTradeLog(): Result<List<TradeRecord>> = Result.success(emptyList())
        override suspend fun clearTradeLog(): Result<Unit> = Result.success(Unit)
    }
}
