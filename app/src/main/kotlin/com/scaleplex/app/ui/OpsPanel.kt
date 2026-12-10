package com.scaleplex.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val OPS_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

private fun opsStamp(ts: Long): String =
    Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(OPS_TIME)

/**
 * 运维中心：把「谁在什么时候对哪台秤做了什么」和「秤端快照」集中呈现。
 * `operation_log` 从 V1 就建表但一直没接线，ScaleService 本轮起对所有写操作记录审计。
 */
@Composable
fun OpsPanel(state: AppState, refresh: MutableState<Int>) {
    var tick by remember { mutableStateOf(0) }
    var opsTab by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    var rxTick by remember { mutableStateOf(0) }
    var portText by remember { mutableStateOf(state.tradePushReceiver.port.toString()) }
    var rxError by remember { mutableStateOf("") }
    val rx = state.tradePushReceiver
    val logs by remember(tick, refresh.value) { mutableStateOf(state.scaleService.auditLog(200)) }
    val history by remember(tick, refresh.value) { mutableStateOf(state.scaleService.deployTaskHistory(50)) }
    val snaps by remember(tick, refresh.value) { mutableStateOf(state.scaleService.snapshots(limit = 50)) }
    val devices = remember(refresh.value) { state.scaleService.devices() }
    fun deviceName(id: Long): String = devices.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
        ?: if (id > 0) "#$id" else "-"

    // 接收器状态是普通字段，只在运行时轮询刷新，避免空闲时反复查库重组
    LaunchedEffect(Unit) {
        while (true) {
            delay(1500)
            if (rx.running) rxTick++
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PanelHeader(
            title = tr("ops.title"),
            subtitle = tr("ops.subtitle"),
            actions = { M3Button(tr("ops.refresh"), small = true, onClick = { tick++ }) },
        )

        M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
            Text(tr("ops.section.receiver"), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it },
                    label = { Text(tr("ops.receiver.port")) },
                    singleLine = true,
                    enabled = !rx.running,
                    modifier = Modifier.width(130.dp),
                )
                M3Button(
                    if (rx.running) tr("ops.receiver.stop") else tr("ops.receiver.start"),
                    small = true,
                    tone = if (rx.running) BtnTone.Warn else BtnTone.Success,
                    onClick = {
                        if (rx.running) {
                            rx.stop()
                        } else {
                            rx.port = portText.toIntOrNull() ?: 2305
                            rx.start().onFailure { rxError = it.message ?: "start failed" }
                        }
                        rxError = rx.lastError
                        rxTick++
                    },
                )
                Text("${tr("ops.receiver.status")}: " +
                    tr(if (rx.running) "ops.receiver.running" else "ops.receiver.stopped"),
                    fontSize = 12.sp)
                Text("recv=${rx.received} parsed=${rx.parsed} pub=${rx.published}", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(tr("ops.receiver.hint"), fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (rxError.isNotBlank()) {
                Text(rxError, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
            val raws = remember(rxTick) { rx.recentRaw(5) }
            if (raws.isNotEmpty()) {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 76.dp)) {
                    items(raws, key = { it.id }) { r ->
                        Text("${opsStamp(r.ts)} [${r.proto}/${r.frameType.ifBlank { "RAW" }}] " +
                            "${r.sourceIp}:${r.sourcePort} ${r.hex.take(60)}", fontSize = 11.sp)
                    }
                }
            }
            val discovered = remember(rxTick) { rx.recentPublish(10) }
            if (discovered.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(tr("ops.receiver.discovered"), fontSize = 12.sp)
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 96.dp)) {
                    items(discovered, key = { "${it.info.sourceIp}:${it.info.deviceId}" }) { p ->
                        Text("${p.info.modelName}  ${tr("ops.receiver.col.deviceNo")}${p.info.deviceNo}  " +
                            "${p.info.ipAddress}  ${p.info.deviceTime}", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            M3Card(modifier = Modifier.weight(1.6f).fillMaxHeight(), padding = PaddingValues(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3Button(tr("ops.section.audit"), small = true, enabled = opsTab != 0, onClick = { opsTab = 0 })
                    M3Button(tr("ops.section.deploy"), small = true, enabled = opsTab != 1, onClick = { opsTab = 1 })
                }
                Spacer(Modifier.height(10.dp))
                if (opsTab == 0) {
                    Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        Text(tr("ops.col.time"), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                        Text(tr("ops.col.action"), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                        Text(tr("ops.col.device"), fontSize = 12.sp, modifier = Modifier.width(90.dp))
                        Text(tr("ops.col.detail"), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(tr("ops.col.result"), fontSize = 12.sp, modifier = Modifier.width(50.dp))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (logs.isEmpty()) {
                        Text(tr("ops.empty"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 16.dp))
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(logs, key = { it.id }) { e ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(opsStamp(e.ts), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                                    Text(e.action, fontSize = 12.sp, modifier = Modifier.width(100.dp))
                                    Text(deviceName(e.deviceId), fontSize = 12.sp, modifier = Modifier.width(90.dp))
                                    Text(e.detail, fontSize = 11.sp, modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        tr(if (e.success) "ops.ok" else "ops.fail"),
                                        fontSize = 12.sp,
                                        modifier = Modifier.width(50.dp),
                                        color = if (e.success) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.error,
                                    )
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                } else {
                    Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        Text(tr("ops.col.time"), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                        Text(tr("ops.col.device"), fontSize = 12.sp, modifier = Modifier.width(90.dp))
                        Text(tr("ops.col.detail"), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(tr("ops.col.result"), fontSize = 12.sp, modifier = Modifier.width(90.dp))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (history.isEmpty()) {
                        Text(tr("ops.empty"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 16.dp))
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(history, key = { it.id }) { h ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(opsStamp(h.ts), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                                    Text(tr("ops.deploy.devices").replace("%s", h.deviceIds.size.toString()),
                                        fontSize = 12.sp, modifier = Modifier.width(90.dp))
                                    Text(
                                        "${tr("ops.deploy.plus").replace("%s", h.pluNos.size.toString())} · " +
                                            "${h.success}/${h.failed}",
                                        fontSize = 11.sp, modifier = Modifier.weight(1f),
                                        color = if (h.hasFailures) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    M3Button(tr("ops.deploy.retry"), small = true, enabled = h.hasFailures,
                                        onClick = {
                                            scope.launch {
                                                state.scaleService.retryDeployTask(h.id)
                                                tick++
                                            }
                                        })
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
            }

            M3Card(modifier = Modifier.weight(1f).fillMaxHeight(), padding = PaddingValues(16.dp)) {
                Text(tr("ops.section.snapshot"), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(10.dp))
                if (snaps.isEmpty()) {
                    Text(tr("ops.empty"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(snaps, key = { it.id }) { s ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("${opsStamp(s.ts)} · ${deviceName(s.deviceId)}", fontSize = 12.sp)
                                    Text("${s.pluCount} ${tr("snapshot.col.count")} · ${s.reason}",
                                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                M3Button(tr("snapshot.delete"), small = true, tone = BtnTone.Ghost,
                                    onClick = {
                                        state.scaleService.deleteSnapshot(s.id)
                                        tick++
                                    })
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}
