package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.DigiHeyCodec
import com.scaleplex.core.model.FirmwareFileKind
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 寺冈「升级模式」原生刷写 —— FTP over TCP 1321。
 *
 * ## 协议依据（2026-12-02 逆向 + 2026-12-03 真机抓包/复验）
 *
 * 1. `MiniProgrammer.exe` 内嵌 Unicode 字符串表（0xBB7C~0xC3A0）：`digiscale`、
 *    `<sm100|sm101|sm120|rm60>boot/program` / `…main/program`、本地文件名
 *    `sm101font.bin` / `sm101const.txb` / `sm101bmap.bap`。
 * 2. 秤端升级模式 boot 固件 `STE48_STD_FLASHv300(SM101+).bin` 内的 FTP 服务端表
 *    （0xF580~0xFB00）：命令 `USER/PASS/QUIT/STOR/RETR/DELE/PORT/PASV/ABOR/...`；
 *    文件名白名单、后缀白名单 `.hex/.bin/.txb/.bap`；应答 `150/226/227/425/553`。
 * 3. **2026-12-03 原厂工具运行时内存抓包**（`tools/digi/stor_capture.log`）：
 *    完整刷写会话，全程 0 次 553、多次 `150 open data connection.`：
 *    - 主程序 `STOR <sm101>main/program5.hex`（**单排 STE47**；`program6` 是双排 STE48）
 *    - 字库 `STOR sm101font.bin`、设置 `STOR sm101const.txb`、位图 `STOR sm101bmap.bap`
 *    - 原厂走 **PORT 主动模式**，每个文件新开一个数据端口：
 *      `PORT 10,10,10,33,216,9` / `…,221,193` / `…,227` / `…,234`
 * 4. **2026-12-03 真机只读复验**（秤 `10.10.10.221` 停在 `001 SCALE READY UPDATE`）：
 *    `USER/PASS/TYPE I` → `PORT 10,10,10,33,232,130` → `200 PORT command okay.`
 *    → `STOR <sm101>main/program5.hex` → `150 open data connection.`。
 *    未建立数据连接、未写任何字节，确认目标名与数据通道均被秤接受。
 *
 * ## `.hey` / `.hex` → Fast Format（两套尺寸，均已真机 dump 逐字节复验）
 *
 * `.hey` 是标准 Motorola S-record 文本「首尾反转 + XOR 0x4A」混淆（见 [DigiHeyCodec]）；
 * **SM100 / SM100+ 用的是明文 `.hex`**。原厂把 S-record 按地址展开成 Flash 缓冲区，
 * 空白填 `0xFF`，结构统一为 `0x20 工具头 + 镜像 + 0xFE0 尾部`，只发送中间镜像：
 *
 * - **SM101 系（`.hey`）= 1024K**：地址 `0x0..0x100000`，取 `[0:0x100000]`；
 *   原厂 dump `0x20..0x100020` 与 `DigiHeyCodec.toFastFormatImage()`
 *   **1048576/1048576 一致（0 差异）**。
 * - **SM100 系（明文 `.hex` 主程序）= 640K**：地址 `0x10000..0xB0000`，
 *   减去基址 `0x10000` 后展开成 640K；2026-12-03 16:05 原厂 dump
 *   `0x20..0xA0020` 与 `DigiHeyCodec.hexToSm100Image()`
 *   **655360/655360 一致（0 差异）**。原厂界面 `640 / 640 K` 即此缓冲区。
 *   绝不把 1024K 镜像写进 SM100。
 *
 * SM100 的 **BOOT** 地址是 `0x0..0xE4C8`（另一套布局），尚未 dump 验证，
 * 暂跳过内置刷写、提示走原厂工具，避免变砖。
 *
 * 目标名里的数字来自 **S0 输出名**：`SM100_3_Mv216.out` → `<sm100>main/program3.hex`，
 * `SM100_1_Bv200.out` → `boot/program1.hex`，SM100+ 双排用 2/4，
 * `SM101_5_Mv308.out` → `<sm101>main/program5.hex`（真机 `150` 已验证）。
 * 因此 [flash] 在 [allowHey] 打开时可以直接转换并发送，不必再依赖原厂工具。
 *
 * ## 传输策略
 *
 * 服务端实现了 PORT/PASV 与独立数据连接，实测原厂走 **PORT 主动模式**：
 * 客户端监听 → 发 `PORT` → 发 `STOR` → 秤从源端口 **1020** 回连。
 *
 * 三个必须照抄的细节（2026-12-04 pcap 逐包确认）：
 * 1. **监听端口必须是「控制连接本地端口 + 1」**。两次原厂成功会话都是
 *    控制 64452→数据 64453、控制 58192→数据 58193。秤几乎不看 `PORT` 的端口参数，
 *    固定回连「控制端口+1」；监听错端口就会 `150` 之后永远等不到回连。
 * 2. **`PORT` 之后不要读应答**：原厂发完 `PORT` 只隔 8ms 就发 `STOR`，SM100 一条
 *    应答都不回。按标准 FTP 等 `200` 会阻塞到超时（SM101 会回 `200`，故用 400ms
 *    短超时试探一次，两种机型都兼容）。
 * 3. 数据端口号大小无关（原厂用过 64453 / 58193），关键是它等于控制端口 + 1。
 *
 * ## 安全约定
 * - 只写官方清单内的虚拟路径，不提供任意路径写入；
 * - 每步校验服务器应答码，非 1xx/2xx 立即中止并回报原文；
 * - `.hey` 只有 `DigiHeyCodec.decode()` 逐行校验通过才允许转换，且必须由调用方
 *   显式传 [allowHey] = true（UI 二次确认），默认仍拒绝，避免误刷；
 * - [probeStor] 提供只读自检：只发到 `STOR` 拿应答，不写任何字节。
 */
