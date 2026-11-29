package com.scaleplex.app.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * ============================================================================
 * Material Design 3 主题令牌
 *
 * 色板由品牌源色 #167799 按 M3 色调算法派生（primary 40 / container 90 一脉），
 * 与设计稿 scaleplex-spa-m3.html 的 CSS 变量一一对应：
 *   --m3-primary ↔ primary       --m3-surface-lowest  ↔ surfaceContainerLowest
 *   --m3-surface-c-low ↔ surfaceContainerLow … 五级容器色随层级递进
 * 浅色方案以 :root 为基准，深色方案以 body.dark 为基准。
 * ============================================================================
 */

private val LightColors = lightColorScheme(
    // Primary
    primary = Color(0xFF00687A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA9EDFF),
    onPrimaryContainer = Color(0xFF001F26),
    inversePrimary = Color(0xFF86D2E5),
    // Secondary
    secondary = Color(0xFF4B6268),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCEE7EE),
    onSecondaryContainer = Color(0xFF062930),
    // Tertiary
    tertiary = Color(0xFF4C6355),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCEE9D6),
    onTertiaryContainer = Color(0xFF092016),
    // Error
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    // Surface
    background = Color(0xFFF6FAFB),
    onBackground = Color(0xFF171C1E),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF171C1E),
    surfaceVariant = Color(0xFFDBE4E7),
    onSurfaceVariant = Color(0xFF3F484B),
    surfaceTint = Color(0xFF00687A),
    inverseSurface = Color(0xFF2C3133),
    inverseOnSurface = Color(0xFFEDF1F3),
    outline = Color(0xFF6F797C),
    outlineVariant = Color(0xFFBEC8CB),
    scrim = Color(0xFF000000),
    // Surface containers（层级越高越"抬升"）
    surfaceBright = Color(0xFFF6FAFB),
    surfaceDim = Color(0xFFD6DCDE),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEFF4F6),
    surfaceContainer = Color(0xFFE9EFF1),
    surfaceContainerHigh = Color(0xFFE3E9EB),
    surfaceContainerHighest = Color(0xFFDDE4E6),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF86D2E5),
    onPrimary = Color(0xFF003640),
    primaryContainer = Color(0xFF004E5C),
    onPrimaryContainer = Color(0xFFA9EDFF),
    inversePrimary = Color(0xFF00687A),
    secondary = Color(0xFFB2CBD2),
    onSecondary = Color(0xFF1D3439),
    secondaryContainer = Color(0xFF334A50),
    onSecondaryContainer = Color(0xFFCEE7EE),
    tertiary = Color(0xFFB2CDB8),
    onTertiary = Color(0xFF1E3527),
    tertiaryContainer = Color(0xFF354C3D),
    onTertiaryContainer = Color(0xFFCEE9D6),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1416),
    onBackground = Color(0xFFDDE4E6),
    surface = Color(0xFF161D1F),
    onSurface = Color(0xFFDDE4E6),
    surfaceVariant = Color(0xFF3F484B),
    onSurfaceVariant = Color(0xFFBFC8CB),
    surfaceTint = Color(0xFF86D2E5),
    inverseSurface = Color(0xFFDDE4E6),
    inverseOnSurface = Color(0xFF2C3133),
    outline = Color(0xFF899396),
    outlineVariant = Color(0xFF3F484B),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF343B3D),
    surfaceDim = Color(0xFF0E1416),
    surfaceContainerLowest = Color(0xFF090F11),
    surfaceContainerLow = Color(0xFF161D1F),
    surfaceContainer = Color(0xFF1A2123),
    surfaceContainerHigh = Color(0xFF252C2E),
    surfaceContainerHighest = Color(0xFF2F3638),
)

/**
 * 界面尺寸常量：与设计稿一致（顶栏 64dp、导航抽屉 208dp、窄屏导航栏 80dp）。
 * 统一在此声明，避免各面板散落魔法数字。
 */
object UiDimens {
    /** 宽屏左侧导航抽屉宽度。 */
    val NavDrawerWidth = 208.dp

    /** 窄屏左侧导航栏（仅图标）宽度（设计稿 @media 900px 下 aside 为 76px）。 */
    val NavRailWidth = 76.dp

    /** 顶栏高度（M3 small top app bar）。 */
    val TopBarHeight = 64.dp

    /** 底部状态栏高度（设计稿 footer 为 40dp）。 */
    val StatusBarHeight = 40.dp

    /** 窄屏阈值：低于此值收起抽屉文字（对应设计稿 @media 900px）。 */
    val CompactBreakpoint = 900.dp

    /** 预览/属性列收窄阈值（对应设计稿 @media 1180px）。 */
    val NarrowBreakpoint = 1180.dp

