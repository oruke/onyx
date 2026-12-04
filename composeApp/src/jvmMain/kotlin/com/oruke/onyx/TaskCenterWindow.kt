package com.oruke.onyx

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.app.component.TaskCenterComponent
import com.oruke.onyx.app.component.TaskCenterIntent
import com.oruke.onyx.app.component.TaskCenterState
import com.oruke.onyx.app.component.shouldAutoCloseTaskCenter
import com.oruke.onyx.app.platform.BindWindowsTaskbarIdentity
import com.oruke.onyx.app.platform.ObservePersistableWindowState
import com.oruke.onyx.app.platform.SyncHiddenWindowState
import com.oruke.onyx.app.platform.activateFromUserRequest
import com.oruke.onyx.app.platform.revealFromBackgroundTask
import com.oruke.onyx.core.model.AppLocale
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.ui.OnyxTooltipHost
import com.oruke.onyx.ui.TaskCenterContent
import com.oruke.onyx.ui.TitleBarBrandTitle
import com.oruke.onyx.ui.theme.OnyxDecoratedWindowTheme
import com.oruke.onyx.ui.theme.OnyxLocaleEnvironment
import com.oruke.onyx.ui.theme.OnyxWindowTheme
import com.oruke.onyx.ui.theme.rememberOnyxWindowIconPainter
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.lang.ref.WeakReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.label_task_center
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.window.DecoratedWindow
import org.jetbrains.jewel.window.TitleBar

/** 任务窗口的最小逻辑宽度，保证分类与任务动作可操作。 */
private const val TASK_WINDOW_MIN_WIDTH = 560

/** 任务窗口的最小逻辑高度，为工具栏之外保留任务列表空间。 */
private const val TASK_WINDOW_MIN_HEIGHT = 360

/** UI 缩放设置的百分比基数。 */
private const val UI_SCALE_BASE = 100.0

/** 自动弹出的任务窗口在全部任务成功完成后停留展示的默认毫秒数（早于 5 秒任务自动归档）。 */
internal const val TASK_WINDOW_AUTO_CLOSE_DELAY_MILLIS = 2_400L

/**
 * 在应用级创建唯一的非模态任务窗口，窗口隐藏不影响任务编排器的生命周期。
 *
 * @param taskCenter 所有文件窗口共享的任务中心组件。
 * @param settings 应用外观设置流，窗口显示时实时响应外观变化。
 * @param resourceLocale 已切换完成的应用级资源语言信号。
 * @param onWindowSizeChanged 窗口尺寸或最大化状态变化回调。
 * @param autoCloseDelayMillis 自动打开的任务窗口在全部成功完成后的停留毫秒数。
 * @return 无返回值。
 */
/**
 * 非快照容器：跟踪任务窗口可见性切换、已处理激活序号与自动弹出前焦点窗口，
 * 避免组合期直接写 MutableState 触发多余重组，并使用弱引用防止钉死已卸载的宿主窗口。
 */
private class TaskCenterWindowFocusTracker(
    /** 上一次组合时窗口是否可见。 */
    var wasVisible: Boolean = false,
    /** 最近一次已捕获的自动弹出请求序号。 */
    var lastCapturedAutoRevealRequest: Long = 0L,
    /** 已消费的手动激活请求序号，跨窗口卸载/重建保持去重，防止自动弹出误抢焦点。 */
    var handledActivationRequest: Long = 0L,
    /** 已消费的自动弹出请求序号。 */
    var handledAutoRevealRequest: Long = 0L,
    /** 自动弹出前的焦点窗口弱引用；隐藏后立即清零以避免滞留已销毁的 ComposeWindow。 */
    var previousFocusedWindow: WeakReference<Window>? = null,
)

