package com.scaleplex.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.db.dao.PluSnapshot
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val SNAP_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

private fun stamp(ts: Long): String =
    Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(SNAP_TIME)

/**
 * 秤端快照历史与一键回滚。
 *
 * 快照是「秤上真实有什么」的副本，与设置页的「备份数据库」（本地库副本）不是一回事：
 * 本地库与秤端经常不一致，只有秤端副本能在误清空后精确恢复。
 */
@Composable
fun SnapshotDialog(state: AppState, device: ScaleDevice, onDismiss: () -> Unit) {
    var refresh by remember { mutableStateOf(0) }
    val snaps by remember(refresh) { mutableStateOf(state.scaleService.snapshots(device.id)) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<PluSnapshot?>(null) }
    val scope = rememberCoroutineScope()

    fun capture() {
        busy = true
        scope.launch {
            state.scaleService.captureSnapshot(device, "manual").fold(
                onSuccess = { n -> message = tr("snapshot.captured").replace("%s", n.toString()) },
                onFailure = { message = "${tr("snapshot.captureFail")}: ${it.message}" },
            )
            refresh++
            busy = false
        }
    }

    fun restore(snap: PluSnapshot) {
        busy = true
        pending = null
        scope.launch {
            state.scaleService.restoreSnapshot(snap.id).fold(
                onSuccess = { r ->
                    message = if (r.ok) tr("snapshot.done").replace("%s", r.actual.toString())
                    else String.format(tr("snapshot.bad"), r.missing.size, r.mismatch.size)
                },
                onFailure = { message = it.message ?: "restore failed" },
            )
            refresh++
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("snapshot.title")) },
        text = {
            Column(modifier = Modifier.width(560.dp)) {
                Text(tr("snapshot.subtitle"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    M3Button(tr("snapshot.capture"), small = true, enabled = !busy, onClick = { capture() })
                    M3Button(tr("ops.refresh"), small = true, enabled = !busy, onClick = { refresh++ })
                    if (busy) Text(tr("diff.preparing"), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(10.dp))
                if (snaps.isEmpty()) {
                    Text(tr("snapshot.empty"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        items(snaps, key = { it.id }) { s ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stamp(s.ts), fontSize = 12.sp, modifier = Modifier.width(100.dp))
                                Text("${s.pluCount} ${tr("snapshot.col.count")}", fontSize = 12.sp, modifier = Modifier.width(110.dp))
                                Text(s.reason, fontSize = 12.sp, modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                M3Button(tr("snapshot.rollback"), small = true, enabled = !busy,
                                    onClick = { pending = s })
                                Spacer(Modifier.width(6.dp))
                                M3Button(tr("snapshot.delete"), small = true, tone = BtnTone.Ghost,
                                    enabled = !busy, onClick = {
                                        state.scaleService.deleteSnapshot(s.id)
                                        refresh++
                                    })
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
                if (message.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(message, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { if (!busy) onDismiss() }) { Text(tr("common.close")) } },
    )

    pending?.let { snap ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(tr("snapshot.confirm")) },
            text = { Text(tr("snapshot.confirmMsg").replace("%s", snap.pluCount.toString())) },
            confirmButton = {
                M3Button(tr("common.yes"), tone = BtnTone.Danger, small = true, onClick = { restore(snap) })
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(tr("common.no")) }
            },
        )
    }
}
