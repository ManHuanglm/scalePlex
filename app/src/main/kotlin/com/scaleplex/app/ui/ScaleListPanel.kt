package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.DeviceStatus
import kotlinx.coroutines.launch

/**
 * 电子秤列表面板（M3 卡片）：标题行（新建 / 删除快捷入口）+ 扁平秤列表
 * （在线状态图标 · 秤号 · IP 地址）+ 底部在线/总数统计。
 * 卡片圆角与描边同内容区其它面板，视觉上属于内容层而非导航层。
 */
@Composable
fun ScaleListPanel(state: AppState, modifier: Modifier = Modifier, refresh: MutableState<Int>) {
    val devices = remember(refresh.value) { state.scaleService.devices() }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(Unit) { state.startHeartbeatPolling() }

    val online = state.deviceRuntimes.values.count { it.status == DeviceStatus.ONLINE }

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ---- 标题行：电子秤列表 + 新建 / 删除 ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr("sidebar.scaleList"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.5.sp,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        state.selectedTab = com.scaleplex.app.Tabs.OVERVIEW
                        refresh.value++
                    },
                ) { Text(tr("device.add"), fontSize = 12.sp) }
                TextButton(
                    enabled = selectedId != null,
                    onClick = {
                        val id = selectedId ?: return@TextButton
                        scope.launch {
                            state.scaleService.deleteDevice(id)
                            selectedId = null
                            refresh.value++
                        }
                    },
                ) {
                    Text(tr("device.delete"), fontSize = 12.sp, color = UiColors.Error)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)

            // ---- 秤列表（状态图标 · 秤号 · IP） ----
            val listState = rememberLazyListState()
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(devices, key = { it.id }) { d ->
                        val status = state.deviceRuntimes[d.id]?.status ?: DeviceStatus.UNKNOWN
                        val selected = selectedId == d.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) colors.secondaryContainer else Color.Transparent)
                                .clickable { selectedId = d.id }
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (status == DeviceStatus.ONLINE) Icons.Default.CheckCircle else Icons.Default.Cancel,
                                contentDescription = statusLabel(status),
                                tint = if (status == DeviceStatus.ONLINE) UiColors.Online else UiColors.Offline,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                scaleNoOf(d),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                                modifier = Modifier.width(44.dp),
                                maxLines = 1,
                            )
                            Text(
                                d.ip,
                                fontSize = 12.sp,
                                color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (devices.isEmpty()) {
                    Text(
                        tr("device.emptyHint"),
                        modifier = Modifier.align(Alignment.Center).padding(12.dp),
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            // ---- 底部统计：在线数 / 总数 ----
            HorizontalDivider(color = colors.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${tr("sidebar.onlineCount")}${tr("common.count")}：$online",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.width(14.dp))
                Text(
                    "${tr("sidebar.totalCount")}${tr("common.count")}：${devices.size}",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}
