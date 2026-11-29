package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.scaleplex.app.DeployTaskStatus
import com.scaleplex.core.i18n.tr
import com.scaleplex.service.io.ImportExportService
import com.scaleplex.core.util.Numbers
import java.awt.print.Printable
import java.awt.print.PrinterJob
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import kotlinx.coroutines.launch

/**
 * 报表（设计稿 #view-report）：
 *   工具条（报表类型 / 时间范围 / 查询 / 导出 / 打印）+ 8 列记录表。
 * 支持「同步历史」（下发任务真实记录）与「交易流水」（秤内交易记录）两类报表。
 */
@Composable
fun ReportPanel(state: AppState, refresh: MutableState<Int>) {
    var reportType by remember { mutableStateOf("sync") }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var queryTick by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val tasks = remember(refresh.value, queryTick) {
        state.deployTasks.filter { task ->
            val date = task.time.toLocalDate()
            (from.isBlank() || !date.isBefore(parseDate(from))) &&
                (to.isBlank() || !date.isAfter(parseDate(to)))
        }
    }
    val trades = remember(refresh.value, queryTick) {
        state.tradeLogService.query(
            from = from.ifBlank { null },
            to = to.ifBlank { null },
            page = 0,
            pageSize = 500,
        )
    }
    val deviceNames = remember(refresh.value) {
        state.scaleService.devices().associate { it.id to it.name }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            Text(tr("report.type"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3Select(
                value = if (reportType == "sync") tr("report.sync") else tr("report.trade"),
                options = listOf("sync" to tr("report.sync"), "trade" to tr("report.trade")),
                onSelect = { reportType = it; queryTick++ },
                modifier = Modifier.width(168.dp),
            )
            Text(tr("report.range"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3TextField(from, { from = it }, Modifier.width(150.dp), tr("report.start"))
            Text("~", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            M3TextField(to, { to = it }, Modifier.width(150.dp), tr("report.end"))
            M3Button(tr("report.query"), tone = BtnTone.Primary, onClick = {
                queryTick++
                message = tr("report.queryDone")
            })
            ToolbarSpacer()
            M3Button(tr("report.exportExcel"), onClick = {
                if (reportType == "trade") {
                    if (trades.isEmpty()) {
                        message = tr("report.emptyExport")
                    } else {
                        val chooser = JFileChooser()
                        chooser.selectedFile = File("trade_report.xlsx")
                        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                            ImportExportService.exportTradeLogXlsx(
                                chooser.selectedFile,
                                trades,
                                state.config.priceDecimals,
                                state.config.weightDecimals,
                            )
                            message = tr("report.exportDone")
                        }
                    }
                } else {
                    exportCsv(
                        "sync_report.csv",
                        listOf(tr("report.time"), tr("report.task"), tr("report.device"), tr("report.total"), tr("common.success"), tr("common.failed"), tr("report.operator"), tr("report.status")),
                        tasks.map {
                            listOf(
                                it.time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
                                it.name, it.target, it.count.toString(), it.success.toString(), it.fail.toString(),
                                "admin",
                                if (it.status == DeployTaskStatus.Partial) tr("deploy.partial") else tr("common.success"),
                            )
                        },
                    )
                    message = tr("report.exportDone")
                }
            })
            M3Button(tr("report.exportPdf"), onClick = {
                val chooser = JFileChooser()
                chooser.selectedFile = File(if (reportType == "trade") "trade_report.pdf" else "sync_report.pdf")
                if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                    val headers = if (reportType == "trade") {
                        listOf(tr("trade.field.time"), tr("trade.field.device"), tr("trade.field.plu"), tr("trade.field.name"), tr("trade.field.weight"), tr("trade.field.amount"))
                    } else {
                        listOf(tr("report.time"), tr("report.task"), tr("report.device"), tr("report.total"), tr("common.success"), tr("common.failed"), tr("report.operator"), tr("report.status"))
                    }
                    val rows = if (reportType == "trade") {
                        trades.map {
                            listOf(
                                it.timestamp?.toString()?.replace('T', ' ') ?: "-",
                                deviceNames[it.deviceId] ?: "-",
                                it.pluNo.toString(),
                                it.pluName,
                                Numbers.weightToDisplay(it.weight, state.config.weightDecimals),
                                Numbers.minorToDisplay(it.amount, state.config.priceDecimals),
                            )
                        }
                    } else {
                        tasks.map {
                            listOf(
                                it.time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), it.name, it.target,
                                it.count.toString(), it.success.toString(), it.fail.toString(), "admin",
                                if (it.status == DeployTaskStatus.Partial) tr("deploy.partial") else tr("common.success"),
                            )
                        }
                    }
                    message = if (rows.isEmpty()) {
                        tr("report.emptyExport")
                    } else if (exportPdf(tr("tab.report"), headers, rows, chooser.selectedFile)) {
                        tr("report.pdfDone")
                    } else {
                        tr("report.pdfFailed")
                    }
                }
            })
            M3Button(tr("report.print"), onClick = {
                val lines = if (reportType == "sync") {
                    tasks.map { "${it.time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}  ${it.name}  ${it.target}  ${it.count}/${it.success}/${it.fail}" }
                } else {
                    trades.map { "${it.timestamp ?: "-"}  ${it.pluNo}  ${it.pluName}  ${Numbers.minorToDisplay(it.amount, state.config.priceDecimals)}" }
                }
                printLines(tr("tab.report"), lines.ifEmpty { listOf(tr("report.empty")) })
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
            if (reportType == "sync") {
                SyncHeader()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (tasks.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        EmptyHint(tr("report.empty"))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(tasks, key = { it.id }) { task ->
                            SyncRow(task)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            } else {
                TradeHeader()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (trades.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        EmptyHint(tr("report.empty"))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(trades, key = { it.id }) { record ->
                            TradeRow(
                                time = record.timestamp?.toString()?.replace('T', ' ') ?: "-",
                                device = deviceNames[record.deviceId] ?: "-",
                                plu = record.pluNo.toString(),
                                name = record.pluName,
                                weight = Numbers.weightToDisplay(record.weight, state.config.weightDecimals),
                                amount = Numbers.minorToDisplay(record.amount, state.config.priceDecimals),
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun parseDate(text: String): LocalDate =
    runCatching { LocalDate.parse(text.trim()) }.getOrDefault(LocalDate.MIN)

@Composable
private fun SyncHeader() {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableHeaderHeight).background(colors.surfaceContainerLow).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(
            tr("report.time") to 1.5f,
            tr("report.task") to 1.5f,
            tr("report.device") to 1f,
            tr("report.total") to 0.8f,
            tr("common.success") to 0.7f,
            tr("common.failed") to 0.7f,
            tr("report.operator") to 0.9f,
            tr("report.status") to 1f,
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
private fun SyncRow(task: com.scaleplex.app.DeployTask) {
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableRowHeight).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(task.time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), Modifier.weight(1.5f), fontSize = 13.sp)
        Text(task.name, Modifier.weight(1.5f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(task.target, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(task.count.toString(), Modifier.weight(0.8f), fontSize = 13.sp)
        Text(task.success.toString(), Modifier.weight(0.7f), fontSize = 13.sp)
        Text(task.fail.toString(), Modifier.weight(0.7f), fontSize = 13.sp)
        Text("admin", Modifier.weight(0.9f), fontSize = 13.sp)
        Box(Modifier.weight(1f)) {
            if (task.status == DeployTaskStatus.Partial) {
                StatusChip(tr("deploy.partial"), ChipTone.Warn)
            } else {
                StatusChip(tr("report.allOk"), ChipTone.Success)
            }
        }
    }
}

@Composable
private fun TradeHeader() {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableHeaderHeight).background(colors.surfaceContainerLow).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(
            tr("trade.field.time") to 1.6f,
            tr("trade.field.device") to 1.1f,
            tr("trade.field.plu") to 0.8f,
            tr("trade.field.name") to 1.6f,
            tr("trade.field.weight") to 1f,
            tr("trade.field.amount") to 1f,
        ).forEach { (label, weight) ->
            Text(
                label,
                Modifier.weight(weight),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TradeRow(time: String, device: String, plu: String, name: String, weight: String, amount: String) {
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableRowHeight).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(time, Modifier.weight(1.6f), fontSize = 13.sp, maxLines = 1)
        Text(device, Modifier.weight(1.1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(plu, Modifier.weight(0.8f), fontSize = 13.sp, maxLines = 1)
        Text(name, Modifier.weight(1.6f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(weight, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1)
        Text(amount, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1)
    }
}

/** 导出 CSV（带表头）。 */
private fun exportCsv(name: String, header: List<String>, rows: List<List<String>>) {
    val chooser = JFileChooser()
    chooser.selectedFile = File(name)
    if (chooser.showSaveDialog(null) != JFileChooser.APPROVE_OPTION) return
    val csv = buildString {
        appendLine(header.joinToString(",") { "\"$it\"" })
        rows.forEach { appendLine(it.joinToString(",") { cell -> "\"${cell.replace("\"", "\"\"")}\"" }) }
    }
    chooser.selectedFile.writeText("\uFEFF" + csv)
}

/** 通过系统打印对话框打印文本报表。 */
private fun printLines(title: String, lines: List<String>) {    val job = PrinterJob.getPrinterJob()
    job.setPrintable { graphics, _, page ->
        if (page > 0) return@setPrintable Printable.NO_SUCH_PAGE
        graphics.drawString(title, 40, 50)
        lines.forEachIndexed { index, line ->
            graphics.drawString(line, 40, 80 + index * 16)
        }
        Printable.PAGE_EXISTS
    }
    if (job.printDialog()) runCatching { job.print() }
}

/**
 * 导出 PDF：把报表渲染为临时 HTML，再调用本机 Chrome / Edge 的无头模式打印成 PDF。
 * 找不到浏览器时返回 false，由调用方给出提示（不静默失败）。
 */
private fun exportPdf(title: String, headers: List<String>, rows: List<List<String>>, target: File): Boolean {
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    val html = buildString {
        append("<!DOCTYPE html><meta charset=\"utf-8\"><title>").append(esc(title)).append("</title>")
        append("<style>")
        append("body{font-family:'Microsoft YaHei','PingFang SC',sans-serif;font-size:12px;color:#1b1c1d;padding:24px}")
        append("h1{font-size:16px;margin:0 0 16px}")
        append("table{border-collapse:collapse;width:100%}")
        append("th,td{border:1px solid #c4c7c5;padding:6px 8px;text-align:left;font-size:12px}")
        append("th{background:#eceef0;font-weight:600}")
        append("</style>")
        append("<h1>").append(esc(title)).append("</h1><table><tr>")
        headers.forEach { append("<th>").append(esc(it)).append("</th>") }
        append("</tr>")
        rows.forEach { row ->
            append("<tr>")
            row.forEach { append("<td>").append(esc(it)).append("</td>") }
            append("</tr>")
        }
        append("</table>")
    }
    val temp = File.createTempFile("scaleplex-report", ".html")
    val browser = listOf(
        "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
        "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
        "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
        "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
    ).firstOrNull { File(it).exists() } ?: return false
    return try {
        temp.writeText(html, Charsets.UTF_8)
        val process = ProcessBuilder(
            browser,
            "--headless=new",
            "--disable-gpu",
            "--no-pdf-header-footer",
            "--print-to-pdf=${target.absolutePath}",
            temp.toURI().toString(),
        ).redirectErrorStream(true).start()
        process.waitFor(40, TimeUnit.SECONDS)
        target.exists() && target.length() > 0
    } catch (e: Exception) {
        false
    } finally {
        temp.delete()
    }
}
