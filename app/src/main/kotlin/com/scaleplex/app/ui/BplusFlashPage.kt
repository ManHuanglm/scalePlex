package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.MettlerFirmwareHistory
import com.scaleplex.core.model.MettlerTargetsCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.io.File
import javax.swing.JFileChooser

/**
 * 一行 bPlus 刷写目标。
 *
 * 持久化复用 [MettlerTargetsCodec]（`ip|port|program|checked`），bPlus 一台秤只有一个固件包，
 * `program` 段留空。
 */
data class BplusTarget(
    val ip: String,
    val port: Int = 3001,
    val checked: Boolean = true,
    /** 在线：`-` / 在线 / 离线 */
    val online: String = "-",
    /** 当前固件版本（ARTS ModuleInformation）。 */
    val version: String = "",
    /** 当前镜像版本（`bPlus_CN_SEG_190218`）。 */
    val imageVersion: String = "",
    /** `-` / 刷新中 / 成功 / 失败 */
    val state: String = "-",
    val progress: Float = 0f,
    val elapsedMs: Long = 0,
    val error: String = "",
)

fun encodeBplusTargets(list: List<BplusTarget>): String =
    MettlerTargetsCodec.encode(list.map { MettlerTargetsCodec.Entry(it.ip, it.port, "", it.checked) })

fun decodeBplusTargets(text: String): List<BplusTarget> =
    MettlerTargetsCodec.decode(text).map { BplusTarget(ip = it.ip, port = it.port, checked = it.checked) }

/**
 * 托利多 **bPlus 下位机整包刷写页**（ARTS / XML over TCP 3001）。
 *
 * 原厂工具就是「选一个 zip → 写配置 → 写固件 → 写国家配置 → 改镜像版本」，本页照此实现：
 * 固件包支持原厂 zip 整包或单个 `.mot`；每台约 70~75 秒（固件 65 秒），串行逐台刷。
 *
 * 与同目录的 [MettlerFlashPage]（bCom / RL00，UDP 5001 分块）是两套完全不同的协议，
 * 所以单独一个页签，避免现场混用。
 */
