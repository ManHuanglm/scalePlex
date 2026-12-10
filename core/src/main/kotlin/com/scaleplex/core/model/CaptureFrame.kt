package com.scaleplex.core.model

/**
 * 抓包调试页共用的帧模型与解析工具（纯 Kotlin，不依赖 UI / 网络层）。
 *
 * 设计目标：现场调试秤时要能一眼看出「谁发的、发的什么、内容是什么」，
 * 所以每帧同时保留原始字节、HEX、自动解码文本、帧类型与结构化字段，
 * 并能无损导出成 JSONL 供离线回放 / 发给同事复现。
 */
enum class CaptureSource(val key: String) {
    /** 应用内驱动经 CommEventBus 发出的 TX/RX。 */
    APP("app"),
    /** 本机 UDP 端口监听到的秤端主动推送。 */
    UDP("udp"),
    /** TCP 中继转发的双向流量。 */
    RELAY("relay"),
    /** 调试页手动发送 / 收到的响应。 */
    MANUAL("manual"),
    /** 从文件导入。 */
    IMPORT("import"),
    ;

    companion object {
        fun of(key: String): CaptureSource = entries.firstOrNull { it.key == key } ?: IMPORT
    }
}

enum class CaptureDir(val key: String) {
    TX("tx"), RX("rx");

    companion object {
        fun of(key: String): CaptureDir = entries.firstOrNull { it.key == key } ?: RX
    }
}

/** 帧类型：用于列表标签、筛选与详情解析。 */
enum class FrameKind(val key: String) {
    ARTS_PUBLISH("arts"),
    XML("xml"),
    FTP_REPLY("ftpReply"),
    FTP_COMMAND("ftpCmd"),
    CSV("csv"),
    TEXT("text"),
    BINARY("binary"),
    EMPTY("empty"),
}

/**
 * 一帧抓到的原始报文。
 * [remote] 形如 `192.168.0.55:3001`；[localPort] 为监听/中继的本机端口（0 = 未知）。
 */
