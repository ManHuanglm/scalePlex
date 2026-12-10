package com.scaleplex.service

import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.DeviceRuntime
import com.scaleplex.core.model.LabelTemplate
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.ScaleGroup
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.db.Database
import com.scaleplex.db.dao.DeployTaskDao
import com.scaleplex.db.dao.DeployTaskRow
import com.scaleplex.db.dao.DeviceDao
import com.scaleplex.db.dao.GroupDao
import com.scaleplex.db.dao.OperationLogDao
import com.scaleplex.db.dao.PluDao
import com.scaleplex.db.dao.PluSnapshot
import com.scaleplex.db.dao.SnapshotDao
import com.scaleplex.driver.api.IScaleDriver
import com.scaleplex.driver.api.ScaleDetection
import com.scaleplex.driver.api.ScaleDriverFactory
import com.scaleplex.driver.impl.DriverRegistry
import com.scaleplex.driver.impl.detect.ScaleAutoDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Device & group management plus multi-scale concurrent batch download.
 *
 * Driver instances are cached per device id and reused across operations so a single
 * connection serves consecutive requests. Batch download fans out to all scales in a
 * group concurrently (bounded by a semaphore) — the core selling point.
 *
 * 并发约束：单台秤（而非整个服务）串行化，见 [withDevice]。心跳探测与业务操作
 * 抢同一路连接时会被固件拒绝（友声单连接），这是"误判离线"的根因。
 */
class ScaleService(private val db: Database) {

    private val log = LoggerFactory.getLogger(ScaleService::class.java)
    private val deviceDao = DeviceDao(db)
    private val groupDao = GroupDao(db)
    private val snapshotDao = SnapshotDao(db)
    private val opLog = OperationLogDao(db)
    private val deployTaskDao = DeployTaskDao(db)
    private val pluDao = PluDao(db)

    /**
     * 写操作前自动保存「秤端」PLU 全量快照。与 Database.backupTo（备份本地库）不同，
     * 只有秤端副本能在误清空后精确恢复原状。关闭后仍可手动 captureSnapshot。
     */
    @Volatile
    var snapshotBeforeWrite: Boolean = true

    /** 清空/删除这类不可撤销操作：拿不到快照就直接拒绝执行，宁可不写也不做无保护的写。 */
    @Volatile
    var requireSnapshotForDestructive: Boolean = true

    /**
     * 驱动缓存：key = 设备 id，value 带上创建时的连接参数签名。
     *
     * 只按 id 缓存会导致"改了 IP/端口/品牌，心跳还在探测旧地址"——用户新加的秤
     * 永远显示离线，而日志里出现的是早已改掉的 IP。参数一变就重建驱动。
     */
    private data class DriverEntry(val signature: String, val driver: IScaleDriver)

    private val drivers = ConcurrentHashMap<Long, DriverEntry>()

    /** 后台清理旧驱动连接（disconnect 是 suspend，不能在同步的 driverFor 里直接调用）。 */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 每台秤一把会话锁：同一时刻只允许一个操作触达该秤的连接。 */
    private val deviceLocks = ConcurrentHashMap<Long, Mutex>()

    /** 最近一次成功探测结果，用于"探测被跳过/抖动"时保持界面状态稳定。 */
    private val lastRuntimes = ConcurrentHashMap<Long, DeviceRuntime>()

    /** 连续探测失败次数，达到 [OFFLINE_AFTER_FAILURES] 才判定离线。 */
    private val probeFailStreak = ConcurrentHashMap<Long, Int>()

    init { DriverRegistry.install() }

    // ---- groups ----
    fun groups(): List<ScaleGroup> = groupDao.list()
    fun addGroup(name: String, note: String = ""): Long = groupDao.insert(ScaleGroup(name = name, note = note))
    fun updateGroup(g: ScaleGroup) = groupDao.update(g)
    fun deleteGroup(id: Long) = groupDao.delete(id)

    // ---- devices ----
    fun devices(groupId: Long? = null): List<ScaleDevice> = deviceDao.list(groupId)

    /**
     * 新增设备：未选择分组时自动归入以品牌命名的分组（不存在则创建），
     * 例：DIGI 寺冈 / 梅特勒-托利多 / 顶尖 / 大华。
     */
    fun addDevice(d: ScaleDevice): Long {
        val groupId = if (d.groupId == 0L) {
            groupDao.list().firstOrNull { it.name == d.brand.displayName }?.id
                ?: groupDao.insert(ScaleGroup(name = d.brand.displayName, note = tr("group.autoBrand")))
        } else {
            d.groupId
        }
        return deviceDao.insert(d.copy(groupId = groupId))
    }
    fun updateDevice(d: ScaleDevice) {
        deviceDao.update(d)
        // 连接参数变了就丢弃旧驱动与失败计数：否则心跳继续用旧 IP/端口探测，
        // 界面上表现为"设备明明在线却一直离线"。
        val entry = drivers[d.id]
        if (entry != null && entry.signature != signatureOf(d)) {
            cleanupScope.launch { runCatching { entry.driver.disconnect() } }
            drivers.remove(d.id)
            lastRuntimes.remove(d.id)
            probeFailStreak.remove(d.id)
        }
    }
    suspend fun deleteDevice(id: Long) {
        drivers.remove(id)?.let { runCatching { it.driver.disconnect() } }
        deviceLocks.remove(id)
        lastRuntimes.remove(id)
        probeFailStreak.remove(id)
        deviceDao.delete(id)
    }
    fun getDevice(id: Long) = deviceDao.get(id)
    fun devicesInGroup(groupId: Long) = deviceDao.list(groupId)

