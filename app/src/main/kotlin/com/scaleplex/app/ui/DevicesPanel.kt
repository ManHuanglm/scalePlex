package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.MtLabelEditorLauncher
import com.scaleplex.app.ui.table.ScrollableTable
import com.scaleplex.app.ui.table.TableHeader
import com.scaleplex.app.ui.table.TableRow
import com.scaleplex.app.ui.table.cellPadding
import com.scaleplex.app.ui.table.rememberRowHover
import com.scaleplex.app.ui.table.rememberTableState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.MtLabelEditor
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.ScaleGroup
import com.scaleplex.service.WritePlan
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * 设备管理面板：分组筛选与分组管理、设备增删改、按分组一键下发、批量下发与时间同步。
 * 设备列表使用与 PLU 一致的可滚动表格（状态点 / 名称 / 品牌 / 分组 / 通信地址 / 操作）。
 */
@Composable
fun DevicesPanel(state: AppState, refresh: MutableState<Int>) {
    var groupFilter by remember { mutableStateOf<Long?>(null) }
    var devices by remember(refresh.value, groupFilter) {
        mutableStateOf(state.scaleService.devices(groupFilter))
    }
    var groups by remember(refresh.value) { mutableStateOf(state.scaleService.groups()) }
    var editing by remember { mutableStateOf<ScaleDevice?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var groupEditing by remember { mutableStateOf<ScaleGroup?>(null) }
    var showGroupEditor by remember { mutableStateOf(false) }
    var batchResults by remember { mutableStateOf<Map<Long, BatchResult>?>(null) }
    var editorMessage by remember { mutableStateOf<String?>(null) }
    var showTimeSync by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var clearPlan by remember { mutableStateOf<WritePlan?>(null) }
    var clearTyped by remember { mutableStateOf("") }
    var clearUnsafe by remember { mutableStateOf(false) }
    var showSnapshotDialog by remember { mutableStateOf(false) }
    var showScanDialog by remember { mutableStateOf(false) }
    var showFirmwareDialog by remember { mutableStateOf(false) }
    var actionMessage by remember { mutableStateOf("") }
    // 长耗时操作（校时 ~17s、读流水 ~35s）必须有可见的进行中状态，期间禁用同组按钮
    var busyAction by remember { mutableStateOf<String?>(null) }
    val checked = remember { mutableStateListOf<Long>() }
    val scope = rememberCoroutineScope()

    val online = devices.count { state.deviceRuntimes[it.id]?.status == DeviceStatus.ONLINE }

    /**
     * 操作失败时的提示：设备此刻是离线状态就直说"离线"，不要抛驱动原始错误码
     * （例如 DIGI 的 `-5 机器未定义错误`——用户看不懂，实际只是秤没开机/不在线）。
     */
    fun failureText(device: ScaleDevice, err: Throwable): String {
        val msg = err.message.orEmpty()
        // 托利多中间件没启动：给可执行的处理建议，而不是 MTScaleAPI 的 EXEC=False
        if (msg.contains("ScaleKey 服务未运行") || msg.contains("9898")) {
            return tr("device.mtServiceDown")
        }
        return if (state.deviceRuntimes[device.id]?.status == DeviceStatus.OFFLINE) {
            tr("device.opOffline")
        } else {
            err.message ?: "failed"
        }
    }
    val table = rememberTableState(
        listOf(36.dp, 84.dp, 60.dp, 122.dp, 56.dp, 100.dp, 100.dp, 96.dp, 80.dp, 148.dp, 200.dp),
    )

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            M3Button(tr("device.scan"), onClick = {
                state.refreshDeviceStatus()
                actionMessage = tr("device.scanning")
            })
            M3Button(tr("device.add"), tone = BtnTone.Success, onClick = {
                editing = ScaleDevice(name = "", brand = ScaleBrand.DIGI, groupId = groupFilter ?: 0)
                showEditor = true
            })
            M3Button(tr("scan.title"), onClick = { showScanDialog = true })
            ToolbarSpacer()
            M3Button(tr("device.pingAll"), tone = BtnTone.Primary, onClick = {
                state.refreshDeviceStatus()
                actionMessage = tr("device.pinging")
            })
        }

        if (actionMessage.isNotBlank()) {
            Text(
                actionMessage,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
        ) {
            // ---- 左：设备分组 ----
            M3Card(
                modifier = Modifier.width(UiDimens.SideColumnWidth).fillMaxHeight(),
                padding = PaddingValues(16.dp),
            ) {
                SectionLabel(tr("device.group"))
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(2.dp),
                ) {
                    CategorySideItem(tr("group.all"), groupFilter == null) { groupFilter = null }
                    groups.forEach { g ->
                        CategorySideItem(g.name, groupFilter == g.id) { groupFilter = g.id }
                    }
                }
                Spacer(Modifier.height(12.dp))
                M3Button(
                    tr("group.add"),
                    tone = BtnTone.Ghost,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        groupEditing = ScaleGroup(name = "")
                        showGroupEditor = true
                    },
                )
                if (groupFilter != null) {
                    M3Button(
                        tr("group.edit"),
                        tone = BtnTone.Ghost,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            groups.firstOrNull { it.id == groupFilter }?.let {
                                groupEditing = it
                                showGroupEditor = true
                            }
                        },
                    )
                    M3Button(
                        tr("group.delete"),
                        tone = BtnTone.Ghost,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            groupFilter?.let { state.scaleService.deleteGroup(it) }
                            groupFilter = null
                            refresh.value++
                        },
                    )
                }
                Spacer(Modifier.weight(1f))
            }

            // ---- 中：设备表格 ----
            M3Card(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                padding = PaddingValues(0.dp),
            ) {
                DeviceTableHeader(devices, checked)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (devices.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        EmptyHint(tr("device.emptyHint"))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(devices.size, key = { devices[it].id }) { i ->
                            val d = devices[i]
                            val status = state.deviceRuntimes[d.id]?.status ?: DeviceStatus.UNKNOWN
                            DeviceSimpleRow(
                                name = d.name.ifBlank { d.brand.displayName + " " + scaleNoOf(d) },
                                model = d.brand.displayName + " " + d.model,
                                ip = d.ip,
                                port = d.port.toString(),
                                status = status,
                                checked = checked.contains(d.id),
                                selected = selectedId == d.id,
                                onCheck = { c -> if (c) checked.add(d.id) else checked.remove(d.id) },
                                onSelect = { selectedId = d.id },
                                onEdit = { editing = d; showEditor = true },
                                onDelete = {
                                    scope.launch {
                                        state.scaleService.deleteDevice(d.id)
                                        if (selectedId == d.id) selectedId = null
                                        refresh.value++
                                    }
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }

            // ---- 右：设备详情 ----
            DeviceDetailPanel(
                device = devices.firstOrNull { it.id == selectedId },
                runtime = devices.firstOrNull { it.id == selectedId }
                    ?.let { state.deviceRuntimes[it.id] },
                groupName = devices.firstOrNull { it.id == selectedId }
                    ?.let { d -> groups.firstOrNull { it.id == d.groupId }?.name ?: tr("group.none") } ?: "",
                busyLabel = busyAction,
                onSyncTime = {
                    val device = devices.firstOrNull { it.id == selectedId }
                    if (device != null && busyAction == null) {
                        scope.launch {
                            busyAction = tr("device.syncing")
                            try {
                                state.scaleService.syncTime(device).fold(
                                    onSuccess = { actionMessage = tr("device.syncTimeDone") },
                                    onFailure = { actionMessage = failureText(device, it) },
                                )
                            } finally {
                                busyAction = null
                            }
                        }
                    }
                },
                onClearPlu = { showClearConfirm = true },
                onSnapshots = { showSnapshotDialog = true },
                onFirmware = { showFirmwareDialog = true },
                onReadTrade = {
                    val device = devices.firstOrNull { it.id == selectedId }
                    if (device != null && busyAction == null) {
                        scope.launch {
                            busyAction = tr("device.readingTrade")
                            try {
                                state.scaleService.readTradeLog(device).fold(
                                    onSuccess = { list ->
                                        state.tradeLogService.store(device.id, list)
                                        actionMessage = if (list.isEmpty() && !state.scaleService.supportsUpload(device)) {
                                            tr("device.readTradeEmptyNoUpload")
                                        } else {
                                            tr("device.readTradeDone") + " " + list.size
                                        }
                                    },
                                    onFailure = { actionMessage = failureText(device, it) },
                                )
                            } finally {
                                busyAction = null
                            }
                        }
                    }
                },
            )
        }
    }

    if (showTimeSync) {
        TimeSyncDialog(state, onDismiss = { showTimeSync = false })
    }
    if (showClearConfirm) {
        val clearDevice = devices.firstOrNull { it.id == selectedId }
        // 打开确认框时一次性回收秤端：既拿到真实条数，也顺手建好回滚快照（避免执行时再读一遍秤）
        LaunchedEffect(showClearConfirm, selectedId) {
            clearPlan = null
            clearTyped = ""
            clearUnsafe = false
            if (clearDevice != null) {
                clearPlan = state.scaleService
                    .prepareWrite(listOf(clearDevice), emptyList(), "before-clear")[clearDevice.id]
            }
        }
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(tr("device.confirmWipe"), fontSize = 22.sp) },
            text = {
                Column {
                    val plan = clearPlan
                    if (plan == null) {
                        Text(tr("diff.preparing"), fontSize = 14.sp)
                    } else {
                        Text(
                            tr("device.wipeMessage").replace("%s", clearDevice?.name.orEmpty()),
                            fontSize = 14.sp,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            tr("wipe.count").replace("%s", plan.diff.scaleTotal.toString()),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            if (plan.protected) tr("diff.snapshot").replace("%s", plan.snapshotId.toString())
                            else plan.warning.ifBlank { tr("diff.noSnapshot") },
                            fontSize = 12.sp,
                            color = if (plan.protected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = clearTyped,
                            onValueChange = { clearTyped = it },
                            singleLine = true,
                            label = { Text(tr("wipe.typeName").replace("%s", clearDevice?.name.orEmpty())) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!plan.protected) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = clearUnsafe, onCheckedChange = { clearUnsafe = it })
                                Text(tr("wipe.unsafe"), fontSize = 12.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                M3Button(
                    tr("common.yes"), tone = BtnTone.Danger,
                    enabled = clearPlan != null && clearTyped == clearDevice?.name.orEmpty() &&
                        (clearPlan?.protected == true || clearUnsafe),
                    onClick = {
                        val plan = clearPlan
                        val device = clearDevice
                        if (plan != null && device != null) {
                            showClearConfirm = false
                            scope.launch {
                                busyAction = tr("device.clearingPlu")
                                try {
                                    state.scaleService.deleteAllPlu(
                                        device,
                                        allowUnsafe = !plan.protected,
                                        snapshotReady = plan.protected,
                                    ).fold(
                                        onSuccess = { actionMessage = tr("device.wipeDone") },
                                        onFailure = { actionMessage = failureText(device, it) },
                                    )
                                } finally {
                                    busyAction = null
                                }
                            }
                        }
                    },
                )
            },
            dismissButton = { M3Button(tr("common.no"), tone = BtnTone.Ghost, onClick = { showClearConfirm = false }) },
        )
    }
    if (showSnapshotDialog) {
        val snapshotDevice = devices.firstOrNull { it.id == selectedId }
        if (snapshotDevice != null) {
            SnapshotDialog(state, snapshotDevice, onDismiss = { showSnapshotDialog = false })
        }
    }
    if (showFirmwareDialog) {
        val firmwareDevice = devices.firstOrNull { it.id == selectedId }
        if (firmwareDevice != null) {
            FirmwareDialog(
                state,
                firmwareDevice,
                onDismiss = { showFirmwareDialog = false },
                onLaunched = { actionMessage = it },
            )
        }
    }
    if (showScanDialog) {
        NetworkScanDialog(
            state,
            onDismiss = { showScanDialog = false },
            onAdded = { refresh.value++ },
        )
    }
    if (showEditor && editing != null) {
        DeviceEditorDialog(state, editing!!, groups, onDismiss = { showEditor = false }) {
            if (editing!!.id == 0L) state.scaleService.addDevice(it) else state.scaleService.updateDevice(it)
            refresh.value++
            showEditor = false
        }
    }
    if (showGroupEditor && groupEditing != null) {
        GroupEditorDialog(groupEditing!!, onDismiss = { showGroupEditor = false }) {
            if (groupEditing!!.id == 0L) {
                state.scaleService.addGroup(it.name, it.note)
            } else {
                state.scaleService.updateGroup(it)
            }
            refresh.value++
            showGroupEditor = false
        }
    }
    batchResults?.let {
        BatchResultDialog(state, it, onDismiss = { batchResults = null })
    }
    editorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { editorMessage = null },
            title = { Text(tr("device.labelEditor")) },
            text = { Text(message, fontSize = 12.sp) },
            confirmButton = {
                Button(onClick = { editorMessage = null }) { Text(tr("common.ok")) }
            },
        )
    }
}

/** 设备表格列标题（ScaleKey 风格密集网格）。 */
private fun deviceHeaders(): List<String> = listOf(
    tr("device.field.status"),
    tr("device.field.no"),
    tr("device.field.ip"),
    tr("device.field.port"),
    tr("device.field.brand"),
    tr("device.field.scaleType"),
    tr("device.field.group"),
    tr("device.field.comm"),
    tr("device.field.infoTime"),
    tr("common.actions"),
)

@Composable
private fun DeviceTableRow(
    table: com.scaleplex.app.ui.table.TableState,
    d: ScaleDevice,
    status: DeviceStatus,
    lastSeen: Long,
    groupName: String,
    checked: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    onCheck: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onLabelEditor: () -> Unit,
    onDelete: () -> Unit,
) {
    val (hoverSource, hovered) = rememberRowHover()
    TableRow(
        table,
        modifier = Modifier
            .background(
                when {
                    selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                    hovered -> MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)
                    else -> Color.Transparent
                },
            )
            .hoverable(hoverSource)
            .clickable(onClick = onSelect),
    ) { index, _ ->
        when (index) {
            0 -> Checkbox(checked = checked, onCheckedChange = onCheck, modifier = Modifier.cellPadding())
            1 -> Row(Modifier.cellPadding(), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(status)
                Spacer(Modifier.width(6.dp))
                Text(statusLabel(status), fontSize = 11.sp, maxLines = 1)
            }
            2 -> Text(scaleNoOf(d), Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1)
            3 -> Text(d.ip, Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            4 -> Text(d.port.toString(), Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1)
            5 -> Text(d.brand.displayName, Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1)
            6 -> Text(d.model, Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            7 -> Text(groupName, Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            8 -> Text(d.commType.name, Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1)
            9 -> Text(formatInfoTime(lastSeen), Modifier.cellPadding(), fontSize = 11.sp, maxLines = 1)
            else -> Row(Modifier.cellPadding(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onEdit) { Text(tr("device.edit"), fontSize = 11.sp) }
                // 托利多标签格式由专用编辑器维护：按机型启动 VisEdit / bLabel / SmartLabel
                if (d.brand == ScaleBrand.METTLER_TOLEDO) {
                    TextButton(onClick = onLabelEditor) {
                        Text(tr("device.labelEditor"), fontSize = 11.sp)
                    }
                }
                TextButton(onClick = onDelete) {
                    Text(tr("device.delete"), fontSize = 11.sp, color = UiColors.Error)
                }
            }
        }
    }
}

/** 最近一次成功获取秤信息的时间（ScaleKey 风格 yyyy/MM/dd HH:mm:ss；无记录显示 -）。 */
private fun formatInfoTime(lastSeen: Long): String =
    if (lastSeen <= 0L) "-"
    else java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(lastSeen))

/** 自动识别防抖：IP 输入停顿该时长后触发探测。 */
private const val AUTO_DETECT_DEBOUNCE_MS = 1200L

/** IPv4 格式校验（四段 0~255 数字）。 */
private fun isValidIpv4(ip: String): Boolean {
    val parts = ip.trim().split(".")
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.toIntOrNull()?.let { it in 0..255 } == true
    }
}

@Composable
private fun GroupEditorDialog(initial: ScaleGroup, onDismiss: () -> Unit, onSave: (ScaleGroup) -> Unit) {
    var group by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.id == 0L) tr("group.add") else tr("group.edit")) },
        text = {
            Column(modifier = Modifier.width(340.dp)) {
                OutlinedTextField(
                    group.name, { group = group.copy(name = it) },
                    label = { Text(tr("group.name")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                OutlinedTextField(
                    group.note, { group = group.copy(note = it) },
                    label = { Text(tr("group.note")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
        },
        confirmButton = { Button(onClick = { onSave(group) }) { Text(tr("common.save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("common.cancel")) } },
    )
}

@Composable
private fun DeviceEditorDialog(
    state: AppState,
    initial: ScaleDevice,
    groups: List<ScaleGroup>,
    onDismiss: () -> Unit,
    onSave: (ScaleDevice) -> Unit,
) {
    var dev by remember { mutableStateOf(initial) }
    var editorError by remember { mutableStateOf<String?>(null) }
    var detecting by remember { mutableStateOf(false) }
    var detectOk by remember { mutableStateOf<Boolean?>(null) }
    var detectMessage by remember { mutableStateOf<String?>(null) }
    var detectJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    // IP 自动识别：命中后回填品牌/型号/通信方式/端口（port=null 的品牌保持用户输入）
    fun startDetection() {
        detectJob?.cancel()
        detectJob = scope.launch {
            detecting = true
            detectOk = null
            detectMessage = tr("device.detect.running")
            val result = runCatching { state.scaleService.detectBrandByIp(dev.ip.trim()) }
            ensureActive() // IP 已再次变更时丢弃过期结果
            detecting = false
            result.fold(
                onSuccess = { detected ->
                    if (detected == null) {
                        detectOk = false
                        detectMessage = tr("device.detect.failed")
                    } else {
                        detectOk = true
                        dev = dev.copy(
                            brand = detected.brand,
                            model = detected.model,
                            commType = detected.commType,
                            port = detected.port ?: dev.port,
                        )
                        val modelText = detected.model.takeIf { it.isNotBlank() }?.let { " / $it" } ?: ""
                        detectMessage =
                            tr("device.detect.success") + detected.brand.displayName + modelText +
                            " · " + detected.matchedBy
                    }
                },
                onFailure = {
                    detectOk = false
                    detectMessage = tr("device.detect.failed")
                },
            )
        }
    }

    // 新增设备：IP 输入停顿后自动识别；编辑已有设备不自动触发（避免覆盖手工选择）
    LaunchedEffect(dev.ip) {
        if (initial.id != 0L || dev.commType == CommType.SERIAL || !isValidIpv4(dev.ip)) return@LaunchedEffect
        delay(AUTO_DETECT_DEBOUNCE_MS)
        startDetection()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.id == 0L) tr("device.add") else tr("device.edit")) },
        text = {
            Column(modifier = Modifier.width(400.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    dev.name, { dev = dev.copy(name = it) },
                    label = { Text(tr("device.field.name")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )

                var brandExpanded by remember { mutableStateOf(false) }
                OutlinedTextField(
                    dev.brand.displayName, {}, readOnly = true,
                    label = { Text(tr("device.field.brand")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    trailingIcon = { TextButton(onClick = { brandExpanded = true }) { Text("▾") } },
                )
                DropdownMenu(brandExpanded, { brandExpanded = false }) {
                    ScaleBrand.values().forEach { b ->
                        DropdownMenuItem(onClick = {
                            // 切换品牌时端口联动为该品牌默认端口（各品牌端口对照表；可手改）
                            dev = dev.copy(brand = b, port = b.defaultPort)
                            brandExpanded = false
                        }, text = { Text(b.displayName) })
                    }
                }

                // 型号：有预设机型的品牌（如顶尖）提供下拉选择，仍可手动输入
                val modelOptions = dev.brand.models
                if (modelOptions.isEmpty()) {
                    OutlinedTextField(
                        dev.model, { dev = dev.copy(model = it) },
                        label = { Text(tr("device.field.model")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                } else {
                    var modelExpanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedTextField(
                            dev.model, { dev = dev.copy(model = it) },
                            label = { Text(tr("device.field.model")) },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            trailingIcon = {
                                TextButton(onClick = { modelExpanded = true }) { Text("▾") }
                            },
                        )
                        DropdownMenu(modelExpanded, { modelExpanded = false }) {
                            modelOptions.forEach { model ->
                                DropdownMenuItem(onClick = {
                                    dev = dev.copy(model = model)
                                    modelExpanded = false
                                }, text = { Text(model) })
                            }
                        }
                    }
                }

                // 托利多：按当前型号显示应使用的标签编辑器，并可直接启动
                if (dev.brand == ScaleBrand.METTLER_TOLEDO) {
                    val editor = MtLabelEditor.fromModel(dev.model)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("device.labelEditor") + "：" + editor.displayName,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            editorError = MtLabelEditorLauncher
                                .launch(dev.model, state.config.mtScaleManagerPath)
                                .exceptionOrNull()
                                ?.let { error ->
                                    tr("mtEditor.launchFailed") + (error.message ?: error.javaClass.simpleName)
                                }
                        }) { Text(tr("common.open"), fontSize = 12.sp) }
                    }
                    editorError?.let { message ->
                        Text(message, fontSize = 11.sp, color = UiColors.Error)
                    }
                }

                var commExpanded by remember { mutableStateOf(false) }
                OutlinedTextField(
                    dev.commType.name, {}, readOnly = true,
                    label = { Text(tr("device.field.comm")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    trailingIcon = { TextButton(onClick = { commExpanded = true }) { Text("▾") } },
                )
                DropdownMenu(commExpanded, { commExpanded = false }) {
                    CommType.entries.forEach { c ->
                        DropdownMenuItem(onClick = { dev = dev.copy(commType = c); commExpanded = false }, text = {
                            Text(c.name)
                        })
                    }
                }

                if (dev.commType == CommType.SERIAL) {
                    OutlinedTextField(
                        dev.serial.portName, { dev = dev.copy(serial = dev.serial.copy(portName = it)) },
                        label = { Text(tr("device.field.serialport")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                    OutlinedTextField(
                        dev.serial.baudRate.toString(),
                        { s -> s.toIntOrNull()?.let { dev = dev.copy(serial = dev.serial.copy(baudRate = it)) } },
                        label = { Text(tr("device.field.baud")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                    var parityExpanded by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        dev.serial.parity.toString(), {}, readOnly = true,
                        label = { Text(tr("serial.parity")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        trailingIcon = { TextButton(onClick = { parityExpanded = true }) { Text("▾") } },
                    )
                    DropdownMenu(parityExpanded, { parityExpanded = false }) {
                        listOf(0, 1, 2).forEach { p ->
                            DropdownMenuItem(onClick = {
                                dev = dev.copy(serial = dev.serial.copy(parity = p))
                                parityExpanded = false
                            }, text = { Text("$p") })
                        }
                    }
                    OutlinedTextField(
                        dev.serial.stopBits.toString(),
                        { s -> s.toIntOrNull()?.let { dev = dev.copy(serial = dev.serial.copy(stopBits = it)) } },
                        label = { Text(tr("serial.stopBits")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                } else {
                    OutlinedTextField(
                        dev.ip, { dev = dev.copy(ip = it) },
                        label = { Text(tr("device.field.ip")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        trailingIcon = {
                            TextButton(onClick = ::startDetection, enabled = !detecting) {
                                Text(if (detecting) tr("device.detect.running") else tr("device.detect"))
                            }
                        },
                    )
                    // 识别结果提示：成功回填品牌/型号，失败提示手动选择
                    detectMessage?.let { message ->
                        Text(
                            message,
                            fontSize = 11.sp,
                            color = if (detectOk == false) UiColors.Error
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    // 寺冈 TWS 协议的"端口"参数为秤号（LabelNet/秤端设置页均填秤号，通常为秤 IP 后 3 位）
                    val portLabel = if (dev.brand == ScaleBrand.DIGI) tr("device.field.scaleNo") else tr("device.field.port")
                    OutlinedTextField(
                        dev.port.toString(),
                        { s -> s.toIntOrNull()?.let { dev = dev.copy(port = it) } },
                        label = { Text(portLabel) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                }

                var groupExpanded by remember { mutableStateOf(false) }
                val currentGroup = groups.firstOrNull { it.id == dev.groupId }
                OutlinedTextField(
                    currentGroup?.name ?: tr("group.none"), {}, readOnly = true,
                    label = { Text(tr("device.field.group")) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    trailingIcon = { TextButton(onClick = { groupExpanded = true }) { Text("▾") } },
                )
                DropdownMenu(groupExpanded, { groupExpanded = false }) {
                    DropdownMenuItem(onClick = { dev = dev.copy(groupId = 0); groupExpanded = false }, text = {
                        Text(tr("group.none"))
                    })
                    groups.forEach { g ->
                        DropdownMenuItem(onClick = { dev = dev.copy(groupId = g.id); groupExpanded = false }, text = {
                            Text(g.name)
                        })
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onSave(dev) }) { Text(tr("common.save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("common.cancel")) } },
    )
}
/** 右侧设备详情栏：基本信息 + 三枚竖向操作按钮（对齐设计稿 .preview-col）。 */
@Composable
private fun DeviceDetailPanel(
    device: ScaleDevice?,
    runtime: com.scaleplex.core.model.DeviceRuntime?,
    groupName: String,
    busyLabel: String?,
    onSyncTime: () -> Unit,
    onClearPlu: () -> Unit,
    onSnapshots: () -> Unit,
    onFirmware: () -> Unit,
    onReadTrade: () -> Unit,
) {
    val status = runtime?.status
    val colors = MaterialTheme.colorScheme
    M3Card(
        modifier = Modifier.width(previewColumnWidth()).fillMaxHeight(),
        padding = PaddingValues(16.dp),
    ) {
        SectionLabel(tr("device.detail"))
        Spacer(Modifier.height(8.dp))
        if (device == null) {
            Text(tr("device.clickRow"), fontSize = 13.sp, color = colors.onSurfaceVariant)
        } else {
            DeviceInfoLine(tr("device.field.name"), device.name)
            DeviceInfoLine(tr("device.field.brand"), device.brand.displayName)
            DeviceInfoLine(tr("device.field.model"), device.model)
            DeviceInfoLine(tr("device.field.ip"), device.ip)
            DeviceInfoLine(tr("device.field.port"), device.port.toString())
            DeviceInfoLine(tr("device.field.group"), groupName)
            DeviceInfoLine(tr("device.field.status"), statusLabel(status ?: DeviceStatus.UNKNOWN))
            // 在线判定通道：区分 DLL 直连 / ARTS 协议应答 / ARTS 仅端口可达 / 纯 TCP，
            // 以及"DLL 冷却中走兜底"这类降级，避免"显示在线但不知怎么探到的"
            DeviceInfoLine(
                tr("device.field.channel"),
                runtime?.channel?.takeIf { it.isNotBlank() } ?: tr("device.channel.none"),
            )
            runtime?.channelDetail?.takeIf { it.isNotBlank() }?.let {
                DeviceInfoLine(tr("device.field.channelDetail"), it)
            }
            Spacer(Modifier.height(20.dp))
            Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                val busy = busyLabel != null
                M3Button(tr("device.syncTime"), tone = BtnTone.Success, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, onClick = onSyncTime)
                M3Button(tr("device.clearPlu"), tone = BtnTone.Warn, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, onClick = onClearPlu)
                M3Button(tr("snapshot.title"), tone = BtnTone.Outlined, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, onClick = onSnapshots)
                // 秤内固件升级：仅寺冈（原厂 Mini Programmer 只支持 SM100/SM101/SM120/RM40/RM50/RM60）
                if (device.brand == ScaleBrand.DIGI) {
                    M3Button(tr("firmware.title"), tone = BtnTone.Primary, modifier = Modifier.fillMaxWidth(),
                        enabled = !busy, onClick = onFirmware)
                }
                M3Button(tr("device.readTrade"), tone = BtnTone.Danger, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, onClick = onReadTrade)
                // 校时/读流水单次要 15~35 秒，必须给出"正在进行"的可见反馈
                if (busyLabel != null) {
                    Text(
                        busyLabel,
                        fontSize = 12.sp,
                        color = colors.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceInfoLine(label: String, value: String) {
    Text(
        "$label：${value.ifBlank { "—" }}",
        fontSize = 13.sp,
        lineHeight = 24.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 设备表头：与设计稿 7 列一致（勾选 / 名称 / 品牌型号 / IP / 端口 / 状态 / 操作）。 */
@Composable
private fun DeviceTableHeader(devices: List<ScaleDevice>, checked: MutableList<Long>) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableHeaderHeight)
            .background(colors.surfaceContainerLow).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp)) {
            Checkbox(
                checked = devices.isNotEmpty() && checked.containsAll(devices.map { it.id }),
                onCheckedChange = { all ->
                    if (all) checked.addAll(devices.map { it.id }.filter { !checked.contains(it) })
                    else checked.removeAll(devices.map { it.id }.toSet())
                },
            )
        }
        DeviceHeaderText(tr("device.field.name"), weight = 1.2f)
        DeviceHeaderText(tr("device.field.brand"), weight = 1.4f)
        DeviceHeaderText(tr("device.field.ip"), 132.dp)
        DeviceHeaderText(tr("device.field.port"), 70.dp)
        DeviceHeaderText(tr("device.field.status"), 92.dp)
        DeviceHeaderText(tr("common.actions"), 100.dp)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.DeviceHeaderText(
    text: String,
    width: androidx.compose.ui.unit.Dp? = null,
    weight: Float? = null,
) {
    val modifier = when {
        width != null -> Modifier.width(width)
        weight != null -> Modifier.weight(weight)
        else -> Modifier
    }
    Text(
        text,
        modifier,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 设备行：52dp、悬停/选中底色，状态以胶囊展示。 */
@Composable
private fun DeviceSimpleRow(
    name: String,
    model: String,
    ip: String,
    port: String,
    status: DeviceStatus,
    checked: Boolean,
    selected: Boolean,
    onCheck: (Boolean) -> Unit,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val (hoverSource, hovered) = rememberRowHover()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(UiDimens.TableRowHeight)
            .background(
                when {
                    selected -> colors.primary.copy(alpha = 0.10f)
                    hovered -> colors.primary.copy(alpha = 0.06f)
                    else -> Color.Transparent
                },
            )
            .hoverable(hoverSource)
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp)) {
            Checkbox(checked = checked, onCheckedChange = onCheck)
        }
        Text(
            name,
            Modifier.weight(1.2f).padding(end = 8.dp),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            model,
            Modifier.weight(1.4f).padding(end = 8.dp),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(ip, Modifier.width(132.dp), fontSize = 13.sp, maxLines = 1)
        Text(port, Modifier.width(70.dp), fontSize = 13.sp, maxLines = 1)
        Box(Modifier.width(92.dp)) {
            when (status) {
                DeviceStatus.ONLINE -> StatusChip(tr("status.online"), ChipTone.Success)
                DeviceStatus.CONNECTING -> StatusChip(tr("device.status.connecting"), ChipTone.Warn)
                else -> StatusChip(tr("device.status.offline"), ChipTone.Neutral)
            }
        }
        Row(Modifier.width(100.dp), verticalAlignment = Alignment.CenterVertically) {
            M3Button(tr("device.edit"), tone = BtnTone.Ghost, small = true, onClick = onEdit)
            M3Button(tr("device.delete"), tone = BtnTone.Ghost, small = true, onClick = onDelete)
        }
    }
}