data class CaptureFrame(
    val id: Long,
    val timestampMs: Long,
    val source: CaptureSource,
    val direction: CaptureDir,
    val remote: String,
    val localPort: Int = 0,
    val data: ByteArray,
    val note: String = "",
) {
    val size: Int get() = data.size

    /** 空格分隔的 HEX，`max` 限制字符数用于列表摘要。 */
    fun hex(max: Int = Int.MAX_VALUE): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(data.size * 3)
        for (b in data) {
            if (sb.length >= max) break
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append("%02X".format(b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /** 带偏移与 ASCII 的标准 hexdump（每行 16 字节）。 */
    fun hexDump(bytesPerLine: Int = 16, maxLines: Int = 4096): String = buildString {
        if (data.isEmpty()) {
            append("(empty)")
            return@buildString
        }
        val lines = (data.size + bytesPerLine - 1) / bytesPerLine
        for (line in 0 until minOf(lines, maxLines)) {
            val off = line * bytesPerLine
            append("%08X  ".format(off))
            for (i in 0 until bytesPerLine) {
                val p = off + i
                if (p < data.size) append("%02X ".format(data[p].toInt() and 0xFF)) else append("   ")
                if (i == 7) append(' ')
            }
            append(" |")
            for (i in 0 until bytesPerLine) {
                val p = off + i
                if (p >= data.size) break
                val c = (data[p].toInt() and 0xFF).toChar()
                append(if (c.code in 32..126) c else '.')
            }
            append('|')
            if (line < minOf(lines, maxLines) - 1) append('\n')
        }
        if (lines > maxLines) append("\n… 余 %d 行未显示".format(lines - maxLines))
    }

    /** 非打印字节替换为 `.` 的 ASCII 视图。 */
    fun ascii(): String = buildString(data.size) {
        for (b in data) {
            val c = (b.toInt() and 0xFF).toChar()
            append(if (c.code in 32..126) c else '.')
        }
    }

    /** UTF-8 优先；出现替换符时回退 GBK（部分秤固件品名/中文用 GBK）。 */
    fun text(): String {
        if (data.isEmpty()) return ""
        val utf8 = String(data, Charsets.UTF_8)
        if ('\uFFFD' !in utf8) return utf8
        return runCatching { String(data, java.nio.charset.Charset.forName("GBK")) }.getOrDefault(utf8)
    }

    fun kind(): FrameKind = classify(data, text())

    /** 列表用的一行摘要。 */
    fun summary(): String {
        val t = text()
        return when (kind()) {
            FrameKind.EMPTY -> "(empty)"
            FrameKind.ARTS_PUBLISH -> {
                val f = structured().toMap()
                "ARTS Publish · " + listOf("modelname", "ipaddress", "deviceno", "messagetype")
                    .mapNotNull { k -> f[k]?.let { "$k=$it" } }.joinToString(" · ")
            }
            FrameKind.XML -> t.lineSequence().firstOrNull()?.take(90) ?: "<xml>"
            FrameKind.FTP_REPLY -> t.lineSequence().firstOrNull()?.trim()?.take(110) ?: ""
            FrameKind.FTP_COMMAND -> t.lineSequence().firstOrNull()?.trim()?.take(110) ?: ""
            FrameKind.CSV -> t.lineSequence().firstOrNull()?.take(110) ?: ""
            FrameKind.TEXT -> t.lineSequence().firstOrNull()?.take(110) ?: ""
            FrameKind.BINARY -> hex(48)
        }
    }

    /** 结构化字段（详情「解析」视图）；未知二进制返回空。 */
    fun structured(): List<Pair<String, String>> {
        val t = text()
        val k = kind()
        if (k == FrameKind.BINARY || k == FrameKind.EMPTY) return emptyList()
        if (k == FrameKind.FTP_REPLY) {
            val line = t.lineSequence().firstOrNull()?.trim().orEmpty()
            val code = line.take(3)
            return listOf("应答码" to code, "含义" to ftpMeaning(code), "原文" to line.removePrefix(code).trim())
        }
        if (k == FrameKind.FTP_COMMAND) {
            val line = t.lineSequence().firstOrNull()?.trim().orEmpty()
            val cmd = line.substringBefore(' ', line)
            return listOf("命令" to cmd, "参数" to line.removePrefix(cmd).trim())
        }
        if (k == FrameKind.ARTS_PUBLISH || k == FrameKind.XML) {
            val map = xmlFields(t)
            val priority = listOf(
                "messagetype", "actioncode", "modelname", "deviceid", "serialnumber",
                "firmwareversion", "deviceno", "departmentid", "ipaddress", "tcpport",
                "devicetime", "timesinceset",
            )
            val ordered = linkedMapOf<String, String>()
            priority.forEach { key -> map[key]?.let { ordered[key] = it } }
            map.forEach { (key, value) -> ordered.putIfAbsent(key, value) }
            return ordered.toList().take(40)
        }
        val lines = t.lineSequence().take(12).toList()
        return lines.mapIndexed { i, line -> "行 ${i + 1}" to line.take(200) }
    }

    /** 无损导出为一行 JSON（data 用 HEX 保存）。 */
    fun toJsonl(): String = buildString {
        append('{')
        append("\"id\":").append(id).append(',')
        append("\"ts\":").append(timestampMs).append(',')
        append("\"src\":\"").append(jsonEscape(source.key)).append("\",")
        append("\"dir\":\"").append(jsonEscape(direction.key)).append("\",")
        append("\"remote\":\"").append(jsonEscape(remote)).append("\",")
        append("\"port\":").append(localPort).append(',')
        append("\"note\":\"").append(jsonEscape(note)).append("\",")
        append("\"hex\":\"").append(hex()).append('"')
        append('}')
    }

    companion object {
        private val JSON_FIELD = Regex(""""(\w+)"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        private val NUMBER_FIELD = Regex(""""(\w+)"\s*:\s*(-?\d+)""")
        private val XML_ELEM = Regex(
            """<([A-Za-z_][\w.:-]*)[^>]*?>([^<]*)</\1>""", RegexOption.IGNORE_CASE,
        )
        private val XML_ATTR = Regex("""([A-Za-z_][\w.:-]*)\s*=\s*["']([^"']*)["']""")
        private val FTP_COMMANDS = setOf(
            "USER", "PASS", "TYPE", "PASV", "PORT", "STOR", "RETR", "DELE", "CWD",
            "QUIT", "ABOR", "LIST", "PWD", "RNFR", "RNTO", "SIZE", "FEAT", "SYST", "NOOP",
        )

        fun classify(data: ByteArray, text: String): FrameKind {
            if (data.isEmpty()) return FrameKind.EMPTY
            val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (trimmed.startsWith("<")) {
                return if (trimmed.contains("<NetworkExploration", ignoreCase = true) ||
                    trimmed.contains("MessageType=\"Publish\"", ignoreCase = true)
                ) FrameKind.ARTS_PUBLISH else FrameKind.XML
            }
            val firstLine = trimmed.lineSequence().firstOrNull()?.trim().orEmpty()
            if (firstLine.length >= 3 && firstLine.take(3).all { it.isDigit() } &&
                (firstLine.length == 3 || firstLine[3] == ' ' || firstLine[3] == '-')
            ) return FrameKind.FTP_REPLY
            val cmd = firstLine.substringBefore(' ', firstLine).uppercase()
            if (cmd in FTP_COMMANDS) return FrameKind.FTP_COMMAND
            val printable = data.count { b ->
                val c = b.toInt() and 0xFF
                c in 9..13 || c in 32..126 || c > 127
            }
            if (printable < data.size * 0.8) return FrameKind.BINARY
            return if (firstLine.contains(',') || text.contains('\n')) FrameKind.CSV else FrameKind.TEXT
        }

        /** 抽取 XML 元素文本与属性，键统一小写、去命名空间前缀。 */
        fun xmlFields(raw: String): Map<String, String> {
            val out = linkedMapOf<String, String>()
            XML_ELEM.findAll(raw).forEach { m ->
                val key = m.groupValues[1].substringAfter(':').lowercase()
                val value = m.groupValues[2].trim()
                if (key.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(key, value)
            }
            XML_ATTR.findAll(raw).forEach { m ->
                val key = m.groupValues[1].substringAfter(':').lowercase()
                val value = m.groupValues[2]
                if (key.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(key, value)
            }
            return out
        }

        fun ftpMeaning(code: String): String = when (code) {
            "150" -> "打开数据连接，开始传输"
            "200" -> "命令成功"
            "220" -> "FTP 服务就绪"
            "221" -> "再见"
            "226" -> "传输完成"
            "227" -> "进入被动模式"
            "230" -> "登录成功"
            "250" -> "文件操作成功"
            "331" -> "需要密码"
            "350" -> "文件/目录存在"
            "421" -> "连接超时"
            "425" -> "无法打开数据连接"
            "426" -> "传输中止"
            "451" -> "本地处理错误"
            "500" -> "语法错误 / 命令无法识别"
            "501" -> "参数错误"
            "502" -> "命令未实现"
            "530" -> "未登录"
            "550" -> "没有该文件/目录"
            "552" -> "超出存储配额"
            "553" -> "文件名不允许（白名单未命中）"
            else -> "其它应答"
        }

        /** 解析 HEX 输入：支持空格 / 0x / 冒号 / 逗号 / 换行分隔。 */
        fun parseHex(text: String): ByteArray? {
            val clean = text.replace(Regex("""0[xX]"""), "")
                .filter { !it.isWhitespace() && it != ',' && it != ':' && it != '-' && it != ';' }
            if (clean.isEmpty()) return ByteArray(0)
            if (clean.length % 2 != 0) return null
            if (!clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return ByteArray(clean.length / 2) { i ->
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                ((hi shl 4) or lo).toByte()
            }
        }

        /** 从 JSONL 行还原；字段缺失或 HEX 非法返回 null。 */
        fun fromJsonl(line: String): CaptureFrame? {
            if (line.isBlank() || !line.trimStart().startsWith("{")) return null
            val fields = JSON_FIELD.findAll(line).associate { m ->
                m.groupValues[1] to jsonUnescape(m.groupValues[2])
            }
            val numbers = NUMBER_FIELD.findAll(line).associate { m ->
                m.groupValues[1] to m.groupValues[2]
            }
            val hex = fields["hex"] ?: return null
            val data = parseHex(hex) ?: return null
            return CaptureFrame(
                id = numbers["id"]?.toLongOrNull() ?: fields["id"]?.toLongOrNull() ?: 0L,
                timestampMs = numbers["ts"]?.toLongOrNull() ?: fields["ts"]?.toLongOrNull()
                    ?: System.currentTimeMillis(),
                source = CaptureSource.of(fields["src"].orEmpty()),
                direction = CaptureDir.of(fields["dir"].orEmpty()),
                remote = fields["remote"].orEmpty(),
                localPort = numbers["port"]?.toIntOrNull() ?: fields["port"]?.toIntOrNull() ?: 0,
                data = data,
                note = fields["note"].orEmpty(),
            )
        }

        private fun jsonEscape(s: String): String = buildString {
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 32) append("\\u%04X".format(c.code)) else append(c)
            }
        }

        private fun jsonUnescape(s: String): String = buildString {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c != '\\' || i + 1 >= s.length) {
                    append(c); i++; continue
                }
                when (s[i + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '"' -> append('"')
                    '\\' -> append('\\')
                    'u' -> {
                        if (i + 5 < s.length) {
                            runCatching { s.substring(i + 2, i + 6).toInt(16).toChar() }
                                .onSuccess { append(it) }
                            i += 6
                            continue
                        }
                    }
                    else -> append(s[i + 1])
                }
                i += 2
            }
        }
    }
}
