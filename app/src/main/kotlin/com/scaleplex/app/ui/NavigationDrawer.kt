package com.scaleplex.app.ui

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
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Scale
import androidx.compose.material.icons.outlined.Sell
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr

/** 导航项：顺序与设计稿 aside 中的 8 个 data-view 完全一致。 */
private data class NavItem(val key: String, val icon: ImageVector)

private val NAV_ITEMS = listOf(
    NavItem("tab.overview", Icons.Outlined.Home),
    NavItem("tab.goods", Icons.Outlined.Inventory2),
    NavItem("tab.label", Icons.Outlined.Sell),
    NavItem("tab.devices", Icons.Outlined.Scale),
    NavItem("tab.deploy", Icons.Outlined.Upload),
    NavItem("tab.console", Icons.Outlined.Terminal),
    NavItem("tab.report", Icons.Outlined.BarChart),
    NavItem("tab.settings", Icons.Outlined.Settings),
)

/**
 * 侧边导航（M3 navigation drawer，208dp）：
 * 8 个 48dp 胶囊导航项，选中态为 primary-container；窄屏（<1180dp）收为 80dp 图标导航栏。
 */
@Composable
fun NavigationDrawer(state: AppState, refresh: MutableState<Int>, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val width = if (compact) UiDimens.NavRailWidth else UiDimens.NavDrawerWidth

    Row {
        Column(
            modifier = Modifier
                .width(width)
                .fillMaxHeight()
                .background(colors.surfaceContainerLow)
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            NAV_ITEMS.forEachIndexed { index, item ->
                DrawerItem(
                    label = tr(item.key),
                    icon = item.icon,
                    selected = state.selectedTab == index,
                    compact = compact,
                    onClick = {
                        state.selectedTab = index
                        refresh.value++
                    },
                )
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
    val bg = if (selected) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent
    val fg = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .height(48.dp)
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
