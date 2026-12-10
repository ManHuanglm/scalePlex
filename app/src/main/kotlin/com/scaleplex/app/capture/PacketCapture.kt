package com.scaleplex.app.capture

import com.scaleplex.communication.CommEventBus
import com.scaleplex.communication.PacketDirection
import com.scaleplex.core.model.CaptureDir
import com.scaleplex.core.model.CaptureFrame
import com.scaleplex.core.model.CaptureSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 抓包调试引擎：把四个来源的原始字节汇成一条实时帧流。
 *
 * 1. **应用内报文**：订阅 [CommEventBus]（驱动层 TCP/UDP/串口都已埋点 emitRaw）；
 *    开启时自动打开 `rawCaptureEnabled`，停止时恢复原值，不污染设置页配置。
 * 2. **UDP 监听**：抓秤端主动推送（托利多 ARTS 2305、佰伦斯 5002 等），
 *    端口被占用时逐端口报错而不是整体失败。
 * 3. **TCP 中继**：本机监听端口 → 转发到秤 `host:port`，双向录制，
 *    适合把秤的上位机地址临时指向本机来抓完整会话（无需管理员权限 / pcap）。
 * 4. **手动发包**：调试页直接发一段 HEX/文本并录制请求与响应。
 *
 * 所有帧同时写内存历史（上限 [MAX_HISTORY]）与 [frames] 热流，
 * UI 通过 flow 收集，避免后台线程直接改 Compose 状态。
 */
class PacketCapture(private val bus: CommEventBus) {

    companion object {
        const val MAX_HISTORY = 5000
        const val DEFAULT_UDP_PORTS = "2305,5002"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _frames = MutableSharedFlow<CaptureFrame>(
        replay = 0,
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<CaptureFrame> = _frames.asSharedFlow()

    private val history = ArrayDeque<CaptureFrame>()
    private val historyLock = Any()
    private val seq = AtomicLong(1)

    @Volatile var paused = false
        private set
    @Volatile var appCapture = false
        private set
    @Volatile var udpRunning = false
        private set
    @Volatile var relayRunning = false
        private set
    @Volatile var lastError = ""
        private set

    private var previousRawEnabled = false
    private var rawListenerRegistered = false

    private val udpSockets = CopyOnWriteArrayList<Pair<Int, DatagramSocket>>()
    private val relayServers = CopyOnWriteArrayList<Pair<Int, ServerSocket>>()
    private val relayClients = CopyOnWriteArrayList<Socket>()
    private val udpJobs = CopyOnWriteArrayList<Job>()
    private val relayJobs = CopyOnWriteArrayList<Job>()

    // ---- 帧输出 ----

    private fun emit(
        source: CaptureSource,
        direction: CaptureDir,
        remote: String,
        data: ByteArray,
        localPort: Int = 0,
        note: String = "",
    ) {
        if (paused) return
        val frame = CaptureFrame(seq.getAndIncrement(), System.currentTimeMillis(), source, direction, remote, localPort, data, note)
        synchronized(historyLock) {
            history.addLast(frame)
            while (history.size > MAX_HISTORY) history.removeFirst()
        }
        _frames.tryEmit(frame)
    }

    fun snapshot(): List<CaptureFrame> = synchronized(historyLock) { history.toList() }

    fun stats(): CaptureStats = synchronized(historyLock) {
        val all = history.toList()
        CaptureStats(
            frames = all.size,
            bytes = all.sumOf { it.size.toLong() },
            tx = all.count { it.direction == CaptureDir.TX },
            rx = all.count { it.direction == CaptureDir.RX },
        )
    }

    fun clear() {
        synchronized(historyLock) { history.clear() }
        bus.clearHistory()
    }

    fun setPaused(value: Boolean) {
        paused = value
    }

    // ---- 来源 1：应用内驱动报文 ----

    fun startAppCapture() {
        if (appCapture) return
        previousRawEnabled = bus.rawCaptureEnabled.getAndSet(true)
        appCapture = true
        if (!rawListenerRegistered) {
            rawListenerRegistered = true
            bus.onRaw { p ->
                if (!appCapture) return@onRaw
                emit(
                    CaptureSource.APP,
                    if (p.direction == PacketDirection.TX) CaptureDir.TX else CaptureDir.RX,
                    p.remote,
                    p.data,
                )
            }
        }
    }

    fun stopAppCapture() {
        if (!appCapture) return
        appCapture = false
        bus.rawCaptureEnabled.set(previousRawEnabled)
    }

    // ---- 来源 2：UDP 端口监听 ----

    fun startUdp(ports: List<Int>): Result<String> = runCatching {
        stopUdp()
        val errors = mutableListOf<String>()
        val opened = mutableListOf<Int>()
        ports.distinct().filter { it in 1..65535 }.forEach { p ->
            runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", p))
                    soTimeout = 500
                }
            }.onSuccess { sock ->
                udpSockets.add(p to sock)
                opened += p
                udpJobs.add(scope.launch { udpLoop(p, sock) })
            }.onFailure { errors += "UDP:$p ${it.message ?: it.javaClass.simpleName}" }
        }
        if (opened.isEmpty()) {
            lastError = errors.joinToString("; ")
            error(lastError.ifBlank { "没有可用端口" })
        }
        udpRunning = true
        lastError = errors.joinToString("; ")
        val ok = "已监听 UDP ${opened.joinToString(",")}"
        if (errors.isEmpty()) ok else "$ok；失败：${errors.joinToString("; ")}"
    }