    /** Create a (or fetch the cached) driver for a device. */
    fun driverFor(device: ScaleDevice): IScaleDriver {
        val sig = signatureOf(device)
        val entry = drivers.compute(device.id) { _, old ->
            if (old != null && old.signature == sig) {
                old
            } else {
                if (old != null) cleanupScope.launch { runCatching { old.driver.disconnect() } }
                DriverEntry(sig, ScaleDriverFactory.create(device))
            }
        }
        return entry!!.driver
    }

    /**
     * 连接参数签名：任一影响连接/协议解析的字段变化都会触发驱动重建。
     * 不含 name/groupId/note/enabled 这类纯展示字段。
     */
    private fun signatureOf(d: ScaleDevice): String = buildString {
        append(d.brand.id).append('|').append(d.commType.id).append('|')
        append(d.ip).append(':').append(d.port).append('|').append(d.model).append('|')
        append(d.serial.portName).append(',').append(d.serial.baudRate).append(',')
        append(d.serial.dataBits).append(',').append(d.serial.parity).append(',').append(d.serial.stopBits).append('|')
        append(d.comm.connectTimeoutMs).append(',').append(d.comm.readTimeoutMs).append(',').append(d.comm.retries)
    }

    /** 该机型是否支持上传类命令（回收 PLU / 读取流水）。 */
    fun supportsUpload(device: ScaleDevice): Boolean = driverFor(device).supportsUpload

    private fun lockFor(device: ScaleDevice): Mutex =
        deviceLocks.getOrPut(device.id) { Mutex() }

    /**
     * 在设备会话锁内执行一次操作：同一台秤的探测/下发/校时/读流水严格串行。
     *
     * 人工触发的业务操作排队等待即可——比抢连接失败、被误判"离线"更符合预期；
     * 心跳探测走 [probeStatus] 的非阻塞分支，永不排队。
     */
    suspend fun <T> withDevice(device: ScaleDevice, block: suspend (IScaleDriver) -> T): T =
        lockFor(device).withLock { block(driverFor(device)) }

    fun isBrandSupported(brand: com.scaleplex.core.model.ScaleBrand) = ScaleDriverFactory.isSupported(brand)

    /**
     * IP 自动识别品牌/型号（添加秤对话框调用）：端口指纹 + 各品牌协议握手探测，
     * 未命中返回 null。探测顺序与外部工具依赖见 [ScaleAutoDetector]。
     */
    suspend fun detectBrandByIp(ip: String): ScaleDetection? = ScaleAutoDetector.detect(ip)

