package com.scaleplex.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.scaleplex.app.capture.PacketCapture
import com.scaleplex.communication.CommEventBus
import com.scaleplex.core.model.DeviceRuntime
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.ScaleConfig
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.db.Database
import com.scaleplex.service.ConfigService
import com.scaleplex.service.CategoryService
import com.scaleplex.service.LabelService
import com.scaleplex.service.PluService
import com.scaleplex.service.ScaleService
import com.scaleplex.service.TradeLogService
import com.scaleplex.service.TradePushReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** 单台秤心跳探测的超时上限：慢秤不得拖住整轮 coroutineScope。 */
private const val PROBE_TIMEOUT_MS = 8_000L
/** 已判定离线的秤在该窗口内降频探测，避免每轮都对不可达主机做完整超时等待。 */
private const val OFFLINE_BACKOFF_MS = 30_000L

/**
 * 左侧导航的页面索引（顺序必须与 [com.scaleplex.app.ui] 里的 `NAV_ITEMS` 一致）。
 * 用常量替代裸数字，新增页面时只改这一处。
 */
object Tabs {
    const val OVERVIEW = 0
    const val GOODS = 1
    const val LABEL = 2
    const val DEVICES = 3
    const val TRADE = 4
    const val DEPLOY = 5
    const val CONSOLE = 6
    const val REPORT = 7
    const val FIRMWARE = 10
    /** 抓包调试页（独立工作台，非弹窗）。 */
    const val CAPTURE = 11
    const val SETTINGS = 8
    const val OPS = 9
}

/**
 * Top-level application state shared across the UI. Holds the service singletons,
 * the live device-status map and UI-level flags (theme, selected tab).
 */
