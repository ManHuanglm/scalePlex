package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.MettlerFirmwareHistory
import com.scaleplex.core.model.MettlerTargetsCodec
import com.scaleplex.driver.impl.mettler.MettlerInfoClient
import com.scaleplex.driver.impl.mettler.MettlerUdpFlasher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import javax.swing.JFileChooser

/**
 * 一行刷新目标（对齐原厂「电子秤网络刷新程序」的列表）。
 *
 * 持久化格式见 [encodeTargets] / [decodeTargets]（只存 ip/port/program/checked，
 * 在线状态与进度是运行期信息，重启后重置）。
 */
data class MtTarget(
    val ip: String,
    val port: Int = 5001,
    /** 该行单独选定的固件文件（完整路径）；空 = 用页面顶部的默认刷新程序文件。 */
    val program: String = "",
    val checked: Boolean = true,
    /** 在线状态：`-` / 在线 / 离线 */
    val online: String = "-",
    /** 在线检测读到的秤内应用版本（运行期，不持久化）。 */
    val version: String = "",
    /** 检测到的刷写协议：`ARTS`（bPlus，TCP 3001 整片 XML）/ `UDP`（bCom、RL00，5001 分块）；空 = 未检测。 */
    val protocol: String = "",
    /** 刷新状态：`-` / 刷新中 / 成功 / 失败 */
    val state: String = "-",
    val progress: Float = 0f,
    /** 本次刷写耗时（毫秒），成功后在「刷新状态」里显示 `成功(77.1s)`。 */
    val elapsedMs: Long = 0,
    val error: String = "",
)

/** 持久化编解码（实际格式见 [MettlerTargetsCodec]，放 core 以便单测）。 */
fun encodeTargets(list: List<MtTarget>): String =
    MettlerTargetsCodec.encode(
        list.map { MettlerTargetsCodec.Entry(it.ip, it.port, it.program, it.checked) },
    )

fun decodeTargets(text: String): List<MtTarget> =
    MettlerTargetsCodec.decode(text).map {
        MtTarget(ip = it.ip, port = it.port, program = it.program, checked = it.checked)
    }

/**
 * 托利多批量刷机页（形态对齐原厂 `UDPFlashCHS`：IP 段生成列表 + 在线检测 + 逐行进度）。
 *
 * 端口 5001 / 帧格式 1026 字节 / 串行 250ms 全部走 [MettlerUdpFlasher]；
 * 所有输入与列表都写入 `ScaleConfig`（`mettler*` 字段），重启后保留：
 * - 顶部「默认刷新程序文件名」支持历史记录下拉回选；
 * - 每行「称内程序」可单独选文件（优先于默认文件）；
 * - 每行「在线状态」后面可远程让秤进入刷机模式（TCP 3001）。
 */
