package com.scaleplex.app.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.scaleplex.app.AppState

/**
 * 根布局（与设计稿 1:1）：
 *   ┌──────────────────────────────────────────────┐
 *   │ 顶栏 64dp：SP · 秤聚 ScalePlex · 搜索/主题/连接/下发 │
 *   ├──────────┬───────────────────────────────────┤
 *   │ 导航 208 │ 内容区（9 个视图）20/20/24 留白       │
 *   ├──────────┴───────────────────────────────────┤
 *   │ 状态栏 40dp                                    │
 *   └──────────────────────────────────────────────┘
 * 窗口宽度低于 [UiDimens.CompactBreakpoint] 时抽屉自动收为 76dp 图标栏（设计稿 @media 900px）；
 * 也可由用户点抽屉底部按钮手动收起（状态持久化在 [com.scaleplex.core.model.ScaleConfig.navCollapsed]）。
 * 窗口宽度通过 [LocalContentWidth] 下发，供各视图套用设计稿的 1180px 断点。
 */
@Composable
fun ScalePlexApp(state: AppState) {
    val refresh = remember { mutableStateOf(0) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val compact = maxWidth < UiDimens.CompactBreakpoint

        CompositionLocalProvider(LocalContentWidth provides maxWidth) {
            Column(modifier = Modifier.fillMaxSize()) {
                AppTopBar(state = state, refresh = refresh, compact = compact)

                Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    NavigationDrawer(state, refresh, compact, state.navCollapsed)
                    ContentTabs(state, refresh, Modifier.weight(1f))
                }

                StatusBar(state)
            }
        }
    }
}
