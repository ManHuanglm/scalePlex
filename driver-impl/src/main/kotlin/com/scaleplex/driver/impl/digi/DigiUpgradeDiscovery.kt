package com.scaleplex.driver.impl.digi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * 寺冈「升级模式」秤发现。
 *
 * 进入 `001 SCALE READY UPDATE` 后，秤会在 `10.10.10.1~254` 上取得一个地址，
 * 但型号面板不显示 IP，用户不知道连哪个 —— 本对象负责把它扫出来。
 *
 * 识别指纹（真机 2026-12-02 @SM-110N）：
 * - 升级模式下秤在 **TCP 1321** 起一个最小 FTP 服务，连接后立即回
 *   `220 Welcome to rm60 FTP server!`；正常工作时该端口不开放；
 * - 该问候语是最强判据：能连上 1321 且带 220 欢迎语即确认是升级模式的秤；
 * - ICMP 可能被过滤，不能只用 ping 判定，必须走 TCP 指纹 + 问候语。
 *
 * 扫描只做 TCP connect，不发送任何业务数据，对秤端零副作用。
 */
object DigiUpgradeDiscovery {

    private val log = LoggerFactory.getLogger(DigiUpgradeDiscovery::class.java)

    /**
     * 升级模式端口指纹：升级模式下秤会起一个最小 FTP 服务（真机实测 1321，
     * 问候语 `220 Welcome to rm60 FTP server!`）。正常工作时该端口不开放。
     */
    /**
     * 升级模式端口指纹。**两套 bootloader 端口不同**：
     * - SM101 / SM120 / SM60 系：TCP **1321**，问候语 `220 Welcome to rm60 FTP server!`
     * - SM100 / SM100+：TCP **1021**，问候语 `220 Service ready for new user.`
     *   （2026-12-03 真机 `10.10.10.241` 确认；两个端口都是 FTP，但机型不通用）
     */
    val FINGERPRINT_PORTS = listOf(DigiFtpFlasher.PORT, DigiFtpFlasher.SM100_PORT)

    /** 官方限定网段。 */
    const val SUBNET_PREFIX = "10.10.10."

    /**
     * 通用刷机端口（多品牌共用）。
     *
     * - 寺冈 DIGI：1321（SM101 系）/ 1021（SM100 系），升级模式 FTP；
     * - 托利多 METTLER：**5001**（原厂「电子秤网络刷新程序」默认端口，2026-12-05 界面确认）；
     * - 其它常见：5002（佰伦斯 BLS）、2305（托利多 ARTS）、21（FTP 普通模式）。
     *
     * 只做 TCP connect，不发送任何业务数据，对秤端零副作用。
     */
    val UNIVERSAL_PORTS = listOf(
        DigiFtpFlasher.PORT,        // 1321 寺冈 SM101 系
        DigiFtpFlasher.SM100_PORT,  // 1021 寺冈 SM100 系
        3001,                       // 托利多 Scale Manager 管理/信息通道（TCP）
        5001,                       // 托利多刷机
        5002,                       // 佰伦斯 BLS
        2305,                       // 托利多 ARTS
        21,                         // 普通 FTP
    )

    /**
     * UDP 短包探测端口。
     *
     * **必须保持为空。** 2026-12-05 真机事故（`base2.pcap` 逐包可证）：
     * 向托利多 `192.168.0.66:5001` 发 1 字节 `0x00`，秤先回 `06 00 00`，
     * 随后屏幕显示 `stack overflow` 并停止响应 —— 它的 UDP 解析器不校验长度，
     * 短包直接把固件打崩，之后连原厂工具都刷不进去，必须断电恢复。
     *
     * 结论：**任何品牌的刷机端口都不允许用盲发短包探测**。
     * 需要探测托利多请用 [com.scaleplex.driver.impl.mettler.MettlerUdpFlasher.probe]，
     * 它发的是完整 86 字节帧。
     */
    internal val UDP_PROBE_PORTS: List<Int> = emptyList()

    /** 一台被发现的升级模式秤（也用于多品牌的通用 IP 范围探测结果）。 */
    data class UpgradeHost(
        val ip: String,
        val openPorts: List<Int>,
        val mac: String = "",
        val vendor: String = "",
        val latencyMs: Long = 0,
        /** 指纹端口的欢迎语（以 `220` 开头即确认为升级模式秤）。 */
        val greeting: String = "",
        /** 命中 220 问候语的 FTP 端口：SM101=1321，SM100=1021。 */
        val ftpPort: Int = 0,
        /** TCP 端口都没开、但 ICMP 可达（主机在线）。 */
        val icmp: Boolean = false,
        /** UDP 探测有回包的端口（托利多/佰伦斯可能是 UDP 刷机口）。 */
        val udpPorts: List<Int> = emptyList(),
    ) {
        /** 有 220 问候语且确定 FTP 端口才算确认（SM100 只开 1021、SM101 只开 1321）。 */
        val confirmed: Boolean get() = ftpPort > 0 && greeting.isNotBlank()

        /** 任意通道有响应即视为「在线」。 */
        val online: Boolean get() = openPorts.isNotEmpty() || udpPorts.isNotEmpty() || icmp
    }

