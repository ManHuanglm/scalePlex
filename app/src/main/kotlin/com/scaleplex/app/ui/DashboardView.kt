package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.DeployTaskStatus
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.DeviceStatus

/**
 * 总览（设计稿 #view-dashboard）：
 *   四张统计卡 + 1.6:1 双卡（设备状态网格 / 最近同步记录）。
 * 数据全部取自真实设备运行时、PLU 库与下发任务队列。
 */
@Composable
fun DashboardView(state: AppState, refresh: MutableState<Int>) {
    val devices = remember(refresh.value) { state.scaleService.devices() }
    val runtimes = state.deviceRuntimes
    val online = devices.count { runtimes[it.id]?.status == DeviceStatus.ONLINE }
    val pluCount = remember(refresh.value) { state.pluService.count() }
    val running = state.deployTasks.count { it.status == DeployTaskStatus.Running }
    val partial = state.deployTasks.count { it.status == DeployTaskStatus.Partial }
    val alerts = devices.count { runtimes[it.id]?.status == DeviceStatus.OFFLINE } + partial
    val scroll = rememberScrollState()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ---- 统计卡（1180dp 以下按设计稿断点转为两列两行） ----
        val stats: List<@Composable (Modifier) -> Unit> = listOf(
            { m ->
                StatCard(title = tr("dashboard.onlineDevices"), modifier = m) {
                    StatValueRow {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(semanticColors.success, RoundedCornerShape(5.dp)),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("$online", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "/ ${devices.size}",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            { m -> StatCard(title = tr("dashboard.goods"), value = pluCount.toString(), modifier = m) },
            { m -> StatCard(title = tr("dashboard.pendingTasks"), value = running.toString(), modifier = m) },
            { m ->
                StatCard(
                    title = tr("dashboard.alerts"),
                    value = alerts.toString(),
                    valueColor = semanticColors.warn,
                    modifier = m,
                )
            },
        )
        val perRow = if (narrowLayout()) 2 else 4
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            stats.chunked(perRow).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    row.forEach { card -> card(Modifier.weight(1f)) }
                }
            }
        }

        // ---- 设备网格 + 最近同步 ----
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
            M3Card(modifier = Modifier.weight(1.6f)) {
                Text(
                    tr("dashboard.deviceGrid"),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.15.sp,
                )
                DeviceGrid(state, devices)
                Text(
                    tr("dashboard.gridHint"),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            M3Card(modifier = Modifier.weight(1f)) {
                Text(
                    tr("dashboard.recentSync"),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.15.sp,
                )
                Spacer(Modifier.height(8.dp))
                RecentSyncTable(state)
            }
        }
    }
}

@Composable
private fun StatCard(
    title: String,
    modifier: Modifier = Modifier,
    value: String = "",
    valueColor: Color? = null,
    valueContent: @Composable (() -> Unit)? = null,
) {
    M3Card(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        outlined = false,
    ) {
        Text(
            title,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        if (valueContent != null) {
            valueContent()
        } else {
            Text(
                value,
                fontSize = 30.sp,
                lineHeight = 34.sp,
                color = valueColor ?: MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun StatValueRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, content = content)
}

/** 设备状态网格：绿=在线 灰=离线 橙=告警（此处以离线标灰、部分失败标橙）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceGrid(state: AppState, devices: List<com.scaleplex.core.model.ScaleDevice>) {
    val semantic = semanticColors
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        devices.forEach { d ->
            val status = state.deviceRuntimes[d.id]?.status
            val color = when (status) {
                DeviceStatus.ONLINE -> semantic.success
                DeviceStatus.OFFLINE -> colors.outlineVariant
                DeviceStatus.CONNECTING -> semantic.warn
                else -> colors.surfaceContainerHighest
            }
            Box(
                Modifier
                    .size(28.dp)
                    .background(color, RoundedCornerShape(8.dp)),
            )
        }
        if (devices.isEmpty()) {
            EmptyHint(tr("device.emptyHint"))
        }
    }
}

/** 最近同步记录：时间 / 目标设备 / 商品数 / 状态。 */
@Composable
private fun RecentSyncTable(state: AppState) {
    val records = state.deployTasks.take(3)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .background(colors.surfaceContainerLow)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(
                tr("report.time") to 1.35f,
                tr("report.device") to 1f,
                tr("report.total") to 0.7f,
                tr("report.status") to 0.85f,
            ).forEach { (label, weight) ->
                Text(
                    label,
                    Modifier.weight(weight),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.5.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        if (records.isEmpty()) {
            EmptyHint(tr("dashboard.noSync"))
        }
        records.forEach { task ->
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    task.time.format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")),
                    Modifier.weight(1.35f),
                    fontSize = 13.sp,
                )
                Text(task.target, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1)
                Text(task.count.toString(), Modifier.weight(0.7f), fontSize = 13.sp)
                Box(Modifier.weight(0.85f)) {
                    if (task.status == DeployTaskStatus.Partial) {
                        StatusChip(tr("deploy.partial"), ChipTone.Danger)
                    } else {
                        StatusChip(tr("common.success"), ChipTone.Success)
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}
