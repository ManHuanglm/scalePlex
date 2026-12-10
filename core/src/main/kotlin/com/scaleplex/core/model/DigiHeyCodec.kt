package com.scaleplex.core.model

/**
 * 寺冈 DIGI S-record 固件解码器（`.hey` 混淆格式 + SM100 的明文 `.hex`）。
 *
 * ## 逆向结论（2026-12-03）
 *
 * `.hey` **不是**私有二进制，而是标准 Motorola S-record 文本经两层可逆变换后的产物：
 *
 * 1. 整个文件按字节**首尾反转**；
 * 2. 每个字节与 `0x4A` **异或**。
 *
 * 解码后字节集恰好只有 19 种：`0-9 A-F` 共 16 个十六进制字符，加 `\r`、`\n`、`S`。
 * 实测原厂 `STE47_CN_Mv308b01(SM101).hey`（1,762,258 B）解码后为 **10133 行**，
 * 全部通过 S-record 校验和：1 条 S0 头、10131 条 S2 数据记录（810,171 B 载荷）、1 条 S8。
 *
 * **SM100 / SM100+ 用的是明文 `.hex`**（同样是 Motorola S-record），
 * 不需要反转/异或，直接走 [decodeText] / [srecordToImage] / [hexToFastFormatImage]。
 *
 * ## S0 头里的「程序槽号」决定 FTP 目标名
 *
 * 原厂 `MiniProgrammer.exe` 字符串表里有模板 `<sm100>main/program?.hex`，
 * 运行时那个 `?` 就是 S0 输出名中间的数字：
 *
 * | S0 头 | 机型 | 类型 | 目标名 |
 * |---|---|---|---|
 * | `SM100_1_Bv200.out` | SM100 单排 | BOOT | `<sm100>boot/program1.hex` |
 * | `SM100_3_Mv216.out` | SM100 单排 | MAIN | `<sm100>main/program3.hex` |
 * | `SM100_2_Bv200.out` | SM100+ 双排 | BOOT | `<sm100>boot/program2.hex` |
 * | `SM100_4_Mv265.out` | SM100+ 双排 | MAIN | `<sm100>main/program4.hex` |
 * | `SM101_5_Mv308.out` | SM101 单排 STE47 | MAIN | `<sm101>main/program5.hex`（真机已验证 `150`） |
 *
 * ## Fast Format 镜像（两套尺寸，2026-12-03 均真机 dump 逐字节复验）
 *
 * 原厂工具把 S-record 按地址展开成 Flash 缓冲区、空白填 `0xFF`（擦除态），
 * 缓冲区结构统一为 `0x20 工具头 + 镜像 + 0xFE0 尾部`，发送的只是中间镜像：
 *
 * | 机型 | 主程序 S-record 地址 | 镜像 | 缓冲区总长 | dump 结果 |
 * |---|---|---|---|---|
 * | SM101（`.hey`） | `0x000000..0x100000` | **1024K** `[0:0x100000]` | 1,052,672 B | `0x20..0x100020` 与 [toFastFormatImage] **1048576/1048576 一致** |
 * | SM100（明文 `.hex`） | `0x010000..0x0B0000` | **640K** `[0x10000:0xB0000]` | 659,456 B | `0x20..0xA0020` 与 [hexToSm100Image] **655360/655360 一致** |
 *
 * 即 SM100 主程序 = S-record 地址**减去基址 `0x10000`** 后展开到 640K，
 * 不能用 1MB 镜像（前 64K 空白 + 长度不符，有变砖风险）。原厂界面
 * `Buffer Format: Fast Format … 640 / 640 K` 就是这块 640K 缓冲区。
 * SM100 的 BOOT 地址是 `0x0..0xE4C8`，尚未 dump 验证，暂不内置转换。
 */
object DigiHeyCodec {

    /** 原厂对 `.hey` 的 S-record 文本逐字节使用的异或键。 */
    const val XOR_KEY = 0x4A

    /** 原厂 Flash→Program 对 `.hey`（SM101 系）显示的发送量：`1024K`。 */
    const val IMAGE_SIZE = 0x100000

    /** SM100 / SM100+ 主程序镜像尺寸：`640K`（真机 dump 逐字节确认）。 */
    const val SM100_IMAGE_SIZE = 0xA0000

    /** SM100 主程序 S-record 的起始地址，展开镜像时需减去该基址。 */
    const val SM100_BASE = 0x10000

    /** S0 输出名里的程序槽号：`SM100_3_Mv216.out` → 3。 */
    private val SLOT_RE = Regex("""SM\d{2,3}\+?_(\d)_""", RegexOption.IGNORE_CASE)

    /** 混淆后允许出现的 19 种字节（十六进制字符 + \r + \n + S）。 */
    private val LEGAL_BYTES: Set<Int> = buildSet {
        for (c in "0123456789ABCDEF") add(c.code xor XOR_KEY)
        add('\n'.code xor XOR_KEY)
        add('\r'.code xor XOR_KEY)
        add('S'.code xor XOR_KEY)
    }