    fun stopUdp() {
        udpRunning = false
        udpJobs.forEach { it.cancel() }
        udpJobs.clear()
        udpSockets.forEach { runCatching { it.second.close() } }
        udpSockets.clear()
    }

    private fun CoroutineScope.udpLoop(port: Int, sock: DatagramSocket) {
        val buf = ByteArray(65535)
        while (isActive && udpRunning && !sock.isClosed) {
            try {
                val dp = DatagramPacket(buf, buf.size)
                sock.receive(dp)
                val data = buf.copyOf(dp.length)
                emit(
                    CaptureSource.UDP, CaptureDir.RX,
                    "${dp.address?.hostAddress ?: "?"}:${dp.port}",
                    data, port,
                )
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                if (sock.isClosed) break
            }
        }
    }

    // ---- 来源 3：TCP 中继 ----

    fun startRelay(localPort: Int, targetHost: String, targetPort: Int): Result<String> = runCatching {
        require(localPort in 1..65535) { "本地端口不合法" }
        require(targetHost.isNotBlank()) { "目标 IP 不能为空" }
        require(targetPort in 1..65535) { "目标端口不合法" }
        stopRelay()
        val server = ServerSocket(localPort).apply { reuseAddress = true; soTimeout = 500 }
        relayServers.add(localPort to server)
        relayRunning = true
        relayJobs.add(scope.launch { relayAcceptLoop(server, localPort, targetHost.trim(), targetPort) })
        lastError = ""
        "中继 0.0.0.0:$localPort → $targetHost:$targetPort（把秤的上位机地址指向本机即可抓包）"
    }

    fun stopRelay() {
        relayRunning = false
        relayJobs.forEach { it.cancel() }
        relayJobs.clear()
        relayServers.forEach { runCatching { it.second.close() } }
        relayServers.clear()
        relayClients.forEach { runCatching { it.close() } }
        relayClients.clear()
    }

