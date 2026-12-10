package com.scaleplex.app.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.DigiTables
import com.scaleplex.core.model.ScaleConfig
import java.io.File
import javax.swing.JFileChooser

/** 条码格式编号 → 描述（DIGI EAN 条码格式表）。 */
private fun formatName(no: Int): String {
    val entry = DigiTables.EAN_BARCODE_FORMATS.firstOrNull { it.first == no }
    return if (no == 0) tr("settings.formatDefault") else "$no · ${entry?.second ?: no}"
}

/**
 * 设置（设计稿 #view-settings）：
 *   两列卡片网格（通用 / 通信参数 / 数据与备份 / 日志与调试 / 官方工具目录 / 关于），
 *   同一行两张卡片等高（对应 .settings-grid 的 grid stretch），
 *   底部居中「保存配置」「恢复默认」。字段全部映射 ScaleConfig，保存后即时生效。
 */
@Composable
fun SettingsPanel(state: AppState, refresh: MutableState<Int>) {
    var cfg by remember { mutableStateOf(state.config) }
    var message by remember { mutableStateOf("") }
    var restoreFile by remember { mutableStateOf<File?>(null) }
    var showLogDebug by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    fun apply(next: ScaleConfig) {
        cfg = next
        state.applyConfig(next)
        if (state.darkMode != next.darkMode) state.applyDarkMode(next.darkMode)
        refresh.value++
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(end = 12.dp),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val colWidth = (maxWidth - 16.dp) / 2

                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    // ---- 第 1 行：通用 / 通信参数 ----
                    SettingsGridRow(colWidth, left = {
                        SettingsCard(tr("settings.section.general"), Icons.Outlined.Tune) {
                            SettingRow(tr("settings.language")) {
                                M3Select(
                                    value = if (cfg.language.startsWith("zh")) tr("settings.langZh") else tr("settings.langEn"),
                                    options = listOf("zh-CN" to tr("settings.langZh"), "en-US" to tr("settings.langEn")),
                                    onSelect = { lang ->
                                        cfg = cfg.copy(language = lang)
                                        state.applyConfig(cfg)
                                        state.configService.applyLocale(lang)
                                        message = tr("settings.saved")
                                        refresh.value++
                                    },
                                    modifier = Modifier.width(200.dp),
                                )
                            }
                            SettingRow(tr("settings.themeMode")) {
                                M3Select(
                                    value = if (state.darkMode) tr("settings.dark") else tr("settings.light"),
                                    options = listOf("dark" to tr("settings.dark"), "light" to tr("settings.light")),
                                    onSelect = { mode ->
                                        cfg = cfg.copy(darkMode = mode == "dark")
                                        state.applyDarkMode(mode == "dark")
                                        message = tr("settings.saved")
                                    },
                                    modifier = Modifier.width(200.dp),
                                )
                            }
                            SettingRow(tr("settings.autoDownload"), divider = false) {
                                M3Switch(cfg.autoDownload, { cfg = cfg.copy(autoDownload = it) })
                            }
                        }
                    }, right = {
                        SettingsCard(tr("settings.section.comm"), Icons.Outlined.Router) {
                            SettingRow(tr("settings.timeout")) {
                                M3TextField(
                                    cfg.connectTimeoutMs.toString(),
                                    { s -> s.toIntOrNull()?.let { cfg = cfg.copy(connectTimeoutMs = it) } },
                                    Modifier.width(120.dp),
                                )
                            }
                            SettingRow(tr("settings.retries")) {
                                M3TextField(
                                    cfg.retries.toString(),
                                    { s -> s.toIntOrNull()?.let { cfg = cfg.copy(retries = it) } },
                                    Modifier.width(120.dp),
                                )
                            }
                            SettingRow(tr("settings.heartbeat")) {
                                M3TextField(
                                    (cfg.heartbeatIntervalMs / 1000).toString(),
                                    { s ->
                                        s.toIntOrNull()?.let {
                                            cfg = cfg.copy(heartbeatIntervalMs = (it * 1000).coerceAtLeast(2000))
                                        }
                                    },
                                    Modifier.width(120.dp),
                                )
                            }
                            SettingRow(tr("settings.barcodeFormat"), divider = false) {
                                M3Select(
                                    value = formatName(cfg.barcodeFormat),
                                    options = DigiTables.EAN_BARCODE_FORMATS.map { it.first.toString() to formatName(it.first) },
                                    onSelect = { key ->
                                        key.toIntOrNull()?.let { no ->
                                            cfg = cfg.copy(barcodeFormat = no)
                                            state.pluService.bulkEdit(state.pluService.all().map { it.pluNo }) {
                                                it.copy(barcodeFormat = no)
                                            }
                                            message = tr("settings.saved")
                                            refresh.value++
                                        }
                                    },
                                    modifier = Modifier.width(200.dp),
                                )
                            }
                        }
                    })

                    // ---- 第 2 行：数据与备份 / 日志与调试 ----
                    SettingsGridRow(colWidth, left = {
                        SettingsCard(tr("settings.section.data"), Icons.Outlined.Storage) {
                            SettingRow(tr("settings.autoBackup")) {
                                M3Switch(cfg.autoBackup, { cfg = cfg.copy(autoBackup = it) })
                            }
                            SettingRow(tr("settings.backupPath")) {
                                M3TextField(
                                    cfg.backupPath,
                                    { cfg = cfg.copy(backupPath = it) },
                                    Modifier.weight(1f),
                                    tr("settings.backupPathHint"),
                                )
                            }
                            SettingRow(tr("settings.dbActions"), divider = false) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    M3Button(tr("settings.backupNow"), small = true, onClick = {
                                        val chooser = JFileChooser()
                                        chooser.selectedFile = File("scaleplex_backup.db")
                                        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                                            runCatching { state.db.backupTo(chooser.selectedFile) }
                                                .onSuccess { message = tr("settings.backupDone") }
                                                .onFailure { message = it.message ?: "backup failed" }
                                        }
                                    })
                                    M3Button(tr("settings.restore"), small = true, onClick = {
                                        val chooser = JFileChooser()
                                        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                                            restoreFile = chooser.selectedFile
                                        }
                                    })
                                }
                            }
                        }
                    }, right = {
                        SettingsCard(tr("settings.section.debug"), Icons.Outlined.BugReport) {
                            SettingRow(tr("settings.logLevel")) {
                                M3Select(
                                    value = cfg.logLevel,
                                    options = listOf("DEBUG", "INFO", "WARN", "ERROR").map { it to it },
                                    onSelect = { cfg = cfg.copy(logLevel = it) },
                                    modifier = Modifier.width(140.dp),
                                )
                            }
                            SettingRow(tr("settings.rawlog")) {
                                M3Switch(cfg.rawPacketLog, {
                                    cfg = cfg.copy(rawPacketLog = it)
                                    state.applyConfig(cfg)
                                })
                            }
                            SettingRow(tr("log.debug.actions"), divider = false) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    M3Button(tr("log.debug.open"), small = true, onClick = { showLogDebug = true })
                                    M3Button(tr("log.debug.openFolder"), small = true, onClick = {
                                        openLogFolder().fold(
                                            onSuccess = { message = tr("log.folderOpened") },
                                            onFailure = { message = tr("log.folderOpenFailed") + (it.message ?: "") },
                                        )
                                    })
                                }
                            }
                        }
                    })

                    // ---- 第 3 行：官方工具目录 / 关于 ----
                    SettingsGridRow(colWidth, left = {
                        SettingsCard(tr("settings.section.tools"), Icons.Outlined.Build) {
                            ToolPathRow(tr("settings.mtDll"), cfg.mtApiDllPath, selectDirectory = false) {
                                cfg = cfg.copy(mtApiDllPath = it)
                            }
                            ToolPathRow(tr("settings.digiTools"), cfg.digiToolsPath) {
                                cfg = cfg.copy(digiToolsPath = it)
                            }
                            ToolPathRow(tr("settings.aclasTools"), cfg.aclasToolsPath) {
                                cfg = cfg.copy(aclasToolsPath = it)
                            }
                            ToolPathRow(tr("settings.mtLabelEditor"), cfg.mtScaleManagerPath) {
                                cfg = cfg.copy(mtScaleManagerPath = it)
                            }
                            ToolPathRow(tr("settings.digiFirmware"), cfg.digiFirmwarePath, divider = false) {
                                cfg = cfg.copy(digiFirmwarePath = it)
                            }
                        }
                    }, right = {
                        SettingsCard(tr("settings.section.about"), Icons.Outlined.Info) {
                            Spacer(Modifier.height(8.dp))
                            AboutRow(tr("about.name"), "秤聚 · ScalePlex")
                            AboutRow(tr("about.version"), "v1.0.0 (build 20261130)")
                            AboutRow(tr("about.position"), tr("about.positionValue"))
                            AboutRow(tr("about.brands"), tr("about.brandsValue"))
                            AboutRow(tr("about.copyright"), "© 2026 ScalePlex Team")
                            Spacer(Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                M3Button(tr("about.checkUpdate"), small = true, onClick = {
                                    message = tr("about.latest")
                                })
                                M3Button(tr("about.manual"), small = true, onClick = {
                                    message = tr("about.manualHint")
                                })
                            }
                        }
                    })
                }
            }

            if (message.isNotBlank()) {
                Text(
                    message,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
            }

            // 底部居中：保存配置 / 恢复默认
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                M3Button(tr("settings.save"), tone = BtnTone.Primary, onClick = {
                    apply(cfg)
                    message = tr("settings.saved")
                })
                Spacer(Modifier.width(10.dp))
                M3Button(tr("settings.restoreDefaults"), onClick = {
                    val defaults = ScaleConfig()
                    cfg = defaults
                    apply(defaults)
                    state.configService.applyLocale(defaults.language)
                    state.applyDarkMode(defaults.darkMode)
                    message = tr("settings.defaultsRestored")
                })
            }
        }

        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scroll),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
        )
    }

    if (showLogDebug) {
        LogDebugDialog(state, onDismiss = { showLogDebug = false })
    }
    restoreFile?.let { backup ->
        AlertDialog(
            onDismissRequest = { restoreFile = null },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(tr("settings.restore"), fontSize = 22.sp) },
            text = { Text(tr("settings.restoreConfirm"), fontSize = 14.sp) },
            confirmButton = {
                M3Button(tr("common.yes"), tone = BtnTone.Primary, onClick = {
                    runCatching { state.db.restoreFrom(backup) }
                        .onSuccess { message = tr("settings.restoreDone") }
                        .onFailure { message = it.message ?: "restore failed" }
                    restoreFile = null
                })
            },
            dismissButton = { M3Button(tr("common.no"), tone = BtnTone.Ghost, onClick = { restoreFile = null }) },
        )
    }
}