    private val S_MARK = 'S'.code xor XOR_KEY
    private val CR_MARK = '\r'.code xor XOR_KEY
    private val LF_MARK = '\n'.code xor XOR_KEY

    /**
     * 解码结果。[ok] 表示「格式合法 + 所有行校验和通过 + 有结束记录 + 有数据」，
     * 可直接用作固件主文件的「校验通过」门槛。
     *
     * @param srecord 还原出的标准 S-record 文本（CRLF 换行），可另存为 `.hex` 供比对/分析。
     */
    data class Decoded(
        val ok: Boolean,
        val reason: String = "",
        val header: String = "",
        val recordCount: Int = 0,
        val badLines: Int = 0,
        val terminated: Boolean = false,
        val startAddr: Long = -1,
        val endAddr: Long = -1,
        val payloadLen: Long = 0,
        val srecord: String = "",
    )

    /**
     * 快速判别：取前 4 KiB，要求全部字节落在 19 种合法集合内，且至少出现一次
     * `S` 与 `\r`/`\n`。用于把 `.hey` 与普通 `.hex`、裸镜像区分开，避免误解码。
     */
    fun isLikelyHey(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        var hasS = false
        var hasEol = false
        val n = minOf(bytes.size, 4096)
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xFF
            if (v !in LEGAL_BYTES) return false
            if (v == S_MARK) hasS = true
            if (v == CR_MARK || v == LF_MARK) hasEol = true
        }
        return hasS && hasEol
    }

    /** `.hey`：首尾反转 + 异或还原成明文，再交给 [decodeText] 逐行校验。 */
    fun decode(bytes: ByteArray): Decoded {
        if (bytes.isEmpty()) return Decoded(false, "空文件")
        if (!isLikelyHey(bytes)) return Decoded(false, "不是 .hey 编码（字节集不匹配）")
        val plain = ByteArray(bytes.size) { i ->
            (bytes[bytes.size - 1 - i].toInt() xor XOR_KEY).toByte()
        }
        return decodeText(String(plain, Charsets.ISO_8859_1))
    }

    /** 明文 S-record（SM100 的 `.hex`）逐行校验；不会抛 IO 异常。 */
    fun decodeText(text: String): Decoded {
        var badLines = 0
        var records = 0
        var terminated = false
        var header = ""
        var minAddr = Long.MAX_VALUE
        var maxAddr = -1L
        var payload = 0L
        val kept = mutableListOf<String>()

        for (raw in text.split("\r\n", "\n")) {
            val line = raw.trim()
            if (line.length < 4 || line[0] != 'S') continue
            val body = hexToBytes(line.substring(2))
            if (body == null || body.size < 2) {
                badLines++
                continue
            }
            // S-record 校验：从长度字节到校验和，累加和低 8 位必须为 0xFF。
            if ((body.sumOf { it.toInt() and 0xFF } and 0xFF) != 0xFF) {
                badLines++
                continue
            }
            records++
            kept += line

            when (val type = line[1].digitToIntOrNull() ?: -1) {
                0 -> {
                    // 原厂 S0 不带地址字段：长度字节之后、校验和之前全是 ASCII 输出名。
                    header = String(body, 1, body.size - 2, Charsets.ISO_8859_1).trim()
                }
                7, 8, 9 -> terminated = true
                1, 2, 3 -> {
                    val addrLen = when (type) { 1 -> 2; 2 -> 3; else -> 4 }
                    if (body.size < 1 + addrLen + 1) {
                        badLines++
                        continue
                    }
                    var addr = 0L
                    for (i in 0 until addrLen) {
                        addr = (addr shl 8) or (body[1 + i].toLong() and 0xFF)
                    }
                    val dataLen = body.size - 1 - addrLen - 1
                    if (dataLen > 0) {
                        if (addr < minAddr) minAddr = addr
                        if (addr + dataLen > maxAddr) maxAddr = addr + dataLen
                        payload += dataLen
                    }
                }
            }
        }

        val reason = buildString {
            if (badLines > 0) append("$badLines 行校验和/格式异常")
            if (records == 0) append(if (isNotEmpty()) "；" else "").append("无有效 S-record 行")
            if (!terminated) append(if (isNotEmpty()) "；" else "").append("缺少 S7/S8/S9 结束记录")
            if (payload <= 0) append(if (isNotEmpty()) "；" else "").append("未解析到数据记录")
        }
        return Decoded(
            ok = badLines == 0 && records > 0 && terminated && payload > 0,
            reason = reason,
            header = header,
            recordCount = records,
            badLines = badLines,
            terminated = terminated,
            startAddr = if (maxAddr >= 0) minAddr else -1,
            endAddr = if (maxAddr >= 0) maxAddr - 1 else -1,
            payloadLen = payload,
            srecord = if (kept.isEmpty()) "" else kept.joinToString("\r\n", postfix = "\r\n"),
        )
    }

    /** 从明文 S-record 文本里取 S0 输出名（`SM100_3_Mv216.out`）。 */
    fun srecordHeader(text: String): String {
        for (raw in text.split("\r\n", "\n")) {
            val line = raw.trim()
            if (line.length < 6 || !line.startsWith("S0")) continue
            val body = hexToBytes(line.substring(2)) ?: continue
            if (body.size < 2) continue
            return String(body, 1, body.size - 2, Charsets.ISO_8859_1).trim()
        }
        return ""
    }

    /** 从 S0 输出名提取程序槽号；取不到返回 null（由调用方走默认候选）。 */
    fun programSlot(header: String): Int? =
        SLOT_RE.find(header)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * 把**明文** S-record 文本按地址展开成 [size] 字节 Fast Format 镜像，
     * 未覆盖区域填 `0xFF`。任一数据行校验和错误或地址越界都返回 null。
     *
     * @param addrBias 地址基址偏移：SM100 主程序 S-record 从 `0x10000` 起，
     *   展开成 640K 镜像时需传 [SM100_BASE]，把 `0x10000` 映射到镜像偏移 0。
     */
    fun srecordToImage(text: String, size: Int = IMAGE_SIZE, addrBias: Int = 0): ByteArray? {
        val img = ByteArray(size) { 0xFF.toByte() }
        var dataRecords = 0
        for (raw in text.split("\r\n", "\n")) {
            val line = raw.trim()
            if (line.length < 4 || line[0] != 'S') continue
            val type = line[1].digitToIntOrNull() ?: continue
            if (type !in 1..3) continue
            val body = hexToBytes(line.substring(2)) ?: return null
            if ((body.sumOf { it.toInt() and 0xFF } and 0xFF) != 0xFF) return null
            val addrLen = when (type) { 1 -> 2; 2 -> 3; else -> 4 }
            if (body.size < 1 + addrLen + 1) continue
            var addr = 0
            for (i in 0 until addrLen) {
                addr = (addr shl 8) or (body[1 + i].toInt() and 0xFF)
            }
            val payload = body.copyOfRange(1 + addrLen, body.size - 1)
            val off = addr - addrBias
            if (off < 0 || off + payload.size > size) return null
            System.arraycopy(payload, 0, img, off, payload.size)
            dataRecords++
        }
        return if (dataRecords > 0) img else null
    }

    /** `.hey`（混淆格式）→ 1024K Fast Format 镜像；校验不过返回 null。 */
    fun toFastFormatImage(bytes: ByteArray, size: Int = IMAGE_SIZE): ByteArray? {
        val decoded = decode(bytes)
        if (!decoded.ok) return null
        return srecordToImage(decoded.srecord, size)
    }

    /** 非 SM100 的明文 `.hex` → 1024K Fast Format 镜像；校验不过返回 null。 */
    fun hexToFastFormatImage(bytes: ByteArray, size: Int = IMAGE_SIZE): ByteArray? {
        val text = String(bytes, Charsets.ISO_8859_1)
        if (!text.trimStart().startsWith("S")) return null
        if (!decodeText(text).ok) return null
        return srecordToImage(text, size)
    }

    /**
     * SM100 / SM100+ **主程序**明文 `.hex` → **640K** Fast Format 镜像。
     *
     * S-record 地址从 `0x10000` 起、到 `0xB0000` 结束，展开时减去 [SM100_BASE]，
     * 得到 `[0x10000:0xB0000]` 这 640K（等价于减基址后展开到 640K）。
     * 校验不过、地址低于基址或越过 640K 都返回 null。
     *
     * 2026-12-03 与原厂工具内存 dump 的真实 640K 镜像比对：
     * **655360 / 655360 逐字节一致，0 差异**（见 `tools/digi/verify_640k.py`）。
     */
    fun hexToSm100Image(bytes: ByteArray): ByteArray? {
        val text = String(bytes, Charsets.ISO_8859_1)
        if (!text.trimStart().startsWith("S")) return null
        if (!decodeText(text).ok) return null
        return srecordToImage(text, SM100_IMAGE_SIZE, SM100_BASE)
    }

    /**
     * `.hey`（混淆格式）→ **SM100 640K** 主程序镜像。
     *
     * 厂商一个 `.hey` 覆盖 SM100 / SM110 / SM80CS，S-record 地址同样从 `0x10000` 起；
     * 而 SM100 的 Fast Format 缓冲区只有 **640K**——按 1024K 发会在写满 640K 后被秤 RST
     * （2026-12-07 现场：`发送中 … 704 KB / 1.0 MB` 时报 `Connection reset by peer`）。
     */
    fun heyToSm100Image(bytes: ByteArray): ByteArray? {
        val decoded = decode(bytes)
        if (!decoded.ok) return null
        return srecordToImage(decoded.srecord, SM100_IMAGE_SIZE, SM100_BASE)
    }

    /** 从文件字节里读出 S0 槽号：兼容 `.hey` 与明文 `.hex`。 */
    fun slotOf(bytes: ByteArray): Int? {
        val text = if (isLikelyHey(bytes)) {
            val plain = ByteArray(bytes.size) { i ->
                (bytes[bytes.size - 1 - i].toInt() xor XOR_KEY).toByte()
            }
            String(plain, Charsets.ISO_8859_1)
        } else {
            String(bytes, Charsets.ISO_8859_1)
        }
        return programSlot(srecordHeader(text))
    }

    private fun hexToBytes(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