    private fun CoroutineScope.relayAcceptLoop(server: ServerSocket, localPort: Int, host: String, port: Int) {
        while (isActive && relayRunning && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                if (server.isClosed) break else continue
            }
            relayClients += client
            launch {
                var upstream: Socket? = null
                try {
                    upstream = Socket().apply { connect(InetSocketAddress(host, port), 3000) }
                    val up = upstream
                    val remote = "$host:$port"
                    val c2u = launch {
                        try {
                            pump(client.getInputStream(), up.getOutputStream(), CaptureDir.TX, remote, localPort)
                        } finally {
                            runCatching { client.close() }
                            runCatching { up.close() }
                        }
                    }
                    val u2c = launch {
                        try {
                            pump(up.getInputStream(), client.getOutputStream(), CaptureDir.RX, remote, localPort)
                        } finally {
                            runCatching { client.close() }
                            runCatching { up.close() }
                        }
                    }
                    joinAll(c2u, u2c)
                } catch (t: Throwable) {
                    lastError = "中继连接失败：${t.message ?: t.javaClass.simpleName}"
                } finally {
                    runCatching { client.close() }
                    runCatching { upstream?.close() }
                    relayClients.remove(client)
                }
            }
        }
    }

    private fun CoroutineScope.pump(
        input: InputStream,
        output: OutputStream,
        direction: CaptureDir,
        remote: String,
        localPort: Int,
    ) {
        val buf = ByteArray(8192)
        while (isActive) {
            val n = try {
                input.read(buf)
            } catch (_: IOException) {
                break
            }
            if (n < 0) break
            if (n == 0) continue
            val chunk = buf.copyOf(n)
            emit(CaptureSource.RELAY, direction, remote, chunk, localPort)
            try {
                output.write(chunk)
                output.flush()
            } catch (_: IOException) {
                break
            }
        }
    }

    // ---- 来源 4：手动发包 ----

    fun sendManual(
        host: String,
        port: Int,
        tcp: Boolean,
        bytes: ByteArray,
        waitMs: Int,
        onDone: (String) -> Unit,
    ) {
        scope.launch {
            val remote = "$host:$port"
            emit(CaptureSource.MANUAL, CaptureDir.TX, remote, bytes)
            val result = runCatching {
                if (tcp) {
                    Socket().use { s ->
                        s.soTimeout = waitMs
                        s.connect(InetSocketAddress(host, port), 3000)
                        s.getOutputStream().apply { write(bytes); flush() }
                        val buf = ByteArray(65535)
                        val n = try {
                            s.getInputStream().read(buf)
                        } catch (_: SocketTimeoutException) {
                            -1
                        }
                        if (n > 0) emit(CaptureSource.MANUAL, CaptureDir.RX, remote, buf.copyOf(n))
                        "已发送 ${bytes.size} 字节，响应 ${if (n > 0) "$n 字节" else "无（超时）"}"
                    }
                } else {
                    DatagramSocket().use { s ->
                        s.soTimeout = waitMs
                        s.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(host, port)))
                        val buf = ByteArray(65535)
                        val dp = DatagramPacket(buf, buf.size)
                        val got = try {
                            s.receive(dp)
                            dp.length
                        } catch (_: SocketTimeoutException) {
                            0
                        }
                        if (got > 0) {
                            emit(
                                CaptureSource.MANUAL, CaptureDir.RX,
                                "${dp.address?.hostAddress ?: host}:${dp.port}",
                                buf.copyOf(got),
                            )
                        }
                        "已发送 ${bytes.size} 字节，响应 ${if (got > 0) "$got 字节" else "无（超时）"}"
                    }
                }
            }
            onDone(result.fold({ it }, { "发送失败：${it.message ?: it.javaClass.simpleName}" }))
        }
    }

    // ---- 导入 / 导出 ----

    fun exportJsonl(file: File): Result<Int> = runCatching {
        val all = snapshot()
        file.writeText(all.joinToString("\n") { it.toJsonl() } + if (all.isEmpty()) "" else "\n", Charsets.UTF_8)
        all.size
    }

    fun exportText(file: File): Result<Int> = runCatching {
        val all = snapshot()
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        val sb = StringBuilder("# ScalePlex capture export\n")
        all.forEach { f ->
            sb.append("[${fmt.format(Date(f.timestampMs))}] ${f.direction} ${f.source.key} ${f.remote} ${f.size}B ${f.kind().key}\n")
            sb.append("HEX  : ${f.hex()}\n")
            sb.append("TEXT : ${f.text().replace("\r", "\\r").replace("\n", "\\n")}\n\n")
        }
        file.writeText(sb.toString(), Charsets.UTF_8)
        all.size
    }

    /** 支持 JSONL（每行一帧）与纯 HEX 文本（每行一段，# 开头为注释）。 */
    fun importFile(file: File): Result<Int> = runCatching {
        var n = 0
        file.readLines(Charsets.UTF_8).forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@forEach
            if (t.startsWith("{")) {
                val f = CaptureFrame.fromJsonl(t) ?: return@forEach
                pushImported(f)
                n++
            } else {
                val bytes = CaptureFrame.parseHex(t) ?: return@forEach
                if (bytes.isEmpty()) return@forEach
                pushImported(
                    CaptureFrame(
                        seq.getAndIncrement(), System.currentTimeMillis(), CaptureSource.IMPORT,
                        CaptureDir.RX, "import:${file.name}", 0, bytes,
                    )
                )
                n++
            }
        }
        n
    }

    private fun pushImported(frame: CaptureFrame) {
        synchronized(historyLock) {
            history.addLast(frame)
            while (history.size > MAX_HISTORY) history.removeFirst()
        }
        _frames.tryEmit(frame)
    }

    fun stopAll() {
        stopAppCapture()
        stopUdp()
        stopRelay()
    }
}

/** 顶部统计条用。 */
data class CaptureStats(
    val frames: Int = 0,
    val bytes: Long = 0,
    val tx: Int = 0,
    val rx: Int = 0,
)
