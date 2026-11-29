package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.communication.Transport
import com.scaleplex.communication.TransportFactory
import com.scaleplex.core.i18n.tr
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JFileChooser
import kotlinx.coroutines.launch

private enum class ConsoleTone { Send, Recv, Warn, Error, Info }

private data class ConsoleLine(val time: LocalTime, val text: String, val tone: ConsoleTone) {
    fun stamp(): String = time.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
}

/**
 * 调试终端（设计稿 #view-console）：
 *   控制条（设备 / 连接 / 断开 / HEX / 时间戳 / 清空 / 保存）+ 日志区 + 发送条。
 * 通过 TransportFactory 直接打开所选秤的传输通道收发原始字节，HEX 模式按十六进制解析输入。
 */
@Composable
fun ConsoleView(state: AppState, refresh: MutableState<Int>) {
    val devices = remember(refresh.value) { state.scaleService.devices() }
    var selectedId by remember { mutableStateOf(devices.firstOrNull()?.id) }
    var connected by remember { mutableStateOf(false) }
    var hexMode by remember { mutableStateOf(false) }
    var timestamps by remember { mutableStateOf(true) }
    var input by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf<Transport?>(null) }
    val lines = remember { mutableStateListOf<ConsoleLine>() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    fun append(text: String, tone: ConsoleTone) = lines.add(ConsoleLine(LocalTime.now(), text, tone))

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.lastIndex)
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---- 控制条 ----
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                M3Select(
                    value = devices.firstOrNull { it.id == selectedId }?.let { "${it.name} (${it.ip})" }
                        ?: tr("console.noDevice"),
                    options = devices.map { it.id.toString() to "${it.name} (${it.ip})" },
                    onSelect = { selectedId = it.toLongOrNull() },
                    modifier = Modifier.width(240.dp),
                )
                M3Button(
                    tr("device.connect"),
                    tone = BtnTone.Success,
                    enabled = !connected && selectedId != null,
                    onClick = {
                        val device = devices.firstOrNull { it.id == selectedId } ?: return@M3Button
                        scope.launch {
                            val t = TransportFactory.create(device, state.commBus)
                            runCatching { t.connect() }.fold(
                                onSuccess = {
                                    transport = t
                                    connected = true
                                    append("已连接 ${device.name} (${device.ip}:${device.port})", ConsoleTone.Recv)
                                },
                                onFailure = { append("连接失败：${it.message ?: it.javaClass.simpleName}", ConsoleTone.Error) },
                            )
                        }
                    },
                )
                M3Button(
                    tr("device.disconnect"),
                    tone = BtnTone.Ghost,
                    enabled = connected,
                    onClick = {
                        scope.launch {
                            runCatching { transport?.disconnect() }
                            transport = null
                            connected = false
                            append("连接已断开", ConsoleTone.Warn)
                        }
                    },
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3Switch(hexMode, { hexMode = it })
                    Text(tr("console.hex"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3Switch(timestamps, { timestamps = it })
                    Text(tr("console.timestamp"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ToolbarSpacer()
                M3Button(tr("console.clear"), tone = BtnTone.Warn, onClick = { lines.clear() })
                M3Button(tr("console.save"), onClick = {
                    val chooser = JFileChooser()
                    chooser.selectedFile = File("console_log.txt")
                    if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                        chooser.selectedFile.writeText(
                            lines.joinToString("\n") { "[${it.stamp()}] ${it.text}" },
                        )
                    }
                })
            }
        }

        // ---- 日志区 ----
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(12.dp)) {
                if (lines.isEmpty()) {
                    item {
                        Text(
                            tr("console.ready"),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = semanticColors.warn,
                        )
                    }
                }
                items(lines) { line ->
                    val color = when (line.tone) {
                        ConsoleTone.Send -> MaterialTheme.colorScheme.primary
                        ConsoleTone.Recv -> semanticColors.success
                        ConsoleTone.Warn -> semanticColors.warn
                        ConsoleTone.Error -> MaterialTheme.colorScheme.error
                        ConsoleTone.Info -> MaterialTheme.colorScheme.onSurface
                    }
                    Text(
                        (if (timestamps) "[${line.stamp()}] " else "") + line.text,
                        fontSize = 12.sp,
                        lineHeight = 22.sp,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                    )
                }
            }
        }

        // ---- 发送条 ----
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                androidx.compose.foundation.layout.Box(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (input.isEmpty()) {
                        Text(
                            tr("console.placeholder"),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.foundation.text.BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            M3Button(
                tr("console.send"),
                tone = BtnTone.Success,
                modifier = Modifier.height(48.dp),
                onClick = {
                    val text = input.trim()
                    if (text.isEmpty()) return@M3Button
                    if (!connected) {
                        append("请先连接设备", ConsoleTone.Warn)
                        return@M3Button
                    }
                    val payload = if (hexMode) parseHex(text) else text.toByteArray(Charsets.UTF_8)
                    if (payload == null) {
                        append("HEX 格式错误：$text", ConsoleTone.Error)
                        return@M3Button
                    }
                    input = ""
                    append("> ${hexMode.preview(payload)}", ConsoleTone.Send)
                    scope.launch {
                        val response = runCatching { transport?.request(payload) }
                        response.fold(
                            onSuccess = { bytes ->
                                if (bytes == null || bytes.isEmpty()) {
                                    append("< 无应答", ConsoleTone.Warn)
                                } else {
                                    append("< ${hexMode.preview(bytes)}", ConsoleTone.Recv)
                                }
                            },
                            onFailure = { append("发送失败：${it.message ?: it.javaClass.simpleName}", ConsoleTone.Error) },
                        )
                    }
                },
            )
        }
    }
}

/** HEX 模式下输入按十六进制字节解析；否则按原文显示/发送。 */
private fun Boolean.preview(bytes: ByteArray): String =
    if (this) bytes.joinToString(" ") { "%02X".format(it) } else String(bytes, Charsets.UTF_8)

private fun parseHex(text: String): ByteArray? {
    val cleaned = text.replace(Regex("[^0-9a-fA-F]"), "")
    if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
    return runCatching {
        ByteArray(cleaned.length / 2) { i -> cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull()
}
