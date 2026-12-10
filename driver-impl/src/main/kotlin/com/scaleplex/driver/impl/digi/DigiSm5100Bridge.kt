package com.scaleplex.driver.impl.digi

import org.slf4j.LoggerFactory
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * 寺冈 SM-5100 系（b 族：SM-110N STE57+ / SM-120 / SM-5100）官方 SMScaleAPI.dll 桥接
 * （information/寺冈开发包(接口)/SM5100DLL&Demo）：
 *
 * - `ConnectScale(char* ip, int port)`：端口 = **2000 + IP 最后一段**（SMScaleAPI.xls 权威定义，
 *   例 192.168.0.55 → 2055），返回 SOCKET 句柄，≤0 = 连接失败（兼在线探测）；
 * - `SendLPlu(s, LabelPLU*)`：逐条下发（标签式 PLU，[DigiSm5100PluCodec] 组装）；
 * - `RDPluFAsLabel(s, RecordNo, LabelPLU*)`：按记录号逐条回收；
 * - `DelPluRecord(s, RecordNo)` / `DelPluFile(s)`：单条删除 / 清空全部 PLU；
 * - `SyncDateTime(s)`：时间同步；`ReadReceiptDetail(s, RecordNo, Receipt_D*)`：流水（暂未接入）。
 * - `CloseConnect(s)`：关闭连接。
 *
 * 返回值语义（SMScaleAPI.xls + 官方 Delphi Demo Unit1.pas + 真机 SM-110N 校准）：
 * - 读操作（RDPluFAsLabel 等）：0x00=成功，0xE0=读取出错，0xE2=无数据；
 * - 写操作（SendLPlu/SendRPlu/DelPluRecord/DelPluFile/SyncDateTime）：**0x06=成功**，
 *   0xE1=写入出错，0xE2=内存不足。
 * DLL 为 32 位原生，64 位 JVM 无法进程内加载
 * → 32 位 PowerShell（SysWOW64）+ P/Invoke 桥接，PLU 结构字节由 Kotlin 侧组装，
 * PS 仅传递 byte[]。工具目录 = 系统属性 `scaleplex.digi.tools`（含 SM5100DLL 目录下的 SMScaleAPI.dll）。
 */
object DigiSm5100Bridge {

    private val log = LoggerFactory.getLogger(DigiSm5100Bridge::class.java)

    const val DLL_NAME = "SMScaleAPI.dll"

    /** SMScaleAPI.dll 相对工具目录的子目录（SM5100DLL&Demo 的 DLL 在其根目录）。 */
    const val DLL_SUBDIR = "SM5100DLL&Demo"

    /** 会话执行模式。 */
    enum class Mode { DOWN, UP, DEL_RECORD, DEL_ALL, TIME, PROBE, RECEIPT, DEL_RECEIPT }

    /** 流水明细记录结构长度（ReceiptDetail，逐字段字节数累加：366）。 */
    const val RECEIPT_STRUCT_SIZE = 366

    /** 流水读取缓冲区（结构与 32 位对齐留余量，按 512 字节整块回传）。 */
    const val RECEIPT_BUFFER_SIZE = 512

    /** 写操作成功码（真机校准：SendLPlu/DelPluRecord/DelPluFile/SyncDateTime 成功返回 0x06）。 */
    const val WRITE_OK = 6

    /**
     * UP 回读的循环上限。32 位 SMScaleAPI.dll 在读完秤端最后一个有效槽位后，
     * 再调 RDPluFAsLabel 会 native 崩溃（0xC0000005 / exit=-1073741819），
     * 所以循环不能无限递增；崩溃本身由 [execute] 按已落盘记录转成部分结果。
     */
    const val MAX_UP_RECORDS = 500

    /** [SessionResult.detail] 前缀：UP 桥接中途崩溃，但已落盘的记录完整可用。 */
    const val UP_PARTIAL_PREFIX = "up-partial"

    /** 会话结果。 */
    data class SessionResult(
        val connected: Boolean,
        val ok: Boolean,
        val detail: String,
        /** 回收的 PLU 数量（UP 模式）。 */
        val recordCount: Int = 0,
        /** UP 回读到的 PLU 号（逗号分隔）。排障用：能确认秤到底返回了哪些号。 */
        val plusNos: String = "",
    )

    fun toolsPath(): String = System.getProperty("scaleplex.digi.tools", "").ifBlank {
        val tools = System.getProperty("scaleplex.tools.dir", "")
        if (tools.isNotBlank()) File(tools, "digi").absolutePath else ""
    }