@Composable
fun BplusFlashPage(state: AppState) {
    val scope = rememberCoroutineScope()
    val cfg = state.config

    var fw by remember { mutableStateOf(cfg.bplusFirmwarePath) }
    val history = remember {
        mutableStateListOf<String>().apply { addAll(MettlerFirmwareHistory.decode(cfg.bplusFirmwareHistory)) }
    }
    var histOpen by remember { mutableStateOf(false) }
    var port by remember { mutableStateOf(cfg.bplusPort.toString()) }
    var prefix by remember { mutableStateOf(cfg.bplusIpPrefix) }
    var ipStart by remember { mutableStateOf(cfg.bplusIpStart) }
    var ipEnd by remember { mutableStateOf(cfg.bplusIpEnd) }
    val targets = remember {
        mutableStateListOf<BplusTarget>().apply { addAll(decodeBplusTargets(cfg.bplusTargets)) }
    }
    var singleIp by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    if (prefix.isBlank()) {
        state.scaleService.localIpv4s().firstOrNull()?.let { ip ->
            prefix = ip.substringBeforeLast('.') + "."
            ipStart = "1"
            ipEnd = "254"
        }
    }

    fun persist() {
        val next = state.config.copy(
            bplusFirmwarePath = fw,
            bplusFirmwareHistory = MettlerFirmwareHistory.encode(history),
            bplusIpPrefix = prefix,
            bplusIpStart = ipStart,
            bplusIpEnd = ipEnd,
            bplusPort = port.toIntOrNull() ?: 3001,
            bplusTargets = encodeBplusTargets(targets),
        )
        state.config = next
        state.configService.save(next)
    }

    fun rememberFw(path: String) {
        val next = MettlerFirmwareHistory.push(history.toList(), path)
        if (next == history.toList()) return
        history.clear()
        history.addAll(next)
    }

    fun pickFirmware(initial: String): String? {
        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.FILES_ONLY
        chooser.dialogTitle = tr("bp.pickFile")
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

    fun normalizedPrefix(): String {
        val p = prefix.trim()
        return if (p.isEmpty() || p.endsWith(".")) p else "$p."
    }

    fun generate() {
        val p = normalizedPrefix()
        val s = ipStart.trim().toIntOrNull()
        val e = ipEnd.trim().toIntOrNull()
        if (p.isBlank()) {
            message = tr("mt.tb.rangeBad")
            return
        }
        if (s == null || e == null || s !in 1..254 || e !in 1..254 || s > e || e - s > 253) {
            message = tr("mt.tb.rangeBad")
            return
        }
        val pt = port.toIntOrNull() ?: 3001
        targets.clear()
        for (i in s..e) targets += BplusTarget(ip = "$p$i", port = pt)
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
            targets += BplusTarget(ip = ip, port = port.toIntOrNull() ?: 3001)
        }
        singleIp = ""
        message = ""
        persist()
    }

    /** 读每台的模块信息：机型 / 当前固件版本 / 镜像版本（同时刷新在线状态）。 */
    fun readVersions() {
        if (targets.isEmpty()) return
        reading = true
        message = ""
        scope.launch {
            targets.indices.chunked(8).forEach { chunk ->
                chunk.map { i ->
                    async(Dispatchers.IO) {
                        i to state.scaleService.readMettlerArtsModules(targets[i].ip, targets[i].port)
                    }
                }.awaitAll().forEach { (i, r) ->
                    val m = r.getOrNull()
                    targets[i] = targets[i].copy(
                        online = if (r.isSuccess) tr("mt.st.online") else tr("mt.st.offline"),
                        version = m?.softwareVersion.orEmpty().ifBlank { targets[i].version },
                        imageVersion = m?.imageVersion.orEmpty().ifBlank { targets[i].imageVersion },
                    )
                }
            }
            message = tr("bp.readDone").replace("%n%", targets.count { it.online == tr("mt.st.online") }.toString())
            reading = false
        }
    }

    /** 逐台串行刷写（每台约 70 秒，串行更稳，也避免同时写 Flash 把秤拖垮）。 */
    fun start() {
        val picks = targets.indices.filter { targets[it].checked }
        if (picks.isEmpty()) {
            message = tr("mt.needTargets")
            return
        }
        val file = File(fw.trim())
        if (!file.isFile) {
            message = tr("mt.needFile")
            return
        }
        if (!state.scaleService.isMettlerArtsFirmware(file.absolutePath)) {
            message = tr("bp.badFile")
            return
        }
        rememberFw(file.absolutePath)
        busy = true
        message = ""
        scope.launch {
            var done = 0
            for (i in picks) {
                val t = targets[i]
                targets[i] = t.copy(state = tr("mt.st.flashing"), progress = 0f, error = "", elapsedMs = 0)
                message = tr("bp.progressOf")
                    .replace("%c%", (done + 1).toString())
                    .replace("%n%", picks.size.toString())
                    .replace("%ip%", t.ip)
                val r = state.scaleService.flashMettlerArtsFirmware(
                    t.ip, file.absolutePath, t.port,
                ) { pg ->
                    scope.launch { targets[i] = targets[i].copy(progress = pg.percent / 100f) }
                }
                targets[i] = targets[i].copy(
                    state = if (r.ok) tr("mt.st.ok") else tr("mt.st.fail"),
                    progress = if (r.ok) 1f else targets[i].progress,
                    error = r.error,
                    elapsedMs = r.elapsedMs,
                    version = r.version.ifBlank { targets[i].version },
                    imageVersion = r.imageVersion.ifBlank { targets[i].imageVersion },
                    online = if (r.ok) tr("mt.st.online") else targets[i].online,
                )
                done++
            }
            busy = false
            message = tr("bp.allDone")
                .replace("%ok%", targets.count { it.state == tr("mt.st.ok") }.toString())
                .replace("%n%", picks.size.toString())
            persist()
        }
    }

    Column(Modifier.fillMaxSize()) {
        // ---------- 固件包 + 端口 ----------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("bp.tb.fw"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    M3TextField(
                        value = fw,
                        onValueChange = { fw = it; persist() },
                        modifier = Modifier.weight(1f),
                        placeholder = tr("bp.noFile"),
                    )
                    Spacer(Modifier.width(4.dp))
                    M3Button("▾", small = true, tone = BtnTone.Outlined, enabled = !busy, onClick = { histOpen = true })
                    Spacer(Modifier.width(4.dp))
                    M3Button(tr("mt.tb.browse"), small = true, tone = BtnTone.Outlined, enabled = !busy, onClick = {
                        pickFirmware(fw)?.let { p ->
                            fw = p
                            rememberFw(p)
                            persist()
                        }
                    })
                }
                DropdownMenu(
                    expanded = histOpen,
                    onDismissRequest = { histOpen = false },
                    modifier = Modifier.widthIn(min = 480.dp),
                ) {
                    if (history.isEmpty()) {
                        DropdownMenuItem(
                            text = {
                                Text(tr("mt.hist.empty"), fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            },
                            enabled = false,
                            onClick = {},
                        )
                    } else {
                        history.forEach { path ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        path, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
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
                                Text(tr("mt.hist.clear"), fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.error)
                            },
                            onClick = { histOpen = false; history.clear(); persist() },
                        )
                    }
                }
            }
            Spacer(Modifier.width(14.dp))
            Text(tr("bp.tb.port"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            M3TextField(
                value = port,
                onValueChange = { v -> port = v.filter { it.isDigit() }.take(5); persist() },
                modifier = Modifier.width(86.dp),
                placeholder = "3001",
            )
        }

        Spacer(Modifier.height(10.dp))

        // ---------- IP 段 + 操作 ----------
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
            M3Button(tr("mt.tb.gen"), small = true, enabled = !busy && !reading, onClick = { generate() })
            Spacer(Modifier.width(6.dp))
            M3Button(
                if (reading) tr("mt.infoReading") else tr("bp.tb.read"),
                small = true, tone = BtnTone.Outlined,
                enabled = !busy && !reading && targets.isNotEmpty(),
                onClick = { readVersions() },
            )
            Spacer(Modifier.width(6.dp))
            M3Button(
                tr("mt.tb.clear"), small = true, tone = BtnTone.Ghost,
                enabled = !busy && !reading,
                onClick = { targets.clear(); message = ""; persist() },
            )

            Spacer(Modifier.weight(1f))
            Text(tr("mt.tb.single"), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            M3TextField(
                value = singleIp,
                onValueChange = { singleIp = it },
                modifier = Modifier.width(126.dp),
                placeholder = "192.168.0.233",
            )
            Spacer(Modifier.width(6.dp))
            M3Button(
                tr("mt.tb.add"), small = true, tone = BtnTone.Outlined,
                enabled = !busy && singleIp.isNotBlank(), onClick = { addSingle() },
            )
            Spacer(Modifier.width(10.dp))
            M3Button(
                if (busy) tr("fw.page.flashing") else tr("bp.tb.start"),
                tone = BtnTone.Success, enabled = !busy && !reading, onClick = { start() },
            )
        }

        if (message.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(message, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            tr("bp.hint"),
            fontSize = 10.5.sp,
            color = MaterialTheme.colorScheme.primary,
        )

        Spacer(Modifier.height(10.dp))

        // ---------- 列表 ----------
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            Column(Modifier.fillMaxSize()) {
                BpHeader()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (targets.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(tr("bp.empty"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(targets.size) { i ->
                            val t = targets[i]
                            BpRow(
                                t = t,
                                busy = busy || reading,
                                onCheck = {
                                    targets[i] = targets[i].copy(checked = !t.checked)
                                    persist()
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BpHeader() {
    Row(
        Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("mt.col.sel"), Modifier.width(40.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.ip"), Modifier.width(140.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.port"), Modifier.width(60.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("bp.col.version"), Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("bp.col.image"), Modifier.width(150.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.state"), Modifier.width(112.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(tr("mt.col.progress"), Modifier.width(172.dp), fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BpRow(t: BplusTarget, busy: Boolean, onCheck: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(40.dp)) {
            Checkbox(checked = t.checked, enabled = !busy, onCheckedChange = { onCheck() })
        }
        Text(
            t.ip, Modifier.width(140.dp), fontSize = 11.5.sp,
            color = when (t.online) {
                tr("mt.st.online") -> UiColors.Success
                tr("mt.st.offline") -> UiColors.Error
                else -> MaterialTheme.colorScheme.onSurface
            },
        )
        Text(t.port.toString(), Modifier.width(60.dp), fontSize = 11.5.sp)
        Text(
            t.version.ifBlank { "-" },
            Modifier.weight(1f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (t.version.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            t.imageVersion.ifBlank { "-" },
            Modifier.width(150.dp), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (t.imageVersion.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            if (t.state == tr("mt.st.ok") && t.elapsedMs > 0) {
                tr("mt.st.okSec")
                    .replace("%s", tr("mt.st.ok"))
                    .replace("%t", "%.1f".format(t.elapsedMs / 1000.0))
            } else {
                t.state
            },
            Modifier.width(112.dp), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = when (t.state) {
                tr("mt.st.ok") -> UiColors.Success
                tr("mt.st.fail"), tr("mt.st.flashing") -> UiColors.Error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        M3ProgressBar(t.progress, Modifier.width(172.dp))
    }
}
