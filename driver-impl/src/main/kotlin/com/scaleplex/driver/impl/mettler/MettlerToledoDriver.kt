package com.scaleplex.driver.impl.mettler

import com.scaleplex.communication.CommEventBus
import com.scaleplex.communication.Transport
import com.scaleplex.communication.TransportFactory
import com.scaleplex.core.model.BatchError
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.LabelTemplate
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.driver.api.AbstractScaleDriver
import com.scaleplex.driver.api.DeepStatusProbe
import com.scaleplex.driver.api.ScaleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File

/**
 * 托利多 METTLER_TOLEDO 驱动（基于梅特勒-托利多官方接口程序 MTScaleKey 1.00.028AB）。
 *
 * **无服务直连模式（默认，2026-11-30 真机 .233 bCom 打通）**：
 * 生成接口任务 XML（Task/Devices/Commands/Data，UTF-8），经 32 位 PowerShell 桥接调用
 * MTScaleAPI.dll 的 ExecuteTaskInFileW 执行，回读 TaskResult。DLL 在自身进程内直连秤的
 * 3001 端口，**不需要** MTScaleKey.exe（requireAdministrator，常驻 9898），也不要求管理员权限。
 * 前提：`MTScaleKey.config` 中 `ServerUsed=false` 且 DLL 同目录依赖齐全（见 ToolsDeployer）。
 *
 * 支持：在线检查(CheckOnline)、商品下发(Item Update)、商品回收(Item Read/ReadAll)、
 * 删除/清空(Item Delete/DeleteAll)、时间同步与读取(DeviceTime)、预置键(PresetDefinition)。
 * 流水（ReceiveTrade 推送 → 数据库）依赖 MTScaleKey 服务，直连模式下不可用，见 MT_TRADE_LOG_UNSUPPORTED。
 *
 * 前置条件：DLL 路径默认取内置工具链 `<dataDir>/tools/mettler`，可在系统设置中用
 * 系统属性 `scaleplex.mt.dll` 覆盖。
 */