object DigiFtpFlasher {

    private val log = LoggerFactory.getLogger(DigiFtpFlasher::class.java)

    /** SM101 系升级模式 FTP 端口（真机实测）。 */
    const val PORT = 1321

    /**
     * SM100 / SM100+ 升级模式 FTP 端口。
     * 2026-12-03 真机确认：`10.10.10.241:1021` 返回 `220 Service ready for new user.`；
     * SM100 上 1321 不监听（与 SM101 是两套 bootloader，端口不同）。
     */
    const val SM100_PORT = 1021

    /**
     * SM100 数据连接的**源端口**（只作记录，不用于主动连接）。
     *
     * 2026-12-04 `C:\temp\digi\app.pcap` 逐包确认：数据是**秤从 1020 端口回连**
     * 客户端 `PORT` 声明的监听端口（`秤:1020 → PC:64453`），属于标准 PORT 主动模式。
     * 不要写成「PC 主动 connect 秤:1020」——那个方向秤不监听，会一直超时。
     */
    const val SM100_DATA_PORT = 1020

    /** 按机型选择升级模式端口：SM100 系 1021，其余（SM101/SM120/RM60）1321。 */
    fun portFor(model: String): Int =
        if (DigiFirmwareSpec.normalizeModel(model) == "SM100") SM100_PORT else PORT

    /**
     * `PORT` 命令里 `p1` 的上限 **249** → 端口 63999。
     *
     * 秤的 FTP 对高位端口很敏感：
     * - 2026-12-03 pcap：`PORT …,255,250`(=65530, p1=255) 时数据只传到 593,920/655,360 就被秤 RST；
     * - 2026-12-09 现场：随机端口落到 p1=251 后，秤只 ACK 掉 `PORT`、**完全不 ACK 后面的 `STOR`**
     *   （控制通道连同 TCP 栈一起停摆，只能断电恢复）；
     * - 历史成功案例的端口全部 p1 ≤ 249：原厂 63740(249,60)、我们 53210(207,218)、
     *   56724(221,148)、62563(244,83)。
     *
     * 所以上限取原厂实测过的最大的 p1=249。
     */
    internal const val MAX_PORT_COMMAND_PORT = 249 * 256 + 255

    /** 读 `PORT` 应答的超时：秤多数不回（原厂直接接 `150`），偶尔回 `200 Command okay.`。 */
    private const val PORT_REPLY_TIMEOUT_MS = 400

    /** `PORT` → `STOR` 的间隔。原厂 pcap 实测 8~18ms，让秤有时间解析完 PORT 再收下一条命令。 */
    private const val PORT_TO_STOR_GAP_MS = 15L

    /**
     * 数据连接的分片大小，**必须是 1024**。
     *
     * 2026-12-09 抓包：原厂 64K 设置分 **64 段、每段恰好 1024 字节**（VB6 `SendData` 的长度），
     * 秤按这个块粒度解析记录流。我们用 8KB 分片时 TCP 会切成 1460 字节，秤端累计错位，
     * 写到 56KB（0xE000）时报 `EB18 ERROR OUT RANGE`。改成 1024 + 每块 flush 后与抓包一致。
     */
    private const val DATA_BLOCK_SIZE = 1024

    /**
     * 打开 PORT 主动模式的数据监听端口。
     *
     * **优先紧邻控制端口**（`ctrlPort+1 … +8`）：原厂 `控制 63738 / 数据 63740`，
     * 我们历史两次成功也都是 `53209→53210`、`62562→62563`，说明秤对相邻端口最友好。
     * 相邻端口被占用时才退回随机端口，并且必须 ≤ [MAX_PORT_COMMAND_PORT]（`p1 ≤ 249`）——
     * 2026-12-09 现场就是随机端口落到 p1=251，秤收下 PORT 后连 STOR 都不 ACK。
     */
    internal fun openDataServer(addr: java.net.InetAddress, ctrlPort: Int): ServerSocket {
        // 1) 优先紧邻控制端口（原厂 63738→63740，我们成功案例 53209→53210、62562→62563）
        for (delta in 1..8) {
            val cand = ctrlPort + delta
            if (cand > MAX_PORT_COMMAND_PORT) continue
            runCatching { return ServerSocket(cand, 1, addr) }
        }
        // 2) 兜底：在安全区间里**主动挑**端口。
        //    不能用 `ServerSocket(0)` 反复重试：Windows 临时端口是顺序分配的，指针一旦爬到
        //    64xxx，连续几十次都超限，重试再多次也回不到低段 —— 2026-12-09 现场就是这样
        //    落进 p1=251，秤收下 PORT 后连 STOR 都不 ACK（只能断电恢复）。
        val lo = 49152
        val hi = MAX_PORT_COMMAND_PORT
        var cand = lo + (System.nanoTime() % (hi - lo + 1)).toInt()
        repeat(hi - lo + 1) {
            val p = if (cand > hi) lo + (cand - hi - 1) else cand
            runCatching { return ServerSocket(p, 1, addr) }
            cand = p + 1
        }
        error("找不到可用的数据监听端口（$lo..$hi）")
    }

    const val USER = "ste"
    const val PASSWORD = "digiscale"

    private const val CONNECT_TIMEOUT_MS = 3000
    private const val READ_TIMEOUT_MS = 15000
    /** 单文件写入后的等待应答时间（秤写完 Flash 才回 226，原厂 640K 约 27 秒）。 */
    private const val WRITE_TIMEOUT_MS = 180_000