    /** 本机处于 10.10.10.x 的 IPv4（原厂要求 PC 必须在该网段）。 */
    fun localUpgradeIps(): List<String> = allLocalIps().filter { it.startsWith(SUBNET_PREFIX) }

    /** 本机是否已按要求设置到 10.10.10.1~240。 */
    fun localReady(): Boolean = localUpgradeIps().any {
        val last = it.removePrefix(SUBNET_PREFIX).toIntOrNull() ?: return@any false
        last in 1..240
    }

    /**
     * 扫描 10.10.10.1~254。只探测指纹端口，先 25 后补齐 110/143，
     * 命中即返回，避免对每台主机都做三次握手。
     */
    suspend fun scan(
        timeoutMs: Int = 400,
        concurrency: Int = 96,
        ports: List<Int> = FINGERPRINT_PORTS,
    ): List<UpgradeHost> = withContext(Dispatchers.IO) {
        val self = localUpgradeIps().toSet()
        val targets = (1..254)
            .map { "$SUBNET_PREFIX$it" }
            .filter { it !in self }

        val found = coroutineScope {
            targets.chunked(concurrency).flatMap { chunk ->
                chunk.map { ip ->
                    async { probe(ip, timeoutMs, ports, allowIcmp = false) }
                }.awaitAll()
            }
        }.filterNotNull()

        val macs = arpTable()
        found.map { h ->
            val mac = macs[h.ip].orEmpty()
            h.copy(mac = mac, vendor = ouiVendor(mac))
        }.sortedBy { ipLast(it.ip) }
            .also { log.info("upgrade-mode scan: {} host(s) {}", it.size, it.map { h -> h.ip }) }
    }

    /**
     * **按 IP 范围探测**（通用连接能力，多品牌共用）。
     *
     * 原厂托利多工具是「IP 起止范围 + 在线检测」，寺冈则是固定的 `10.10.10.x`；
     * 这里统一成「给定起止 IP，逐个探测 [UNIVERSAL_PORTS]」，任何品牌都能复用。
     * 只做 TCP connect，不发送任何业务数据。
     */
    suspend fun scanRange(
        startIp: String,
        endIp: String = "",
        timeoutMs: Int = 400,
        concurrency: Int = 96,
        ports: List<Int> = UNIVERSAL_PORTS,
    ): List<UpgradeHost> = withContext(Dispatchers.IO) {
        val targets = expandRange(startIp, endIp)
        if (targets.isEmpty()) {
            log.warn("scanRange: 范围非法 start={} end={}", startIp, endIp)
            return@withContext emptyList()
        }
        val self = allLocalIps().toSet()
        val list = targets.filter { it !in self }
        val found = coroutineScope {
            list.chunked(concurrency).flatMap { chunk ->
                chunk.map { ip -> async { probe(ip, timeoutMs, ports) } }.awaitAll()
            }
        }.filterNotNull()

        val macs = arpTable()
        found.map { h ->
            val mac = macs[h.ip].orEmpty()
            h.copy(mac = mac, vendor = ouiVendor(mac))
        }.sortedBy { ipLast(it.ip) }
            .also {
                log.info("range scan {}-{}: {} host(s) {}", startIp, endIp, it.size, it.map { h -> h.ip })
            }
    }

