package com.scaleplex.driver.impl.mettler

import com.scaleplex.core.model.BatchError
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.ScaleDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * MTScaleKey 32 位原生 DLL 桥接器。
 *
 * MTScaleAPI.dll 为 32 位 VC++ 库（`extern "C" __stdcall ExecuteTaskInFileW`），64 位 JVM
 * 无法进程内加载——通过系统自带的 32 位 PowerShell（SysWOW64）以 P/Invoke 方式调用，
 * 任务以 UTF-8 XML 文件交互，执行完读取 TaskResult 文件解析结果。
 *
 * **无服务直连模式（2026-11-30 真机确认）**：MTScaleKey.config 中
 * `<GeneralSettings><ServerUsed>false</ServerUsed>` 时，DLL 在自身进程内直接与秤通讯，
 * **不需要** MTScaleKey.exe（requireAdministrator，常驻 localhost:9898）。
 * 前提是**整套依赖 DLL 齐全**（MTScalebCom/MTScaleRL00/MTScalebTwin/CheckOnline/
 * DeviceExplore/TransferData/TransferEth…），缺任何一个都会退化成
 * `ServiceError / ConnectServer Error`——这正是早期"必须装中间件"误判的根因。
 *
 * 执行细节（真机校准）：
 * - 任务工作区由 DLL 自行创建于 `CWD/Data/<TaskID>/{Input,Output}`，结果文件是
 *   `Data/<TaskID>/Output/TaskResult.xml`（不是我们传入的 OutputFile 路径）；
 * - `ExecuteTaskInFileW(..., synch=true)` 对**慢任务**会提前返回 false（任务仍在后台线程跑），
 *   不能用返回值判成败，必须轮询结果文件的 TaskStatus 到 Complete/Error；
 * - ReadAll 结果数据在 GUID.xml，文件名由 TaskResult 的 &lt;DataFile&gt; 给出（不要靠猜）；
 * - Item Read 若请求列表里有不存在的货号，整条命令返回 DataNotFoundError 且不回写已命中的记录。
 */
object MtScaleKeyBridge {

    private val log = LoggerFactory.getLogger(MtScaleKeyBridge::class.java)

    const val DLL_PATH_PROPERTY = "scaleplex.mt.dll"
    const val DEFAULT_DLL_PATH = "C:\\MTScaleKey\\MTScaleAPI\\MTScaleAPI.dll"
    const val DLL_NAME = "MTScaleAPI.dll"

    /** 32 位 PowerShell（64 位 Windows 必有；32 位系统直接用系统 PowerShell）。 */
    private fun powershell32(): File {
        val wow = File("C:\\Windows\\SysWOW64\\WindowsPowerShell\\v1.0\\powershell.exe")
        return if (wow.exists()) wow else File("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")
    }

    /** MTScaleKey 服务端监听端口（仅"服务模式"使用；无服务直连模式不需要）。 */
    const val SERVER_PORT = 9898

