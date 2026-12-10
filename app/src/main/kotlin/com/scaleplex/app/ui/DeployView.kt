package com.scaleplex.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.scaleplex.app.DeployLogTone
import com.scaleplex.app.DeployTask
import com.scaleplex.app.DeployTaskStatus
import com.scaleplex.core.i18n.tr
import javax.swing.JFileChooser
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 下发任务（设计稿 #view-deploy）：
 *   工具条（同步模式 / 失败自动重试 / 新建任务 / 重试失败 / 导出错误）
 *   左：任务表（名称 / 设备组 / 数量 / 进度 / 状态 / 操作）　右：任务明细日志。
 * 任务真实调用 ScaleService.downloadToDevices，进度为批量下发期间的占用示意。
 */
@Composable
fun DeployView(state: AppState, refresh: MutableState<Int>) {
    var syncMode by remember { mutableStateOf("incremental") }
    var autoRetry by remember { mutableStateOf(true) }
    var showNewTask by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val devices = remember(refresh.value) { state.scaleService.devices() }
    val groups = remember(refresh.value) { state.scaleService.groups() }
    val plus = remember(refresh.value) { state.pluService.all() }

    fun startTask(name: String, groupName: String, targets: List<com.scaleplex.core.model.ScaleDevice>) {
        if (targets.isEmpty()) {
            state.addDeployLog("没有可下发的设备", DeployLogTone.Warn)
            return
        }
        val task = DeployTask(
            id = System.currentTimeMillis(),
            name = name,
            target = groupName,
            count = plus.size,
            progress = 0f,
            status = DeployTaskStatus.Running,
            success = 0,
            fail = 0,
            deviceIds = targets.map { it.id },
        )
        state.upsertDeployTask(task)
        state.addDeployLog("新建任务：$name（${plus.size} 条，${targets.size} 台秤）", DeployLogTone.Send)
        val job = scope.launch {
            val ticker = launch {
                var p = 0f
                while (isActive && p < 0.9f) {
                    delay(300)
                    p += 0.06f
                    state.upsertDeployTask(task.copy(progress = p.coerceAtMost(0.9f)))
                }
            }
            val results = runCatching { state.scaleService.downloadToDevices(targets, plus) }
            ticker.cancel()
            results.fold(
                onSuccess = { map ->
                    val ok = map.values.sumOf { it.success }
                    val fail = map.values.sumOf { it.failed }
                    state.upsertDeployTask(
                        task.copy(
                            progress = 1f,
                            status = if (fail > 0) DeployTaskStatus.Partial else DeployTaskStatus.Done,
                            success = ok,
                            fail = fail,
                        ),
                    )
                    state.lastSyncText = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                    state.addDeployLog(
                        "任务完成：$name，成功 $ok，失败 $fail",
                        if (fail > 0) DeployLogTone.Error else DeployLogTone.Recv,
                    )
                },
                onFailure = { error ->
                    state.upsertDeployTask(task.copy(progress = 1f, status = DeployTaskStatus.Partial, fail = plus.size))
                    state.addDeployLog("任务失败：$name — ${error.message ?: error.javaClass.simpleName}", DeployLogTone.Error)
                },
            )
            refresh.value++
        }
        state.registerDeployJob(job)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            Text(
                tr("deploy.syncMode"),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            M3Select(
                value = if (syncMode == "incremental") tr("deploy.incremental") else tr("deploy.full"),
                options = listOf("incremental" to tr("deploy.incremental"), "full" to tr("deploy.full")),
                onSelect = { syncMode = it },
                modifier = Modifier.width(140.dp),
            )
            Spacer(Modifier.width(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                M3Switch(autoRetry, { autoRetry = it })
                Text(
                    tr("deploy.autoRetry"),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ToolbarSpacer()
            M3Button(tr("deploy.newTask"), onClick = { showNewTask = true })
            M3Button(tr("ops.deploy.stop"), tone = BtnTone.Ghost, onClick = {
                val n = state.cancelDeployJobs()
                state.addDeployLog("已停止 $n 个正在执行的下发任务", DeployLogTone.Warn)
                refresh.value++
            })
            M3Button(tr("deploy.retryFailed"), tone = BtnTone.Warn, onClick = {
                val failed = state.deployTasks.filter { it.status == DeployTaskStatus.Partial }
                if (failed.isEmpty()) {
                    state.addDeployLog("暂无可重试的失败项", DeployLogTone.Warn)
                } else {
                    failed.forEach { t ->
                        val targets = devices.filter { it.id in t.deviceIds }
                        startTask(t.name, t.target, targets)
                    }
                }
            })
            M3Button(tr("deploy.exportErrors"), onClick = {
                val fails = state.deployTasks.filter { it.fail > 0 }
                if (fails.isEmpty()) {
                    state.addDeployLog("没有失败条目可导出", DeployLogTone.Warn)
                } else {
                    val chooser = JFileChooser()
                    chooser.selectedFile = File("task_errors.csv")
                    if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                        chooser.selectedFile.writeText(
                            buildString {
                                appendLine("任务,设备组,总数,成功,失败")
                                fails.forEach { appendLine("${it.name},${it.target},${it.count},${it.success},${it.fail}") }
                            },
                        )
                    }
                }
            })
        }

        Row(modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // ---- 任务表 ----
            M3Card(modifier = Modifier.weight(1f).fillMaxHeight(), padding = PaddingValues(0.dp)) {
                TaskTableHeader()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val rows = state.deployTasks
                if (rows.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        EmptyHint(tr("deploy.empty"))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(rows, key = { it.id }) { task ->
                            TaskRow(
                                task = task,
                                onPause = {
                                    state.upsertDeployTask(task.copy(status = DeployTaskStatus.Partial))
                                    state.addDeployLog("任务已暂停：${task.name}", DeployLogTone.Warn)
                                },
                                onDetail = {
                                    state.addDeployLog(
                                        "查看任务：${task.name}｜成功 ${task.success}，失败 ${task.fail}",
                                        DeployLogTone.Send,
                                    )
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }

            // ---- 任务明细日志 ----
            M3Card(
                modifier = Modifier.width(logColumnWidth()).fillMaxHeight(),
            ) {
                Text(
                    tr("deploy.log"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                DeployLogBox(state, Modifier.weight(1f))
                Spacer(Modifier.height(12.dp))
                M3Button(
                    tr("deploy.clearLog"),
                    tone = BtnTone.Ghost,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { state.deployLogs.clear() },
                )
            }
        }
    }

    if (showNewTask) {
        NewTaskDialog(
            groups = groups.map { it.id to it.name },
            onDismiss = { showNewTask = false },
            onConfirm = { name, groupId ->
                showNewTask = false
                val groupName = groups.firstOrNull { it.id == groupId }?.name ?: tr("group.all")
                val targets = if (groupId == null) devices.filter { it.enabled } else devices.filter { it.groupId == groupId }
                startTask(name, groupName, targets)
            },
        )
    }
}

@Composable
private fun TaskTableHeader() {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(UiDimens.TableHeaderHeight)
            .background(colors.surfaceContainerLow)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(
            tr("deploy.name") to 1.5f,
            tr("deploy.group") to 1f,
            tr("deploy.count") to 0.7f,
            tr("common.progress") to 1.4f,
            tr("report.status") to 0.9f,
            tr("common.actions") to 0.8f,
        ).forEach { (label, weight) ->
            Text(
                label,
                Modifier.weight(weight),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TaskRow(task: DeployTask, onPause: () -> Unit, onDetail: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().height(UiDimens.TableRowHeight).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(task.name, Modifier.weight(1.5f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(task.target, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(task.count.toString(), Modifier.weight(0.7f), fontSize = 13.sp)
        Row(Modifier.weight(1.4f), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .background(colors.surfaceVariant, RoundedCornerShape(3.dp)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(task.progress.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(colors.primary, RoundedCornerShape(3.dp)),
                )
            }
            Spacer(Modifier.width(10.dp))
            Text("${(task.progress * 100).toInt()}%", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        Box(Modifier.weight(0.9f)) {
            when (task.status) {
                DeployTaskStatus.Running -> StatusChip(tr("deploy.running"), ChipTone.Warn)
                DeployTaskStatus.Done -> StatusChip(tr("deploy.done"), ChipTone.Success)
                DeployTaskStatus.Partial -> StatusChip(tr("deploy.partial"), ChipTone.Danger)
            }
        }
        Box(Modifier.weight(0.8f)) {
            if (task.status == DeployTaskStatus.Running) {
                M3Button(tr("deploy.pause"), onClick = onPause, tone = BtnTone.Ghost, small = true)
            } else {
                M3Button(tr("deploy.detail"), onClick = onDetail, tone = BtnTone.Ghost, small = true)
            }
        }
    }
}

@Composable
private fun DeployLogBox(state: AppState, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.deployLogs.size) {
        if (state.deployLogs.isNotEmpty()) listState.animateScrollToItem(state.deployLogs.lastIndex)
    }
    androidx.compose.material3.Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(12.dp),
        ) {
            if (state.deployLogs.isEmpty()) {
                item {
                    Text(
                        tr("deploy.logReady"),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = semanticColors.warn,
                    )
                }
            }
            items(state.deployLogs) { line ->
                val color = when (line.tone) {
                    DeployLogTone.Info -> MaterialTheme.colorScheme.onSurface
                    DeployLogTone.Send -> MaterialTheme.colorScheme.primary
                    DeployLogTone.Recv -> semanticColors.success
                    DeployLogTone.Warn -> semanticColors.warn
                    DeployLogTone.Error -> MaterialTheme.colorScheme.error
                }
                Text(
                    "[${line.stamp()}] ${line.text}",
                    fontSize = 12.sp,
                    lineHeight = 22.sp,
                    fontFamily = FontFamily.Monospace,
                    color = color,
                )
            }
        }
    }
}

/** 新建任务弹窗：任务名称 / 目标设备组 / 商品数量（取当前 PLU 总数）。 */
@Composable
private fun NewTaskDialog(
    groups: List<Pair<Long, String>>,
    onDismiss: () -> Unit,
    onConfirm: (String, Long?) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var groupId by remember { mutableStateOf<Long?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(tr("deploy.newTask"), fontSize = 22.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionLabel(tr("deploy.name"))
                M3TextField(name, { name = it }, Modifier.fillMaxWidth(), tr("deploy.nameHint"))
                SectionLabel(tr("deploy.group"))
                M3Select(
                    value = groups.firstOrNull { it.first == groupId }?.second ?: tr("group.all"),
                    options = listOf("" to tr("group.all")) + groups.map { it.first.toString() to it.second },
                    onSelect = { groupId = it.toLongOrNull() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            M3Button(tr("common.ok"), tone = BtnTone.Primary, onClick = {
                onConfirm(name.ifBlank { tr("deploy.untitled") }, groupId)
            })
        },
        dismissButton = {
            M3Button(tr("common.cancel"), tone = BtnTone.Ghost, onClick = onDismiss)
        },
    )
}