@Composable
fun MettlerFlashPage(state: AppState) {
    val scope = rememberCoroutineScope()
    val cfg = state.config

    var fw by remember { mutableStateOf(cfg.mettlerFirmwarePath) }
    val history = remember {
        mutableStateListOf<String>().apply { addAll(MettlerFirmwareHistory.decode(cfg.mettlerFirmwareHistory)) }
    }
    var histOpen by remember { mutableStateOf(false) }
    var port by remember { mutableStateOf(cfg.mettlerPort.toString()) }
    var prefix by remember { mutableStateOf(cfg.mettlerIpPrefix) }
    var ipStart by remember { mutableStateOf(cfg.mettlerIpStart) }
    var ipEnd by remember { mutableStateOf(cfg.mettlerIpEnd) }
    val targets = remember { mutableStateListOf<MtTarget>().apply { addAll(decodeTargets(cfg.mettlerTargets)) } }
    var singleIp by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var detecting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    /** 待确认「远程进入刷机模式」的 IP，空 = 不显示确认框。 */
    var enterIp by remember { mutableStateOf("") }
    var entering by remember { mutableStateOf(false) }

    // 首次进入时按本机网段预填前缀
    if (prefix.isBlank()) {
        state.scaleService.localIpv4s().firstOrNull()?.let { ip ->
            prefix = ip.substringBeforeLast('.') + "."
            ipStart = "1"
            ipEnd = "254"
        }
    }

    fun persist() {
        val next = state.config.copy(
            mettlerPort = port.toIntOrNull() ?: 5001,
            mettlerFirmwarePath = fw,
            mettlerFirmwareHistory = MettlerFirmwareHistory.encode(history),
            mettlerIpPrefix = prefix,
            mettlerIpStart = ipStart,
            mettlerIpEnd = ipEnd,
            mettlerTargets = encodeTargets(targets),
        )
        state.config = next
        state.configService.save(next)
    }

    /** 把用过/选过的固件文件放进历史（最新在最前，去重，最多 12 条）。 */
    fun rememberFw(path: String) {
        val next = MettlerFirmwareHistory.push(history.toList(), path)
        if (next == history.toList()) return
        history.clear()
        history.addAll(next)
    }

    /** 弹文件选择框；返回 null = 取消。 */
    fun pickFirmware(initial: String): String? {
        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.FILES_ONLY
        chooser.dialogTitle = tr("mt.pickFile")
        val f = File(initial.trim())
        if (f.isFile) chooser.selectedFile = f else if (f.parentFile?.isDirectory == true) {
            chooser.currentDirectory = f.parentFile
        }
        return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            chooser.selectedFile.absolutePath
        } else {
            null
        }
    }

    /** 该行实际要刷的文件：行内单独选的优先，否则用默认文件。 */
    fun fileFor(t: MtTarget): String {
        val own = t.program.trim()
        if (own.isNotEmpty() && File(own).isFile) return own
        return fw.trim()
    }

    fun normalizedPrefix(): String {
        val p = prefix.trim()
        return if (p.isEmpty() || p.endsWith(".")) p else "$p."
    }

    fun generate() {
        val p = normalizedPrefix()
        if (p.isBlank()) {
            message = tr("mt.tb.rangeBad")
            return
        }
        val s = ipStart.trim().toIntOrNull()
        val e = ipEnd.trim().toIntOrNull()
        if (s == null || e == null || s !in 1..254 || e !in 1..254 || s > e || e - s > 253) {
            message = tr("mt.tb.rangeBad")
            return
        }
        val pt = port.toIntOrNull() ?: 5001
        targets.clear()
        for (i in s..e) targets += MtTarget(ip = "$p$i", port = pt)
        message = tr("mt.genDone").replace("%n%", targets.size.toString())
        persist()
    }

    fun addSingle() {
        val ip = singleIp.trim()
        val ok = ip.count { it == '.' } == 3 && ip.split('.').all {
            it.toIntOrNull()?.let { v -> v in 0..255 } == true
        }
        if (!ok) {
            message = tr("mt.tb.ipBad")
            return
        }
        if (targets.none { it.ip == ip }) {
            targets += MtTarget(ip = ip, port = port.toIntOrNull() ?: 5001)
        }
        singleIp = ""
        message = ""
        persist()
    }

    fun detect() {
        if (targets.isEmpty()) return
        detecting = true
        message = ""
        scope.launch {
            val idx = targets.indices.toList()
            idx.chunked(16).forEach { chunk ->
                chunk.map { i ->
                    async(Dispatchers.IO) {
                        // bCom / RL00 走 3001 的 TXT 协议；bPlus 只认 ARTS/XML，要单独回读模块信息
                        val txt = state.scaleService.readMettlerInfo(targets[i].ip)
                        if (txt.isSuccess) {
                            Triple(i, tr("mt.st.online"), txt.getOrNull()?.applSw.orEmpty() to "UDP")
                        } else {
                            val arts = state.scaleService.readMettlerArtsModules(targets[i].ip)
                            val m = arts.getOrNull()
                            Triple(
                                i,
                                if (arts.isSuccess) tr("mt.st.online") else tr("mt.st.offline"),
                                (if (arts.isSuccess) m?.softwareVersion.orEmpty() else "") to
                                    (if (arts.isSuccess) "ARTS" else ""),
                            )
                        }
                    }
                }.awaitAll().forEach { (i, online, rest) ->
                    val (ver, proto) = rest
                    targets[i] = targets[i].copy(
                        online = online,
                        version = ver.ifBlank { targets[i].version },
                        protocol = proto.ifBlank { targets[i].protocol },
                    )
                }
            }
            val onlineCount = targets.count { it.online == tr("mt.st.online") }
            val bplusCount = targets.count { it.protocol == "ARTS" }
            message = if (bplusCount > 0) {
                tr("mt.detectDoneArts")
                    .replace("%n%", onlineCount.toString())
                    .replace("%b%", bplusCount.toString())
            } else {
                tr("mt.detectDone").replace("%n%", onlineCount.toString())
            }
            detecting = false
            persist()
        }
    }

    /** @param only 只刷这些行（进模式成功后自动单行刷写用）；null = 刷所有勾选行。 */
    fun startBatch(only: List<Int>? = null) {
        val picks = only ?: targets.indices.filter { targets[it].checked }
        if (picks.isEmpty()) {
            message = tr("mt.needTargets")
            return
        }
        // 一行都没文件 → 直接提示（避免整批刷成「失败」）
        if (picks.none { File(fileFor(targets[it])).isFile }) {
            message = tr("mt.needFile")
            return
        }
        busy = true
        message = ""
        scope.launch {
            val bplusCache = mutableMapOf<String, Boolean>()
            for (i in picks) {
                val t = targets[i]
                val path = fileFor(t)
                val file = File(path)
                if (!file.isFile) {
                    targets[i] = t.copy(state = tr("mt.st.fail"), progress = 0f, error = tr("mt.row.noFile"))
                    continue
                }
                rememberFw(path)
                targets[i] = t.copy(state = tr("mt.st.flashing"), progress = 0f, error = "")
                // 刷写方式由**文件内容**决定：bPlus 是 S-record 文本（`$Firmware for …`）→ ARTS 3001 整片写；
                // bCom / RL00 是二进制 .dat → UDP 5001 分块。用户不需要额外选项。
                val isBplus = bplusCache.getOrPut(path) { state.scaleService.isMettlerArtsFirmware(path) }
                if (isBplus) {
                    val r = state.scaleService.flashMettlerArtsFirmware(t.ip, path, t.port) { pg ->
                        scope.launch {
                            targets[i] = targets[i].copy(progress = pg.percent / 100f)
                        }
                    }
                    targets[i] = targets[i].copy(
                        state = if (r.ok) tr("mt.st.ok") else tr("mt.st.fail"),
                        progress = if (r.ok) 1f else targets[i].progress,
                        error = r.error,
                        program = path,
                        elapsedMs = r.elapsedMs,
                        version = r.version.ifBlank { targets[i].version },
                        protocol = "ARTS",
                    )
                } else {
                    val r = state.scaleService.flashMettlerFirmware(t.ip, path, t.port) { pg ->
                        if (pg.seq % 20 == 0 || pg.seq == pg.total - 1) {
                            scope.launch {
                                targets[i] = targets[i].copy(progress = pg.percent / 100f)
                            }
                        }
                    }
                    targets[i] = targets[i].copy(
                        state = if (r.ok) tr("mt.st.ok") else tr("mt.st.fail"),
                        progress = if (r.ok) 1f else targets[i].progress,
                        error = r.error,
                        program = path,
                        elapsedMs = r.elapsedMs,
                        protocol = "UDP",
                    )
                }
            }
            busy = false
            persist()
        }
    }

    /**
     * 让某一行进更新模式，**成功后 3 秒自动接着刷这一行**。
     *
     * 命令按机型区分（点阵 / 数字 / 串口），由用户在对话框里选，只发一条：
     * 发错版本会让秤重启但不进刷机模式（2026-12-07 现场），所以不做「自动挨个试」。
     * 串口模式只发命令并提示，不自动刷。
     */
    fun runEnter(ip: String, frame: MettlerInfoClient.UpdateFrame) {
        message = ""
        scope.launch {
            val idx = targets.indexOfFirst { it.ip == ip }
            if (idx >= 0 && targets[idx].protocol == "ARTS") {
                // bPlus：不需要进更新模式，整片固件由 ARTS 3001 直接写入
                enterIp = ""
                message = tr("mt.bplusNoMode")
                return@launch
            }
            if (idx >= 0) {
                targets[idx] = targets[idx].copy(state = tr("mt.row.modeEntering"), elapsedMs = 0, error = "")
            }
            val r = state.scaleService.requestMettlerUpdateMode(ip, frame)
            entering = false
            enterIp = ""
            if (r.isFailure) {
                val err = r.exceptionOrNull()?.message ?: "failed"
                if (idx >= 0) targets[idx] = targets[idx].copy(state = tr("mt.st.fail"), error = err)
                message = tr("mt.enterFail").replace("%s", err)
                return@launch
            }
            if (idx >= 0) targets[idx] = targets[idx].copy(state = tr("mt.st.modeSent"))
            if (frame == MettlerInfoClient.UpdateFrame.RL00_SERIAL) {
                message = tr("mt.enterSerialSent")
                return@launch
            }
            // 以太网：秤约 3 秒重启进网络刷机状态，直接接着刷这一行
            message = tr("mt.autoFlash").replace("%ip%", ip)
            delay(3000)
            if (idx < 0 || busy) return@launch
            if (File(fileFor(targets[idx])).isFile) startBatch(listOf(idx))
            else message = tr("mt.row.noFile")
        }
    }

    Column(Modifier.fillMaxSize()) {
        // ---------- 工具条 1：文件（带历史下拉） + 端口 ----------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("mt.tb.fw"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    M3TextField(
                        value = fw,
                        onValueChange = { fw = it; persist() },
                        modifier = Modifier.weight(1f),
                        placeholder = tr("mt.noFile"),
                    )
                    Spacer(Modifier.width(4.dp))
                    M3Button(
                        "▾", small = true, tone = BtnTone.Outlined,
                        enabled = !busy,
                        onClick = { histOpen = true },
                    )
                    Spacer(Modifier.width(4.dp))
                    M3Button(tr("mt.tb.browse"), small = true, tone = BtnTone.Outlined, enabled = !busy, onClick = {
                        pickFirmware(fw)?.let { p ->
                            fw = p
                            rememberFw(p)
                            persist()
                        }
                    })
                }
                // 历史记录下拉（最近使用在最前，可一键清空）
                DropdownMenu(
                    expanded = histOpen,
                    onDismissRequest = { histOpen = false },
                    modifier = Modifier.widthIn(min = 480.dp),
                ) {
                    if (history.isEmpty()) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    tr("mt.hist.empty"), fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            enabled = false,
                            onClick = {},
                        )
                    } else {
                        Text(
                            tr("mt.hist.tip"),
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp),
                        )
                        history.forEach { path ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        path, fontSize = 12.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = if (path == fw) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface,
                                    )
                                },
                                onClick = {
                                    histOpen = false
                                    fw = path
                                    rememberFw(path)
                                    persist()
                                },
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    tr("mt.hist.clear"), fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                histOpen = false
                                history.clear()
                                persist()
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.width(14.dp))
            Text(tr("mt.tb.port"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            M3TextField(
                value = port,
                onValueChange = { v -> port = v.filter { it.isDigit() }.take(5); persist() },
                modifier = Modifier.width(86.dp),
                placeholder = "5001",
            )
        }

        Spacer(Modifier.height(10.dp))

        // ---------- 工具条 2：IP 段 + 操作 ----------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("mt.tb.range"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            M3TextField(
                value = prefix,
                onValueChange = { prefix = it; persist() },
                modifier = Modifier.width(132.dp),
                placeholder = "192.168.0.",
            )
            Spacer(Modifier.width(4.dp))
            M3TextField(
                value = ipStart,
                onValueChange = { v -> ipStart = v.filter { it.isDigit() }.take(3); persist() },
                modifier = Modifier.width(62.dp),
                placeholder = "1",
            )
            Text("  —  ", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3TextField(
                value = ipEnd,
                onValueChange = { v -> ipEnd = v.filter { it.isDigit() }.take(3); persist() },
                modifier = Modifier.width(62.dp),
                placeholder = "254",
            )
            Spacer(Modifier.width(8.dp))
            M3Button(tr("mt.tb.gen"), small = true, enabled = !busy && !detecting, onClick = { generate() })
            Spacer(Modifier.width(6.dp))
            M3Button(
                if (detecting) tr("mt.infoReading") else tr("mt.tb.detect"),
                small = true, tone = BtnTone.Outlined,
                enabled = !busy && !detecting && targets.isNotEmpty(),
                onClick = { detect() },
            )
            Spacer(Modifier.width(6.dp))
            M3Button(
                tr("mt.tb.clear"), small = true, tone = BtnTone.Ghost,
                enabled = !busy && !detecting,
                onClick = { targets.clear(); message = ""; persist() },
            )

            Spacer(Modifier.weight(1f))
            Text(tr("mt.tb.single"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            M3TextField(
                value = singleIp,
                onValueChange = { singleIp = it },
                modifier = Modifier.width(126.dp),
                placeholder = "192.168.0.66",
            )
            Spacer(Modifier.width(6.dp))
            M3Button(
                tr("mt.tb.add"), small = true, tone = BtnTone.Outlined,
                enabled = !busy && singleIp.isNotBlank(), onClick = { addSingle() },
            )
            Spacer(Modifier.width(10.dp))
            M3Button(
                if (busy) tr("fw.page.flashing") else tr("mt.tb.start"),
                tone = BtnTone.Success, enabled = !busy && !detecting, onClick = { startBatch() },
            )
        }

        if (message.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(message, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // 选了 bPlus 固件（.mot）就提示走 ARTS 直写，避免现场误以为要「进入刷机模式」
        if (fw.trim().lowercase().let { it.endsWith(".mot") || it.endsWith(".zip") }) {
            Spacer(Modifier.height(4.dp))
            Text(
                tr("mt.bplusHint"),
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Spacer(Modifier.height(10.dp))

        // ---------- 列表 ----------
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            Column(Modifier.fillMaxSize()) {
                MtHeader()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (targets.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            tr("mt.tb.empty"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(targets.size) { i ->
                            val t = targets[i]
                            MtRow(
                                t = t,
                                busy = busy || detecting,
                                onCheck = {
                                    targets[i] = targets[i].copy(checked = !t.checked)
                                    persist()
                                },
                                onPickProgram = {
                                    pickFirmware(targets[i].program.ifBlank { fw })?.let { p ->
                                        targets[i] = targets[i].copy(program = p)
                                        rememberFw(p)
                                        persist()
                                    }
                                },
                                onEnterMode = { enterIp = t.ip },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }

    // ---------- 远程进入刷机模式（逐行，可选以太网/串口通道） ----------
    if (enterIp.isNotBlank()) {
        val ip = enterIp
        AlertDialog(
            onDismissRequest = { if (!entering) enterIp = "" },
            title = { Text(tr("mt.enterTitle")) },
            text = {
                Column(Modifier.width(470.dp)) {
                    Text(tr("mt.enterIp").replace("%ip%", ip), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    Text(tr("mt.enterBody"), fontSize = 13.sp, lineHeight = 19.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(tr("mt.enterBodySerial"), fontSize = 11.sp, lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Text(tr("mt.enterWarn"), fontSize = 11.sp, lineHeight = 16.sp, color = UiColors.Warn)
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        tr("mt.enterPickHint"),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        M3Button(
                            tr("mt.enterEthMatrix"),
                            tone = BtnTone.Primary,
                            enabled = !entering && !busy,
                            onClick = { entering = true; runEnter(ip, MettlerInfoClient.UpdateFrame.BCOM230_ETHERNET) },
                        )
                        Spacer(Modifier.width(6.dp))
                        M3Button(
                            tr("mt.enterEthDigital"),
                            tone = BtnTone.Primary,
                            enabled = !entering && !busy,
                            onClick = { entering = true; runEnter(ip, MettlerInfoClient.UpdateFrame.BCOM_DIGITAL_ETHERNET) },
                        )
                        Spacer(Modifier.width(6.dp))
                        M3Button(
                            tr("mt.enterSerial"),
                            tone = BtnTone.Outlined,
                            enabled = !entering && !busy,
                            onClick = { entering = true; runEnter(ip, MettlerInfoClient.UpdateFrame.RL00_SERIAL) },
                        )
                    }
                }
            },
            dismissButton = {
                M3Button(
                    tr("common.no"), tone = BtnTone.Ghost,
                    enabled = !entering,
                    onClick = { enterIp = "" },
                )
            },
        )
    }
}

@Composable
private fun MtHeader() {
    Row(
        Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("mt.col.sel"), Modifier.width(40.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.ip"), Modifier.width(126.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.port"), Modifier.width(56.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.program"), Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(6.dp))
        Text(tr("mt.col.online"), Modifier.width(206.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.state"), Modifier.width(112.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.progress"), Modifier.width(172.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MtRow(
    t: MtTarget,
    busy: Boolean,
    onCheck: () -> Unit,
    onPickProgram: () -> Unit,
    onEnterMode: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(40.dp)) {
            Checkbox(checked = t.checked, onCheckedChange = { onCheck() })
        }
        Text(t.ip, Modifier.width(126.dp), fontSize = 11.5.sp)
        Text(t.port.toString(), Modifier.width(56.dp), fontSize = 11.5.sp)

        // 称内程序：可单独选文件（选了就优先用该文件刷这台）
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                t.program.ifBlank { "-" },
                Modifier.weight(1f), fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (t.program.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(4.dp))
            M3Button(
                tr("mt.tb.browse"), small = true, tone = BtnTone.Ghost,
                enabled = !busy, onClick = onPickProgram,
            )
        }
        Spacer(Modifier.width(6.dp))

        // 在线状态 + 版本，后面带「进入刷机模式」按钮（bPlus 走 ARTS 直写，不需要进模式）
        Row(Modifier.width(206.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                t.online, Modifier.width(36.dp), fontSize = 11.sp,
                color = when (t.online) {
                    tr("mt.st.online") -> UiColors.Success
                    tr("mt.st.offline") -> UiColors.Error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                t.version, Modifier.weight(1f), fontSize = 10.5.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            M3Button(
                tr("mt.row.mode"), small = true, tone = BtnTone.Outlined,
                enabled = !busy && t.protocol != "ARTS", onClick = onEnterMode,
            )
        }

        Text(
            // 成功时带耗时：成功(77.1s)
            if (t.state == tr("mt.st.ok") && t.elapsedMs > 0) {
                tr("mt.st.okSec")
                    .replace("%s", tr("mt.st.ok"))
                    .replace("%t", "%.1f".format(t.elapsedMs / 1000.0))
            } else {
                t.state
            },
            Modifier.width(112.dp), fontSize = 11.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = when (t.state) {
                tr("mt.st.ok") -> UiColors.Success
                tr("mt.st.fail"), tr("mt.st.flashing") -> UiColors.Error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        M3ProgressBar(t.progress, Modifier.width(172.dp))
    }
}