@Composable
internal fun TaskCenterWindow(
    taskCenter: TaskCenterComponent,
    settings: StateFlow<OnyxSettings>,
    resourceLocale: StateFlow<AppLocale>,
    onWindowSizeChanged: ((width: Int, height: Int, maximized: Boolean?) -> Unit)? = null,
    autoCloseDelayMillis: Long = TASK_WINDOW_AUTO_CLOSE_DELAY_MILLIS,
) {
    val state by taskCenter.state.collectAsState()
    val autoRevealRequest by taskCenter.autoRevealRequest.collectAsState()
    val preferences by settings.collectAsState()
    val windowState = rememberSyncedTaskWindowState(preferences, state.visible, onWindowSizeChanged)
    val listState = rememberLazyListState()
    val focusTracker = remember { TaskCenterWindowFocusTracker() }
    if (state.visible) {
        val becameVisible = !focusTracker.wasVisible
        val newAutoReveal = state.openedAutomatically &&
            autoRevealRequest != focusTracker.lastCapturedAutoRevealRequest
        if (becameVisible || newAutoReveal) {
            if (state.openedAutomatically) {
                capturePreviousFocusedWindow(true)?.let { captured ->
                    focusTracker.previousFocusedWindow = WeakReference(captured)
                }
                focusTracker.lastCapturedAutoRevealRequest = autoRevealRequest
            } else if (becameVisible) {
                focusTracker.previousFocusedWindow = null
            }
        }
    } else if (focusTracker.wasVisible || focusTracker.previousFocusedWindow != null) {
        focusTracker.previousFocusedWindow = null
    }
    focusTracker.wasVisible = state.visible
    LaunchedEffect(state.filter) { listState.scrollToItem(0) }
    // 关闭或隐藏时彻底卸载原生 DecoratedWindow，释放 Skiko Direct3D12 上下文与 GPU 内存，
    // 外层保留 listState 与 windowState 以在重新打开时维持尺寸与滚动位置。
    if (!state.visible) return

    var pointerHovered by remember { mutableStateOf(false) }

    val tasks by taskCenter.tasks.collectAsState()
    val shouldAutoClose = shouldAutoCloseTaskCenter(state, tasks, preferences.autoCloseTaskCenterWhenFinished)
    val completionKey = remember(tasks) {
        tasks.joinToString("|") { task -> "${task.id}:${task.status}" }
    }
    LaunchedEffect(shouldAutoClose, pointerHovered, completionKey, autoCloseDelayMillis) {
        if (!shouldAutoClose || pointerHovered) return@LaunchedEffect
        delay(autoCloseDelayMillis)
        taskCenter.dispatch(TaskCenterIntent.AutoCloseWhenIdle)
    }

    OnyxDecoratedWindowTheme(preferences) {
        OnyxLocaleEnvironment(resourceLocale) {
            DecoratedWindow(
                onCloseRequest = { taskCenter.dispatch(TaskCenterIntent.Close) },
                visible = true,
                title = stringResource(Res.string.label_task_center),
                icon = rememberOnyxWindowIconPainter(),
                state = windowState,
                onPreviewKeyEvent = { event ->
                    if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                        taskCenter.dispatch(TaskCenterIntent.Close)
                        true
                    } else {
                        false
                    }
                },
            ) {
                BindWindowsTaskbarIdentity(window)
                BindNativeTaskWindowActivation(
                    window = window,
                    windowState = windowState,
                    state = state,
                    autoRevealRequest = autoRevealRequest,
                    uiScale = preferences.uiScale,
                    focusTracker = focusTracker,
                )
                TitleBar { _ ->
                    TitleBarBrandTitle(
                        title = stringResource(Res.string.label_task_center),
                        startPadding = 12.dp,
                    )
                }
                OnyxWindowTheme(preferences) {
                    OnyxTooltipHost {
                        TaskCenterContent(
                            state = state,
                            tasks = tasks,
                            listState = listState,
                            dispatch = taskCenter::dispatch,
                            autoCloseWhenFinished = preferences.autoCloseTaskCenterWhenFinished,
                            autoClosingSoon = shouldAutoClose,
                            autoClosePausedByHover = pointerHovered,
                            modifier = Modifier.trackTaskWindowHover { pointerHovered = it },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberSyncedTaskWindowState(
    preferences: OnyxSettings,
    visible: Boolean,
    onWindowSizeChanged: ((width: Int, height: Int, maximized: Boolean?) -> Unit)?,
): WindowState {
    val windowState = rememberWindowState(
        placement = if (preferences.taskCenterWindowMaximized) {
            WindowPlacement.Maximized
        } else {
            WindowPlacement.Floating
        },
        width = preferences.taskCenterWindowWidth.dp,
        height = preferences.taskCenterWindowHeight.dp,
    )
    SyncHiddenWindowState(
        windowState = windowState,
        visible = visible,
        width = preferences.taskCenterWindowWidth,
        height = preferences.taskCenterWindowHeight,
        maximized = preferences.taskCenterWindowMaximized,
    )
    if (onWindowSizeChanged != null) {
        ObservePersistableWindowState(
            windowState = windowState,
            windowKind = RootWindowKind.TASK_CENTER,
            currentWidth = preferences.taskCenterWindowWidth,
            currentHeight = preferences.taskCenterWindowHeight,
            currentMaximized = preferences.taskCenterWindowMaximized,
            enabled = visible,
            onWindowSizeChanged = { _, width, height, maximized ->
                onWindowSizeChanged(width, height, maximized)
            },
        )
    }
    return windowState
}

private fun capturePreviousFocusedWindow(openedAutomatically: Boolean): Window? {
    if (!openedAutomatically) return null
    return KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow
        ?.takeIf { candidate -> candidate.name != "onyx-task-center" }
}

@Composable
private fun BindNativeTaskWindowActivation(
    window: ComposeWindow,
    windowState: WindowState,
    state: TaskCenterState,
    autoRevealRequest: Long,
    uiScale: Int,
    focusTracker: TaskCenterWindowFocusTracker,
) {
    SideEffect {
        window.name = "onyx-task-center"
        val scale = uiScale / UI_SCALE_BASE
        window.minimumSize = Dimension(
            (TASK_WINDOW_MIN_WIDTH * scale).toInt(),
            (TASK_WINDOW_MIN_HEIGHT * scale).toInt(),
        )
    }
    LaunchedEffect(window, state.activationRequest, state.visible) {
        if (state.visible && state.activationRequest != focusTracker.handledActivationRequest) {
            focusTracker.handledActivationRequest = state.activationRequest
            window.activateFromUserRequest(windowState)
        }
    }
    LaunchedEffect(window, autoRevealRequest, state.visible) {
        if (state.visible && autoRevealRequest != focusTracker.handledAutoRevealRequest) {
            focusTracker.handledAutoRevealRequest = autoRevealRequest
            if (state.openedAutomatically) {
                val ownerFocus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow
                    ?.takeIf { candidate -> candidate !== window }
                    ?: focusTracker.previousFocusedWindow?.get()?.takeIf { candidate -> candidate.isDisplayable }
                window.revealFromBackgroundTask(windowState, ownerFocus)
            }
        }
    }
}

private fun Modifier.trackTaskWindowHover(onHoverChanged: (Boolean) -> Unit): Modifier {
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                when (event.type) {
                    PointerEventType.Move,
                    PointerEventType.Press -> onHoverChanged(true)
                    PointerEventType.Exit -> onHoverChanged(false)
                    else -> Unit
                }
            }
        }
    }
}