    /**
     * 5xx 后重连重试的最大轮次。
     *
     * 秤回 `502 Command not implemented` 之后再往同一会话发 `STOR` 不会再有 `150`
     * （真机 15:42 实测：换 `sm100font.bin` 也失败，重连后用原名即成功）。
     * 每遇到 5xx 就断开、重连、把剩余文件放到下一轮。
     */
    private const val ROUND_LIMIT = 3

    /** PASV 227 应答里的 `h1,h2,h3,h4,p1,p2`。 */
    private val PASV_RE = Regex("""(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3})""")

    /** 一次刷写中单个文件的进度回调。 */
    data class Progress(
        val file: String,
        val target: String,
        val sent: Long,
        val total: Long,
        val stage: String,
    )

    /** 刷写结果。[perFile] 记录每个文件的服务器应答，便于排查。 */
    data class FlashResult(
        val ok: Boolean,
        val written: Int,
        val failed: Int,
        val perFile: List<Pair<String, String>> = emptyList(),
        val error: String = "",
    )

    /**
     * 一个待发送文件。[image] 非空表示已由 S-record（`.hey` / `.hex`）转成
     * Fast Format 内存镜像（SM101 1024K / SM100 主程序 640K），否则从 [disk] 流式读取原始字节。
     */
    private data class Prepared(
        val meta: DigiFirmwareFile,
        val disk: File,
        val image: ByteArray?,
        /** S0 头里的程序槽号，用于精确生成 `programN.hex` 目标名。 */
        val slot: Int? = null,
        /** 跳过 128 字节地址头后的起始偏移（SM100 数据文件）。 */
        val payloadOffset: Long = 0,
        /** 需要发送的字节数；null 表示从 [payloadOffset] 发到文件末尾。 */
        val payloadLength: Long? = null,
    ) {
        val length: Long get() = image?.size?.toLong()
            ?: payloadLength
            ?: (disk.length() - payloadOffset)
    }

    /**
     * SM100 数据文件（字库/设置/位图）的 **128 字节地址头**：
     *
     * ```
     * 0x00-0x1F  ASCII "STARTADDRESSENDADDRESSFILELENGTH"
     * 0x20       STARTADDRESS  uint32 LE   → 目标 Flash 起始地址
     * 0x24       ENDADDRESS    uint32 LE   → 起始 + 长度 - 1
     * 0x28       FILELENGTH    uint32 LE   → 真正要发送的数据字节数
     * ```
     *
     * 实例（`SM100FONT_GB_V201.bin`，文件 1,310,848 B）：
     * `START=0x0B0000`、`END=0x1EFFFF`、`LEN=0x140000`，`0x80+LEN` 正好等于文件大小；
     * `0B0000` 也正是原厂 STOR 目标名 `sm100font_0B0000.bin` 里的地址段。
     *
     * **2026-12-04 决定性证据**：用 TCP 序列号算原厂实际传输量——
     * 主程序 655,360 B（=0xA0000，与镜像一致），字库 **1,310,720 B（=0x140000）**，
     * 比文件少 **128 字节**。也就是说原厂**只发数据区、跳过这个头**。
     * 我们之前把 128 字节头也当数据发了，秤校验不过 → 数据发完后不回 `226` →
     * 屏显 `EB19 ERROR ETHERNET`，秤重启后 `no main program` / 字库不生效。
     */
    private const val ADDR_HEADER_SIZE = 128
    private val ADDR_HEADER_MAGIC = "STARTADDRESSENDADDRESSFILELENGTH".toByteArray(Charsets.ISO_8859_1)