    /** 内容区外缘留白（设计稿 .view 为 20/20/24）。 */
    val PanelPadding = 20.dp

    /** 控件间距。 */
    val ControlGap = 8.dp

    /** 卡片/面板之间的间距。 */
    val CardGap = 16.dp

    /** 导航项高度（M3 navigation drawer item）。 */
    val NavItemHeight = 48.dp

    /** 三栏布局：左侧分类/分组栏宽度。 */
    val SideColumnWidth = 196.dp

    /** 三栏布局：右侧预览/属性栏宽度。 */
    val PreviewColumnWidth = 280.dp

    /** 下发任务：右侧日志栏宽度。 */
    val LogColumnWidth = 340.dp

    /** 工具按钮高度（设计稿 .btn 为 40dp）。 */
    val ButtonHeight = 40.dp

    /** 小号文字按钮高度（表格内 .btn-sm）。 */
    val SmallButtonHeight = 32.dp

    /** 数据表表头高度。 */
    val TableHeaderHeight = 48.dp

    /** 数据表行高。 */
    val TableRowHeight = 52.dp
}

/** 状态与语义色：集中管理，避免界面层硬编码颜色（M3 success / warn 为按同色板扩展）。 */
object UiColors {
    val Online = Color(0xFF2E9E5B)
    val Connecting = Color(0xFFE0A426)
    val Offline = Color(0xFFD64545)
    val Unknown = Color(0xFF8E9AA0)
    val Success = Color(0xFF2C6B45)
    val Warn = Color(0xFF785900)
    val Error = Color(0xFFBA1A1A)
}

/**
 * 语义色（success / warn）：M3 色板没有这两组角色，按设计稿 --m3-success / --m3-warn
 * 的同源扩展定义，浅色与深色各一套，通过 [LocalSemanticColors] 下发。
 */
data class SemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warn: Color,
    val onWarn: Color,
    val warnContainer: Color,
    val onWarnContainer: Color,
)

private val LightSemanticColors = SemanticColors(
    success = Color(0xFF2C6B45),
    onSuccess = Color(0xFFFFFFFF),
    successContainer = Color(0xFFBFEBCF),
    onSuccessContainer = Color(0xFF08341C),
    warn = Color(0xFF785900),
    onWarn = Color(0xFFFFFFFF),
    warnContainer = Color(0xFFFFE0A3),
    onWarnContainer = Color(0xFF4A3600),
)

private val DarkSemanticColors = SemanticColors(
    success = Color(0xFF8FD8AE),
    onSuccess = Color(0xFF00391C),
    successContainer = Color(0xFF1C4B2F),
    onSuccessContainer = Color(0xFFA6E7BA),
    warn = Color(0xFFF3C24C),
    onWarn = Color(0xFF3A2A00),
    warnContainer = Color(0xFF4E3B00),
    onWarnContainer = Color(0xFFFFDF9E),
)

val LocalSemanticColors = androidx.compose.runtime.staticCompositionLocalOf { LightSemanticColors }

/** 当前主题下的语义色（success / warn 及容器色）。 */
val semanticColors: SemanticColors
    @Composable get() = LocalSemanticColors.current

/**
 * 应用主题：M3 色板 + 圆角形状（4 / 8 / 12 / 16 / 28）。
 * 深色模式由调用方传入（系统主题或用户配置）。
 */
@Composable
fun Theme(dark: Boolean = androidx.compose.foundation.isSystemInDarkTheme(), content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(
        LocalSemanticColors provides if (dark) DarkSemanticColors else LightSemanticColors,
    ) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(4.dp),
                small = RoundedCornerShape(8.dp),
                medium = RoundedCornerShape(12.dp),
                large = RoundedCornerShape(16.dp),
                extraLarge = RoundedCornerShape(28.dp),
            ),
            content = content,
        )
    }
}

/** 内容区可用宽度（根布局下发，供各视图做响应式断点）。 */
val LocalContentWidth = androidx.compose.runtime.compositionLocalOf { 1440.dp }

/** 是否处于设计稿 1180px 以下的窄布局（预览列收窄、统计卡两列）。 */
@Composable
fun narrowLayout(): Boolean = LocalContentWidth.current < UiDimens.NarrowBreakpoint

/** 三栏布局中预览/属性列宽度（设计稿 @media 1180px 下为 240）。 */
@Composable
fun previewColumnWidth(): Dp = if (narrowLayout()) 240.dp else UiDimens.PreviewColumnWidth

/** 下发任务日志列宽度（设计稿 @media 1180px 下为 300）。 */
@Composable
fun logColumnWidth(): Dp = if (narrowLayout()) 300.dp else UiDimens.LogColumnWidth