    /**
     * MTScaleKey 服务是否在运行（仅用于诊断提示）。
     *
     * 无服务直连模式下该端口不应该有监听，这不影响任何功能；
     * 只有配置成服务模式（ServerUsed=true）时才必须启动 MTScaleKey.exe。
     */
    fun serverAvailable(timeoutMs: Int = 300): Boolean = runCatching {
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress("127.0.0.1", SERVER_PORT), timeoutMs)
            true
        }
    }.getOrDefault(false)

    fun dllPath(): String {
        System.getProperty(DLL_PATH_PROPERTY, "").takeIf { it.isNotBlank() }?.let { return it }
        // 内置工具链兜底：<dataDir>/tools/mettler/MTScaleAPI.dll（见 Main.kt ToolsDeployer）
        val tools = System.getProperty("scaleplex.tools.dir", "")
        if (tools.isNotBlank()) {
            val deployed = File(tools, "mettler\\$DLL_NAME").takeIf { it.exists() }
            if (deployed != null) return deployed.absolutePath
        }
        return DEFAULT_DLL_PATH
    }

    /**
     * MTScaleAPI 任务互斥锁：多台秤并发心跳时 ExecuteTaskInFileW 会互相冲突
     * （真机校准：两任务同时执行时其一返回 EXEC=False），全部串行化。
     */
    private val taskMutex = Mutex()

    /**
     * 以文件方式执行一次 MTScaleKey 任务。
     * [taskDir] 内应已生成 Task.xml（引用 DeviceList/Commands/Data），返回结果文件（TaskResult.xml）。
     */
    /**
     * 保证 `MTScaleKey.config` 的 `<GeneralSettings>` 段里有 `ServerUsed=false`。
     *
     * 只补这一项，不动 MTScaleKey 自己写入的其它参数（DeviceID/BackupDir/日志设置等）。
     * 返回是否做了修改，便于单测断言。
     */
    internal fun ensureDirectMode(dllDir: File): Boolean {
        val cfg = File(dllDir, "MTScaleKey.config")
        if (!cfg.isFile) return false
        // ISO-8859-1 逐字节保真，避免改动 BOM/编码
        val text = String(cfg.readBytes(), Charsets.ISO_8859_1)
        val re = Regex("<GeneralSettings>(.*?)</GeneralSettings>", RegexOption.DOT_MATCHES_ALL)
        val m = re.find(text) ?: return false
        val body = m.groupValues[1]
        val fixed = when {
            "<ServerUsed>true</ServerUsed>" in body ->
                body.replace("<ServerUsed>true</ServerUsed>", "<ServerUsed>false</ServerUsed>")
            "<ServerUsed>" in body -> body
            else -> body.trimEnd() + "\r\n      <ServerUsed>false</ServerUsed>\r\n    "
        }
        if (fixed == body) return false
        val out = text.substring(0, m.groups[1]!!.range.first) + fixed +
            text.substring(m.groups[1]!!.range.last + 1)
        runCatching { cfg.writeBytes(out.toByteArray(Charsets.ISO_8859_1)) }
        log.warn("MTScaleKey.config 缺少 GeneralSettings/ServerUsed=false，已就地修补（无服务直连）")
        return true
    }

    suspend fun executeTask(taskDir: File, taskId: String, timeoutMs: Long = 180_000): Result<File> =
        withContext(Dispatchers.IO) {
            taskMutex.withLock {
                runCatching {
                    val dll = File(dllPath())
                    if (!dll.exists()) {
                        error("MTScaleAPI.dll 不存在: ${dll.absolutePath} （请在系统设置中配置 MTScaleKey DLL 路径）")
                    }
                    // 每次执行前确保「无服务直连」：MTScaleKey 运行时可能把配置改写，
                    // 让 `ServerUsed` 从 <GeneralSettings> 挪到 <LogSettings>，DLL 就退化成
                    // 服务模式 → 所有任务返回 `ServiceError / CheckServerInfo Error`
                    // （2026-12-10 现场 192.168.0.66 RL00，下发与校时全失败）。
                    ensureDirectMode(dll.parentFile)
                    val taskFile = File(taskDir, "Task.xml")
                    if (!taskFile.exists()) error("Task.xml 不存在: ${taskFile.absolutePath}")
                    val resultFile = File(taskDir, "TaskResult.xml")
                    resultFile.delete()

                    val ps1 = File(taskDir, "bridge.ps1")
                    ps1.writeText(
                        buildBridgeScript(dll.absolutePath, taskId, taskFile.absolutePath, resultFile.absolutePath),
                        Charsets.UTF_8,
                    )

                    val ps = powershell32()
                    if (!ps.exists()) error("未找到 Windows PowerShell: ${ps.absolutePath}")

                    val process = ProcessBuilder(
                        ps.absolutePath, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1.absolutePath,
                    )
                        // 工作目录切到 DLL 所在目录：MTScaleAPI.dll 的依赖（MTScaleKeyData/MTConfiguration 等）
                        // 与 MTScaleKey.config 都在其旁，Windows 加载器按 CWD 搜索依赖
                        .directory(dll.parentFile)
                        .redirectErrorStream(true)
                        .start()

                    val output = process.inputStream.readBytes().toString(Charset.defaultCharset())
                    val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (!finished) {
                        process.destroyForcibly()
                        error("MTScaleKey 任务执行超时 (${timeoutMs}ms)")
                    }
                    val exit = process.exitValue()
                    if (exit != 0) {
                        log.warn("MT bridge exit={} output={}", exit, output.take(500))
                        error("MTScaleKey 桥接调用失败 (exit=$exit): ${output.take(300)}")
                    }
                    // EXEC=False 不等于失败（同步调用会提前返回，任务仍在 DLL 后台线程执行），
                    // 以结果文件的 TaskStatus 为准。
                    val result = awaitResult(taskId, dll.parentFile, taskDir, timeoutMs)
                    // 依赖 DLL 不全 / 配置成服务模式但服务没起，DLL 只会回一句 ConnectServer Error，
                    // 这里翻译成可操作的提示
                    val text = runCatching { result.readText(StandardCharsets.UTF_8) }.getOrDefault("")
                    if (text.contains("ConnectServer Error")) {
                        val missing = REQUIRED_DLLS.filterNot { File(dll.parentFile, it).exists() }
                        val hint = if (missing.isEmpty()) {
                            "秤通讯组件未就绪：请确认 MTScaleKey.config 里 ServerUsed=false（无服务直连），" +
                                "或启动 MTScaleKey 服务（localhost:$SERVER_PORT）"
                        } else {
                            "托利多 DLL 依赖缺失（${missing.joinToString(", ")}）：请把 MTScaleKey" +
                                "「无服务调用 Dll」整套文件复制到 ${dll.parentFile.absolutePath}"
                        }
                        error(hint)
                    }
                    result
                }
            }
        }

    /** 轮询任务结果文件直到 Complete/Error；无服务直连模式下结果落在 Data/&lt;taskId&gt;/Output/。 */
    private suspend fun awaitResult(taskId: String, dllDir: File, taskDir: File, timeoutMs: Long): File {
        val deadline = System.currentTimeMillis() + timeoutMs
        val candidates = listOf(
            File(dllDir, "Data/$taskId/Output/TaskResult.xml"),
            File(taskDir, "TaskResult.xml"),
        )
        var lastStatus: String? = null
        var lastFile: File? = null
        while (System.currentTimeMillis() < deadline) {
            for (f in candidates) {
                if (!f.exists() || f.length() == 0L) continue
                val text = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: continue
                val status = Regex("<TaskStatus>([^<]*)</TaskStatus>").find(text)?.groupValues?.get(1)?.trim()
                    ?: continue
                lastStatus = status
                lastFile = f
                if (status == "Complete" || status == "Error") return f
            }
            delay(200)
        }
        val detail = lastStatus?.let { "最后状态 $it" } ?: "未产生结果文件"
        error("托利多任务超时（${timeoutMs}ms，$detail）")
    }

    /** 将 TaskResult 解析为按设备汇总的 [BatchResult]。 */
    fun parseResult(resultFile: File, devices: List<ScaleDevice>, total: Int): Map<Long, BatchResult> {
        val xml = resultFile.readText(StandardCharsets.UTF_8)
        val scaleResults = MtScaleKeyXml.parseTaskResultXml(xml)
        return devices.associate { device ->
            val sr = scaleResults[device.id]
            val result = if (sr == null) {
                BatchResult(total = total, failed = total,
                    errors = listOf(BatchError(device.id, null, "任务结果中缺少该秤的执行记录")))
            } else if (sr.ok) {
                BatchResult.ok(total)
            } else {
                BatchResult(
                    total = total,
                    success = 0,
                    failed = total,
                    errors = buildList {
                        add(BatchError(device.id, null, "${sr.returnCode} / ${sr.status}"))
                        sr.failedCommandIds.forEach { add(BatchError(device.id, null, "命令失败: $it")) }
                    },
                )
            }
            device.id to result
        }
    }

    /** 无服务直连模式必需的同目录依赖（缺一即退化为 ConnectServer Error）。 */
    private val REQUIRED_DLLS = listOf(
        "MTCommonScaleAPI.dll", "MTScaleKeyData.dll", "MTSTDData.dll", "MTXML.dll",
        "TransferEth.dll", "TransferData.dll", "CheckOnline.dll", "MTScalebCom.dll",
    )

    /**
     * 生成的桥接脚本：P/Invoke 调用 ExecuteTaskInFileW（Unicode/stdcall）。
     * 脚本消息保持纯 ASCII —— Windows PowerShell 5 把无 BOM 的 .ps1 按 ANSI 解析。
     */
    private fun buildBridgeScript(dllPath: String, taskId: String, inputFile: String, outputFile: String): String = """
        |${'$'}ErrorActionPreference = 'Stop'
        |Add-Type -TypeDefinition @"
        |using System;
        |using System.Runtime.InteropServices;
        |public static class MTScaleKeyApi {
        |    [DllImport(@"$dllPath", CharSet = CharSet.Unicode, CallingConvention = CallingConvention.StdCall)]
        |    public static extern bool ExecuteTaskInFileW(string taskId, string inputFile, string outputFile, bool synch);
        |    [DllImport(@"$dllPath", CharSet = CharSet.Unicode, CallingConvention = CallingConvention.StdCall)]
        |    public static extern void Release();
        |}
        |"@
        |${'$'}ok = [MTScaleKeyApi]::ExecuteTaskInFileW('$taskId', '$inputFile', '$outputFile', ${'$'}true)
        |Write-Output ('EXEC=' + ${'$'}ok)
        |[MTScaleKeyApi]::Release()
        |exit 0
    """.trimMargin()
}
