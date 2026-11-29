package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.core.i18n.tr
import java.io.File

/**
 * 关于面板（M3 卡片）：品牌标识 + 版本 + 关键信息表 + 版权。
 * 与设计稿「关于」卡片一致：左侧信息项为标签色，右侧为正文色。
 */
@Composable
fun AboutPanel() {
    val colors = MaterialTheme.colorScheme

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column(
                modifier = Modifier.width(560.dp).padding(horizontal = 32.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("SP", color = colors.onPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(16.dp))
                Text("ScalePlex", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${tr("about.version")} 0.1.0",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
                HorizontalDivider(color = colors.outlineVariant)
                Spacer(Modifier.height(16.dp))

                InfoRow(tr("about.position"), tr("about.positionValue"))
                InfoRow(tr("about.brands"), tr("about.brandsValue"))
                InfoRow(tr("about.dataDir").trimEnd('：', ':', ' '), dataDirectory(), monospace = true)

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = colors.outlineVariant)
                Spacer(Modifier.height(14.dp))
                Text(
                    tr("about.copyright"),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

/** 信息行：左标签固定宽度，右值可换行。 */
@Composable
private fun InfoRow(label: String, value: String, monospace: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = colors.onSurfaceVariant,
            modifier = Modifier.width(88.dp),
        )
        Text(
            value,
            fontSize = 12.sp,
            color = colors.onSurface,
            fontFamily = if (monospace) androidx.compose.ui.text.font.FontFamily.Monospace else null,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 当前数据目录（与 logback/数据库一致；便携版为安装目录 data/，否则 ~/.scaleplex）。 */
fun dataDirectory(): String =
    System.getProperty("scaleplex.data.dir")?.takeIf { it.isNotBlank() }
        ?: (System.getProperty("user.home") + File.separator + ".scaleplex")
