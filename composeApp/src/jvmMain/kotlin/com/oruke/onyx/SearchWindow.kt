package com.oruke.onyx

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.app.component.SearchPanelState
import com.oruke.onyx.app.platform.BindWindowsTaskbarIdentity
import com.oruke.onyx.app.platform.ObservePersistableWindowState
import com.oruke.onyx.app.platform.SyncHiddenWindowState
import com.oruke.onyx.app.platform.activateFromUserRequest
import com.oruke.onyx.core.model.AppLocale
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.ui.OnyxTooltipHost
import com.oruke.onyx.ui.SearchPanel
import com.oruke.onyx.ui.SearchPanelActions
import com.oruke.onyx.ui.SearchPanelPresentation
import com.oruke.onyx.ui.TitleBarBrandTitle
import com.oruke.onyx.ui.isSearchFocusInputShortcut
import com.oruke.onyx.ui.theme.OnyxDecoratedWindowTheme
import com.oruke.onyx.ui.theme.OnyxLocaleEnvironment
import com.oruke.onyx.ui.theme.OnyxWindowTheme
import com.oruke.onyx.ui.theme.rememberOnyxWindowIconPainter
import java.awt.Dimension
import kotlinx.coroutines.flow.StateFlow
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.label_search_title
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.window.DecoratedWindow
import org.jetbrains.jewel.window.TitleBar

/** 完整搜索窗口的最小逻辑宽度。 */
private const val SEARCH_WINDOW_MIN_WIDTH = 640

/** 完整搜索窗口的最小逻辑高度，为结果区保留可用空间。 */
private const val SEARCH_WINDOW_MIN_HEIGHT = 420

/** 外观设置百分比换算的基数。 */
private const val SEARCH_WINDOW_SCALE_BASE = 100.0

/**
 * 为所属文件窗口展示独立的非模态完整搜索，显示状态不拥有搜索任务的生命周期。
 *
 * @param state 完整搜索会话的最新状态。
 * @param presentation 当前搜索历史与位置显示能力。
 * @param actions 发送到所属根组件的搜索动作。
 * @param settings 当前应用外观设置。
 * @param resourceLocale 已切换完成的应用级资源语言信号。
 * @param onWindowSizeChanged 窗口尺寸或最大化状态变化回调。
 * @return 无返回值。
 */
@Composable
internal fun SearchWindow(
    state: SearchPanelState,
    presentation: SearchPanelPresentation,
    actions: SearchPanelActions,
    settings: OnyxSettings,
    resourceLocale: StateFlow<AppLocale>,
    onWindowSizeChanged: ((width: Int, height: Int, maximized: Boolean?) -> Unit)? = null,
) {
    // 外层保留 listState 与 windowState，关闭搜索窗口时彻底卸载原生 DecoratedWindow，
    // 释放 Skiko Direct3D12 渲染上下文与整棵 SearchPanel 树，同时重新打开后仍可还原滚动位置。
    val windowState = rememberWindowState(
        placement = if (settings.searchWindowMaximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        width = settings.searchWindowWidth.dp,
        height = settings.searchWindowHeight.dp,
    )
    SyncHiddenWindowState(
        windowState = windowState,
        visible = state.visible,
        width = settings.searchWindowWidth,
        height = settings.searchWindowHeight,
        maximized = settings.searchWindowMaximized,
    )
    if (onWindowSizeChanged != null) {
        ObservePersistableWindowState(
            windowState = windowState,
            windowKind = RootWindowKind.SEARCH,
            currentWidth = settings.searchWindowWidth,
            currentHeight = settings.searchWindowHeight,
            currentMaximized = settings.searchWindowMaximized,
            enabled = state.visible,
            onWindowSizeChanged = { _, width, height, maximized ->
                onWindowSizeChanged(width, height, maximized)
            },
        )
    }
    val listState = rememberLazyListState()
    var focusRequestNonce by remember { mutableStateOf(0L) }
    if (!state.visible) return
    OnyxDecoratedWindowTheme(settings) {
        OnyxLocaleEnvironment(resourceLocale) {
            DecoratedWindow(
                onCloseRequest = actions.onClose,
                visible = true,
                title = stringResource(Res.string.label_search_title),
                icon = rememberOnyxWindowIconPainter(),
                state = windowState,
                onPreviewKeyEvent = { event ->
                    when {
                        event.type == KeyEventType.KeyDown && event.key == Key.Escape -> {
                            actions.onClose()
                            true
                        }

                        isSearchFocusInputShortcut(event) -> {
                            focusRequestNonce += 1L
                            true
                        }

                        else -> false
                    }
                },
            ) {
                BindWindowsTaskbarIdentity(window)
                SideEffect {
                    window.name = "onyx-search"
                    val scale = settings.uiScale / SEARCH_WINDOW_SCALE_BASE
                    window.minimumSize = Dimension(
                        (SEARCH_WINDOW_MIN_WIDTH * scale).toInt(),
                        (SEARCH_WINDOW_MIN_HEIGHT * scale).toInt(),
                    )
                }
                LaunchedEffect(state.activationRequest, state.visible) {
                    if (!state.visible) return@LaunchedEffect
                    window.activateFromUserRequest(windowState)
                }
                TitleBar { _ ->
                    TitleBarBrandTitle(
                        title = stringResource(Res.string.label_search_title),
                        startPadding = 12.dp,
                    )
                }
                OnyxWindowTheme(settings) {
                    OnyxTooltipHost {
                        SearchPanel(
                            state = state,
                            presentation = presentation,
                            actions = actions,
                            listState = listState,
                            focusRequestNonce = focusRequestNonce,
                        )
                    }
                }
            }
        }
    }
}
