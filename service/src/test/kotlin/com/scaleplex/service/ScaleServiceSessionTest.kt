package com.scaleplex.service

import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.db.Database
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull

/**
 * 会话串行化回归测试（不依赖真机）。
 *
 * 背景：友声等固件只允许单连接。心跳探测与下发/校时同时触达秤时，后到的一方会收到
 * CONNECT_FAIL，在修复前被解释成"秤离线"，导致下发直接失败且界面误报离线。
 */
class ScaleServiceSessionTest {

    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var service: ScaleService
    private lateinit var device: ScaleDevice

    @Before
    fun setUp() {
        dbFile = File.createTempFile("scaleplex-session-", ".db").apply { delete() }
        db = Database(dbFile)
        service = ScaleService(db)
        val id = service.addDevice(
            ScaleDevice(
                name = "锁测试秤",
                brand = ScaleBrand.YOUSHENG,
                model = "JH",
                commType = CommType.TCP,
                ip = "127.0.0.1",
                port = 33581,
            )
        )
        device = assertNotNull(service.getDevice(id))
    }

    @After
    fun tearDown() {
        db.close()
        dbFile.delete()
    }

    /** 业务操作占用会话时，心跳探测必须"跳过"（返回 null），而不是抢连接后判离线。 */
    @Test
    fun `heartbeat probe is skipped while device session is busy`() = runBlocking {
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            service.withDevice(device) {
                holding.complete(Unit)
                release.await()
            }
        }
        holding.await()

        assertNull(service.probeStatus(device), "心跳探测应跳过占用中的秤，返回 null")

        release.complete(Unit)
        holder.join()
    }

    /** 同一台秤的多个操作必须严格串行，绝不并发触达连接。 */
    @Test
    fun `operations on the same device never overlap`() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val jobs = (1..6).map {
            async(Dispatchers.Default) {
                service.withDevice(device) {
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { prev -> maxOf(prev, now) }
                    delay(60)
                    active.decrementAndGet()
                }
            }
        }
        jobs.awaitAll()
        assertEquals(1, maxActive.get(), "同一台秤的会话数应恒为 1")
    }

    /** 不同设备互不阻塞（批量下发的并行能力不能被单设备锁削弱）。 */    @Test
    fun `different devices proceed in parallel`() = runBlocking {
        val secondId = service.addDevice(
            ScaleDevice(
                name = "第二台",
                brand = ScaleBrand.YOUSHENG,
                model = "JH",
                commType = CommType.TCP,
                ip = "127.0.0.2",
                port = 33581,
            )
        )
        val second = assertNotNull(service.getDevice(secondId))
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        listOf(device, second).map { dev ->
            async(Dispatchers.Default) {
                service.withDevice(dev) {
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { prev -> maxOf(prev, now) }
                    delay(200)
                    active.decrementAndGet()
                }
            }
        }.awaitAll()
        assertEquals(2, maxActive.get(), "不同设备应能并行")
    }

    /**
     * 回归：改了秤的 IP/端口/机型后必须重建驱动。
     *
     * 旧实现只按设备 id 缓存驱动，用户在界面里把 192.168.3.189 改成 192.168.3.85 后，
     * 心跳仍然连旧 IP（日志里全是被改掉的地址），界面就一直显示离线。
     */
    @Test
    fun `editing connection params rebuilds the cached driver`() {
        val first = service.driverFor(device)
        assertEquals(first, service.driverFor(device), "参数未变时应复用同一实例")

        service.updateDevice(device.copy(ip = "192.168.3.85", port = 33581))
        val moved = assertNotNull(service.getDevice(device.id))
        val afterIp = service.driverFor(moved)
        assertNotSame(first, afterIp, "改 IP 后必须重建驱动，不能继续探测旧地址")

        service.updateDevice(moved.copy(model = "TM-xA UA006"))
        val afterModel = service.driverFor(assertNotNull(service.getDevice(device.id)))
        assertNotSame(afterIp, afterModel, "改机型后同样要重建（协议族可能不同）")

        // 纯展示字段不影响连接，不该触发重建
        service.updateDevice(moved.copy(model = "TM-xA UA006", name = "改个名字", note = "备注"))
        val afterName = service.driverFor(assertNotNull(service.getDevice(device.id)))
        assertEquals(afterModel, afterName, "只改名称/备注不应重建驱动")
    }
}
