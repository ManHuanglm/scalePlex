package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.DeployTaskStatus
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.DeviceStatus

/**
 * 底部状态栏（设计稿 footer，40dp）：
 *   已连接 X / Y 台设备 · 待下发队列 · 最后同步 · 告警 · 主题。
 */
@Composable
fun StatusBar(state: AppState) {
    val colors = MaterialTheme.colorScheme
    val semantic = semanticColors
    val devices = state.deviceRuntimes.values
    val online = devices.count { it.status == DeviceStatus.ONLINE }
    val offline = devices.count { it.status == DeviceStatus.OFFLINE }
    val queue = state.deployTasks.count { it.status == DeployTaskStatus.Running }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(UiDimens.StatusBarHeight)
            .background(colors.surfaceContainerLow),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant))
        Row(
            modifier = Modifier.fillMaxWidth().height(UiDimens.StatusBarHeight).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FooterText(
                buildAnnotatedString {
                    append(tr("footer.connected") + " ")
                    withStyle(SpanStyle(color = semantic.success, fontWeight = FontWeight.SemiBold)) {
                        append(online.toString())
                    }
                    append(" / ${devices.size} " + tr("footer.devices"))
                },
            )
            FooterGap()
            FooterText(
                buildAnnotatedString {
                    append(tr("footer.queue") + "：")
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(queue.toString()) }
                },
            )
            FooterGap()
            FooterText(
                buildAnnotatedString {
                    append(tr("footer.lastSync") + "：")
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(state.lastSyncText) }
                },
            )
            FooterGap()
            FooterText(
                buildAnnotatedString {
                    append(tr("footer.alerts") + "：")
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = if (offline > 0) semantic.warn else Color.Unspecified)) {
                        append(offline.toString())
                    }
                    append(" " + tr("common.count"))
                },
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (state.darkMode) tr("footer.darkTheme") else tr("footer.lightTheme"),
                fontSize = 12.sp,
                letterSpacing = 0.4.sp,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FooterText(text: androidx.compose.ui.text.AnnotatedString, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, fontSize = 12.sp, letterSpacing = 0.4.sp, color = color)
}

@Composable
private fun FooterGap() {
    Spacer(Modifier.width(24.dp))
}
