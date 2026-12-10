package com.scaleplex.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr

/**
 * 顶部应用栏（设计稿 header.app-bar，64dp）：
 *   [SP] 秤聚 · ScalePlex / 统一条码标签秤管理平台     搜索框 · 主题 · 连接 · 下发任务
 * 全局搜索在商品档案页内即时过滤，回车跳转到商品档案。
 */
@Composable
fun AppTopBar(
    state: AppState,
    refresh: MutableState<Int>,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf(state.globalKeyword) }

    Surface(modifier = modifier, color = colors.surfaceContainerLow) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(UiDimens.TopBarHeight)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // ---- 品牌标识 ----
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "SP",
                        color = colors.onPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        tr("app.title"),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.15.sp,
                        color = colors.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        tr("app.subtitle"),
                        fontSize = 12.sp,
                        letterSpacing = 0.4.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.weight(1f))

                // ---- 右侧操作区 ----
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                ) {
                    GlobalSearchField(
                        value = query,
                        onValueChange = {
                            query = it
                            state.onGlobalSearch(it)
                        },
                        onSubmit = { text ->
                            query = text
                            state.submitGlobalSearch(text)
                            refresh.value++
                        },
                        modifier = Modifier.width(if (compact) 180.dp else 280.dp),
                    )
                    M3IconButton(
                        icon = if (state.darkMode) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                        contentDescription = tr("settings.darkMode"),
                        onClick = { state.applyDarkMode(!state.darkMode) },
                    )
                    M3Button(
                        text = tr("device.connect"),
                        tone = BtnTone.Success,
                        onClick = {
                            state.refreshDeviceStatus()
                            refresh.value++
                        },
                    )
                    M3Button(
                        text = tr("tab.deploy"),
                        tone = BtnTone.Primary,
                        onClick = {
                            state.selectedTab = com.scaleplex.app.Tabs.DEPLOY
                            refresh.value++
                        },
                    )
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}

/**
 * 全局搜索框：280×48 胶囊、surfaceContainerHigh 底色、前置 20dp 搜索图标（设计稿 .search）。
 */
@Composable
private fun GlobalSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.height(48.dp), shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(
            modifier = Modifier.fillMaxSize().padding(start = 14.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Outlined.Search,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        tr("search.placeholder"),
                        fontSize = 14.sp,
                        letterSpacing = 0.25.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 14.sp, color = colors.onSurface, letterSpacing = 0.25.sp),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                                onSubmit(value)
                                true
                            } else {
                                false
                            }
                        },
                )
            }
        }
    }
}
