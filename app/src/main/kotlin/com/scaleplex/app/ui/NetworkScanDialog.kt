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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import com.scaleplex.service.DiscoveredScale
import kotlinx.coroutines.launch

/** 网段批量发现：并发探测一段 IP，勾选命中协议的秤后批量入库。 */
@Composable
fun NetworkScanDialog(state: AppState, onDismiss: () -> Unit, onAdded: () -> Unit) {
    val defaultPrefix = remember {
        state.scaleService.devices().firstOrNull()?.ip
            ?.substringBeforeLast('.')?.plus(".") ?: "192.168.0."
    }
    var prefix by remember { mutableStateOf(defaultPrefix) }
    var fromText by remember { mutableStateOf("1") }
    var toText by remember { mutableStateOf("60") }
    var busy by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<DiscoveredScale>()) }
    val checked = remember { mutableStateListOf<String>() }
    val scope = rememberCoroutineScope()

    fun runScan() {
        busy = true
        results = emptyList()
        checked.clear()
        done = 0
        total = 0
        message = ""
        scope.launch {
            results = state.scaleService.scanIpRange(
                prefix,
                fromText.toIntOrNull() ?: 1,
                toText.toIntOrNull() ?: 60,
                onProgress = { d, t -> done = d; total = t },
            )
            message = tr("scan.found").replace("%s", results.size.toString())
            busy = false
        }
    }

    fun addSelected() {
        val existing = state.scaleService.devices().map { it.ip }.toSet()
        var added = 0
        var skipped = 0
        results.filter { it.ip in checked }.forEach { d ->
            if (d.ip in existing) {
                skipped++
                return@forEach
            }
            state.scaleService.addDevice(
                ScaleDevice(
                    name = "${d.detection.brand.displayName} ${d.ip.substringAfterLast('.')}",
                    brand = d.detection.brand,
                    model = d.detection.model,
                    commType = d.detection.commType,
                    ip = d.ip,
                    port = d.detection.port ?: 3001,
                ),
            )
            added++
        }
        message = String.format(tr("scan.added"), added, skipped)
        onAdded()
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("scan.title")) },
        text = {
            Column(modifier = Modifier.width(520.dp)) {
                Text(tr("scan.hint"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(prefix, { prefix = it }, singleLine = true,
                        label = { Text(tr("scan.prefix")) }, modifier = Modifier.width(190.dp), enabled = !busy)
                    OutlinedTextField(fromText, { fromText = it }, singleLine = true,
                        label = { Text(tr("scan.from")) }, modifier = Modifier.width(100.dp), enabled = !busy)
                    OutlinedTextField(toText, { toText = it }, singleLine = true,
                        label = { Text(tr("scan.to")) }, modifier = Modifier.width(100.dp), enabled = !busy)
                    M3Button(tr("scan.run"), small = true, enabled = !busy, onClick = { runScan() })
                }
                if (busy) {
                    Spacer(Modifier.height(6.dp))
                    Text(String.format(tr("scan.progress"), done, total), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(8.dp))
                if (results.isEmpty()) {
                    Text(if (busy) tr("scan.running") else tr("scan.empty"), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                        items(results, key = { it.ip }) { d ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Checkbox(
                                    checked = d.ip in checked,
                                    onCheckedChange = { c -> if (c) checked.add(d.ip) else checked.remove(d.ip) },
                                )
                                Text(d.ip, fontSize = 12.sp, modifier = Modifier.width(130.dp))
                                Text(d.detection.brand.displayName, fontSize = 12.sp, modifier = Modifier.width(120.dp))
                                Text("${d.detection.model} · ${d.detection.matchedBy}", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        confirmButton = {
            M3Button(tr("scan.add"), small = true, enabled = !busy && checked.isNotEmpty(),
                onClick = { addSelected() })
        },
        dismissButton = { TextButton(onClick = { if (!busy) onDismiss() }) { Text(tr("common.close")) } },
    )
}