    /** 读取并校验地址头；不是这种格式返回 null（原样发送整个文件）。 */
    internal fun readAddrHeader(file: File): Pair<Long, Long>? = runCatching {
        if (file.length() <= ADDR_HEADER_SIZE) return@runCatching null
        file.inputStream().use { input ->
            val head = ByteArray(ADDR_HEADER_SIZE)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) return@runCatching null
                read += n
            }
            for (i in ADDR_HEADER_MAGIC.indices) {
                if (head[i] != ADDR_HEADER_MAGIC[i]) return@runCatching null
            }
            fun le32(off: Int): Long =
                (head[off].toLong() and 0xFF) or
                    ((head[off + 1].toLong() and 0xFF) shl 8) or
                    ((head[off + 2].toLong() and 0xFF) shl 16) or
                    ((head[off + 3].toLong() and 0xFF) shl 24)
            val start = le32(0x20)
            val len = le32(0x28)
            if (len <= 0 || ADDR_HEADER_SIZE + len > file.length()) return@runCatching null
            start to len
        }
    }.getOrNull()

    /**
     * FTP 控制通道。
     *
     * [eol] 是**发送**命令的行尾。原厂（寺冈 SM100 的刷新程序）用**单字节 `
`**：
     * 2026-12-09 抓包反推（`PORT` 两次 25/26 字节、数据口 52059/52125、`STOR` 28 字节）
     * 只有 `
` 能同时对上；我们一直发 `
`，秤会把 `
` 留在文件名/端口后面，
     * 于是报 `EB01 ERROR LOAD FILE`、也不回连数据端口。
     */
    private class Ftp(val socket: Socket, var eol: String = "\r\n") : AutoCloseable {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())

        fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return sb.toString().ifEmpty { "<EOF>" }
                if (b == '\n'.code) return sb.toString().trim('\r', '\n')
                sb.append(b.toChar())
            }
        }

        fun send(line: String) {
            output.write((line + eol).toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        /** 发送命令并读取一行应答。 */
        fun command(line: String): String {
            send(line)
            return readLine()
        }

        override fun close() {
            runCatching { send("QUIT") }
            runCatching { socket.close() }
        }
    }

    /** 型号 → 虚拟路径前缀。原厂用小写型号加尖括号：`<sm101>main/program`。 */
    fun pathPrefix(model: String): String =
        "<" + DigiFirmwareSpec.normalizeModel(model).lowercase() + ">"

    /**
     * 按优先级列出某类型所有可能的 STOR 目标名，逐个尝试、5xx 自动换下一个。
     *
     * 目标名里的数字是 **S0 输出名的程序槽号**（见 [DigiHeyCodec]）：
     * `SM100_1/3_…` = SM100 单排、`SM100_2/4_…` = SM100+ 双排、
     * `SM101_5_…` = STE47 单排（真机 `150` 已验证）、`program6` = STE48 双排。
     * [slot] 来自待刷文件自己的 S0 头，命中率最高放首位；取不到时按机型给默认序列。
     *
     * 字库/设置用 `sm100font` / `sm101font` 等（**不带**尖括号和路径），
     * SM100 原厂字符串是 `sm100font_` / `sm100const_` 前缀，故额外补一个带语言标签
     * （如 `sm100font_GB.bin`）的候选；位图固定 `…bmap.bap`。
     */
    fun candidateTargets(
        model: String,
        kind: FirmwareFileKind,
        fileName: String = "",
        slot: Int? = null,
    ): List<String> {
        val p = pathPrefix(model)
        val m = DigiFirmwareSpec.normalizeModel(model)
        val base = m.lowercase()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val tag = Regex("""(?:FONT|const)_([A-Za-z0-9]{2,4})_""", RegexOption.IGNORE_CASE)
            .find(fileName)?.groupValues?.get(1).orEmpty()
        return when (kind) {
            FirmwareFileKind.MAIN, FirmwareFileKind.BOOT -> {
                val dir = if (kind == FirmwareFileKind.MAIN) "main" else "boot"
                val defaults = if (m == "SM100") {
                    if (kind == FirmwareFileKind.BOOT) listOf(1, 2, 3, 4) else listOf(3, 4, 1, 2)
                } else {
                    listOf(5, 6)
                }
                val slots = (listOfNotNull(slot) + defaults).distinct()
                buildList {
                    slots.forEach { n ->
                        add("${p}${dir}/program${n}.hex")
                        add("${p}${dir}/program${n}")
                    }
                    add("${p}${dir}/program")
                    add("${p}${dir}/program.hex")
                    // boot 后缀白名单包含 .bin，留一个兜底变体
                    add("${p}${dir}/program.bin")
                }.distinct()
            }
            FirmwareFileKind.FONT -> buildList {
                // SM100 原厂实名带 Flash 基址段：pcap 实测 `STOR sm100font_0B0000.bin`
                if (m == "SM100") add("${base}font_0B0000.bin")
                add("${base}font.bin")
                if (tag.isNotBlank()) add("${base}font_$tag.bin")
                add("${base}font")
                add("${base}font.$ext")
            }
            FirmwareFileKind.SETTING -> buildList {
                add("${base}const.txb")
                if (tag.isNotBlank()) add("${base}const_$tag.txb")
                add("${base}const")
                add("${base}const.$ext")
            }
            FirmwareFileKind.BMAP -> listOf("${base}bmap.bap", "${base}bmap", "${base}bmap.$ext")
            FirmwareFileKind.UNKNOWN -> emptyList()
        }.filter { !it.endsWith(".") }.distinct()
    }

    /** 首选目标名（供 UI 展示与单测）。 */
    fun targetPath(model: String, kind: FirmwareFileKind): String? =
        candidateTargets(model, kind).firstOrNull()

    /** 从 227 应答中解析被动模式端口；无法解析返回 null（回退内联发送）。 */
    internal fun parsePassivePort(reply: String): Int? {
        if (!reply.startsWith("227")) return null
        val m = PASV_RE.find(reply) ?: return null
        val v = m.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
        if (v.take(4).any { it !in 0..255 } || v[4] !in 0..255 || v[5] !in 0..255) return null
        return v[4] * 256 + v[5]
    }

    /**
     * 组 FTP PORT（主动模式）命令。2026-12-03 原厂抓到 `PORT 10,10,10,33,209,193`，
     * 真机复验 `PORT 10,10,10,33,232,130` 回 `200 PORT command okay.`。
     */
    internal fun portCommand(localIp: String, port: Int): String =
        "PORT ${localIp.replace('.', ',')},${(port shr 8) and 0xFF},${port and 0xFF}"

    /**
     * 登录并读取问候语；用于「连通性自检」，不写任何数据。
     *
     * 端口按机型自动选择（SM100=1021，SM101=1321）；[model] 为空时依次尝试
     * 1321、1021，兼容扫描页「手动添加 IP」不知道机型的场景。
     */
    fun probe(ip: String, model: String? = null): Result<String> = runCatching {
        val ports = if (model.isNullOrBlank()) listOf(PORT, SM100_PORT) else listOf(portFor(model))
        var lastError: Exception? = null
        for (port in ports) {
            try {
                return@runCatching Socket().use { s ->
                    s.soTimeout = READ_TIMEOUT_MS
                    s.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
                    // 自检只发 USER/PASS/QUIT，行尾用标准 `\r\n` 即可
                    val ftp = Ftp(s)
                    val greet = ftp.readLine()
                    check(greet.startsWith("220")) { "非 FTP 应答：$greet" }
                    val u = ftp.command("USER $USER")
                    check(u.startsWith("331") || u.startsWith("230")) { "用户名被拒：$u" }
                    val p = ftp.command("PASS $PASSWORD")
                    check(p.startsWith("230")) { "密码错误：$p" }
                    runCatching { ftp.command("QUIT") }
                    "$greet | $u | $p | port=$port"
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("无法连接升级端口 $ports")
    }

    /**
     * **连通自检**：只做 `220 → USER → PASS → TYPE I`，**绝不发 `PORT` / `STOR`**。
     *
     * 方法名沿用 `probeStor` 只是为兼容既有调用方。
     *
     * 2026-12-04 真机教训：旧实现发完 `STOR` 立刻断开、不建立数据连接，秤会一直
     * 卡在「等待数据连接」状态，之后所有 `PORT` 都无响应（屏显 `EB19 ERROR
     * ETHERNET`），**必须断电才能清**。因此这里退化为纯登录自检，不碰数据通道。
     */
    fun probeStor(
        ip: String,
        model: String,
        @Suppress("UNUSED_PARAMETER") kind: FirmwareFileKind = FirmwareFileKind.MAIN,
    ): Result<String> = probe(ip, model)

    private fun isHey(f: DigiFirmwareFile): Boolean =
        f.path.substringAfterLast('.').equals("hey", true)

    /**
     * 文件本身是不是 SM100 系固件包。
     *
     * 厂商命名：100 系列主程序以 `STE16` 开头（如 `STE16_STD_Mv271(SM100_SM110_SM80CS).hey`），
     * 文件名里也常带 `SM100`。机型识别兜底用——只要中了就按 **640K** 展开。
     */
    internal fun isSm100File(name: String): Boolean {
        val n = name.uppercase()
        return n.startsWith("STE16") || n.contains("SM100")
    }

    /** SM100 系用明文 `.hex` 当主程序/引导程序（SM101 系则用混淆的 `.hey`）。 */
    private fun isHexImage(f: DigiFirmwareFile): Boolean =
        f.path.substringAfterLast('.').equals("hex", true) &&
            (f.kind == FirmwareFileKind.MAIN || f.kind == FirmwareFileKind.BOOT)

    /**
     * 按官方顺序刷写一个固件包。
     *
     * [skipBoot] 用于「boot 已是新版」的场景；[onProgress] 回报字节进度。
     * [allowHey] 打开时，S-record 主文件会先逐行校验，再转成对应尺寸的
     * Fast Format 镜像（SM101 系 1024K / SM100 主程序 **640K**）通过
     * `programN.hex` + PORT 发送（默认关闭，须由 UI 二次确认）。
     * SM100 的 BOOT 因镜像尺寸未验证会跳过并提示走原厂工具。
     * 每个文件按 [candidateTargets] 逐个尝试，`553` 会换下一个名字。
     */
    fun flash(
        ip: String,
        model: String,
        pkg: DigiFirmwarePackage,
        skipBoot: Boolean = false,
        onProgress: (Progress) -> Unit = {},
        allowHey: Boolean = false,
    ): FlashResult {
        val all = pkg.orderedFiles().filter { it.kind != FirmwareFileKind.UNKNOWN }
            .filter { skipBoot.not() || it.kind != FirmwareFileKind.BOOT }
        // SM101 系：主程序是 `.hey`，包里附带的 `.hex` 不用下传；
        // SM100 系：包里没有 `.hey`，明文 `.hex` 就是要刷的主程序/引导程序。
        val hasHey = all.any { isHey(it) }
        val files = if (hasHey) {
            all.filter { !it.path.substringAfterLast('.').equals("hex", true) }
        } else {
            all
        }
        if (files.isEmpty()) return FlashResult(false, 0, 0, error = "包内没有可下传的文件")

        val packed = files.filter { isHey(it) || isHexImage(it) }
        if (packed.isNotEmpty() && !allowHey) {
            return FlashResult(
                ok = false, written = 0, failed = packed.size,
                perFile = packed.map { it.name to "需要显式启用内置转换" },
                error = "包含 S-record 主程序（${packed.size} 个 .hey/.hex）：软件已支持" +
                    "「逐行校验 → 对应尺寸 Fast Format → programN.hex + PORT」内置刷写，" +
                    "请在确认弹窗选择「内置刷写」；或改用「原厂工具刷写」",
            )
        }

        // 2026-12-03 16:05 真机 dump 逐字节确认（tools/digi/verify_640k.py）：
        // SM100 主程序发送 **640K** 镜像 = S-record [0x10000:0xB0000]（减基址 0x10000
        // 后展开），与 `DigiHeyCodec.hexToSm100Image()` 655360/655360 完全一致，故放开
        // 内置刷写。SM100 的 BOOT 地址是 0x0..0xE4C8、镜像尺寸尚未 dump 验证，
        // 刷错会变砖 → 逐文件跳过并提示走原厂工具（不阻断同包内其它文件）。
        val sm100Model = DigiFirmwareSpec.normalizeModel(model) == "SM100"

        // 预备阶段：容器文件原样流式读取；S-record（.hey/.hex）先逐行校验，
        // 再转成对应尺寸（SM101 1024K / SM100 主程序 640K）的内存镜像，并从 S0 头取程序槽号。
        val prepared = mutableListOf<Prepared>()
        var failed = 0
        val perFile = mutableListOf<Pair<String, String>>()
        // 失败原因单独收集：UI 横幅只显示 error，若为空就只剩 `failed=N`，现场无法定位。
        val failNotes = mutableListOf<String>()
        fun fail(note: String) {
            failed++
            if (failNotes.size < 3) failNotes += note
        }
        for (f in files) {
            // 机型说 SM100，或包名是 STE16…/含 SM100（厂商 100 系命名）都按 SM100 处理
            val sm100 = sm100Model || isSm100File(f.name)
            if (sm100 && isHexImage(f) && f.kind == FirmwareFileKind.BOOT) {
                perFile += f.name to "跳过：SM100 引导程序(BOOT)镜像尺寸未 dump 验证，请用原厂工具刷写"
                continue
            }
            val disk = File(f.path)
            if (!disk.isFile) {
                fail("${f.name}: 本地文件不存在")
                perFile += f.name to "本地文件不存在：${f.path}"
                continue
            }
            if (!isHey(f) && !isHexImage(f)) {
                // 字库/设置/位图可能带 128 字节地址头：只发数据区，跳过头部（原厂行为）
                val hdr = readAddrHeader(disk)
                if (hdr != null) {
                    prepared += Prepared(
                        f, disk, null,
                        payloadOffset = ADDR_HEADER_SIZE.toLong(),
                        payloadLength = hdr.second,
                    )
                    perFile += f.name to (
                        "带地址头：起始 0x${hdr.first.toString(16).uppercase()}，" +
                            "发送 ${hdr.second} B 数据（跳过 128 B 头）"
                        )
                } else {
                    prepared += Prepared(f, disk, null)
                }
                continue
            }
            val raw = try {
                disk.readBytes()
            } catch (e: Exception) {
                fail("${f.name}: 读取固件失败：${e.message}")
                perFile += f.name to "读取固件失败：${e.message}"
                continue
            }
            val decoded = if (isHey(f)) {
                DigiHeyCodec.decode(raw)
            } else {
                DigiHeyCodec.decodeText(String(raw, Charsets.ISO_8859_1))
            }
            if (!decoded.ok) {
                fail("${f.name}: S-record 校验未通过：${decoded.reason}")
                perFile += f.name to "S-record 校验未通过：${decoded.reason}（禁止刷写）"
                continue
            }
            // 镜像尺寸只看「机型 + 文件种类」，不能只看扩展名：
            // SM100 主程序的厂商包也是 `.hey`（如 STE16_STD_Mv271(SM100_SM110_SM80CS).hey），
            // 若按 `.hey` 走 1024K，写满 640K 后秤会 RST（2026-12-07 现场）。
            val img = when {
                sm100 && f.kind == FirmwareFileKind.MAIN ->
                    if (isHey(f)) DigiHeyCodec.heyToSm100Image(raw) else DigiHeyCodec.hexToSm100Image(raw)
                isHey(f) -> DigiHeyCodec.toFastFormatImage(raw)
                else -> DigiHeyCodec.hexToFastFormatImage(raw)
            }
            if (img == null) {
                fail("${f.name}: 无法生成 Fast Format 镜像（地址越界）")
                perFile += f.name to "无法生成 Fast Format 镜像（S-record 校验或地址越界，禁止刷写）"
                continue
            }
            val slot = DigiHeyCodec.programSlot(decoded.header)
            prepared += Prepared(f, disk, img, slot)
            perFile += f.name to (
                "校验通过：${decoded.recordCount} 行 S-record / ${decoded.payloadLen} B 载荷 → " +
                    "${img.size} B Fast Format 镜像" +
                    (if (sm100 && f.kind == FirmwareFileKind.MAIN) "（SM100 640K，基址 0x10000）" else "") +
                    (slot?.let { "，S0 槽号=$it → program$it.hex" } ?: "")
                )
        }
        if (prepared.isEmpty()) {
            val onlySkippedBoot = perFile.any { it.second.startsWith("跳过") }
            return FlashResult(
                false, 0, failed, perFile,
                if (onlySkippedBoot) {
                    "本包仅有 SM100 引导程序(BOOT)，已跳过内置刷写；请用原厂工具刷 BOOT"
                } else {
                    "没有可发送的文件（检查包内文件与校验结果）"
                },
            )
        }

        var written = 0
        // 秤在 5xx（尤其 `502 Command not implemented`）之后，当前控制会话就失效了：
        // 同一会话里换下一个目标名也拿不到 `150`（真机 15:42 实测）。所以按「轮次」处理——
        // 本轮一遇 5xx 立即停手，把该文件与剩余文件留到下一轮，**断开重连**后再试。
        var pending: List<Prepared> = prepared.toList()
        val reasonByFile = mutableMapOf<String, String>()
        var round = 0

        while (pending.isNotEmpty() && round < ROUND_LIMIT) {
            round++
            val items = pending
            pending = emptyList()
            val retry = mutableListOf<Prepared>()
            val succeeded = mutableSetOf<String>()
            var seen5xx = false

            runCatching {
                val s = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(ip, portFor(model)), CONNECT_TIMEOUT_MS)
                    soTimeout = READ_TIMEOUT_MS
                }
                // 数据监听端口：优先紧邻控制端口（原厂 63738→63740），并保证 `p1 ≤ 249`。
                // 秤按 PORT 声明值回连（原厂 `控制 54127 / PORT 54624` 就不是 +1，所以仍以声明值为准）。
                val dataServer = openDataServer(s.localAddress, s.localPort)
                try {
                    s.soTimeout = READ_TIMEOUT_MS
                    // 控制命令一律标准 `\r\n`：2026-12-09 真机实测，改成单字节 `\n` 时
                    // USER/PASS 被秤拼成一条回 `530 Not logged in`，PORT 回 `502 Command not implemented`。
                    val ftp = Ftp(s)
                    val greet = ftp.readLine()
                    if (!greet.startsWith("220")) error("非 FTP 应答：$greet")
                    val u = ftp.command("USER $USER")
                    if (!u.startsWith("331") && !u.startsWith("230")) error("用户名被拒：$u")
                    val p = ftp.command("PASS $PASSWORD")
                    if (!p.startsWith("230")) error("密码错误：$p")
                    val t = ftp.command("TYPE I")
                    if (!t.startsWith("200")) error("TYPE I 被拒：$t")
                    // 行尾一律标准 CRLF。2026-12-09 11:52 真机：把 PORT/STOR 改成单字节 `\n`
                    // 后秤直接回 `502 Command not implemented`（它按 `\r\n` 断行）。
                    // 原厂抓包长度也支持 CRLF（IP 段是 11 字符）：
                    //   "PORT 10,10,10,33,203,59\r\n"  = 25 字节（原厂实测 25）
                    //   "PORT 10,10,10,33,203,157\r\n" = 26 字节（原厂实测 26）

                    for (item in items) {
                        if (seen5xx) {
                            retry += item
                            continue
                        }
                        val f = item.meta
                        // **SM100 的设置文件**按本地文件名原样下发：2026-12-09 抓包实测
                        // `STOR SM100const_CN_v216.txb`（22 字符 = 28 字节命令），而硬编码的
                        // `sm100const.txb` 秤认不出来，屏显 `EB01 ERROR LOAD FILE`。
                        // 字库/位图不能这么改：12-03 抓包实测它们带地址段（`sm100font_0B0000.bin`），
                        // SM101 也用固定名（`sm101font.bin`），仍走 [candidateTargets]。
                        val sm100File = sm100Model || isSm100File(f.name)
                        val targets = buildList {
                            if (sm100File && f.kind == FirmwareFileKind.SETTING && f.name.isNotBlank()) {
                                add(f.name)
                            }
                            addAll(candidateTargets(model, f.kind, f.name, item.slot))
                        }.distinct()
                        var handled = false
                        var lastRejection = ""
                        for (target in targets) {
                            var dataSocket: Socket? = null

                            // PORT 主动模式：先监听 → 发 PORT → 隔 ~15ms 发 STOR → accept 秤的回连。
                            // 2026-12-04 pcap：原厂 PORT→STOR 只隔 8~18ms；原厂那次秤**不**回 PORT 应答，
                            // 但 2026-12-09 抓包这台秤回了 19 字节 `200 Command okay.` —— 不消费掉就会
                            // 和 STOR 的应答错位（把 200 当成 STOR 结果，白等 15s 超时）。
                            val dataPort = dataServer.localPort
                            ftp.send(portCommand(s.localAddress.hostAddress.orEmpty(), dataPort))
                            s.soTimeout = PORT_REPLY_TIMEOUT_MS
                            val portReply = runCatching { ftp.readLine() }.getOrDefault("")
                            s.soTimeout = READ_TIMEOUT_MS
                            if (portReply.startsWith("5")) {
                                // 秤拒了 PORT：十有八九是端口被它判为非法（p1 过大），换下一轮/下个名字也没用，
                                // 直接记原因（带上端口号，现场抓包能一眼对上）
                                reasonByFile[f.name] = "PORT :$dataPort 被拒：$portReply"
                                perFile += f.name to "[第${round}轮][PORT:$dataPort] PORT 被拒：$portReply"
                                handled = true
                                break
                            }
                            Thread.sleep(PORT_TO_STOR_GAP_MS)

                            val storTry = runCatching { ftp.command("STOR $target") }
                            if (storTry.isFailure) {
                                val m = storTry.exceptionOrNull()?.message ?: "timeout"
                                reasonByFile[f.name] = "STOR $target 无应答（$m），秤可能仍在写 Flash/需要断电重启"
                                perFile += f.name to (
                                    "[第${round}轮][PORT:$dataPort] STOR $target 无应答：$m" +
                                        (portReply.takeIf { it.isNotBlank() }?.let { "（PORT 应答 $it）" } ?: "")
                                    )
                                handled = true
                                break
                            }
                            var resp = storTry.getOrThrow()
                            // 兜底：若秤把 PORT 的 200 又回了一次，继续读，直到拿到 STOR 的 1xx/5xx
                            var guard = 0
                            while (guard < 3 && !resp.startsWith("1") && !resp.startsWith("5")) {
                                resp = runCatching { ftp.readLine() }.getOrDefault("")
                                guard++
                            }
                            perFile += f.name to "[第${round}轮][PORT:$dataPort] STOR $target -> $resp"

                            if (resp.startsWith("5")) {
                                lastRejection = resp
                                // 秤已丢弃该会话，换名重试也没用 → 交给下一轮重连
                                seen5xx = true
                                reasonByFile[f.name] = "STOR $target -> $resp（会话失效）"
                                break
                            }
                            if (!resp.startsWith("1") && !resp.startsWith("2")) {
                                reasonByFile[f.name] = "STOR $target 应答异常：$resp"
                                handled = true
                                break
                            }

                            // 秤从源端口 1020 回连 dataPort，收到 STOR 后才发起。
                            dataServer.soTimeout = WRITE_TIMEOUT_MS
                            dataSocket = runCatching { dataServer.accept() }.getOrElse { e ->
                                perFile += f.name to (
                                    "数据连接未建立：秤未回连本机 :$dataPort（${e.message}）"
                                    )
                                null
                            }
                            if (dataSocket == null) {
                                reasonByFile[f.name] = "秤未回连本机 :$dataPort"
                                handled = true
                                break
                            }
                            // 减小内核发送缓冲：默认 64KB 会让数据积压在 SO_SNDBUF，
                            // 收尾时容易连同缓冲一起被丢掉（实测差额正好约 64KB）。
                            runCatching { dataSocket?.setSendBufferSize(16 * 1024) }

                            // 先把秤在数据连接上主动发的 banner 读掉。
                            // 2026-12-09 抓包：原厂每次 STOR 后，秤从 1020 回连成功都会先发
                            // 18 字节 `SM100boot   V200\r`，然后才收数据；我们之前不读它，
                            // 秤端可能因此把后续字节当成握手回执，写到 56KB（0xE000）时报
                            // `EB18 ERROR OUT RANGE`。
                            val banner = runCatching {
                                dataSocket?.soTimeout = 400
                                val inp = dataSocket?.getInputStream() ?: return@runCatching ""
                                val b = ByteArray(64)
                                val n = inp.read(b)
                                if (n > 0) String(b, 0, n, Charsets.ISO_8859_1).trim() else ""
                            }.getOrDefault("")
                            if (banner.isNotEmpty()) {
                                perFile += f.name to "[第${round}轮] 数据连接 banner: $banner"
                            }

                            val out: OutputStream = dataSocket.let { ds ->
                                BufferedOutputStream(ds.getOutputStream())
                            }
                            s.soTimeout = WRITE_TIMEOUT_MS
                            var sent = 0L
                            val total = item.length
                            val image = item.image
                            // 不人为 sleep：原厂 VB6 阻塞 send 是连续流，节奏由秤的 TCP 窗口决定
                            // （实测 640K/26.7s、1.3MB/49.5s ≈ 26KB/s）。
                            if (image != null) {
                                var off = 0
                                while (off < image.size) {
                                    val n = minOf(DATA_BLOCK_SIZE, image.size - off)
                                    out.write(image, off, n)
                                    out.flush()   // 每块单独成段，与原厂 1024B/段一致
                                    off += n
                                    sent += n
                                    onProgress(Progress(f.name, target, sent, total, "sending"))
                                }
                            } else {
                                item.disk.inputStream().use { input ->
                                    // 跳过 128 字节地址头（无头文件 payloadOffset=0）
                                    var toSkip = item.payloadOffset
                                    while (toSkip > 0) {
                                        val sk = input.skip(toSkip)
                                        if (sk <= 0) break
                                        toSkip -= sk
                                    }
                                    var remaining = item.length
                                    val buf = ByteArray(DATA_BLOCK_SIZE)
                                    while (remaining > 0) {
                                        val want = minOf(buf.size.toLong(), remaining).toInt()
                                        val n = input.read(buf, 0, want)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        out.flush()   // 每块单独成段，与原厂 1024B/段一致
                                        remaining -= n
                                        sent += n
                                        onProgress(Progress(f.name, target, sent, total, "sending"))
                                    }
                                }
                            }
                            out.flush()
                            // **必须 shutdownOutput，不能直接 close**：
                            // 发送循环已写完 655,360，但秤接收窗口小，最后 ~64KB 还堵在内核
                            // SO_SNDBUF；直接 close 会 RST 丢弃 → 秤收到不完整数据 → 不回 226。
                            runCatching { dataSocket?.shutdownOutput() }
                            s.soTimeout = WRITE_TIMEOUT_MS
                            val done = runCatching { ftp.readLine() }.getOrElse { "<no-ack>" }
                            // 排空数据连接残留，避免 close 时因未读数据发 RST
                            runCatching {
                                dataSocket?.soTimeout = 500
                                val inp = dataSocket?.getInputStream() ?: return@runCatching
                                val tmp = ByteArray(1024)
                                while (inp.read(tmp) >= 0) { /* drain */ }
                            }
                            runCatching { dataSocket?.close() }
                            perFile += f.name to ("[第${round}轮] done -> $done")
                            if (done.startsWith("2")) {
                                written++
                                succeeded += f.name
                                reasonByFile.remove(f.name)
                            } else {
                                reasonByFile[f.name] = "未收到 226（实际：$done）"
                            }
                            onProgress(Progress(f.name, target, sent, total, "done"))
                            handled = true
                            break
                        }
                        if (!handled) {
                            if (seen5xx) {
                                retry += item
                            } else {
                                reasonByFile[f.name] = "所有候选目标名均被拒绝（最后应答：$lastRejection）"
                                perFile += f.name to (
                                    "所有候选目标名均被拒绝（最后应答：$lastRejection）。" +
                                        "请确认秤已停在 `001 SCALE READY UPDATE` 升级模式"
                                    )
                            }
                        }
                    }
                    if (!seen5xx) runCatching { ftp.command("QUIT") }
                } finally {
                    runCatching { dataServer.close() }
                    runCatching { s.close() }
                }
            }.onFailure {
                if (seen5xx) {
                    log.warn("flash {} 第 {} 轮 5xx 中断: {}", ip, round, it.message)
                    retry += items.filter { it.meta.name !in succeeded }
                } else {
                    log.warn("flash {} 中止: {}", ip, it.message)
                    return FlashResult(
                        false, written, failed + retry.size, perFile,
                        it.message ?: "flash failed",
                    )
                }
            }

            pending = retry.toList()
            if (seen5xx && round < ROUND_LIMIT) {
                log.info(
                    "flash {} 收到 5xx，断开重连后重试 {} 个文件（第 {} 轮）",
                    ip, pending.size, round,
                )
            }
        }

        // 轮次用尽仍未成功的文件统一登记
        pending.forEach { item ->
            fail("${item.meta.name}: ${reasonByFile[item.meta.name] ?: "未完成"}")
        }

        val ok = failed == 0 && written > 0
        log.info("flash {} model={} written={} failed={} allowHey={}", ip, model, written, failed, allowHey)
        if (perFile.isNotEmpty()) log.info("flash {} 明细: {}", ip, perFile.joinToString(" | ") { "${it.first}: ${it.second}" })
        // 失败原因：优先用阶段失败，其次用逐文件明细的最后两条（含 STOR 目标 / PORT 端口 / 秤端应答）——
        // 之前只回 `failed=0`，现场完全看不出卡在哪一步。
        val error = if (ok) {
            ""
        } else {
            failNotes.joinToString("；").ifBlank {
                perFile.takeLast(2).joinToString("；") { "${it.first}: ${it.second}" }
                    .ifBlank { "failed=$failed" }
            }
        }
        if (!ok) log.warn("flash {} 失败明细: {}", ip, error)
        return FlashResult(ok, written, failed, perFile, error)
    }
}
