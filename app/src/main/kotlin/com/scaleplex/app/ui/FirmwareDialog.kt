package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareCheck
import com.scaleplex.core.model.FirmwareFileKind
import com.scaleplex.core.model.ScaleDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JFileChooser

/**
 * 寺冈秤内固件升级对话框。
 *
 * 链路：扫描原厂「升级文件」目录 → 选包（按设备机型自动过滤）→ 前置检查
 * （机型 / 固件包 / 原厂工具 / 本机 IP / 秤端升级模式）→ 启动原厂 Mini Programmer。
 *
 * 真正刷写由原厂工具完成（厂商私有传输协议，官方也只提供这一条路径）；
 * 本对话框负责把「选错包、IP 不对、秤没进升级模式」这些失败点提前拦住。
 */
@Composable
fun FirmwareDialog(
    state: AppState,
    device: ScaleDevice,
    onDismiss: () -> Unit,
    onLaunched: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    // 路径优先用设置值；没配就回填自动探测到的原厂目录，让用户看得见在扫哪里
    var rootPath by remember {
        mutableStateOf(
            state.config.digiFirmwarePath.ifBlank {
                state.scaleService.digiFirmwareRoot("")?.absolutePath ?: ""
            },
        )
    }
    var packages by remember { mutableStateOf<List<DigiFirmwarePackage>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var scanError by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<DigiFirmwarePackage?>(null) }
    var onlyMatching by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }

    fun scan(path: String) {
        scanning = true
        scanError = ""
        selected = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { state.scaleService.digiFirmwarePackages(path) }
            }
            result.fold(
                onSuccess = {
                    packages = it
                    if (it.isEmpty()) scanError = tr("firmware.scanEmpty")
                    else selected = it.firstOrNull { p -> p.matchesModel(device.model) } ?: it.first()
                },
                onFailure = {
                    packages = emptyList()
                    scanError = it.message ?: "scan failed"
                },
            )
            scanning = false
        }
    }

    // 打开即扫描一次（用当前配置路径）
    androidx.compose.runtime.LaunchedEffect(device.id) { scan(rootPath) }

    val visible = if (onlyMatching) packages.filter { it.matchesModel(device.model) } else packages
    // 前置检查要探测网卡与磁盘（找原厂工具），放到后台线程，避免扫描期间卡住界面
    var checks by remember { mutableStateOf<List<FirmwareCheck>>(emptyList()) }
    androidx.compose.runtime.LaunchedEffect(selected, rootPath, device.model) {
        checks = withContext(Dispatchers.IO) {
            state.scaleService.digiFirmwarePreflight(device, selected, rootPath)
        }
    }
    val blocking = checks.count { !it.ok }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(tr("firmware.title"), fontSize = 22.sp) },
        text = {
            Column(
                modifier = Modifier.width(780.dp).heightIn(max = 620.dp).verticalScroll(rememberScrollState()),
            ) {
                // ---- 设备信息 ----
                M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            device.name.ifBlank { device.brand.displayName },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Text("${device.model.ifBlank { "-" }} · ${device.ip}", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(tr("firmware.supportedModels")
                        .replace("%s", DigiFirmwareSpec.MODELS.joinToString(" / ")),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                Spacer(Modifier.height(10.dp))

                // ---- 固件包目录 ----
                Text(tr("firmware.section.packages"), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3TextField(rootPath, { rootPath = it }, Modifier.weight(1f), tr("firmware.rootHint"))
                    M3Button(tr("common.open"), small = true, onClick = {
                        val chooser = JFileChooser()
                        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                            rootPath = chooser.selectedFile.absolutePath
                            state.config = state.config.copy(digiFirmwarePath = rootPath)
                            scan(rootPath)
                        }
                    })
                    M3Button(tr("firmware.rescan"), small = true, onClick = { scan(rootPath) })
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(onlyMatching, { onlyMatching = it })
                    Text(tr("firmware.onlyMatching").replace("%s", device.model.ifBlank { "-" }), fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (scanning) tr("firmware.scanning")
                        else tr("firmware.found").replace("%s", visible.size.toString()),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (scanError.isNotBlank()) {
                    Text(scanError, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }

                // ---- 包列表 ----
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().height(172.dp),
                ) {
                    if (visible.isEmpty()) {
                        Box(Modifier.fillMaxWidth().height(172.dp), contentAlignment = Alignment.Center) {
                            Text(
                                if (scanning) tr("firmware.scanning") else tr("firmware.noPackage"),
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxWidth()) {
                            items(visible.size, key = { visible[it].location }) { i ->
                                val p = visible[i]
                                val isSel = selected?.location == p.location
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .background(
                                            if (isSel) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                            else androidx.compose.ui.graphics.Color.Transparent,
                                        )
                                        .clickable { selected = p }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(p.model.ifBlank { "?" }, Modifier.width(58.dp), fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium)
                                    Text("v${p.version.ifBlank { "-" }}", Modifier.width(58.dp), fontSize = 12.sp)
                                    Text(p.name, Modifier.weight(1f), fontSize = 12.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text("${p.files.size} ${tr("firmware.filesUnit")}", Modifier.width(62.dp),
                                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(formatSize(p.totalBytes), Modifier.width(72.dp), fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    StatusChip(
                                        if (p.complete) tr("firmware.complete") else tr("firmware.incomplete"),
                                        if (p.complete) ChipTone.Success else ChipTone.Warn,
                                    )
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }

                // ---- 选中包的文件明细 ----
                selected?.let { pkg ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        tr("firmware.section.files") + "  ·  " +
                            tr("firmware.orderHint"),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            pkg.orderedFiles().forEach { f ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(kindLabel(f.kind), Modifier.width(62.dp), fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium)
                                    Text(f.name, Modifier.weight(1f), fontSize = 11.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(f.version, Modifier.width(46.dp), fontSize = 11.sp)
                                    Text(f.addressRange, Modifier.width(128.dp), fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(formatSize(f.size), Modifier.width(64.dp), fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (!f.valid) {
                                        Text(tr("firmware.badFile"), fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                            pkg.warnings.takeIf { it.isNotEmpty() }?.forEach { w ->
                                Text("• $w", Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                                    fontSize = 11.sp, color = UiColors.Warn)
                            }
                        }
                    }
                }

                // ---- 前置检查 ----
                Spacer(Modifier.height(10.dp))
                Text(tr("firmware.section.preflight"), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                checks.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            if (c.ok) "✓" else "✕",
                            Modifier.width(18.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (c.ok) UiColors.Success else UiColors.Error,
                        )
                        Text(
                            "${tr(c.key)}：${c.detail}",
                            fontSize = 11.5.sp,
                            color = if (c.ok) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                }

                // ---- 官方步骤 ----
                Spacer(Modifier.height(10.dp))
                M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(12.dp)) {
                    Text(tr("firmware.steps.title"), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    listOf(
                        "firmware.step.1", "firmware.step.2", "firmware.step.3",
                        "firmware.step.4", "firmware.step.5", "firmware.step.6",
                    ).forEachIndexed { i, key ->
                        Text("${i + 1}. ${tr(key)}", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 17.sp)
                    }
                }

                if (message.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(message, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            M3Button(
                tr("firmware.launch"),
                tone = BtnTone.Success,
                enabled = !scanning && blocking == 0,
                onClick = {
                    val pkg = selected
                    state.scaleService.launchDigiProgrammer(device, pkg, rootPath).fold(
                        onSuccess = { exe ->
                            message = ""
                            onLaunched(tr("firmware.launched").replace("%s", exe.absolutePath))
                            onDismiss()
                        },
                        onFailure = { message = it.message ?: "launch failed" },
                    )
                },
            )
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    runCatching {
                        java.awt.Desktop.getDesktop().open(
                            java.io.File(rootPath.ifBlank { "." }).let { if (it.isDirectory) it else java.io.File(".") },
                        )
                    }.onFailure { message = tr("firmware.openFolderFailed") }
                }) { Text(tr("firmware.openFolder"), fontSize = 13.sp) }
                TextButton(onClick = onDismiss) { Text(tr("common.close")) }
            }
        },
    )
}

/** 文件类型本地化名。 */
private fun kindLabel(kind: FirmwareFileKind): String = tr("firmware.kind.${kind.key}")

/** 字节数 → 人类可读（1.7 MB）。 */
internal fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