    /**
     * 网段批量发现：并发探测 prefix+from..to，只返回真正完成协议握手的 IP。
     * 未命中（超时/无应答）的不返回，避免把网段里所有主机都当成秤。
     */
    suspend fun scanIpRange(
        prefix: String,
        from: Int,
        to: Int,
        maxConcurrency: Int = 16,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<DiscoveredScale> = coroutineScope {
        val base = prefix.trim().trimEnd('.') + "."
        val start = from.coerceIn(1, 254)
        val end = to.coerceIn(start, 254)
        val range = start..end
        val total = range.count()
        val sem = Semaphore(maxConcurrency)
        val found = java.util.Collections.synchronizedList(mutableListOf<DiscoveredScale>())
        var done = 0
        range.map { n ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val ip = base + n
                    val d = runCatching { ScaleAutoDetector.detect(ip) }.getOrNull()
                    if (d != null) found += DiscoveredScale(ip, d)
                    synchronized(this@ScaleService) { done++; onProgress(done, total) }
                }
            }
        }.awaitAll()
        found.sortedWith(compareBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 })
    }

    /** 持久化的下发历史（重启后仍可查看 / 重试）。 */
    fun deployTaskHistory(limit: Int = 50): List<DeployTaskRow> = deployTaskDao.list(limit)

    /** 按历史记录里的设备与货号重发一次（用于失败重试）。 */
    suspend fun retryDeployTask(taskId: Long): Map<Long, BatchResult> {
        val row = deployTaskDao.get(taskId) ?: return emptyMap()
        val devices = row.deviceIds.mapNotNull { getDevice(it) }
        val wanted = row.pluNos.toSet()
        val plus = pluDao.all().filter { it.pluNo in wanted }
        if (devices.isEmpty() || plus.isEmpty()) {
            audit("deploy.retry", detail = "task=$taskId skipped devices=${devices.size} plus=${plus.size}",
                success = false)
            return emptyMap()
        }
        audit("deploy.retry", detail = "task=$taskId devices=${devices.size} plus=${plus.size}")
        return downloadToDevices(devices, plus)
    }

    /** Connect a single device and refresh its runtime status. */
    suspend fun connect(device: ScaleDevice): DeviceRuntime {
        val res = withDevice(device) { it.connect() }
        val runtime = res.fold(
            onSuccess = { DeviceRuntime(device, DeviceStatus.ONLINE, device.model) },
            onFailure = { DeviceRuntime(device, DeviceStatus.OFFLINE, device.model) },
        )
        lastRuntimes[device.id] = runtime
        if (runtime.status == DeviceStatus.ONLINE) probeFailStreak.remove(device.id)
        return runtime
    }

    /**
     * **统一记录一次探测失败**（协议返回离线 / 心跳超时 / 探测异常）。
     *
     * 修复（2026-12-01）：此前心跳的 `withTimeout` 超时只在 AppState 里写退避时间戳，
     * 既不累加 [probeFailStreak] 也不更新状态，导致秤"从未探测成功却一直显示在线"。
     * 现在所有失败都经此收敛，达到 [OFFLINE_AFTER_FAILURES] 即判离线，离线退避才生效。
     *
     * @param force 用户手动扫描时跳过抖动容忍，直接返回真实离线结果。
     */
    fun recordProbeFailure(device: ScaleDevice, reason: String, force: Boolean = false): DeviceRuntime {
        val streak = probeFailStreak.merge(device.id, 1, Int::plus) ?: 1
        val previous = lastRuntimes[device.id]
        if (!force && streak < OFFLINE_AFTER_FAILURES && previous?.status == DeviceStatus.ONLINE) {
            log.debug("probe {} failed (streak={}), keep ONLINE: {}", device.id, streak, reason)
            return previous.copy(device = device)
        }
        val runtime = DeviceRuntime(
            device = device,
            status = DeviceStatus.OFFLINE,
            model = previous?.model?.takeIf { it.isNotBlank() } ?: device.model,
            firmware = previous?.firmware ?: "",
            lastSeen = previous?.lastSeen ?: 0L,
            channel = previous?.channel ?: "",
            channelDetail = reason,
        )
        lastRuntimes[device.id] = runtime
        log.debug("probe {} -> OFFLINE after {} failures: {}", device.id, streak, reason)
        return runtime
    }

    /**
     * Protocol-level reachability probe: ONLINE only when the scale actually answers
     * a status request. UDP transports "connect" trivially (connectionless), so the
     * online state must be decided by an application-level ping, not transport connect.
     *
     * 两条互斥路径：
     * - [force] = false（心跳）：拿不到会话锁就返回 null（本轮跳过，状态原样保留），
     *   绝不与正在进行的下发/校时抢连接；探测失败也容忍单次抖动。
     * - [force] = true（用户手动扫描）：排队等锁，返回真实结果。
     *
     * @return null 表示"本轮跳过或已被外层超时取消"：调用方对「超时」应调用
     *   [recordProbeFailure] 计一次失败，对「会话忙」则原样保留状态。
     */
    suspend fun probeStatus(device: ScaleDevice, force: Boolean = false): DeviceRuntime? {
        val lock = lockFor(device)
        if (force) {
            lock.lock()
        } else if (!lock.tryLock()) {
            log.debug("probe {} skipped: device session busy", device.id)
            return null
        }
        try {
            val drv = driverFor(device)
            // 心跳（force=false）：只用 getStatus 快路径，绝不触碰慢速 DLL。
            // 手动扫描（force=true）：对实现了 DeepStatusProbe 的驱动做完整深度探测，
            // 用于验证主通道（如托利多 CheckOnline DLL）是否已恢复。
            val status = runCatching {
                if (force && drv is com.scaleplex.driver.api.DeepStatusProbe) drv.probeDeep().getOrNull()
                else drv.getStatus().getOrNull()
            }.getOrNull()
            // 外层 withTimeout 已取消本协程：不要再重复计一次失败，交给调用方统一处理
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null
            if (status?.online == true) {
                probeFailStreak.remove(device.id)
                val runtime = DeviceRuntime(
                    device = device,
                    status = DeviceStatus.ONLINE,
                    model = status.model?.takeIf { it.isNotBlank() } ?: device.model,
                    firmware = status.firmware ?: "",
                    lastSeen = System.currentTimeMillis(),
                    channel = status.channel,
                    channelDetail = status.channelDetail,
                )
                lastRuntimes[device.id] = runtime
                return runtime
            }
            return recordProbeFailure(
                device,
                status?.channelDetail?.takeIf { it.isNotBlank() } ?: "探测未返回在线状态",
                force,
            )
        } finally {
            lock.unlock()
        }
    }

    suspend fun disconnect(device: ScaleDevice) {
        withDevice(device) { }
        drivers.remove(device.id)?.let { runCatching { it.driver.disconnect() } }
        lastRuntimes.remove(device.id)
        probeFailStreak.remove(device.id)
    }

    /**
     * 协议级连通判定，宽松重试：偶发超时或刚被别的会话占用不代表秤离线。
     * 下发前置探测用它，避免把一次失败直接报成 "scale offline"。
     */
    private suspend fun reachable(drv: IScaleDriver, attempts: Int = PRECHECK_ATTEMPTS): Boolean {
        repeat(attempts) { i ->
            if (runCatching { drv.getStatus().getOrNull()?.online == true }.getOrDefault(false)) return true
            if (i < attempts - 1) delay(PRECHECK_RETRY_DELAY_MS)
        }
        return false
    }

    /**
     * Push PLUs to a set of devices concurrently. Returns one [BatchResult] per device.
     * [maxConcurrency] bounds simultaneous connections to avoid saturating the host.
     */
    suspend fun downloadToDevices(
        devices: Collection<ScaleDevice>,
        plus: List<PluItem>,
        maxConcurrency: Int = 4,
        /** 由 [prepareWrite] 生成：传入后跳过重复回收（一次回收同时产出差异预览与快照）。 */
        plans: Map<Long, WritePlan> = emptyMap(),
    ): Map<Long, BatchResult> = coroutineScope {
        val sem = Semaphore(maxConcurrency)
        devices.map { device ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    // 整个下发过程持有该秤的会话锁：心跳探测会跳过而不是抢连接
                    withDevice(device) { drv ->
                        // 协议级连通探测（UDP connect 无握手，connect() 成功不代表可达）
                        if (!reachable(drv)) {
                            audit("plu.download", device.id, tr("device.unreachable"), success = false)
                            device.id to BatchResult(total = plus.size, failed = plus.size,
                                errors = listOf(com.scaleplex.core.model.BatchError(device.id, null, tr("device.unreachable"))))
                        } else {
                            // 直接调用（未走 prepareWrite）时兜底保存一次秤端快照
                            if (plans[device.id] == null) {
                                runCatching { autoSnapshot(drv, device, "download") }
                                    .onFailure { log.warn("auto snapshot failed for {}: {}", device.id, it.message) }
                            }
                            val r = drv.downloadPluBatch(plus)
                            val result = r.getOrElse {
                                BatchResult(total = plus.size, failed = plus.size,
                                    errors = listOf(com.scaleplex.core.model.BatchError(device.id, null, it.message ?: "error")))
                            }
                            // 下发 PLU 后顺带对时：秤内时钟跟着本机走，省得现场再单独点「时间同步」。
                            // 部分品牌不支持（syncTime 返回 UnsupportedOperationException），
                            // 只记录不影响下发结果，也不会让整批判失败。
                            val clock = runCatching { drv.syncTime() }.getOrNull()
                            val clockNote = when {
                                clock == null -> "clock=error"
                                clock.isSuccess -> "clock=ok"
                                else -> "clock=skip"
                            }
                            audit(
                                "plu.download", device.id,
                                "total=${plus.size} success=${result.success} failed=${result.failed} " +
                                    "snapshot=${plans[device.id]?.snapshotId ?: "auto"} $clockNote",
                                result.allOk,
                            )
                            device.id to result
                        }
                    }
                }
            }
        }.awaitAll().toMap().also { results ->
            // 下发历史落库：此前只存在 AppState 内存里，重启即丢，也没有失败重试入口
            runCatching {
                deployTaskDao.save(
                    deviceIds = devices.map { it.id },
                    pluNos = plus.map { it.pluNo },
                    total = results.values.sumOf { it.total },
                    success = results.values.sumOf { it.success },
                    failed = results.values.sumOf { it.failed },
                    detail = "devices=${devices.size}",
                )
            }.onFailure { log.warn("deploy task persist failed: {}", it.message) }
        }
    }

    /** Push PLUs to every scale in a group. */
    suspend fun downloadToGroup(groupId: Long, plus: List<PluItem>): Map<Long, BatchResult> =
        downloadToDevices(devicesInGroup(groupId), plus)

    /**
     * Push a label template to a set of devices concurrently, mirroring [downloadToDevices]
     * result semantics (one [BatchResult] per device, single record).
     */
    suspend fun downloadLabelToDevices(
        devices: Collection<ScaleDevice>,
        template: LabelTemplate,
        maxConcurrency: Int = 4,
    ): Map<Long, BatchResult> = coroutineScope {
        val sem = Semaphore(maxConcurrency)
        devices.map { device ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    withDevice(device) { drv ->
                        if (!reachable(drv)) {
                            device.id to BatchResult(total = 1, failed = 1,
                                errors = listOf(com.scaleplex.core.model.BatchError(device.id, null, tr("device.unreachable"))))
                        } else {
                            val r = drv.downloadLabelTemplate(template).fold(
                                onSuccess = { BatchResult.ok(total = 1) },
                                onFailure = { BatchResult.single(com.scaleplex.core.model.BatchError(device.id, null, it.message ?: "error")) },
                            )
                            device.id to r
                        }
                    }
                }
            }
        }.awaitAll().toMap()
    }

    /** Push a label template to every scale in a group. */
    suspend fun downloadLabelToGroup(groupId: Long, template: LabelTemplate): Map<Long, BatchResult> =
        downloadLabelToDevices(devicesInGroup(groupId), template)

    suspend fun syncTime(device: ScaleDevice): Result<Unit> =
        withDevice(device) { it.syncTime() }
            .also { r -> audit("time.sync", device.id, r.exceptionOrNull()?.message ?: "ok", r.isSuccess) }

    /** 读取秤内实时时钟（协议不支持时返回失败）。 */
    suspend fun readTime(device: ScaleDevice): Result<java.time.LocalDateTime> =
        withDevice(device) { it.readTime() }
            .also { r -> audit("time.read", device.id, r.getOrNull()?.toString() ?: "unsupported", r.isSuccess) }

    /** 读取秤内流水（与心跳共用会话锁，避免固件拒绝并发连接）。 */
    suspend fun readTradeLog(device: ScaleDevice): Result<List<TradeRecord>> =
        withDevice(device) { it.readTradeLog() }
            .also { r -> audit("trade.read", device.id, "count=${r.getOrNull()?.size ?: 0}", r.isSuccess) }

    /** 从秤回收 PLU（上传类命令，部分机型恒返回空集，见 [IScaleDriver.supportsUpload]）。 */
    suspend fun uploadPlu(device: ScaleDevice): Result<List<PluItem>> =
        withDevice(device) { it.uploadPlu() }
            .also { r ->
                val got = r.getOrNull().orEmpty()
                // 记下回收到哪些 PLU 号：现场「秤里有 1 号却回收不到」时能直接定位是秤端没返回还是解析丢了
                audit(
                    "plu.upload", device.id,
                    "count=${got.size} plu=${got.map { it.pluNo }.sorted().joinToString(",")}",
                    r.isSuccess,
                )
            }

    // ---- 写操作安全网：快照 / 差异预览 / 回滚 ----

    /**
     * 下发前的准备：一次秤端回收同时产出「差异预览」和「秤端快照」，避免重复读秤。
     * 回收为空时**不创建空快照**（否则回滚会把秤清成空的），并在 [WritePlan.warning] 里说明。
     */
    suspend fun prepareWrite(
        devices: Collection<ScaleDevice>,
        plus: List<PluItem>,
        reason: String = "download",
        maxConcurrency: Int = 4,
    ): Map<Long, WritePlan> = coroutineScope {
        val sem = Semaphore(maxConcurrency)
        devices.map { device ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    withDevice(device) { drv ->
                        val existing = if (drv.supportsUpload) {
                            runCatching { drv.uploadPlu().getOrNull() }.getOrNull().orEmpty()
                        } else emptyList()
                        var snapshotId: Long? = null
                        val warning = when {
                            !drv.supportsUpload -> "本机型不支持回收 PLU，无法生成快照与差异预览"
                            existing.isEmpty() -> "秤端回收为 0 条（或回收失败），未创建快照；本次操作无回滚保护"
                            !snapshotBeforeWrite -> "自动快照已关闭"
                            else -> {
                                snapshotId = snapshotDao.save(device.id, reason, existing)
                                audit("snapshot.saved", device.id, "reason=$reason count=${existing.size} id=$snapshotId")
                                ""
                            }
                        }
                        device.id to WritePlan(
                            deviceId = device.id,
                            snapshotId = snapshotId,
                            diff = diffPlu(existing, plus),
                            snapshotCount = existing.size,
                            warning = warning,
                        )
                    }
                }
            }
        }.awaitAll().toMap()
    }

    /** 直接调用 [downloadToDevices] 时的兜底快照（已走 prepareWrite 的不会重复执行）。 */
    private suspend fun autoSnapshot(drv: IScaleDriver, device: ScaleDevice, reason: String): Long? {
        if (!snapshotBeforeWrite || !drv.supportsUpload) return null
        val items = runCatching { drv.uploadPlu().getOrNull() }.getOrNull().orEmpty()
        if (items.isEmpty()) {
            audit("snapshot.skipped", device.id, "回收为空，$reason 未创建快照", success = false)
            return null
        }
        val id = snapshotDao.save(device.id, reason, items)
        audit("snapshot.saved", device.id, "reason=$reason count=${items.size} id=$id")
        return id
    }

    /** 手动「立即快照」，返回条数。空结果视为失败，绝不写入空快照。 */
    suspend fun captureSnapshot(device: ScaleDevice, reason: String = "manual"): Result<Int> = runCatching {
        withDevice(device) { drv ->
            if (!drv.supportsUpload) error("本机型不支持回收 PLU")
            val items = drv.uploadPlu().getOrThrow()
            if (items.isEmpty()) error("秤端回收结果为 0 条，无法确认快照完整性")
            val id = snapshotDao.save(device.id, reason, items)
            audit("snapshot.saved", device.id, "reason=$reason count=${items.size} id=$id")
            items.size
        }
    }

    fun snapshots(deviceId: Long? = null, limit: Int = 50): List<PluSnapshot> =
        snapshotDao.list(deviceId, limit)

    // ---- 寺冈秤内固件升级（原厂 Mini Programmer 链路） ----

    /** 固件包根目录：优先用设置值，否则自动探测原厂安装位置。 */
    fun digiFirmwareRoot(configured: String): java.io.File? {
        if (configured.isNotBlank()) return java.io.File(configured).takeIf { it.isDirectory }
        return com.scaleplex.driver.impl.digi.DigiFirmwareCatalog.defaultRoots().firstOrNull()
    }

    /** 扫描固件包（目录 + zip），按机型与版本排序。 */
    fun digiFirmwarePackages(configured: String): List<com.scaleplex.core.model.DigiFirmwarePackage> {
        val root = digiFirmwareRoot(configured) ?: return emptyList()
        return com.scaleplex.driver.impl.digi.DigiFirmwareCatalog.scan(root)
    }

    /**
     * 可切换的固件目录：自动探测根目录 + 其一级分组（`SM101升级文件` 等）。
     * 界面用它做下拉直选，选中后重新扫描该目录。
     *
     * 原厂常把同一套「升级文件」在多个盘符各放一份（C:/D:/E: 镜像），
     * 因此只取**第一个**确实分出多机型子目录的根，避免下拉里出现重复条目。
     */
    /**
     * 解析**单个**固件文件（不要求整包）。
     *
     * 现场常只拿到一个 `SM100const_CN_v216.txb`（64K 设置区）或 `.bin` 字库，
     * 不想为了刷它把整包都放进来。返回 null 表示不是可识别的固件文件。
     */
    fun digiFirmwareFile(path: String): com.scaleplex.core.model.DigiFirmwareFile? =
        runCatching {
            com.scaleplex.driver.impl.digi.DigiFirmwareCatalog.parse(java.io.File(path))
        }.getOrNull()

    fun digiFirmwareGroups(configured: String): List<String> {
        val roots = buildList {
            digiFirmwareRoot(configured)?.let { add(it) }
            addAll(com.scaleplex.driver.impl.digi.DigiFirmwareCatalog.defaultRoots())
        }.distinctBy { it.absolutePath }
        var fallback: List<String> = emptyList()
        roots.forEach { r ->
            val groups = com.scaleplex.driver.impl.digi.DigiFirmwareCatalog.firmwareGroups(r)
            if (groups.size > 1) return groups.map { it.absolutePath }
            if (fallback.isEmpty() && groups.isNotEmpty()) fallback = groups.map { it.absolutePath }
        }
        return fallback
    }

    /** 升级前置检查（型号 / 固件包 / 原厂工具 / 本机 IP / 秤端升级模式）。 */
    fun digiFirmwarePreflight(
        device: ScaleDevice,
        pkg: com.scaleplex.core.model.DigiFirmwarePackage?,
        configured: String,
    ): List<com.scaleplex.core.model.FirmwareCheck> =
        com.scaleplex.driver.impl.digi.DigiFirmwareUpdater.preflight(device, pkg, configured)

    /** 扫描 10.10.10.1~254，找出处于 `001 SCALE READY UPDATE` 的秤。 */
    suspend fun scanDigiUpgradeMode(): List<com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.UpgradeHost> =
        com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.scan()

    /**
     * **通用 IP 范围探测**（多品牌连接能力）。
     *
     * 与 [scanDigiUpgradeMode] 的固定 `10.10.10.x` 不同，这里探测任意起止 IP，
     * 端口覆盖寺冈 1321/1021、托利多 5001、佰伦斯 5002 等（见 `UNIVERSAL_PORTS`）。
     * 只做 TCP connect，不写秤。
     */
    suspend fun scanIpRange(
        startIp: String,
        endIp: String = "",
    ): List<com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.UpgradeHost> =
        com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.scanRange(startIp, endIp)

    /** 本机全部 IPv4，供范围输入框预填。 */
    fun localIpv4s(): List<String> =
        com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.allLocalIps()

    /**
     * 托利多内置刷写（UDP 5001）。
     *
     * 协议与帧映射见 [com.scaleplex.driver.impl.mettler.MettlerUdpFlasher]：
     * 请求 `[seq LE16][84B]`、应答 `06 + seq`，帧数据按 1KB 稀疏块从固件文件取。
     */
    suspend fun flashMettlerFirmware(
        ip: String,
        filePath: String,
        port: Int = com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.PORT,
        onProgress: (com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.Progress) -> Unit = {},
    ): com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.FlashResult =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val file = java.io.File(filePath)
            if (!file.isFile) {
                return@withContext com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.FlashResult(
                    false, 0, "固件文件不存在：$filePath",
                )
            }
            val bytes = runCatching { file.readBytes() }.getOrElse {
                return@withContext com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.FlashResult(
                    false, 0, "读取固件失败：${it.message}",
                )
            }
            com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.flash(ip, bytes, port, onProgress)
                .also { r ->
                    audit(
                        "firmware.mettler", null,
                        "ip=$ip file=${file.name} size=${bytes.size} frames=${r.frames} " +
                            "ok=${r.ok} elapsed=${"%.1f".format(r.elapsedSec)}s " +
                            "msPerFrame=${"%.1f".format(r.msPerFrame)} " +
                            "retrans=${r.retransmits} ${r.error}",
                        success = r.ok,
                    )
                }
        }

    /**
     * bPlus 下位机固件刷写（**ARTS / XML over TCP 3001**，与 bCom/RL00 的 UDP 5001 分块完全不同）。
     *
     * 一次事务把整片 S-record（`.mot`，首行 `$Firmware for …`）塞进 `<Firmware>` 发过去，
     * 秤边收边写 Flash（实测 5.77MB 约 65 秒），收完回 `MessageType="Response"`。
     * 刷完可选回读模块信息确认新版本（`verifyVersion`）。
     */
    suspend fun flashMettlerArtsFirmware(
        ip: String,
        filePath: String,
        port: Int = com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.PORT,
        verifyVersion: Boolean = true,
        onProgress: (com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.Progress) -> Unit = {},
    ): com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.Result =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val file = java.io.File(filePath)
            val r = com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.flash(
                ip, file, port, onProgress, verifyVersion,
            )
            audit(
                "firmware.bplus", null,
                "ip=$ip file=${file.name} size=${r.bytes} ok=${r.ok} " +
                    "elapsed=${"%.1f".format(r.elapsedSec)}s version=${r.version} " +
                    "image=${r.imageVersion} ${r.error}",
                success = r.ok,
            )
            r
        }

    /**
     * 该文件是不是 bPlus 固件——决定走 ARTS 3001 还是 UDP 5001。
     *
     * 认两种：S-record 文本（`.mot`，首行 `$Firmware for …`），以及**原厂 zip 整包**
     * （`bplus通用1.3.zip`，里面有 `Firmware/` 下的 `.mot`）。
     */
    fun isMettlerArtsFirmware(filePath: String): Boolean = runCatching {
        com.scaleplex.driver.impl.mettler.MettlerArtsFirmware
            .looksLikeFirmware(java.io.File(filePath).readBytes())
    }.getOrDefault(false)

    /** 读 bPlus 秤的模块信息（ARTS `ReadAll ModuleInformation`）：机型 / 固件版本 / 镜像版本。 */
    suspend fun readMettlerArtsModules(
        ip: String,
        port: Int = com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.PORT,
    ): Result<com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.Modules> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.scaleplex.driver.impl.mettler.MettlerArtsFirmware.readModules(ip, port)
        }

    /**
     * 请求托利多秤重启进入「更新模式」（TCP 3001，18 字节命令）。
     *
     * 命令按机型区分（见 [com.scaleplex.driver.impl.mettler.MettlerInfoClient.UpdateFrame]）：
     * bCom230 点阵 / bCom 数字版进**以太网**更新模式，RL00 进串口。不写 Flash、不改配置。
     */
    suspend fun requestMettlerUpdateMode(
        ip: String,
        frame: com.scaleplex.driver.impl.mettler.MettlerInfoClient.UpdateFrame =
            com.scaleplex.driver.impl.mettler.MettlerInfoClient.UpdateFrame.BCOM230_ETHERNET,
    ): Result<Unit> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.scaleplex.driver.impl.mettler.MettlerInfoClient.enterUpdateMode(ip, frame = frame)
    }

    /**
     * 秤是否已经进入 UDP 更新模式（能应答 seq0 帧的 `06`）。
     *
     * 只发一帧完整 1026 字节（**不发短包/空包**，会打崩秤）；
     * 用于「发完进入模式命令后确认就绪」，就绪了再开始刷写。
     */
    suspend fun probeMettlerUpdateMode(
        ip: String,
        port: Int = com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.PORT,
        timeoutMs: Int = 600,
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.probe(ip, port, timeoutMs).isSuccess
    }

    /**
     * 读取托利多秤的设备信息（TCP 3001，只读）：秤号 / 部门 / Boot 版本 / 应用版本。
     *
     * 2026-12-05 从 `Scale Manager` 抓包还原，用来在刷写前后核对型号与版本。
     */
    suspend fun readMettlerInfo(
        ip: String,
    ): Result<com.scaleplex.driver.impl.mettler.MettlerInfoClient.Info> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.scaleplex.driver.impl.mettler.MettlerInfoClient.read(ip)
        }

    /** 本机是否已进入 10.10.10.x 网段（原厂硬性要求）。 */
    fun digiUpgradeLocalReady(): Boolean =
        com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.localReady()

    /** 本机 10.10.10.x 地址列表，用于界面提示。 */
    fun digiUpgradeLocalIps(): List<String> =
        com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery.localUpgradeIps()

    /** 升级模式 FTP 连通性自检（只登录，不写数据）。 */
    fun probeDigiUpgradeFtp(ip: String): Result<String> =
        com.scaleplex.driver.impl.digi.DigiFtpFlasher.probe(ip)

    /** 原生刷写：TCP 1321 上走最小 FTP（USER ste / PASS digiscale / TYPE I / STOR）。 */
    suspend fun flashDigiFirmware(
        ip: String,
        model: String,
        pkg: com.scaleplex.core.model.DigiFirmwarePackage,
        skipBoot: Boolean = false,
        onProgress: (com.scaleplex.driver.impl.digi.DigiFtpFlasher.Progress) -> Unit = {},
        allowHey: Boolean = false,
    ): com.scaleplex.driver.impl.digi.DigiFtpFlasher.FlashResult = runCatching {
        // 刷写是同步阻塞的 socket 会话（1024K 可能要几十秒）。必须切到 IO，
        // 否则 Compose 主线程被占住，进度条一直停在 0、结果也刷不出来。
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.scaleplex.driver.impl.digi.DigiFtpFlasher.flash(ip, model, pkg, skipBoot, onProgress, allowHey)
        }
    }.getOrElse {
        com.scaleplex.driver.impl.digi.DigiFtpFlasher.FlashResult(
            ok = false, written = 0, failed = 0, error = it.message ?: "flash failed",
        )
    }.let { r ->
        // 逐文件失败时 error 是空的，把服务器的原话带出来（如 553 File name not allowed），
        // 否则界面只剩「failed=4」，无法判断是路径不对、秤不在升级模式还是写保护。
        if (r.ok || r.error.isNotBlank()) r
        else r.copy(error = firstServerRejection(r.perFile) ?: "failed=${r.failed}")
    }.also { r ->
        audit(
            "firmware.flash", null,
            "ip=$ip model=$model pkg=${pkg.name} v${pkg.version} ok=${r.ok} written=${r.written} failed=${r.failed}" +
                " allowHey=$allowHey" + (if (r.error.isBlank()) "" else " reason=${r.error}"),
            success = r.ok,
        )
    }

    /** 取第一条被判失败的服务器应答（`STOR <目标> -> 5xx ...`）。 */
    private fun firstServerRejection(perFile: List<Pair<String, String>>): String? =
        perFile.firstOrNull { it.second.contains("-> 4") || it.second.contains("-> 5") }?.second
            ?: perFile.firstOrNull { it.second.startsWith("done ->", true) && !it.second.contains("-> 2") }?.second

    /**
     * 连通自检：只做 `220 → USER → PASS → TYPE I`，**不发 `PORT` / `STOR`**。
     *
     * 旧实现发完 `STOR` 立刻断开、不建数据连接，秤会一直卡在「等待数据连接」，
     * 之后所有 `PORT` 无响应（真机 `EB19 ERROR ETHERNET`），必须断电才能清。
     */
    fun probeDigiStor(
        ip: String,
        model: String,
        kind: com.scaleplex.core.model.FirmwareFileKind = com.scaleplex.core.model.FirmwareFileKind.MAIN,
    ): Result<String> = com.scaleplex.driver.impl.digi.DigiFtpFlasher.probeStor(ip, model, kind)
        .also { r ->
            audit(
                "firmware.probeStor", null,
                "ip=$ip model=$model ${r.getOrElse { it.message ?: "failed" }}",
                success = r.isSuccess,
            )
        }

    /** 启动原厂升级工具并记录审计。 */
    fun launchDigiProgrammer(
        device: ScaleDevice,
        pkg: com.scaleplex.core.model.DigiFirmwarePackage?,
        configured: String,
    ): Result<java.io.File> = runCatching {
        val exe = com.scaleplex.driver.impl.digi.DigiFirmwareUpdater.launchProgrammer(configured).getOrThrow()
        audit(
            "firmware.launch", device.id,
            "${device.model} ${pkg?.let { "pkg=${it.name} v${it.version}" } ?: "pkg=-"} tool=${exe.absolutePath}",
        )
        exe
    }

    fun deleteSnapshot(id: Long): Boolean = snapshotDao.delete(id) > 0

    /**
     * 一键回滚：先保存回滚前状态（防止回滚把情况弄更糟），再清空 + 整批写回，最后逐条回读校验。
     * 校验只比对货号/品名/单价——不同品牌回收能拿到的字段集合不同，全字段比对会误报。
     */
    suspend fun restoreSnapshot(snapshotId: Long): Result<RestoreReport> = runCatching {
        val snap = snapshotDao.get(snapshotId) ?: error("快照不存在: $snapshotId")
        val device = getDevice(snap.deviceId) ?: error("快照对应的设备已删除: ${snap.deviceId}")
        val items = snap.items
        withDevice(device) { drv ->
            runCatching { drv.uploadPlu().getOrNull() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                snapshotDao.save(device.id, "before-rollback", it)
            }
        }
        withDevice(device) { drv ->
            drv.deleteAllPlu().getOrThrow()
            if (items.isNotEmpty()) {
                val r = drv.downloadPluBatch(items).getOrThrow()
                if (r.failed > 0) error("回滚下发有 ${r.failed} 条失败")
            }
        }
        val actual = withDevice(device) { drv ->
            runCatching { drv.uploadPlu().getOrNull() }.getOrNull().orEmpty()
        }
        val onScale = actual.associateBy { it.pluNo }
        val missing = items.filterNot { it.pluNo in onScale }.map { it.pluNo }
        val mismatch = items.filter {
            val a = onScale[it.pluNo]
            a != null && (a.displayName.trim() != it.displayName.trim() || a.unitPrice != it.unitPrice)
        }.map { it.pluNo }
        val report = RestoreReport(items.size, actual.size, missing, mismatch)
        audit(
            "plu.rollback", device.id,
            "snapshot=$snapshotId expect=${report.expect} actual=${report.actual} " +
                "missing=${missing.size} mismatch=${mismatch.size}",
            report.ok,
        )
        report
    }

    /**
     * 清空秤内 PLU。默认必须先拿到秤端快照，否则拒绝执行（2026-11-30 误清空 976 条的教训）。
     * UI 在明确告知风险后可用 [allowUnsafe] 放行。
     */
    suspend fun deleteAllPlu(
        device: ScaleDevice,
        allowUnsafe: Boolean = false,
        /** 调用方已通过 [prepareWrite] 建好快照时置 true，避免重复读秤（友声全量回收约 23s）。 */
        snapshotReady: Boolean = false,
    ): Result<Unit> = runCatching {
            val snap: Result<Int> = when {
                snapshotReady -> Result.success(0)
                snapshotBeforeWrite -> captureSnapshot(device, "before-clear")
                else -> Result.failure(IllegalStateException("自动快照已关闭"))
            }
            if (!snapshotReady && requireSnapshotForDestructive && !allowUnsafe && snap.isFailure) {
                error("操作前无法保存秤端快照（${snap.exceptionOrNull()?.message}），" +
                    "已阻止清空以避免不可恢复的数据丢失")
            }
            withDevice(device) { it.deleteAllPlu().getOrThrow() }
            audit("plu.clear", device.id,
                "snapshot=${if (snapshotReady) "prepared" else snap.getOrNull() ?: "none"}")
        }.onFailure { audit("plu.clear", device.id, it.message ?: "failed", success = false) }

    /** 删除秤内单个 PLU，同样受快照保护。 */
    suspend fun deletePluOnDevice(
        device: ScaleDevice,
        pluNo: Int,
        allowUnsafe: Boolean = false,
    ): Result<Unit> = runCatching {
        val snap = if (snapshotBeforeWrite) captureSnapshot(device, "before-delete-$pluNo")
        else Result.failure(IllegalStateException("自动快照已关闭"))
        if (requireSnapshotForDestructive && !allowUnsafe && snap.isFailure) {
            error("操作前无法保存秤端快照（${snap.exceptionOrNull()?.message}），已阻止删除")
        }
        withDevice(device) { it.deletePlu(pluNo).getOrThrow() }
        audit("plu.delete", device.id, "plu=$pluNo snapshot=${snap.getOrNull() ?: "none"}")
    }.onFailure { audit("plu.delete", device.id, "plu=$pluNo ${it.message}", success = false) }

    // ---- 操作审计（operation_log 从 V1 就建表，此前全项目未接线） ----

    fun auditLog(limit: Int = 200) = opLog.recent(limit)

    private fun audit(action: String, deviceId: Long? = null, detail: String = "", success: Boolean = true) {
        runCatching { opLog.log(action, ACTOR, deviceId, detail.take(500), success) }
            .onFailure { log.warn("audit log failed: {}", it.message) }
    }

    private companion object {
        const val ACTOR = "local"
        /** 连续失败达到该次数才把设备判为离线（单次超时视为抖动）。 */
        const val OFFLINE_AFTER_FAILURES = 2

        /** 下发前置连通探测的最大尝试次数。 */
        const val PRECHECK_ATTEMPTS = 2

        /** 前置探测两次尝试之间的间隔。 */
        const val PRECHECK_RETRY_DELAY_MS = 400L
    }
}