/**
 * 一行两列卡片：行高取两卡固有高度较大者，两卡等高（对应 CSS grid 的 stretch）。
 * 列宽固定传入，避免 weight 在固有高度测量时把文字挤成 0 宽而算矮。
 */
@Composable
private fun SettingsGridRow(
    colWidth: Dp,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.width(colWidth).fillMaxHeight()) { left() }
        Box(Modifier.width(colWidth).fillMaxHeight()) { right() }
    }
}

/** 设置卡片：标题（带主色图标）+ 分隔线 + 设置行（.card.settings-card）。 */
@Composable
private fun SettingsCard(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    M3Card(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(4.dp))
        Column(content = content)
    }
}

/**
 * 设置行：标签 + 右侧控件，行间 1dp 分隔线（.settings-card .form-row）。
 * `divider = false` 用于卡片最后一行（CSS 里 :last-of-type 不画线）。
 */
@Composable
private fun SettingRow(
    label: String,
    divider: Boolean = true,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            content()
        }
        if (divider) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** 关于行：92dp 标签 + 值，行高 2.1 倍（.about-block b）。 */
@Composable
private fun AboutRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            label,
            fontSize = 13.sp,
            lineHeight = 27.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(92.dp),
        )
        Text(value, fontSize = 13.sp, lineHeight = 27.sp)
    }
}

/** 官方工具目录：标签 + 路径输入框 + 浏览按钮。 */
@Composable
private fun ToolPathRow(
    label: String,
    value: String,
    selectDirectory: Boolean = true,
    divider: Boolean = true,
    onChange: (String) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.width(118.dp),
            )
            Spacer(Modifier.width(12.dp))
            M3TextField(value, onChange, Modifier.weight(1f), tr("settings.pathHint"))
            Spacer(Modifier.width(8.dp))
            M3Button(tr("common.open"), small = true, onClick = {
                val chooser = JFileChooser()
                if (selectDirectory) chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    onChange(chooser.selectedFile.absolutePath)
                }
            })
        }
        if (divider) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
