package com.scaleplex.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Scale
import androidx.compose.material.icons.outlined.Sell
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.Tabs
import com.scaleplex.core.i18n.tr

/** 导航项：顺序必须与 [Tabs] 里的索引常量一一对应。 */
private data class NavItem(val tab: Int, val key: String, val icon: ImageVector)

private val NAV_ITEMS = listOf(
    NavItem(Tabs.OVERVIEW, "tab.overview", Icons.Outlined.Home),
    NavItem(Tabs.GOODS, "tab.goods", Icons.Outlined.Inventory2),
    NavItem(Tabs.LABEL, "tab.label", Icons.Outlined.Sell),
    NavItem(Tabs.DEVICES, "tab.devices", Icons.Outlined.Scale),
    NavItem(Tabs.TRADE, "tab.trade", Icons.AutoMirrored.Outlined.ReceiptLong),
    NavItem(Tabs.DEPLOY, "tab.deploy", Icons.Outlined.Upload),
    NavItem(Tabs.CONSOLE, "tab.console", Icons.Outlined.Terminal),
    NavItem(Tabs.REPORT, "tab.report", Icons.Outlined.BarChart),
    NavItem(Tabs.FIRMWARE, "tab.firmware", Icons.Outlined.SystemUpdateAlt),
    NavItem(Tabs.CAPTURE, "tab.capture", Icons.Outlined.BugReport),
    NavItem(Tabs.OPS, "tab.ops", Icons.Outlined.History),
    NavItem(Tabs.SETTINGS, "tab.settings", Icons.Outlined.Settings),
)

/**
 * 侧边导航（M3 navigation drawer，208dp）：
 * 10 个 48dp 胶囊导航项，选中态为 primary-container。
 *
 * 两种收起方式（宽度都动画过渡到 [UiDimens.NavRailWidth]，只留图标）：
 *  - 窗口低于 [UiDimens.CompactBreakpoint] 时自动收起（`compact`）；
 *  - 用户点底部「收起导航」手动收起（`collapsed`，随配置持久化）。
 * 收起态下每项带悬停气泡，避免只剩图标认不出页面。
 */
@Composable
fun NavigationDrawer(
    state: AppState,
    refresh: MutableState<Int>,
    compact: Boolean,
    collapsed: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val rail = compact || collapsed
    val width by animateDpAsState(
        targetValue = if (rail) UiDimens.NavRailWidth else UiDimens.NavDrawerWidth,
        animationSpec = tween(180),
        label = "navWidth",
    )

    Row {
        Column(
            modifier = Modifier
                .width(width)
                .fillMaxHeight()
                .background(colors.surfaceContainerLow)
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            NAV_ITEMS.forEach { item ->
                DrawerItem(
                    label = tr(item.key),
                    icon = item.icon,
                    selected = state.selectedTab == item.tab,
                    compact = rail,
                    onClick = {
                        state.selectedTab = item.tab
                        refresh.value++
                    },
                )
            }
            Spacer(Modifier.weight(1f))
            // 窄屏下已由窗口宽度强制收起，不再给手动开关（避免点了没反应）
            if (!compact) {
                CollapseToggle(collapsed = rail, onClick = state::toggleNavCollapsed)
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(colors.outlineVariant))
    }
}

@Composable
private fun DrawerItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bg = if (selected) colors.primaryContainer else Color.Transparent
    val fg = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant

    val item: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .height(UiDimens.NavItemHeight)
                .background(bg, RoundedCornerShape(24.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = if (compact) 0.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (compact) Arrangement.Center else Arrangement.Start,
        ) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(22.dp))
            }
            if (!compact) {
                Spacer(Modifier.width(12.dp))
                Text(
                    label,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.1.sp,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    if (compact) {
        RailTooltip(label) { item() }
    } else {
        item()
    }
}

/** 收起态悬停气泡：图标栏里只有图标，靠它补上页面名。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RailTooltip(label: String, content: @Composable () -> Unit) {
    TooltipArea(
        tooltip = {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
                shadowElevation = 4.dp,
            ) {
                Text(
                    label,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    maxLines = 1,
                )
            }
        },
        delayMillis = 400,
        content = content,
    )
}

/** 抽屉底部折叠开关：与导航项同高，收起后只剩居中的箭头。 */
@Composable
private fun CollapseToggle(collapsed: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = if (collapsed) tr("nav.expand") else tr("nav.collapse")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(UiDimens.NavItemHeight)
            .background(Color.Transparent, RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = if (collapsed) 0.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (collapsed) Arrangement.Center else Arrangement.Start,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            Icon(
                if (collapsed) Icons.Outlined.ChevronRight else Icons.Outlined.ChevronLeft,
                contentDescription = label,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        if (!collapsed) {
            Spacer(Modifier.width(12.dp))
            Text(
                label,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.1.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
