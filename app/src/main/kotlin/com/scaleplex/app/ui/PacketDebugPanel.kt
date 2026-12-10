package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.capture.PacketCapture
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.CaptureDir
import com.scaleplex.core.model.CaptureFrame
import com.scaleplex.core.model.CaptureSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.JFileChooser

private val CAP_TIME = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

/**
 * 抓包调试页：把「看报文」从设置页的小弹窗升级为独立工作台。
 *
 * 四个捕获源（应用内驱动 / UDP 监听 / TCP 中继 / 手动发包）汇成一条实时帧流，
 * 左侧列表可按时分方向/来源/类型/关键字筛选，右侧对选中帧做
 * HEX dump、UTF-8·GBK 自动文本、结构化解析（ARTS Publish、FTP 应答/命令）三种视图。
 * 支持 JSONL 无损导出与导入回放，方便把现场抓包发给同事复现。
 */
@Composable
fun PacketDebugPanel(state: AppState, refresh: MutableState<Int>) {
    val cap = state.capture
    val devices = remember(refresh.value) { state.scaleService.devices() }

    // 帧历史：进入页面先回填引擎已有历史，之后实时收集热流（按 id 去重）
    val frames = remember {
        mutableStateListOf<CaptureFrame>().apply { addAll(cap.snapshot()) }
    }
    LaunchedEffect(Unit) {
        cap.frames.collect { f ->
            if (f.id > (frames.lastOrNull()?.id ?: -1L)) {
                frames.add(f)
                while (frames.size > PacketCapture.MAX_HISTORY) frames.removeAt(0)
            }
        }
    }

    var appOn by remember { mutableStateOf(cap.appCapture) }
    var udpOn by remember { mutableStateOf(cap.udpRunning) }
    var relayOn by remember { mutableStateOf(cap.relayRunning) }
    var paused by remember { mutableStateOf(cap.paused) }
    var autoScroll by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }

    var udpPorts by remember { mutableStateOf(PacketCapture.DEFAULT_UDP_PORTS) }
    var relayLocal by remember { mutableStateOf("9001") }
    var relayTarget by remember { mutableStateOf(devices.firstOrNull()?.let { "${it.ip}:${it.port}" } ?: "192.168.0.55:3001") }

    var dirFilter by remember { mutableStateOf("ALL") }
    var srcFilter by remember { mutableStateOf("ALL") }
    var kindFilter by remember { mutableStateOf("ALL") }
    var keyword by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<CaptureFrame?>(null) }
    var detailTab by remember { mutableStateOf(0) }

    // 手动发包
    var manualHost by remember { mutableStateOf(devices.firstOrNull()?.ip ?: "192.168.0.55") }
    var manualPort by remember { mutableStateOf(devices.firstOrNull()?.port?.toString() ?: "3001") }
    var manualProto by remember { mutableStateOf("TCP") }
    var manualHex by remember { mutableStateOf(true) }
    var manualInput by remember { mutableStateOf("") }
    var manualResult by remember { mutableStateOf("") }

    val filtered = frames.filter { f ->
        val dirOk = dirFilter == "ALL" || f.direction.name == dirFilter
        val srcOk = srcFilter == "ALL" || f.source.key == srcFilter
        val kindOk = kindFilter == "ALL" || f.kind().key == kindFilter
        val kwOk = keyword.isBlank() ||
            f.remote.contains(keyword, true) ||
            f.summary().contains(keyword, true) ||
            f.text().take(512).contains(keyword, true) ||
            f.hex(128).replace(" ", "").contains(keyword.replace(" ", ""), true)
        dirOk && srcOk && kindOk && kwOk
    }

    val listState = rememberLazyListState()
    LaunchedEffect(filtered.size, autoScroll) {
        if (autoScroll && filtered.isNotEmpty()) listState.animateScrollToItem(filtered.lastIndex)
    }

    fun show(msg: String) { notice = msg }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelHeader(
            title = tr("cap.title"),
            subtitle = tr("cap.subtitle"),
            actions = {
                StatusChip(
                    if (paused) tr("cap.paused") else tr("cap.live"),
                    if (paused) ChipTone.Warn else ChipTone.Success,
                )
                M3Button(tr("cap.import"), onClick = {
                    val chooser = JFileChooser()
                    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                        val n = cap.importFile(chooser.selectedFile)
                        show(n.fold(
                            { tr("cap.msg.imported").replace("%n", it.toString()) },
                            { e -> e.message ?: e.toString() },
                        ))
                    }
                }, small = true)
                M3Button(tr("cap.export"), onClick = {
                    val chooser = JFileChooser()
                    chooser.selectedFile = File("scaleplex_capture.jsonl")
                    if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                        val r = if (chooser.selectedFile.name.endsWith(".txt", true)) {
                            cap.exportText(chooser.selectedFile)
                        } else cap.exportJsonl(chooser.selectedFile)
                        show(r.fold(
                            { tr("cap.msg.exported").replace("%n", it.toString()) },
                            { e -> e.message ?: e.toString() },
                        ))
                    }
                }, small = true)
                M3Button(tr("cap.clear"), tone = BtnTone.Warn, small = true, onClick = {
                    cap.clear(); frames.clear(); selected = null; show(tr("cap.msg.cleared"))
                })
            },
        )

        // ---- 捕获源 ----
        M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(12.dp)) {
            SectionLabel(tr("cap.source"))
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                M3Switch(appOn, { on ->
                    appOn = on
                    if (on) cap.startAppCapture() else cap.stopAppCapture()
                    show(if (on) tr("cap.msg.appOn") else tr("cap.msg.appOff"))
                })
                Text(tr("cap.appTraffic"), fontSize = 13.sp)
                Text(
                    tr("cap.appTrafficHint"), fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("cap.udpPorts"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                M3TextField(udpPorts, { udpPorts = it }, modifier = Modifier.width(170.dp), placeholder = "2305,5002")
                M3Button(
                    if (udpOn) tr("cap.stop") else tr("cap.start"),
                    tone = if (udpOn) BtnTone.Warn else BtnTone.Success,
                    small = true,
                    onClick = {
                        if (udpOn) {
                            cap.stopUdp(); udpOn = false; show(tr("cap.msg.udpOff"))
                        } else {
                            val ports = udpPorts.split(',', '，', ' ', ';').mapNotNull { it.trim().toIntOrNull() }
                            val r = cap.startUdp(ports)
                            udpOn = r.isSuccess
                            show(r.fold({ it }, { tr("cap.msg.udpFail").replace("%e", it.message ?: "") }))
                        }
                    },
                )
                if (udpOn) StatusChip("UDP " + tr("cap.running"), ChipTone.Success)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("cap.relay"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                M3TextField(relayLocal, { relayLocal = it }, modifier = Modifier.width(90.dp), placeholder = "9001")
                Text("→", fontSize = 13.sp)
                M3TextField(relayTarget, { relayTarget = it }, modifier = Modifier.width(210.dp), placeholder = "192.168.0.55:3001")
                M3Button(
                    if (relayOn) tr("cap.stop") else tr("cap.start"),
                    tone = if (relayOn) BtnTone.Warn else BtnTone.Success,
                    small = true,
                    onClick = {
                        if (relayOn) {
                            cap.stopRelay(); relayOn = false; show(tr("cap.msg.relayOff"))
                        } else {
                            val host = relayTarget.substringBefore(':').trim()
                            val port = relayTarget.substringAfter(':', "").trim().toIntOrNull() ?: 0
                            val r = cap.startRelay(relayLocal.toIntOrNull() ?: 0, host, port)
                            relayOn = r.isSuccess
                            show(r.fold({ it }, { tr("cap.msg.relayFail").replace("%e", it.message ?: "") }))
                        }
                    },
                )
                if (relayOn) StatusChip(tr("cap.running"), ChipTone.Success)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                tr("cap.hint"),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- 手动发包 ----
        M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(12.dp)) {
            SectionLabel(tr("cap.manual"))
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M3TextField(manualHost, { manualHost = it }, modifier = Modifier.width(160.dp), placeholder = "192.168.0.55")
                M3TextField(manualPort, { manualPort = it }, modifier = Modifier.width(90.dp), placeholder = "3001")
                M3Select(
                    value = manualProto,
                    options = listOf("TCP" to "TCP", "UDP" to "UDP"),
                    onSelect = { manualProto = it },
                    modifier = Modifier.width(90.dp),
                )
                M3Switch(manualHex, { manualHex = it })
                Text(tr("cap.hex"), fontSize = 12.sp)
                M3Button(
                    tr("cap.send"), tone = BtnTone.Primary, small = true,
                    onClick = {
                        val bytes = if (manualHex) {
                            CaptureFrame.parseHex(manualInput)
                        } else manualInput.toByteArray(Charsets.UTF_8)
                        if (bytes == null || bytes.isEmpty()) {
                            manualResult = tr("cap.msg.badHex")
                        } else {
                            cap.sendManual(
                                manualHost.trim(), manualPort.toIntOrNull() ?: 0,
                                manualProto == "TCP", bytes, 3000,
                            ) { manualResult = it }
                            manualResult = tr("cap.msg.sending")
                        }
                    },
                )
                if (manualResult.isNotBlank()) {
                    Text(
                        manualResult, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            M3TextField(
                manualInput, { manualInput = it }, modifier = Modifier.fillMaxWidth(),
                placeholder = if (manualHex) "48 65 6C 6C 6F 0D 0A" else "输入文本，UTF-8 发送",
            )
        }

        if (notice.isNotBlank()) {
            Text(notice, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, maxLines = 2)
        }

        // ---- 列表 + 详情 ----
        Row(modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // 左：报文列表
            M3Card(
                modifier = Modifier.weight(0.58f).fillMaxHeight(),
                padding = PaddingValues(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    M3Select(
                        value = if (dirFilter == "ALL") tr("cap.filter.dir") else dirFilter,
                        options = listOf("ALL" to tr("cap.filter.all"), "TX" to "TX", "RX" to "RX"),
                        onSelect = { dirFilter = it },
                        modifier = Modifier.width(96.dp),
                    )
                    M3Select(
                        value = if (srcFilter == "ALL") tr("cap.filter.src") else tr("cap.src." + srcFilter),
                        options = listOf("ALL" to tr("cap.filter.all")) +
                            CaptureSource.entries.map { it.key to tr("cap.src." + it.key) },
                        onSelect = { srcFilter = it },
                        modifier = Modifier.width(112.dp),
                    )
                    M3Select(
                        value = if (kindFilter == "ALL") tr("cap.filter.kind") else kindFilter,
                        options = listOf("ALL" to tr("cap.filter.all")) +
                            listOf("arts", "xml", "ftpReply", "ftpCmd", "csv", "text", "binary", "empty")
                                .map { it to it },
                        onSelect = { kindFilter = it },
                        modifier = Modifier.width(116.dp),
                    )
                    M3TextField(keyword, { keyword = it }, modifier = Modifier.weight(1f), placeholder = tr("cap.filter.keyword"))
                    M3Button(
                        if (paused) tr("cap.resume") else tr("cap.pause"),
                        tone = if (paused) BtnTone.Success else BtnTone.Warn, small = true,
                        onClick = { paused = !paused; cap.setPaused(paused) },
                    )
                    M3Switch(autoScroll, { autoScroll = it })
                    Text(tr("cap.autoScroll"), fontSize = 11.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    tr("cap.stats").replace("%n", filtered.size.toString())
                        .replace("%t", frames.size.toString())
                        .replace("%b", frames.sumOf { it.size.toLong() }.toString()),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(6.dp)) {
                        if (filtered.isEmpty()) {
                            item { EmptyHint(tr("cap.empty")) }
                        }
                        items(filtered, key = { it.id }) { f ->
                            FrameRow(f, selected?.id == f.id) { selected = f }
                        }
                    }
                }
            }

            // 右：帧详情
            M3Card(
                modifier = Modifier.weight(0.42f).fillMaxHeight(),
                padding = PaddingValues(10.dp),
            ) {
                SectionLabel(tr("cap.detail"))
                Spacer(Modifier.height(6.dp))
                val f = selected
                if (f == null) {
                    EmptyHint(tr("cap.none"))
                } else {
                    Text(
                        "${CAP_TIME.format(Date(f.timestampMs))}  ${f.direction}  ${f.remote}  ${f.size} B  ${f.kind().key}",
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    TabRow(selectedTabIndex = detailTab, containerColor = Color.Transparent) {
                        listOf(tr("cap.tab.hex"), tr("cap.tab.text"), tr("cap.tab.parsed")).forEachIndexed { i, label ->
                            Tab(selected = detailTab == i, onClick = { detailTab = i }, text = { Text(label, fontSize = 12.sp) })
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val scroll = rememberScrollState()
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(8.dp)
                            .verticalScroll(scroll),
                    ) {
                        when (detailTab) {
                            0 -> Text(
                                f.hexDump(), fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            1 -> Text(
                                f.text().ifBlank { "(binary) ${f.ascii()}" },
                                fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            else -> {
                                val fields = f.structured()
                                if (fields.isEmpty()) {
                                    Text(tr("cap.parsedNone"), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        fields.forEach { (k, v) ->
                                            Row(modifier = Modifier.fillMaxWidth()) {
                                                Text(
                                                    k, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.width(120.dp), maxLines = 1,
                                                )
                                                Text(
                                                    v, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FrameRow(f: CaptureFrame, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dirColor = if (f.direction == CaptureDir.TX) UiColors.Success else UiColors.Error
    val bg = if (selected) colors.primaryContainer.copy(alpha = 0.45f) else Color.Transparent
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    CAP_TIME.format(Date(f.timestampMs)), fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant,
                )
                Surface(shape = RoundedCornerShape(4.dp), color = dirColor.copy(alpha = 0.15f)) {
                    Text(
                        f.direction.name, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, color = dirColor,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                Text(
                    f.source.key, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    f.remote, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    color = colors.onSurface, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text("${f.size}B", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(4.dp), color = colors.surfaceContainerHigh) {
                    Text(
                        f.kind().key, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                "  " + f.summary().ifBlank { f.hex(64) },
                fontSize = 10.5.sp, fontFamily = FontFamily.Monospace,
                color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            )
        }
    }
}