class MettlerToledoDriver(
    private val device: ScaleDevice,
    override val transport: Transport = TransportFactory.create(device, CommEventBus()),
) : AbstractScaleDriver(), DeepStatusProbe {

    override val brand: ScaleBrand = ScaleBrand.METTLER_TOLEDO

    private val log = LoggerFactory.getLogger(MettlerToledoDriver::class.java)

    /**
     * **心跳快路径**：只做纯 Kotlin ARTS/端口探测，毫秒级，不加载任何 32 位 DLL。
     *
     * 2026-12-01 真机复核：旧实现每轮先跑 `checkOnlineViaDll()`（20s 超时），
     * 撞上心跳 8s 上限后协程被取消，即便 ARTS 随后算出在线结果也已被丢弃，
     * 反被记成失败并判离线。DLL CheckOnline 只在 [probeDeep]（手动扫描）里做。
     */
    override suspend fun getStatus(): Result<ScaleStatus> = withContext(Dispatchers.IO) {
        runCatching { probeArts() }
    }

    /**
     * **手动扫描深度探测**：先用 `MTScaleAPI.dll CheckOnline` 验证无服务直连主通道，
     * 失败再兜底 ARTS。仅由 `probeStatus(force = true)` 调用，不进心跳。
     */
    override suspend fun probeDeep(): Result<ScaleStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val model = device.model.ifBlank { "Mettler Toledo" }
            val viaDll = runCatching { checkOnlineViaDll() }.getOrDefault(false)
            if (viaDll) {
                log.info("Mettler {} online via MTScaleAPI.dll (direct, 手动扫描)", device.ip)
                return@runCatching ScaleStatus(
                    online = true,
                    model = model,
                    channel = "DLL(CheckOnline)",
                    channelDetail = "无服务直连 MTScaleAPI.dll CheckOnline 成功（手动扫描）",
                )
            }
            val direct = probeArts()
            direct.copy(
                channelDetail = "CheckOnline DLL 不可用，走 ARTS 兜底；" + direct.channelDetail,
            )
        }
    }

    /** 纯 Kotlin ARTS/端口探测，不依赖 DLL；返回带通道标注的 [ScaleStatus]。 */
    private fun probeArts(): ScaleStatus {
        val model = device.model.ifBlank { "Mettler Toledo" }
        // 沿用设备配置的超时（默认 connect 3000 / read 2000）；MettlerArtsProbe 内部
        // 已有 coerceIn(300,5000)。**不要再额外收紧**：现场部分秤 TCP 握手就要 ~2s，
        // 2026-12-01 复核时压到 2000ms 曾把 .233/.85 等误判为离线。
        val direct = MettlerArtsProbe.probe(device.ip, device.comm.connectTimeoutMs, device.comm.readTimeoutMs)
        val channel = when {
            !direct.alive -> ""
            direct.protocol == "ARTS" -> "ARTS"
            else -> "ARTS-TCP"
        }
        log.debug("Mettler {} ARTS probe={} channel={} {}", device.ip, direct.alive, channel, direct.detail)
        return ScaleStatus(
            online = direct.alive,
            model = model,
            channel = channel,
            channelDetail = direct.detail,
        )
    }

    /**
     * 用 MTScaleAPI.dll 做 CheckOnline（Control=Read）。
     * 真机校准 .233 bCom：`<CheckOnline><Status>1</Status>` = 在线，-1 = 离线。
     */
    private suspend fun checkOnlineViaDll(): Boolean {
        val taskId = MtScaleKeyXml.newTaskId()
        val taskDir = newTaskDir(taskId)
        File(taskDir, "DeviceList.xml")
            .writeText(MtScaleKeyXml.buildDeviceListXml(listOf(device), emptyMap()), Charsets.UTF_8)
        File(taskDir, "Task.xml")
            .writeText(
                MtScaleKeyXml.buildTaskXml(taskId, MtScaleKeyXml.TASK_TYPE_CHECK_ONLINE, "DeviceList.xml"),
                Charsets.UTF_8,
            )
        val resultFile = MtScaleKeyBridge.executeTask(taskDir, taskId, timeoutMs = 20_000).getOrElse { return false }
        val xml = resultFile.readText(Charsets.UTF_8)
        if (xml.contains("<TaskStatus>Error</TaskStatus>")) return false
        val dataFileName = MtScaleKeyXml.firstCommandDataFile(xml) ?: return false
        val dataXml = File(resultFile.parentFile, dataFileName).readText(Charsets.UTF_8)
        val status = MtScaleKeyXml.parseCheckOnlineStatus(dataXml) ?: return false
        return status >= 0
    }

    /** 读取秤内实时时钟（DeviceTime Control=Read，真机校准 .231 bComS）。 */
    override suspend fun readTime(): Result<java.time.LocalDateTime> = withContext(Dispatchers.IO) {
        runCatching {
            val taskId = MtScaleKeyXml.newTaskId()
            val taskDir = newTaskDir(taskId)
            File(taskDir, "DeviceList.xml").writeText(
                MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")), Charsets.UTF_8,
            )
            File(taskDir, "Commands.xml").writeText(
                MtScaleKeyXml.buildCommandsXml(listOf(MtCommand(MtScaleKeyXml.CMD_DEVICE_TIME, control = "Read"))),
                Charsets.UTF_8,
            )
            File(taskDir, "Task.xml").writeText(
                MtScaleKeyXml.buildTaskXml(taskId, MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"), Charsets.UTF_8,
            )
            val resultFile = MtScaleKeyBridge.executeTask(taskDir, taskId).getOrElse { throw IllegalStateException(it.message) }
            val xml = resultFile.readText(Charsets.UTF_8)
            val dataFileName = MtScaleKeyXml.firstCommandDataFile(xml)
                ?: error("DeviceTime 读取无数据文件（命令未执行成功）")
            val dataXml = File(resultFile.parentFile, dataFileName).readText(Charsets.UTF_8)
            MtScaleKeyXml.parseDeviceTime(dataXml) ?: error("DeviceTime 数据解析失败: ${dataXml.take(200)}")
        }
    }

    override suspend fun downloadPlu(plu: PluItem): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val results = downloadViaTask(listOf(plu), includePreset = plu.hotKey > 0)
            val r = results[device.id] ?: error("任务结果中缺少该秤的执行记录")
            if (!r.allOk) error("PLU ${plu.pluNo} 下发失败: ${r.errors.firstOrNull()?.message ?: "unknown"}")
            val verify = verifyLanded(listOf(plu))
            if (verify.isNotEmpty()) error("PLU ${plu.pluNo} 下发后回读校验失败：${verify.first()}")
        }
    }

    override suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val results = downloadViaTask(list, includePreset = list.any { it.hotKey > 0 })
            val base = results[device.id] ?: return@runCatching BatchResult(
                total = list.size, failed = list.size,
                errors = listOf(BatchError(device.id, null, "任务结果中缺少该秤的执行记录")),
            )
            if (!base.allOk) return@runCatching base
            // 任务返回 Succeeded 只代表秤收到：真机 .233 的价格要到 1~2s 后才可见，
            // 必须回读确认（否则又会是"软件显示成功、秤上没生效"）。
            val missing = verifyLanded(list)
            if (missing.isEmpty()) {
                base
            } else {
                BatchResult(
                    total = list.size,
                    success = list.size - missing.size,
                    failed = missing.size,
                    errors = missing.take(20).map { BatchError(device.id, it, "下发后回读未命中（秤端未落盘）") },
                )
            }
        }
    }

    /**
     * 回读校验：ReadAll 取回全量商品后比对货号是否存在且单价一致（分）。
     *
     * 真机 .233 校准：更新已有 PLU 立即生效，但**新建** PLU 的价格要 2~6s 才可见，
     * 因此最多轮询 4 轮、每轮间隔 2s（只重读未命中的那部分）。
     * @return 仍未命中的 PLU 号
     */
    private suspend fun verifyLanded(plus: List<PluItem>): List<Int> {
        val expect = plus.associate { it.pluNo to it.unitPrice }
        var pending = expect
        var missing = diffLanded(pending)
        var attempt = 0
        while (missing.isNotEmpty() && attempt < 3) {
            attempt++
            kotlinx.coroutines.delay(2000)
            pending = expect.filterKeys { it in missing }
            missing = diffLanded(pending)
        }
        return missing
    }

    private suspend fun diffLanded(expect: Map<Int, Long>): List<Int> {
        if (expect.isEmpty()) return emptyList()
        // Item Read 在「一批里有不存在的货号」时整条命令返回 DataNotFoundError 且不回写已找到的记录，
        // 所以回读校验优先走 ReadAll（一次拿全量再过滤），失败才退化为分块 Read。
        val all = runCatching { readAllItems() }.getOrElse {
            runCatching { readItemsByPluRange() }.getOrDefault(emptyList())
        }
        val found = all.associate { it.pluNo to it.unitPrice }
        return expect.filter { (pluNo, price) ->
            val actual = found[pluNo]
            // 读回 0 分 = 价格没落秤（新建记录时先有品名、价格稍后生效），同样算失败
            actual == null || (price > 0 && actual != price)
        }.keys.toList()
    }

    override suspend fun deletePlu(pluNo: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val dataFile = "Data_Delete.xml"
            val files = mutableMapOf(
                "DeviceList.xml" to MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")),
                "Commands.xml" to MtScaleKeyXml.buildCommandsXml(
                    listOf(MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Delete", dataFile = dataFile)),
                ),
                dataFile to MtScaleKeyXml.buildItemDataXml(listOf(PluItem(pluNo = pluNo))),
                "Task.xml" to MtScaleKeyXml.buildTaskXml(MtScaleKeyXml.newTaskId(), MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            )
            execute(files, total = 1).fold(
                onSuccess = { results ->
                    val r = results[device.id]
                    if (r == null || !r.allOk) error("删除 PLU $pluNo 失败: ${r?.errors?.firstOrNull()?.message ?: "无结果"}")
                },
                onFailure = { throw it },
            )
        }
    }

    override suspend fun deleteAllPlu(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val files = mapOf(
                "DeviceList.xml" to MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")),
                "Commands.xml" to MtScaleKeyXml.buildCommandsXml(
                    listOf(MtCommand(MtScaleKeyXml.CMD_ITEM, control = "DeleteAll")),
                ),
                "Task.xml" to MtScaleKeyXml.buildTaskXml(MtScaleKeyXml.newTaskId(), MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            )
            execute(files, total = 1).fold(
                onSuccess = { results ->
                    val r = results[device.id]
                    if (r == null || !r.allOk) error("清空 PLU 失败: ${r?.errors?.firstOrNull()?.message ?: "无结果"}")
                },
                onFailure = { throw it },
            )
        }
    }

    override suspend fun syncTime(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val files = mapOf(
                "DeviceList.xml" to MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")),
                "Commands.xml" to MtScaleKeyXml.buildCommandsXml(
                    listOf(MtCommand(MtScaleKeyXml.CMD_DEVICE_TIME, dataFile = "Data_Time.xml")),
                ),
                "Data_Time.xml" to MtScaleKeyXml.buildDeviceTimeDataXml(),
                "Task.xml" to MtScaleKeyXml.buildTaskXml(MtScaleKeyXml.newTaskId(), MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            )
            execute(files, total = 1).fold(
                onSuccess = { results ->
                    val r = results[device.id]
                    if (r == null || !r.allOk) error("时间同步失败: ${r?.errors?.firstOrNull()?.message ?: "无结果"}")
                },
                onFailure = { throw it },
            )
        }
    }

    override suspend fun uploadPlu(): Result<List<PluItem>> = withContext(Dispatchers.IO) {
        runCatching {
            // ReadAll 一次读全量（真机 .233 976 条约 2s）。个别型号若不支持则回落按 PLU 分块 Read。
            val all = runCatching { readAllItems() }.getOrDefault(emptyList())
            if (all.isNotEmpty()) return@runCatching all
            readItemsByPluRange()
        }
    }

    /** Item ReadAll：一次读全部商品；结果数据文件名取自 TaskResult 的 &lt;DataFile&gt;。 */
    private suspend fun readAllItems(): List<PluItem> {
        val taskId = MtScaleKeyXml.newTaskId()
        val taskDir = newTaskDir(taskId)
        val input = mapOf(
            "DeviceList.xml" to MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")),
            "Commands.xml" to MtScaleKeyXml.buildCommandsXml(listOf(MtCommand(MtScaleKeyXml.CMD_ITEM, control = "ReadAll"))),
            "Task.xml" to MtScaleKeyXml.buildTaskXml(taskId, MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
        )
        input.forEach { (name, content) -> File(taskDir, name).writeText(content, Charsets.UTF_8) }
        val resultFile = MtScaleKeyBridge.executeTask(taskDir, taskId).getOrElse { throw IllegalStateException(it.message) }
        val result = MtScaleKeyBridge.parseResult(resultFile, listOf(device), 1)[device.id]
        if (result == null || !result.allOk) error("回收 PLU 失败: ${result?.errors?.firstOrNull()?.message ?: "无结果"}")
        val outDir = resultFile.parentFile
        // DLL 把回收结果写成 GUID.xml，并在 TaskResult 的 <DataFile> 中给出文件名
        val resultText = resultFile.readText(Charsets.UTF_8)
        val dataName = Regex("<DataFile>([^<]+\\.xml)</DataFile>").find(resultText)?.groupValues?.get(1)
        val dataXml = dataName?.let { File(outDir, it).takeIf { f -> f.exists() }?.readText(Charsets.UTF_8) }
            ?: outDir.listFiles { f ->
                f.name != "TaskResult.xml" && f.name.endsWith(".xml") &&
                    runCatching { f.readText(Charsets.UTF_8).contains("<Item>") }.getOrDefault(false)
            }?.firstOrNull()?.readText(Charsets.UTF_8) ?: return emptyList()
        return MtScaleKeyXml.parseItemDataXml(dataXml)
    }

    /**
     * 按 PLU 号分块 Read（ReadAll 不可用时的通用回收路径）。
     *
     * 扫描上限默认 500（约 9 块、25s）；货号超过该范围的门店可用系统属性
     * `scaleplex.mt.pluScanMax` 调大（每 60 个号一块，单条约 40ms）。
     */
    private suspend fun readItemsByPluRange(): List<PluItem> {
        val max = System.getProperty("scaleplex.mt.pluScanMax", "500").toIntOrNull()?.coerceIn(1, 9999) ?: 500
        val chunk = 60
        val found = mutableListOf<PluItem>()
        (1..max step chunk).forEach { start ->
            val ids = start until minOf(start + chunk, max + 1)
            found += runCatching { readItems(ids) }.getOrDefault(emptyList())
        }
        return found
    }

    /** 读指定 PLU 集合（一次任务多条 Item Read）。 */
    private suspend fun readItems(ids: IntRange): List<PluItem> {
        val taskId = MtScaleKeyXml.newTaskId()
        val taskDir = newTaskDir(taskId)
        val dataXml = buildString {
            appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
            appendLine("<Data>")
            ids.forEach { appendLine("  <Item><PLU>$it</PLU></Item>") }
            appendLine("</Data>")
        }
        val input = mapOf(
            "DeviceList.xml" to MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml")),
            "Commands.xml" to MtScaleKeyXml.buildCommandsXml(
                listOf(MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Read", dataFile = "Data_Item.xml")),
            ),
            "Data_Item.xml" to dataXml,
            "Task.xml" to MtScaleKeyXml.buildTaskXml(taskId, MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
        )
        input.forEach { (name, content) -> File(taskDir, name).writeText(content, Charsets.UTF_8) }
        val resultFile = MtScaleKeyBridge.executeTask(taskDir, taskId).getOrElse { return emptyList() }
        // 读取结果直接覆盖同名数据文件（Data_Item.xml），也可能另存为新文件
        val out = File(resultFile.parentFile, "Data_Item.xml").takeIf { it.exists() }?.readText(Charsets.UTF_8)
            ?: resultFile.parentFile.listFiles { f ->
                f.name != "TaskResult.xml" && f.name.endsWith(".xml") &&
                    runCatching { f.readText(Charsets.UTF_8).contains("<Item>") }.getOrDefault(false)
            }?.firstOrNull()?.readText(Charsets.UTF_8)
            ?: return emptyList()
        return MtScaleKeyXml.parseItemDataXml(out)
    }

    override suspend fun readLabelFormats(): Result<List<LabelTemplate>> =
        Result.failure(
            UnsupportedOperationException(
                "托利多标签格式由专用编辑器维护（VisEdit/bLabel/SmartLabel），" +
                    "请在设备列表点击「标签编辑」打开对应编辑器设计下发，暂不支持回收",
            ),
        )

    override suspend fun downloadLabelTemplate(template: LabelTemplate): Result<Unit> =
        Result.failure(
            UnsupportedOperationException(
                "托利多标签格式由各型号专用编辑器维护（RL00=VisEdit，bCom/bPro=bLabel，" +
                    "bPlus/FreshBase/bComS=SmartLabel），请在设备列表点击「标签编辑」设计并下发；" +
                    "ScalePlex 通过 Item.LabelFormatID 引用秤内既有标签号",
            ),
        )

    override suspend fun readTradeLog(): Result<List<TradeRecord>> =
        Result.failure(
            UnsupportedOperationException(MT_TRADE_LOG_UNSUPPORTED),
        )

    override suspend fun clearTradeLog(): Result<Unit> =
        Result.failure(UnsupportedOperationException(MT_TRADE_LOG_UNSUPPORTED))

    // ---- 内部：任务组装与执行 ----

    /** 组装"下发数据"任务：Item Delete(本批 PLU) + Item Update，执行并解析结果。 */
    private suspend fun downloadViaTask(
        plus: List<PluItem>,
        priceDecimals: Int = 2,
        includePreset: Boolean,
    ): Map<Long, BatchResult> {
        val taskId = MtScaleKeyXml.newTaskId()
        val files = mutableMapOf<String, String>()
        files["Data_Item.xml"] = MtScaleKeyXml.buildItemDataXml(plus, priceDecimals)
        files["Data_Delete.xml"] = MtScaleKeyXml.buildDeleteDataXml(plus)
        val commands = mutableListOf(
            // 覆盖已有 PLU 的正确写法（2026-11-30 真机 .233 校准）：
            // ClearData=true 会清空整张 PLU 表（接口文档 §3.3「先把秤内对应数据清空后再下发」），
            // 绝不能用于常规下发；而 Update 单独使用又不会覆盖已存在记录。
            // 先 Delete 再 Update，两个命令在同一 Task 内顺序执行，删不存在的 PLU 也不会报错。
            MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Delete", dataFile = "Data_Delete.xml"),
            MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Update", dataFile = "Data_Item.xml", clearData = false),
        )
        if (includePreset) {
            files["Data_Preset.xml"] = MtScaleKeyXml.buildPresetDataXml(plus)
            commands += MtCommand(MtScaleKeyXml.CMD_PRESET, control = "Update", dataFile = "Data_Preset.xml")
        }
        files["Commands.xml"] = MtScaleKeyXml.buildCommandsXml(commands)
        files["DeviceList.xml"] = MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(device.id to "Commands.xml"))
        files["Task.xml"] = MtScaleKeyXml.buildTaskXml(taskId, MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml")
        return execute(files, total = plus.size).getOrElse { throw IllegalStateException(it.message) }
    }

    /** 写入任务文件并执行，解析 TaskResult。 */
    private suspend fun execute(files: Map<String, String>, total: Int): Result<Map<Long, BatchResult>> {
        val taskId = Regex("<TaskID>(.*?)</TaskID>").find(files["Task.xml"] ?: "")?.groupValues?.get(1)
            ?: MtScaleKeyXml.newTaskId()
        val taskDir = newTaskDir(taskId)
        files.forEach { (name, content) ->
            File(taskDir, name).writeText(content, Charsets.UTF_8)
        }
        log.info("MT task {} -> {} device={} model={} ip={}", taskId, taskDir.absolutePath, device.name, device.model, device.ip)
        val resultFile = MtScaleKeyBridge.executeTask(taskDir, taskId).getOrElse { return Result.failure(IllegalStateException(it.message)) }
        return Result.success(MtScaleKeyBridge.parseResult(resultFile, listOf(device), total))
    }

    private fun newTaskDir(taskId: String): File =
        File(System.getProperty("java.io.tmpdir"), "scaleplex-mt$taskId").apply { mkdirs() }
}

/**
 * 托利多流水说明（2026-11-30 复核结论，避免再误以为是"没实现"）：
 * 流水不是"从秤里拉"，而是秤端按 `<ReceiveTrade>` 配置**主动推送**到 PC（TCP 2305 / UDP 5001），
 * 由 MTScaleKey 的 ReceiveTrade 组件写入数据库（表 Details/NoCashDetail/CashTotal）。
 * 无服务直连用的 MTScaleAPI.dll 里没有 ReceiveTrade 组件（TaskType=99 设置
 * `ReceiveTrade.DatabaseSettings.*` 直接返回 ProgramError），所以三个动作缺一不可：
 * ① 以管理员启动 MTScaleKey.exe（或注册开机自启的计划任务）；
 * ② 在 MTScaleKey 里配置流水数据库（PostgreSQL/MySQL/SQL Server/SQLite 之一）；
 * ③ 在秤端把流水上传目标指到本机 2305 端口。
 * 商品/时间/删除/回收已在直连模式下全部可用，不受此限制。
 */
private const val MT_TRADE_LOG_UNSUPPORTED =
    "托利多流水为秤端主动推送（ReceiveTrade → TCP 2305），需同时满足：①以管理员启动 MTScaleKey 服务、" +
        "②在 MTScaleKey 中配置流水数据库、③秤端把流水上传目标指向本机 2305。" +
        "商品下发/回收/删除/校时已可在无服务直连模式下使用，不受影响"
