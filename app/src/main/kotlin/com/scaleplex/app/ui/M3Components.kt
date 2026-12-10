package com.scaleplex.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Box as LayoutBox

/*
 * ============================================================================
 * 设计稿（scaleplex-spa-m3.html）中的通用控件在 Compose 中的 1:1 实现：
 *   .btn  / .btn-primary / .btn-success / .btn-warn / .btn-danger / .btn-ghost
 *   .btn-sm、.icon-btn、.chip、.card、.toolbar、.side-list、.field-input、.switch
 * 尺寸与圆角、状态层色值均按 CSS 定义取值。
 * ============================================================================
 */

/** 按钮色调，对应设计稿的按钮类名。 */
enum class BtnTone { Outlined, Primary, Success, Warn, Danger, Ghost }

/**
 * M3 通用按钮：40dp 高、20dp 圆角、左右 20dp 内边距（小号为 32dp / 16dp / 12dp）。
 * 禁用态沿用 M3 的 12% onSurface 容器色。
 */
@Composable
fun M3Button(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: BtnTone = BtnTone.Outlined,
    enabled: Boolean = true,
    small: Boolean = false,
    icon: ImageVector? = null,
) {
    val colors = MaterialTheme.colorScheme
    val semantic = semanticColors
    val container: Color = when (tone) {
        BtnTone.Outlined, BtnTone.Ghost -> Color.Transparent
        BtnTone.Primary -> colors.primary
        BtnTone.Success -> semantic.success
        BtnTone.Warn -> semantic.warnContainer
        BtnTone.Danger -> colors.error
    }
    val content: Color = when (tone) {
        BtnTone.Outlined -> colors.onSurface
        BtnTone.Ghost -> colors.primary
        BtnTone.Primary -> colors.onPrimary
        BtnTone.Success -> semantic.onSuccess
        BtnTone.Warn -> semantic.onWarnContainer
        BtnTone.Danger -> colors.onError
    }
    val border = if (tone == BtnTone.Outlined) {
        BorderStroke(1.dp, colors.outline)
    } else {
        null
    }
    Button(
        onClick = onClick,
        modifier = modifier.height(if (small) UiDimens.SmallButtonHeight else UiDimens.ButtonHeight),
        enabled = enabled,
        shape = RoundedCornerShape(if (small) 16.dp else 20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = colors.onSurface.copy(alpha = 0.12f),
            disabledContentColor = colors.onSurface.copy(alpha = 0.38f),
        ),
        border = border,
        elevation = null,
        contentPadding = PaddingValues(horizontal = if (small) 12.dp else 20.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(if (small) 16.dp else 18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text,
            fontSize = if (small) 13.sp else 14.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.1.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 卡片：12dp 圆角、1dp outline-variant 描边、16dp 内边距（.card）。 */
@Composable
fun M3Card(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(16.dp),
    color: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    outlined: Boolean = true,
    /** 内容超高时允许纵向滚动（窄窗口/小屏下避免底部按钮被裁掉）。 */
    scrollable: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = color,
        border = if (outlined) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
    ) {
        Column(
            modifier = Modifier.padding(padding)
                .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            content = content,
        )
    }
}

/** 视图工具条：40dp 高按钮行，底部 16dp 间距（.toolbar）。 */
@Composable
fun M3Toolbar(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** 工具条弹性占位（.spacer）。 */
@Composable
fun RowScope.ToolbarSpacer() {
    Spacer(Modifier.weight(1f))
}

/** 小标题：12sp / 500 / 0.5sp 字距 / onSurfaceVariant（h4）。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 状态胶囊色调。 */
enum class ChipTone { Success, Warn, Danger, Neutral }

/** 状态胶囊：26dp 高、8dp 圆角、前置 6dp 圆点（.chip）。 */
@Composable
fun StatusChip(text: String, tone: ChipTone, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val semantic = semanticColors
    val bg: Color = when (tone) {
        ChipTone.Success -> semantic.successContainer
        ChipTone.Warn -> semantic.warnContainer
        ChipTone.Danger -> colors.errorContainer
        ChipTone.Neutral -> colors.surfaceContainerHigh
    }
    val fg: Color = when (tone) {
        ChipTone.Success -> semantic.onSuccessContainer
        ChipTone.Warn -> semantic.onWarnContainer
        ChipTone.Danger -> colors.onErrorContainer
        ChipTone.Neutral -> colors.onSurfaceVariant
    }
    Surface(modifier = modifier, shape = RoundedCornerShape(8.dp), color = bg) {
        Row(
            modifier = Modifier.height(26.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(6.dp).background(fg, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp, maxLines = 1)
        }
    }
}

/** 空状态提示（.empty-hint）。 */
@Composable
fun EmptyHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.padding(vertical = 20.dp),
        fontSize = 13.sp,
        letterSpacing = 0.2.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** M3 开关：52×32 轨道（Compose M3 Switch 默认尺寸即 52×32）。 */
@Composable
fun M3Switch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        colors = SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
            checkedTrackColor = MaterialTheme.colorScheme.primary,
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            uncheckedBorderColor = MaterialTheme.colorScheme.outline,
        ),
    )
}

/** 开关行：左标签 + 右开关（.form-row + .switch）。 */
@Composable
fun M3SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        M3Switch(checked, onCheckedChange)
    }
}

