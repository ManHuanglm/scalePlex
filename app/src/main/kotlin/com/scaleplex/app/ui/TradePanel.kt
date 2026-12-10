package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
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
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.core.util.Numbers
import com.scaleplex.service.io.ImportExportService
import java.io.File
import javax.swing.JFileChooser
import kotlinx.coroutines.launch

/**
 * 交易流水（设计稿 #view-trade）：
 *   工具条（设备 / 日期范围 / 查询 / 读取流水 / 导出 / 清空本地）+ 汇总条 + 流水表。
 *
 * 数据来自本地缓存表 `trade_log_local`；「读取流水」从秤整批回读后**替换**该秤缓存
 * （驱动回读的都是全量，见 `TradeLogService.store`），因此重复点击不会产生重复行。
 */
@Composable
fun TradePanel(state: AppState, refresh: MutableState<Int>) {
    var deviceFilter by remember { mutableStateOf<Long?>(null) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var queryTick by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val devices = remember(refresh.value) { state.scaleService.devices() }
    // 设备名允许为空（真机添加时只填了 IP），空名就退成地址，否则表格里这一列全是空白
    val deviceNames = remember(refresh.value) {
        devices.associate { it.id to it.name.ifBlank { "${it.ip}:${it.port}" } }
    }

    val records = remember(refresh.value, queryTick, deviceFilter, from, to) {
        runCatching {
            state.tradeLogService.query(
                deviceId = deviceFilter,
                // ts 存的是 ISO 本地时间（2026-11-30T14:52:43），只填日期时补足时分秒，
                // 否则 `ts<=2026-11-30` 会把当天记录全部排除。
                from = fromBound(from),
                to = toBound(to),
                page = 0,
                pageSize = 2000,
            )
        }.getOrDefault(emptyList())
    }
    val totalAmount = records.sumOf { it.amount }

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            Text(tr("trade.field.device"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3Select(
                value = if (deviceFilter == null) {
                    tr("trade.filter.device")
                } else {
                    deviceNames[deviceFilter] ?: tr("trade.filter.device")
                },
                options = buildList {
                    add("0" to tr("trade.filter.device"))
                    devices.forEach { d ->
                        val offline = state.deviceRuntimes[d.id]?.status == DeviceStatus.OFFLINE
                        val name = deviceNames[d.id] ?: d.name
                        add(d.id.toString() to if (offline) "$name · ${tr("trade.offline")}" else name)
                    }
                },
                onSelect = { key -> deviceFilter = key.toLongOrNull()?.takeIf { it > 0 } },
                modifier = Modifier.width(190.dp),
            )
            Text(tr("trade.range"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3TextField(from, { from = it }, Modifier.width(140.dp), tr("trade.dateHint"))
            Text("~", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3TextField(to, { to = it }, Modifier.width(140.dp), tr("trade.dateHint"))
            M3Button(tr("report.query"), enabled = !busy, onClick = {
                queryTick++
                message = tr("report.queryDone")
            })
            ToolbarSpacer()
            M3Button(tr("trade.read"), tone = BtnTone.Primary, enabled = !busy, onClick = {
                if (busy) return@M3Button
                scope.launch {
                    busy = true
                    val selected = devices.filter { deviceFilter == null || it.id == deviceFilter }
                    // 「全部设备」时跳过已知离线的秤：否则每台都要等一次连接超时，
                    // 读一台在线秤会被 5 台离线秤拖住，提示里还全是失败信息。
                    val skipped = if (deviceFilter == null) {
                        selected.filter { state.deviceRuntimes[it.id]?.status == DeviceStatus.OFFLINE }
                    } else {
                        emptyList()
                    }
                    val targets = selected - skipped.toSet()
                    var read = 0
                    var stored = 0
                    val failures = mutableListOf<String>()
                    try {
                        targets.forEachIndexed { index, device ->
                            val deviceLabel = deviceNames[device.id] ?: device.name
                            message = tr("trade.readingDevice")
                                .replace("%s", deviceLabel)
                                .replace("%d", "${index + 1}/${targets.size}")
                            state.scaleService.readTradeLog(device).fold(
                                onSuccess = { list ->
                                    state.tradeLogService.store(device.id, list)
                                    read++
                                    stored += list.size
                                },
                                onFailure = { err ->
                                    val offline = state.deviceRuntimes[device.id]?.status == DeviceStatus.OFFLINE
                                    failures += "${deviceNames[device.id] ?: device.name}：" + (
                                        if (offline) tr("device.opOffline") else err.message ?: tr("common.failed")
                                        )
                                },
                            )
                        }
                        val skippedText = if (skipped.isEmpty()) {
                            ""
                        } else {
                            "；" + tr("trade.skipped").replace("%s", skipped.size.toString())
                        }
                        message = if (read == 0 && failures.isNotEmpty()) {
                            failures.joinToString("；")
                        } else if (read == 0) {
                            tr("trade.readNoTarget") + skippedText
                        } else {
                            tr("trade.readDone")
                                .replace("%s", stored.toString())
                                .replace("%d", read.toString()) +
                                skippedText +
                                if (failures.isEmpty()) "" else "；" + failures.joinToString("；")
                        }
                        queryTick++
                    } finally {
                        busy = false
                    }
                }
            })
            M3Button(tr("trade.export"), enabled = !busy && records.isNotEmpty(), onClick = {
                val chooser = JFileChooser()
                chooser.selectedFile = File("trade_report.xlsx")
                if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                    runCatching {
                        ImportExportService.exportTradeLogXlsx(
                            chooser.selectedFile,
                            records,
                            state.config.priceDecimals,
                            state.config.weightDecimals,
                        )
                    }.fold(
                        onSuccess = { message = tr("report.exportDone") },
                        onFailure = { message = it.message ?: tr("common.failed") },
                    )
                }
            })
            M3Button(tr("trade.clearLocal"), enabled = !busy && records.isNotEmpty(), onClick = {
                showClearConfirm = true
            })
        }

        if (message.isNotBlank()) {
            Text(
                message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        M3Card(modifier = Modifier.fillMaxWidth().weight(1f), padding = PaddingValues(0.dp)) {
            TradeSummary(
                count = records.size,
                amount = Numbers.minorToDisplay(totalAmount, state.config.priceDecimals),
                deviceLabel = if (deviceFilter == null) tr("trade.filter.device") else deviceNames[deviceFilter] ?: "-",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TradeTableHeader()
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (records.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    EmptyHint(tr("trade.empty"))
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(records, key = { it.id }) { record ->
                        TradeLine(
                            record = record,
                            device = deviceNames[record.deviceId] ?: "-",
                            weight = Numbers.weightToDisplay(record.weight, state.config.weightDecimals),
                            unitPrice = Numbers.minorToDisplay(record.unitPrice, state.config.priceDecimals),
                            amount = Numbers.minorToDisplay(record.amount, state.config.priceDecimals),
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        val scopeText = if (deviceFilter == null) {
            tr("trade.filter.device")
        } else {
            deviceNames[deviceFilter] ?: "-"
        }
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(tr("trade.clearLocal"), fontSize = 22.sp) },
            text = { Text(tr("trade.clearLocalMessage").replace("%s", scopeText), fontSize = 14.sp) },
            confirmButton = {
                M3Button(tr("common.yes"), tone = BtnTone.Danger, onClick = {
                    showClearConfirm = false
                    if (deviceFilter == null) {
                        state.tradeLogService.clearAll()
                    } else {
                        state.tradeLogService.clearDevice(deviceFilter!!)
                    }
                    queryTick++
                    message = tr("trade.clearLocalDone")
                })
            },
            dismissButton = {
                M3Button(tr("common.no"), tone = BtnTone.Ghost, onClick = { showClearConfirm = false })
            },
        )
    }
}

/** 汇总条：条数 + 合计金额 + 当前设备范围。 */
@Composable
private fun TradeSummary(count: Int, amount: String, deviceLabel: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tr("trade.summaryCount").replace("%s", count.toString()),
            fontSize = 13.sp,
            color = colors.onSurfaceVariant,
        )
        Text(
            "·",
            fontSize = 13.sp,
            color = colors.outline,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Text(tr("trade.summaryDevice").replace("%s", deviceLabel), fontSize = 13.sp, color = colors.onSurfaceVariant)
        Box(Modifier.weight(1f))
        Text(tr("trade.summaryAmount"), fontSize = 12.sp, color = colors.onSurfaceVariant)
        Text(
            "¥$amount",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.primary,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

@Composable
private fun TradeTableHeader() {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableHeaderHeight)
            .background(colors.surfaceContainerLow).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(
            tr("trade.field.time") to 1.7f,
            tr("trade.field.device") to 1.1f,
            tr("trade.field.plu") to 0.8f,
            tr("trade.field.name") to 1.8f,
            tr("trade.field.weight") to 1f,
            tr("trade.field.unitPrice") to 1f,
            tr("trade.field.amount") to 1f,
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
private fun TradeLine(
    record: TradeRecord,
    device: String,
    weight: String,
    unitPrice: String,
    amount: String,
) {
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableRowHeight).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        Text(
            record.timestamp?.toString()?.replace('T', ' ') ?: "-",
            Modifier.weight(1.7f),
            fontSize = 13.sp,
            maxLines = 1,
        )
        Text(device, Modifier.weight(1.1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(record.pluNo.toString(), Modifier.weight(0.8f), fontSize = 13.sp, maxLines = 1)
        Text(
            record.pluName.ifBlank { "-" },
            Modifier.weight(1.8f),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(weight, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1)
        Text(unitPrice, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1)
        Text(amount, Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/**
 * 起始日期：只填 yyyy-MM-dd 时补 `T00:00`（不带秒）。
 * 不补足秒是为了兼容历史缓存行——早期写入用 `LocalDateTime.toString()`，
 * 整分记录的 ts 会省略秒（`2026-11-30T00:00`），下界写成 `T00:00:00` 会把它漏掉。
 */
private fun fromBound(text: String): String? {
    val t = text.trim()
    if (t.isEmpty()) return null
    return if (t.length <= 10) "${t}T00:00" else t.replace(' ', 'T')
}

/** 截止日期：只填 yyyy-MM-dd 时补 23:59:59，保证当天记录不被排除。 */
private fun toBound(text: String): String? {
    val t = text.trim()
    if (t.isEmpty()) return null
    return if (t.length <= 10) "${t}T23:59:59" else t.replace(' ', 'T')
}