    /** 本机全部 IPv4（不限网段）。 */
    fun allLocalIps(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic -> nic.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    /**
     * 展开 IPv4 起止范围（含端点）。`endIp` 为空时只探测 `startIp`。
     * 超过 [maxHosts] 视为输入错误，避免误填导致长时间扫描。
     */
    fun expandRange(startIp: String, endIp: String = "", maxHosts: Int = 2048): List<String> {
        val s = parseIpv4(startIp) ?: return emptyList()
        val e = parseIpv4(endIp.ifBlank { startIp }) ?: return emptyList()
        if (e < s) return emptyList()
        val count = e - s + 1
        if (count > maxHosts) return emptyList()
        return (0 until count.toInt()).map { formatIpv4(s + it) }
    }

    private fun parseIpv4(ip: String): Long? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var v = 0L
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n.toLong()
        }
        return v
    }

    private fun formatIpv4(v: Long): String =
        "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"

    /** 探测单台主机：连上后读一行欢迎语，`220 Welcome to ... FTP server` 即确认。 */
    private fun probe(
        ip: String,
        timeoutMs: Int,
        ports: List<Int>,
        allowIcmp: Boolean = true,
    ): UpgradeHost? {        val open = mutableListOf<Int>()
        var latency = 0L
        var greeting = ""
        var ftpPort = 0
        for (p in ports) {
            val t0 = System.nanoTime()
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip, p), timeoutMs)
                    if (open.isEmpty()) latency = (System.nanoTime() - t0) / 1_000_000
                    open += p
                    // 读问候语确认是秤的 FTP，而不是别的服务（SM101=1321、SM100=1021）
                    if (p in FINGERPRINT_PORTS && greeting.isBlank()) {
                        s.soTimeout = timeoutMs.coerceAtLeast(500)
                        val g = runCatching {
                            val input = s.getInputStream()
                            val sb = StringBuilder()
                            while (sb.length < 64) {
                                val b = input.read()
                                if (b < 0 || b == '\n'.code) break
                                sb.append(b.toChar())
                            }
                            sb.toString().trim()
                        }.getOrDefault("")
                        if (g.startsWith("220")) {
                            greeting = g
                            ftpPort = p
                        }
                    }
                }
            } catch (_: Exception) {
                // 单个端口失败不影响其它端口判定
            }
        }
        if (open.isEmpty()) {
            if (!allowIcmp) return null
            // TCP 全不通时的兜底：ICMP 判断主机是否在线，
            // 再对已知 UDP 刷机口发一个探测字节（托利多/佰伦斯可能是 UDP）。
            val t0 = System.nanoTime()
            val alive = runCatching {
                java.net.InetAddress.getByName(ip).isReachable(timeoutMs)
            }.getOrDefault(false)
            if (!alive) return null
            val icmpLatency = (System.nanoTime() - t0) / 1_000_000
            val udp = UDP_PROBE_PORTS.filter { udpProbe(ip, it, timeoutMs) }
            return UpgradeHost(
                ip = ip,
                openPorts = emptyList(),
                latencyMs = icmpLatency,
                icmp = true,
                udpPorts = udp,
            )
        }
        return UpgradeHost(ip = ip, openPorts = open, latencyMs = latency, greeting = greeting, ftpPort = ftpPort)
    }

    /**
     * UDP 端口探测：发一个 `0x00` 字节后等回包。
     *
     * **仅用于无害端口；刷机端口（5001/5002/2305）禁止调用**——托利多秤会被
     * 1 字节短包打成 `stack overflow`（2026-12-05 真机事故）。
     * 目前 [UDP_PROBE_PORTS] 为空，本函数实际不会被触发。
     */
    private fun udpProbe(ip: String, port: Int, timeoutMs: Int): Boolean = runCatching {
        java.net.DatagramSocket().use { s ->
            s.soTimeout = timeoutMs.coerceAtLeast(300)
            val addr = java.net.InetSocketAddress(ip, port)
            val probe = byteArrayOf(0x00)
            s.send(java.net.DatagramPacket(probe, probe.size, addr))
            val buf = ByteArray(64)
            s.receive(java.net.DatagramPacket(buf, buf.size))
            true
        }
    }.getOrDefault(false)

    /** 读取 ARP 表（`arp -a` 免管理员），用于显示 MAC 与判断是否同一台秤。 */
    fun arpTable(): Map<String, String> = runCatching {
        val proc = ProcessBuilder("arp", "-a").redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader(Charsets.ISO_8859_1).use { it.readText() }
        proc.waitFor()
        val map = mutableMapOf<String, String>()
        Regex("""(\d+\.\d+\.\d+\.\d+)\s+([0-9a-fA-F]{2}(?:-[0-9a-fA-F]{2}){5})""")
            .findAll(text)
            .forEach { m -> map[m.groupValues[1]] = m.groupValues[2].uppercase() }
        map
    }.getOrDefault(emptyMap())

    /** 常见网卡厂商标识（只覆盖扫码时能遇到的情况）。 */
    fun ouiVendor(mac: String): String {
        if (mac.isBlank()) return ""
        val oui = mac.replace('-', ':').substringBeforeLast(':').uppercase()
        return when {
            oui.startsWith("00:06:C0") -> "Mettler-Toledo"
            oui.startsWith("00:60:03") -> "村田/嵌入式网卡"
            oui.startsWith("00:0E:CF") -> "PROFIBUS Nutzerorganisation"
            oui.startsWith("00:1B:1B") -> "Siemens"
            else -> ""
        }
    }

    private fun ipLast(ip: String): Int = ip.substringAfterLast('.').toIntOrNull() ?: 0

    /** 结果格式化：把发现的 IP 拼成可直接展示的文本。 */
    fun describe(hosts: List<UpgradeHost>): String =
        hosts.joinToString("，") { h ->
            buildString {
                append(h.ip)
                if (h.mac.isNotBlank()) append(" (${h.mac})")
                if (!h.confirmed) append(" [端口不全]")
            }
        }

    /** 固件包目录（复用既有自动探测）。 */
    fun firmwareRoot(): File? = DigiFirmwareCatalog.defaultRoots().firstOrNull()
}