/**
 * 下拉选择：40dp 高、4dp 圆角、1dp outline 描边的朴素质感（对应设计稿 select）。
 * 点击后弹出 M3 DropdownMenu。
 */
@Composable
fun M3Select(
    value: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    LayoutBox(modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = Color.Transparent,
            border = BorderStroke(1.dp, if (expanded) colors.primary else colors.outline),
            modifier = Modifier.fillMaxWidth().height(40.dp)
                .then(if (enabled) Modifier.clickable { expanded = true } else Modifier),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    value.ifBlank { placeholder },
                    fontSize = 13.sp,
                    letterSpacing = 0.2.sp,
                    color = if (value.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text("▾", fontSize = 10.sp, color = colors.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (key, label) ->
                DropdownMenuItem(
                    text = { Text(label, fontSize = 13.sp) },
                    onClick = { expanded = false; onSelect(key) },
                )
            }
        }
    }
}

/** 文本输入：40dp 高、4dp 圆角、1dp outline 描边的单行输入框。 */
@Composable
fun M3TextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, colors.outline),
        modifier = modifier.height(40.dp),
    ) {
        LayoutBox(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                textStyle = TextStyle(fontSize = 13.5.sp, color = colors.onSurface, letterSpacing = 0.2.sp),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 图标按钮：40dp 圆形状态层（.icon-btn）。 */
@Composable
fun M3IconButton(icon: ImageVector, contentDescription: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    androidx.compose.material3.IconButton(onClick = onClick, modifier = modifier.size(40.dp)) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * 进度条：百分比**画在条中间**，满进度转绿（原厂 `UDPFlashCHS` 样式）。
 *
 * 不能直接用 `Text` + `ContentAlignment.Center`：Compose 按「行盒」居中，中文字体的行盒
 * 比 20dp 的条还高，负偏移会被夹到 0，数字就贴到条底边（2026-12-07 截图实测：条 y27~42、
 * 字只占 y36~42）。这里用 [Canvas] + `TextMeasurer` 自己算基线：数字没有下伸部，
 * 让基线落在中心线下方 **0.35em**（约半个字高），与字体行高无关。
 */
@Composable
fun M3ProgressBar(progress: Float, modifier: Modifier = Modifier) {
    val p = progress.coerceIn(0f, 1f)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val fontSize = 10.sp
    val label = "${(p * 100).toInt()}%"
    val style = TextStyle(
        fontSize = fontSize,
        fontWeight = FontWeight.Medium,
        color = if (p >= 0.5f) Color.White else colors.onSurfaceVariant,
    )
    val measurer = rememberTextMeasurer()
    val layout = measurer.measure(label, style)

    Box(
        modifier
            .height(20.dp)
            .clip(shape)
            .background(colors.primary.copy(alpha = 0.12f))
            .border(1.dp, colors.outlineVariant, shape),
    ) {
        // 已刷部分：从左侧生长
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                .fillMaxWidth(p)
                .background(if (p >= 1f) semanticColors.success else colors.primary),
        )
        Canvas(Modifier.matchParentSize()) {
            val fontPx = fontSize.toPx()
            val x = (size.width - layout.size.width) / 2f
            val baseline = size.height / 2f + fontPx * 0.35f
            drawText(layout, topLeft = Offset(x, baseline - layout.firstBaseline))
        }
    }
}
