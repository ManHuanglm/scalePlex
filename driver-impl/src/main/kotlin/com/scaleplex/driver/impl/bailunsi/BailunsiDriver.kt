package com.scaleplex.driver.impl.bailunsi

import com.scaleplex.communication.CommEventBus
import com.scaleplex.communication.Transport
import com.scaleplex.communication.TransportFactory
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.driver.api.AbstractScaleDriver
import com.scaleplex.driver.api.ScaleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * 佰伦斯 / 佰仕特 BLS 条码秤驱动（TLB150A 等，真机标定 2026-12-01 @192.168.0.75）。
 *
 * - **在线探测**：纯 Kotlin UDP 5002 发 275B 开场帧，收 19B ACK 判在线（[BlsProtocol.probe]）。
 *   只读、毫秒级、不依赖任何外部工具，可安全进心跳。真机已验证。
 * - **PLU 下发**：BLS 数据帧的完整 ACK 握手未公开，改用官方 `MUABLS.exe` SDK 桥接
 *   （项目内 AclasBridge / RongtaPluBridge 同款做法）：生成 `BLSConfig.ini` +
 *   `BLSPLUFile/PLUData.txt` + `hk.txt`，运行 SDK，读回 `[RESULT]`。
 *   工具由 [com.scaleplex.app.ToolsDeployer] 释放到 `<dataDir>/tools/bailunsi/`。
 * - **上传类操作**：官方 SDK 仅提供下发，无回收/校时/流水接口；[supportsUpload] = false，
 *   相关方法明确报「本机型不支持」，避免把「0 条」误读成秤上没数据。
 *
 * 关于「回收那几项能不能补」的核查结论（2026-12-01，详见 README）：
 * 官方上位机（PLS30E）另带 Delphi 写的 32 位 COM 组件 `blcDevice.dll`，其类型库
 * （`{DDE16172-DDAF-489B-8006-26665FFBB767}`）确实暴露了 `Read`/`Write`/`SyncDateTime`
 * 以及 `ITPLU`/`ITDanRe`/`ITDayRe`/`ITXcLabel` 等接口——**协议层支持**回收、流水、校时、标签。
 * 但在独立宿主进程里实测不可靠：PLU 字段可读写，而连接类属性（Host/Port/Mode/TimeOut）
 * 多数抛 `E_UNEXPECTED`，`CheckStatus`/`Read` 恒 False，对象状态在两次调用间还不一致。
 * 该组件显然依赖上位机进程内的全局初始化状态，因此在拿到厂商的初始化说明/指令集之前，
 * 这里仍按「不支持」处理，而不是给出会失败的假实现。
 *
 * 注意：SDK 运行时会 bind 本机 **UDP 5002** 等秤应答，因此同一时刻只能有一个下发会话；
 * 本驱动用 `sdkLock` 串行化，且心跳探测使用随机本地端口，不占用 5002。
 */