    fun dllPath(): File? {
        val tools = toolsPath()
        if (tools.isBlank()) return null
        // SM5100DLL&Demo 目录优先（用户自备工具目录），其次工具目录根（内置释放布局）
        val sub = File(tools, DLL_SUBDIR)
        val inSub = File(sub, DLL_NAME)
        return when {
            inSub.exists() -> inSub
            File(tools, DLL_NAME).exists() -> File(tools, DLL_NAME)
            else -> null
        }
    }

    fun isConfigured(): Boolean = dllPath() != null

    /** 寺冈 b 族通讯端口：2000 + IP 最后一段（SMScaleAPI.xls）。 */
    fun portOf(ip: String): Int = ip.trim().substringAfterLast('.').toIntOrNull()?.let { 2000 + it }
        ?: error("无法解析秤 IP 最后一段: $ip")

    /**
     * **纯 Kotlin TCP 在线探测**：只做 `connect()` + 可选短读，不加载 32 位 DLL、不读商品。
     *
     * 背景（2026-12-01 长时日志复核）：官方 `Mode.PROBE` 会调 `RDPluFAsLabel(s,1,buf)`，
     * 在 SM-110N @192.168.0.55 上触发 32 位 PowerShell 进程 native 崩溃
     * （`exit=-1073741819` = 0xC0000005），7 小时内 343 次探测 0 次成功返回，
     * 界面却因超时保留旧状态而一直"假在线"。在线判定本就不需要读商品——
     * 官方 `ConnectScale` 的语义也是"端口可连即在线"，这里用等价的纯 Socket 实现，
     * 彻底绕开有崩溃风险的进程外桥接。
     *
     * 判定：端口 connect 成功即在线；与 [com.scaleplex.driver.impl.mettler.MettlerArtsProbe]
     * 的 RL00 兜底一致（秤不主动发数据，短读超时不算失败）。
     */
    fun probeTcp(ip: String, connectTimeoutMs: Int = 1500, readTimeoutMs: Int = 400): SessionResult {
        val port = runCatching { portOf(ip) }.getOrElse {
            return SessionResult(false, false, "IP 无法解析: $ip")
        }
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), connectTimeoutMs.coerceIn(300, 5000))
                socket.soTimeout = readTimeoutMs.coerceIn(100, 2000)
                // 秤端一般不主动发数据；读到字节视为有应答，读超时/EOS 都只说明"无主动推送"
                val n = runCatching { socket.getInputStream().read() }.getOrDefault(-1)
                val detail = if (n >= 0) "$ip:$port 可连且有应答" else "$ip:$port 端口可达（无主动应答）"
                log.debug("SM5100 TCP probe {} -> online detail={}", ip, detail)
                SessionResult(connected = true, ok = true, detail = detail)
            }
        }.getOrElse {
            log.debug("SM5100 TCP probe {}:{} failed: {}", ip, port, it.message)
            SessionResult(connected = false, ok = false, detail = it.message ?: "连接失败")
        }
    }

    /**
     * 执行一个连接会话。
     * - DOWN：[dataFile] 为连续 N×[DigiSm5100PluCodec.STRUCT_SIZE] 字节的 PLU 结构流，逐条下发；
     * - UP：[dataFile] 为输出文件，逐条 RDPluFAsLabel 回收直至失败；
     * - DEL_RECORD：[recordNo] 指定记录号；DEL_ALL/TIME/PROBE 无需数据。
     */
    fun execute(ip: String, mode: Mode, dataFile: File? = null, recordNo: Int = 0, timeoutMs: Long = 300_000): SessionResult {
        log.info("SM5100 {}:{} mode={} recordNo={} timeout={}ms", ip, portOf(ip), mode, recordNo, timeoutMs)
        val dll = dllPath() ?: error("SM5100 SMScaleAPI.dll 未找到（系统设置：寺冈工具目录下 ${DLL_SUBDIR}\\$DLL_NAME）")
        val outPath = dataFile?.absolutePath ?: ""
        val ps1 = File(System.getProperty("java.io.tmpdir"), "scaleplex-sm5100-${mode.name.lowercase()}.ps1")
        ps1.writeText(buildScript(dll.absolutePath, ip, mode, outPath, recordNo), Charsets.UTF_8)

        val ps = File("C:\\Windows\\SysWOW64\\WindowsPowerShell\\v1.0\\powershell.exe")
            .takeIf { it.exists() } ?: File("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        if (!ps.exists()) error("未找到 Windows PowerShell: ${ps.absolutePath}")

        val process = ProcessBuilder(
            ps.absolutePath, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1.absolutePath,
        ).directory(File(toolsPath().ifBlank { "." })).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("SMScaleAPI 会话超时 (${timeoutMs}ms)")
        }
        if (process.exitValue() != 0) {
            log.warn("SM5100 bridge exit={} output={}", process.exitValue(), output.take(400))
            // b 族 UP：32 位 DLL 读完秤端最后一个有效槽位后再调用会 native 崩溃
            // （现场 SM-110N：读到第 5 条时 exit=-1073741819）。UP 脚本已逐条 Flush，
            // 崩溃前落盘的完整 LabelPLU 结构仍然有效，绝不能因为进程崩溃就全部丢弃——
            // 否则下发回读恒为 0 条，8 条 PLU 会被全部误报成「未落秤」。
            val partial = if (mode == Mode.UP) partialUpCount(dataFile) else 0
            if (partial > 0) {
                log.info("SM5100 UP 桥接在第 {} 条后崩溃，按已落盘的 {} 条部分结果返回", partial + 1, partial)
                return SessionResult(
                    connected = true,
                    ok = true,
                    detail = "$UP_PARTIAL_PREFIX(bridge crashed after $partial records)",
                    recordCount = partial,
                )
            }
            error("SMScaleAPI 调用失败: ${output.take(300)}")
        }
        val json = output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") }
            ?: error("SMScaleAPI 桥接无结果: ${output.take(200)}")
        return parseResult(json).also { log.info("SM5100 {} result: {}", ip, it) }
    }

    private fun parseResult(json: String): SessionResult {
        fun intOf(key: String) = Regex("\"$key\":(-?\\d+)").find(json)?.groupValues?.lastOrNull()?.toIntOrNull() ?: 0
        fun strOf(key: String) = Regex("\"$key\":\"([^\"]*)\"").find(json)?.groupValues?.lastOrNull() ?: ""
        val connected = Regex("\"connected\":(true|false)").find(json)?.groupValues?.lastOrNull() == "true"
        return SessionResult(
            connected = connected,
            ok = intOf("ret") == 0,
            detail = strOf("detail"),
            recordCount = intOf("count"),
            plusNos = strOf("plus"),
        )
    }

    /**
     * UP 输出文件里完整 LabelPLU 结构的条数。桥接进程 native 崩溃时，
     * 只有逐条 Flush 过的完整结构可用，末尾残缺块直接忽略。
     */
    internal fun partialUpCount(file: File?): Int {
        if (file == null || !file.isFile) return 0
        return (file.length() / DigiSm5100PluCodec.STRUCT_SIZE).toInt()
    }

    /**
     * 生成桥接脚本。socket 句柄 IntPtr；PLU 缓冲 byte[]（5284B）由 P/Invoke 原样传递。
     * DOWN：读 PLU 流文件循环 SendLPlu；UP：循环 RDPluFAsLabel 写输出文件。
     */
    internal fun buildScript(dllPath: String, ip: String, mode: Mode, dataPath: String, recordNo: Int): String {
        val port = portOf(ip)
        val modeInit = when (mode) {
            // 注意：脚本消息必须纯 ASCII —— Windows PowerShell 5 将无 BOM 的 .ps1 按 ANSI(GBK)
            // 解析，UTF-8 中文会导致字符串字面量乱码、脚本报错（真机联调发现）。
            Mode.DOWN -> """
|${'$'}bytes = [System.IO.File]::ReadAllBytes('$dataPath')
|${'$'}size = ${DigiSm5100PluCodec.STRUCT_SIZE}
|if ((${'$'}bytes.Length % ${'$'}size) -ne 0) { throw "PLU stream size (${'$'}(${'$'}bytes.Length)) is not a multiple of ${'$'}size" }
|${'$'}count = ${'$'}bytes.Length / ${'$'}size
|${'$'}sent = 0
|for (${'$'}i = 0; ${'$'}i -lt ${'$'}count; ${'$'}i++) {
|    ${'$'}chunk = New-Object byte[] ${'$'}size
|    [Array]::Copy(${'$'}bytes, (${'$'}i * ${'$'}size), ${'$'}chunk, 0, ${'$'}size)
|    ${'$'}r = [SmApi]::SendLPlu(${'$'}s, ${'$'}chunk)
|    if (${'$'}r -ne 0 -and ${'$'}r -ne ${DigiSm5100Bridge.WRITE_OK}) { throw "SendLPlu record ${'$'}(${'$'}i+1) failed ret=${'$'}r" }
|    ${'$'}sent++
|}
|Write-Output ('{{"connected":true,"ret":0,"count":' + ${'$'}sent + ',"detail":"down"}}')
"""
            Mode.UP -> """
|${'$'}fs = [System.IO.File]::Create('$dataPath')
|${'$'}bw = New-Object System.IO.BinaryWriter(${'$'}fs)
|${'$'}size = ${DigiSm5100PluCodec.STRUCT_SIZE}
|${'$'}buf = New-Object byte[] ${'$'}size
|${'$'}n = 0
|${'$'}pluNos = ''
|# 官方 Demo（ScaleAPI.pas / Unit1.pas）注释：RecordNo 从 0 开始。
|# 先单独读 0 号记录：0 基机型的第一条 PLU（现场"1 号商品"回收不到就是被这里漏掉），
|# 1 基机型 0 号多半无效/重复，Kotlin 侧按 PLU 号去重兜底。
|${'$'}r0 = [SmApi]::RDPluFAsLabel(${'$'}s, 0, ${'$'}buf)
|if (${'$'}r0 -eq 0) {
|    ${'$'}p0 = [BitConverter]::ToInt32(${'$'}buf, 0)
|    if (${'$'}p0 -gt 0 -and ${'$'}p0 -lt 999900) {
|        ${'$'}bw.Write(${'$'}buf)
|        ${'$'}bw.Flush()
|        ${'$'}n++
|        ${'$'}pluNos = '' + ${'$'}p0
|    }
|}
|${'$'}recNo = 1
|while (${'$'}true) {
|    [Array]::Clear(${'$'}buf, 0, ${'$'}size)
|    ${'$'}r = [SmApi]::RDPluFAsLabel(${'$'}s, ${'$'}recNo, ${'$'}buf)
|    if (${'$'}r -ne 0) { break }
|    # Skip empty / system slot markers (pluNo <= 0 or ~999997) before another native call
|    ${'$'}pluNo = [BitConverter]::ToInt32(${'$'}buf, 0)
|    if (${'$'}pluNo -le 0 -or ${'$'}pluNo -ge 999900) { break }
|    ${'$'}bw.Write(${'$'}buf)
|    ${'$'}bw.Flush()
|    ${'$'}n++
|    if (${'$'}pluNos -eq '') { ${'$'}pluNos = '' + ${'$'}pluNo } else { ${'$'}pluNos = ${'$'}pluNos + ',' + ${'$'}pluNo }
|    ${'$'}recNo++
|    if (${'$'}n -ge ${DigiSm5100Bridge.MAX_UP_RECORDS}) { break }
|}
|${'$'}bw.Flush(); ${'$'}bw.Close(); ${'$'}fs.Close()
|Write-Output ('{{"connected":true,"ret":0,"count":' + ${'$'}n + ',"detail":"up","plus":"' + ${'$'}pluNos + '"}}')
"""
            Mode.DEL_RECORD -> """
|${'$'}r = [SmApi]::DelPluRecord(${'$'}s, $recordNo)
|if (${'$'}r -ne 0 -and ${'$'}r -ne ${DigiSm5100Bridge.WRITE_OK}) { throw "DelPluRecord($recordNo) failed ret=${'$'}r" }
|Write-Output '{"connected":true,"ret":0,"detail":"delRecord"}'
"""
            Mode.DEL_ALL -> """
|${'$'}r = [SmApi]::DelPluFile(${'$'}s)
|if (${'$'}r -ne 0 -and ${'$'}r -ne ${DigiSm5100Bridge.WRITE_OK}) { throw "DelPluFile failed ret=${'$'}r" }
|Write-Output '{"connected":true,"ret":0,"detail":"delAll"}'
"""
            Mode.DEL_RECEIPT -> """
|${'$'}r = [SmApi]::DelReceiptDetailRD(${'$'}s, $recordNo)
|if (${'$'}r -ne 0 -and ${'$'}r -ne ${DigiSm5100Bridge.WRITE_OK}) { throw "DelReceiptDetailRD($recordNo) failed ret=${'$'}r" }
|Write-Output '{"connected":true,"ret":0,"detail":"delReceipt"}'
"""
            Mode.TIME -> """
|${'$'}r = [SmApi]::SyncDateTime(${'$'}s)
|if (${'$'}r -ne 0 -and ${'$'}r -ne ${DigiSm5100Bridge.WRITE_OK}) { throw "SyncDateTime failed ret=${'$'}r" }
|Write-Output '{"connected":true,"ret":0,"detail":"time"}'
"""
            Mode.PROBE -> """
|${'$'}buf = New-Object byte[] ${DigiSm5100PluCodec.STRUCT_SIZE}
|${'$'}r = -1
|if (${'$'}s.ToInt64() -gt 0) { ${'$'}r = [SmApi]::RDPluFAsLabel(${'$'}s, 1, ${'$'}buf) }
|if (${'$'}s.ToInt64() -gt 0 -and ${'$'}r -ne -1) { Write-Output ('{{"connected":true,"ret":' + ${'$'}r + ',"detail":"probe"}}') } else { Write-Output ('{{"connected":false,"ret":' + ${'$'}r + ',"detail":"probe api fail"}}') }
"""
            // 流水明细（0x51 销售明细）：ReadReceiptDetail 由记录号 1 起顺序读，0xE0/0xE2 结束。
            // 记录按 512 字节整块回传，Kotlin 侧按 366 字节结构解析（DigiReceiptDetailCodec）。
            Mode.RECEIPT -> """
|${'$'}fs = [System.IO.File]::Create('$dataPath')
|${'$'}bw = New-Object System.IO.BinaryWriter(${'$'}fs)
|${'$'}buf = New-Object byte[] ${DigiSm5100Bridge.RECEIPT_BUFFER_SIZE}
|${'$'}n = 0
|${'$'}last = 0
|for (${'$'}rec = 1; ${'$'}rec -le 2000; ${'$'}rec++) {
|    [Array]::Clear(${'$'}buf, 0, ${DigiSm5100Bridge.RECEIPT_BUFFER_SIZE})
|    ${'$'}r = [SmApi]::ReadReceiptDetail(${'$'}s, ${'$'}rec, ${'$'}buf)
|    if (${'$'}r -ne 0) { ${'$'}last = ${'$'}r; break }
|    ${'$'}bw.Write(${'$'}buf, 0, ${DigiSm5100Bridge.RECEIPT_BUFFER_SIZE})
|    ${'$'}n++
|}
|${'$'}bw.Flush(); ${'$'}bw.Close(); ${'$'}fs.Close()
|Write-Output ('{{"connected":true,"ret":0,"count":' + ${'$'}n + ',"detail":"receipt last=' + ${'$'}last + '"}}')
"""
        }
        return """
|${'$'}ErrorActionPreference = 'Stop'
|Add-Type -TypeDefinition @"
|using System;
|using System.Runtime.InteropServices;
|public static class SmApi {
|    [DllImport(@"$dllPath", CharSet = CharSet.Ansi)]
|    public static extern IntPtr ConnectScale(string ip, int port);
|    [DllImport(@"$dllPath")]
|    public static extern int CloseConnect(IntPtr s);
|    [DllImport(@"$dllPath")]
|    public static extern int SendLPlu(IntPtr s, byte[] plu);
|    [DllImport(@"$dllPath")]
|    public static extern int RDPluFAsLabel(IntPtr s, int recordNo, byte[] plu);
|    [DllImport(@"$dllPath")]
|    public static extern int DelPluRecord(IntPtr s, int recordNo);
|    [DllImport(@"$dllPath")]
|    public static extern int DelPluFile(IntPtr s);
|    [DllImport(@"$dllPath")]
|    public static extern int SyncDateTime(IntPtr s);
|    [DllImport(@"$dllPath")]
|    public static extern int ReadReceiptDetail(IntPtr s, int recordNo, byte[] data);
|    [DllImport(@"$dllPath")]
|    public static extern int DelReceiptDetailRD(IntPtr s, int recordNo);
|}
|"@
|${'$'}s = [SmApi]::ConnectScale('$ip', $port)
|try {
$modeInit|} finally {
|    if (${'$'}s -ne [IntPtr]::Zero -and ${'$'}s.ToInt64() -gt 0) { ${'$'}null = [SmApi]::CloseConnect(${'$'}s) }
|}
|exit 0
""".trimMargin()
    }
}