class AppState(
    val db: Database,
    val configService: ConfigService,
    config: ScaleConfig,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val commBus = CommEventBus()

    /** 抓包调试页共用的捕获引擎：跨页面存活，切走页面不停抓。 */
    val capture = PacketCapture(commBus)

    val pluService = PluService(db)
    val categoryService = CategoryService(db)
    val scaleService = ScaleService(db)
    val labelService = LabelService(db)
    val tradeLogService = TradeLogService(db)

    /**
     * 托利多流水推送接收器：**TCP + UDP 双栈**监听（默认 2305）。
     * 现场实测秤端每 10~30 秒向本机 UDP 2305 推送 ARTS `NetworkExploration Publish`
     * 设备发布帧，接收器会结构化落 `arts_device_publish`；交易明细帧按 `Details`
     * 字段解析后增量写入本地流水库，无法识别的二进制帧只留档。
     */
    val tradePushReceiver = TradePushReceiver(
        db, tradeLogService,
        deviceResolver = { ip -> scaleService.devices().firstOrNull { it.ip == ip }?.id },
    )

    var config: ScaleConfig by mutableStateOf(config)
    var darkMode by mutableStateOf(config.darkMode)

    /** 窗口底色：与 Theme 的 background 令牌保持一致（浅色 #F6FAFB / 深色 #0E1416）。 */
    val bgColor get() = if (darkMode) androidx.compose.ui.graphics.Color(0xFF0E1416)
                        else androidx.compose.ui.graphics.Color(0xFFF6FAFB)

    /** 切换深色模式并持久化到配置（app_config.darkMode）。 */
    fun applyDarkMode(enabled: Boolean) {
        darkMode = enabled
        config = config.copy(darkMode = enabled)
        configService.save(config)
    }

    /**
     * 侧栏折叠：只显示图标的窄导航栏。窗口变窄时由 `compact` 强制折叠，
     * 用户手动折叠的状态单独持久化（app_config.navCollapsed），两者互不覆盖。
     */
    var navCollapsed by mutableStateOf(config.navCollapsed)

    fun toggleNavCollapsed() {
        navCollapsed = !navCollapsed
        config = config.copy(navCollapsed = navCollapsed)
        configService.save(config)
    }

    /** Selected left-tab index. */
    var selectedTab by mutableStateOf(0)

    /**
     * 顶栏全局搜索请求：写入后由 PLU 面板消费（填入搜索框）并置空，
     * 避免把 PLU 面板的内部筛选状态提升到全局。
     */
    var pluSearchRequest by mutableStateOf<String?>(null)

    /** 顶栏搜索框文本（跨页面保留，与设计稿一致）。 */
    var globalKeyword by mutableStateOf("")

    /** 顶栏搜索输入：仅在商品档案页即时过滤，不改变当前页面。 */
    fun onGlobalSearch(text: String) {
        globalKeyword = text
        if (selectedTab == Tabs.GOODS) pluSearchRequest = text
    }

    /** 顶栏搜索回车：跳转到商品档案并过滤。 */
    fun submitGlobalSearch(text: String) {
        globalKeyword = text
        pluSearchRequest = text
        selectedTab = Tabs.GOODS
    }

    // ---- 下发任务与日志（总览 / 下发任务 / 调试终端 共享） ----

    /** 下发任务队列（内存态，随会话推进）。结果同时落库到 deploy_task，见 ScaleService。 */
    val deployTasks = androidx.compose.runtime.mutableStateListOf<DeployTask>()

    /** 正在执行的下发协程，供「停止当前下发」取消。 */
    private val activeDeployJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    fun registerDeployJob(job: Job) {
        activeDeployJobs.entries.removeIf { it.value.isCompleted }
        activeDeployJobs[java.util.UUID.randomUUID().toString()] = job
    }

    fun cancelDeployJobs(): Int {
        var n = 0
        activeDeployJobs.values.forEach { if (it.isActive) { it.cancel(); n++ } }
        activeDeployJobs.clear()
        return n
    }

    /** 下发明细日志。 */
    val deployLogs = androidx.compose.runtime.mutableStateListOf<DeployLogLine>()

    /** 最近一次下发完成时间（状态栏展示）。 */
    var lastSyncText by mutableStateOf("-")

    fun addDeployLog(text: String, tone: DeployLogTone = DeployLogTone.Info) {
        deployLogs.add(DeployLogLine(java.time.LocalTime.now(), text, tone))
        if (deployLogs.size > 500) deployLogs.removeAt(0)
    }

    fun upsertDeployTask(task: DeployTask) {
        val idx = deployTasks.indexOfFirst { it.id == task.id }
        if (idx >= 0) deployTasks[idx] = task else deployTasks.add(0, task)
    }

    /** Live runtime status per device id (observable map), refreshed by the heartbeat poller. */
    val deviceRuntimes = mutableStateMapOf<Long, DeviceRuntime>()

    private var heartbeatJob: Job? = null

    /** 上次探测超时/跳过的时刻，用于离线秤退避。 */
    private val offlineProbeAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /**
     * 周期心跳：按配置间隔对每台秤做协议级状态探测（getStatus 应答判定在线），
     * 避免以 UDP connect 误判在线。每批探测并行执行并等待全部完成后再进入下一轮，
     * 避免同设备探测重叠。
     */
    fun startHeartbeatPolling() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            while (isActive) {
                val devices = scaleService.devices()
                syncRuntimes(devices)
                coroutineScope {
                    devices.forEach { dev ->
                        launch {
                            // 单台秤探测失败（离线/未注册驱动）不应中断整轮心跳；
                            // null = 该秤正在下发/校时，本轮跳过，保留上次状态（不误判离线）
                            val now = System.currentTimeMillis()
                            val lastFail = offlineProbeAt[dev.id] ?: 0L
                            if (lastFail > 0 && now - lastFail < OFFLINE_BACKOFF_MS &&
                                deviceRuntimes[dev.id]?.status == DeviceStatus.OFFLINE
                            ) {
                                return@launch // 离线秤退避，避免每轮都等满超时
                            }
                            // withTimeout 截断慢秤：一次 23s 的全量回收会把整轮心跳拖到下一轮。
                            //
                            // 修复（2026-12-01）：以前超时后 rt=null 只写退避时间戳、既不累加失败
                            // 也不更新状态，秤「从未探测成功却一直显示在线」。现在严格区分三种结果：
                            //   ① 超时/异常 → 计一次真实失败（达阈值判离线，离线退避才生效）
                            //   ② 正常 null  → 会话忙被跳过，原样保留状态（不计失败）
                            //   ③ 非 null    → 更新为探测返回的真实状态
                            val outcome = runCatching {
                                withTimeout(PROBE_TIMEOUT_MS) { scaleService.probeStatus(dev) }
                            }
                            val rt = outcome.getOrNull()
                            when {
                                outcome.isFailure -> {
                                    val reason = outcome.exceptionOrNull()?.message ?: "探测异常"
                                    deviceRuntimes[dev.id] = scaleService.recordProbeFailure(dev, reason)
                                    offlineProbeAt[dev.id] = now
                                }
                                rt == null -> { /* 会话忙，本轮跳过 */ }
                                else -> {
                                    offlineProbeAt.remove(dev.id)
                                    deviceRuntimes[dev.id] = rt
                                }
                            }
                        }
                    }
                }
                delay(config.heartbeatIntervalMs.coerceAtLeast(2000).toLong())
            }
        }
    }

    /**
     * 运行时状态表与设备表保持一致：移除已删除设备、为新增设备补默认状态，
     * 保证界面上的设备总数在首轮探测尚未返回时也准确。
     */
    private fun syncRuntimes(devices: List<ScaleDevice>) {
        val ids = devices.map { it.id }.toSet()
        deviceRuntimes.keys.toList().forEach { id ->
            if (id !in ids) deviceRuntimes.remove(id)
        }
        devices.forEach { dev ->
            if (deviceRuntimes[dev.id] == null) deviceRuntimes[dev.id] = DeviceRuntime(dev)
        }
    }

    fun applyConfig(cfg: ScaleConfig) {
        config = cfg
        configService.save(cfg)
        commBus.rawCaptureEnabled.set(cfg.rawPacketLog)
    }

    /** 立即执行一轮协议级在线探测（侧边栏手动刷新用，不等待心跳周期）。 */
    fun refreshDeviceStatus() {
        scope.launch {
            val devices = scaleService.devices()
            syncRuntimes(devices)
            coroutineScope {
                devices.forEach { dev ->
                    launch {
                        // 手动扫描：排队等会话锁并返回真实结果（force = true）
                        runCatching { scaleService.probeStatus(dev, force = true) }.getOrNull()
                            ?.let { deviceRuntimes[dev.id] = it }
                    }
                }
            }
        }
    }

    /**
     * 启动自动下发（参考银豹"自动下发"）：配置开启时，稍等心跳首轮探测后
     * 向全部启用秤下发一次全量 PLU，结果仅记录日志，不打扰用户。
     */
    fun startAutoDownloadIfNeeded() {
        if (!config.autoDownload) return
        val job = scope.launch {
            delay(5000)
            scaleService.downloadToDevices(
                scaleService.devices().filter { it.enabled },
                pluService.all(),
            )
        }
        registerDeployJob(job)
    }

    fun currentDevice(id: Long): ScaleDevice? = scaleService.getDevice(id)

    fun shutdown() {
        capture.stopAll()
        scope.cancel()
    }
}