class BailunsiDriver(
    private val device: ScaleDevice,
) : AbstractScaleDriver() {

    override val brand: ScaleBrand = ScaleBrand.BAILUNSI

    override val transport: Transport =
        TransportFactory.create(device, CommEventBus())

    /** 官方 SDK 只做下发，回收 PLU / 读流水均不可用。 */
    override val supportsUpload: Boolean get() = false

    private val port: Int = if (device.port > 0) device.port else BlsProtocol.DEFAULT_PORT

    /** UDP 无连接；真实可达性由 [getStatus] 的协议握手判定。 */
    override suspend fun connect(): Result<Unit> = Result.success(Unit)
    override suspend fun disconnect(): Result<Unit> = Result.success(Unit)

    override suspend fun getStatus(): Result<ScaleStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val online = BlsProtocol.probe(device.ip, port)
            ScaleStatus(
                online = online,
                model = device.model.ifBlank { "TLB150A" },
                channel = if (online) "UDP:$port" else "",
                channelDetail = if (online) "BLS 握手帧 19B ACK（真机标定）"
                else "UDP $port 无应答（秤离线或未开启 BLS 服务）",
            )
        }
    }

    override suspend fun downloadPlu(plu: PluItem): Result<Unit> =
        downloadPluBatch(listOf(plu)).map { }

    /**
     * 批量下发：走官方 MUABLS.exe，保证秤端真实写入。
     * SDK 每次启动会扫描 `BLSConfig.ini` 里的全部 IP 并下发整个 PLUData.txt，
     * 因此这里按整批处理而非逐条调用。
     */
    override suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (list.isEmpty()) return@runCatching BatchResult.ok(0)
                val sdk = locateSdk()
                    ?: error("佰伦斯工具目录未找到（需 MUABLS.exe，可用系统属性 " +
                        "$TOOLS_PATH_PROPERTY 指定，或重启应用由 ToolsDeployer 释放）")
                synchronized(sdkLock) { runSdk(sdk, list) }
            }
        }

    private fun runSdk(sdk: File, list: List<PluItem>): BatchResult {
        val work = Files.createTempDirectory("scaleplex-bls-").toFile()
        try {
            // 把 EXE 复制到工作目录：SDK 用相对路径读 ini/PLU 文件，兼容 CWD 与 StartupPath
            val exe = File(work, SDK_EXE).also { sdk.copyTo(it, overwrite = true) }
            val pluDir = File(work, "BLSPLUFile").apply { mkdirs() }
            File(pluDir, "PLUData.txt").writeBytes(BlsProtocol.encodePluFile(list))
            File(pluDir, "hk.txt").writeBytes(BlsProtocol.encodeHotKeys(list))
            val ini = File(work, "BLSConfig.ini")
            ini.writeBytes(BlsProtocol.configIni(device.ip))

            val proc = ProcessBuilder(exe.absolutePath)
                .directory(work)
                .redirectErrorStream(true)
                .start()

            var finished = false
            var success = false
            var message = ""
            val deadline = System.currentTimeMillis() + SDK_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val (done, ok, msg) = BlsProtocol.parseResult(runCatching { ini.readBytes() }
                    .getOrDefault(ByteArray(0)))
                if (done) {
                    finished = true; success = ok; message = msg
                    break
                }
                if (proc.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                    // 进程已退出，再读一次结果文件（写入可能稍晚于进程退出）
                    Thread.sleep(150)
                    val (done2, ok2, msg2) = BlsProtocol.parseResult(runCatching { ini.readBytes() }
                        .getOrDefault(ByteArray(0)))
                    finished = done2; success = ok2; message = msg2
                    break
                }
            }
            if (proc.isAlive) proc.destroyForcibly()
            val output = runCatching { proc.inputStream.readBytes().toString(Charsets.UTF_8) }
                .getOrDefault("").take(200)

            check(finished) { "佰伦斯 SDK 下发超时或无结果（${SDK_TIMEOUT_MS}ms）$output" }
            check(success) { "佰伦斯下发失败: $message $output" }
            return BatchResult.ok(list.size)
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private fun locateSdk(): File? {
        System.getProperty(TOOLS_PATH_PROPERTY, "").takeIf { it.isNotBlank() }?.let {
            File(it, SDK_EXE).takeIf(File::exists)?.let { return it }
        }
        val dataDir = System.getProperty(DATA_DIR_PROPERTY, "").takeIf { it.isNotBlank() }
            ?: (System.getProperty("user.home") + File.separator + ".scaleplex")
        return File(dataDir, "tools${File.separator}bailunsi${File.separator}$SDK_EXE")
            .takeIf(File::exists)
    }

    // ---- 官方 SDK 未提供上传类命令 ----

    override suspend fun deletePlu(pluNo: Int): Result<Unit> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 无删除命令（可重新下发覆盖该 PLU 号）"))

    override suspend fun deleteAllPlu(): Result<Unit> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 无清空 PLU 命令"))

    override suspend fun uploadPlu(): Result<List<PluItem>> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持 PLU 回收（仅下发）"))

    override suspend fun readLabelFormats(): Result<List<com.scaleplex.core.model.LabelTemplate>> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持标签格式回收"))

    override suspend fun syncTime(): Result<Unit> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持远程校时（请在秤端设置）"))

    override suspend fun readTime(): Result<java.time.LocalDateTime> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持读取秤内时间"))

    override suspend fun downloadLabelTemplate(template: com.scaleplex.core.model.LabelTemplate): Result<Unit> =
        Result.failure(UnsupportedOperationException("佰伦斯标签模板需使用官方 Professional Version 上位机编辑下发"))

    override suspend fun readTradeLog(): Result<List<com.scaleplex.core.model.TradeRecord>> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持流水回收"))

    override suspend fun clearTradeLog(): Result<Unit> =
        Result.failure(UnsupportedOperationException("佰伦斯官方 SDK 不支持流水清空"))

    private companion object {
        const val SDK_EXE = "MUABLS.exe"
        const val TOOLS_PATH_PROPERTY = "scaleplex.bailunsi.tools"
        const val DATA_DIR_PROPERTY = "scaleplex.data.dir"
        const val SDK_TIMEOUT_MS = 90_000L
        const val POLL_MS = 250L

        /** 全局互斥：SDK 会独占本机 UDP 5002，同一时刻只允许一个下发会话。 */
        val sdkLock = Any()
    }
}
