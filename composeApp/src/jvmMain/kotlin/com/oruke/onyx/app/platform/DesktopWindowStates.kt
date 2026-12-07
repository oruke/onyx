package com.oruke.onyx.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.oruke.onyx.app.component.MIN_PERSISTED_WINDOW_HEIGHT
import com.oruke.onyx.app.component.MIN_PERSISTED_WINDOW_WIDTH
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.core.model.OnyxSettings
import java.awt.Frame
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 首次显示最大化兜底轮询间隔（毫秒）。 */
private const val INITIAL_MAXIMIZE_POLL_INTERVAL_MS = 16L

/** 首次显示最大化兜底最大等待时长（毫秒）。 */
private const val INITIAL_MAXIMIZE_WAIT_LIMIT_MS = 1_500L

/** 等待窗口真正落入 `MAXIMIZED_BOTH` 状态的最大轮询次数（6 × 16ms ≈ 96ms）。 */
private const val INITIAL_MAXIMIZE_SETTLE_POLLS = 6

/** DWM 隐身首帧的硬性解除上限（毫秒），保证任意异常下窗口都不会滞留不可见。 */
private const val INITIAL_UNCLOAK_SAFETY_LIMIT_MS = 350L

/** 主窗口与图片查看器窗口的 Compose Desktop 状态集合。 */
internal data class DesktopWindowStates(
    /** 主窗口状态。 */
    val main: WindowState,
    /** 图片查看器窗口状态。 */
    val imageViewer: WindowState,
)

/** 窗口几何与摆放状态的不可变采样快照。 */
private data class WindowGeometrySnapshot(
    /** 当前窗口逻辑尺寸。 */
    val size: DpSize,
    /** 当前窗口摆放状态（浮动、最大化、全屏）。 */
    val placement: WindowPlacement,
    /** 当前窗口是否处于最小化状态。 */
    val isMinimized: Boolean,
)

/**
 * 创建并绑定可持久化的桌面窗口状态。
 *
 * 窗口实例始终保留在应用组合范围内，因此临时关闭图片查看器不会丢失位置、尺寸或最大化状态。
 * 调用方必须在设置恢复完成后再创建本状态，确保原生窗口第一次显示时就使用持久化尺寸。
 *
 * @param settings 已完成恢复的应用设置。
 * @param persistMainWindowSize 是否允许当前窗口更新主窗口持久化尺寸。
 * @param mainWindowVisible 主窗口当前是否可见。
 * @param imageViewerVisible 图片查看器当前是否可见。
 * @param onWindowSizeChanged 只更新指定窗口尺寸与最大化状态的组件事件入口。
 * @return 主窗口与图片查看器窗口状态。
 */
@Composable
internal fun rememberDesktopWindowStates(
    settings: OnyxSettings,
    persistMainWindowSize: Boolean,
    mainWindowVisible: Boolean = true,
    imageViewerVisible: Boolean = false,
    onWindowSizeChanged: (RootWindowKind, Int, Int, Boolean?) -> Unit,
): DesktopWindowStates {
    val mainWindowState = remember {
        WindowState(
            placement = if (settings.mainWindowMaximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            size = DpSize(settings.mainWindowWidth.dp, settings.mainWindowHeight.dp),
            position = WindowPosition.PlatformDefault,
        )
    }
    val imageViewerWindowState = remember {
        WindowState(
            placement = WindowPlacement.Maximized,
            size = DpSize(settings.imageViewerWindowWidth.dp, settings.imageViewerWindowHeight.dp),
            position = WindowPosition.Aligned(Alignment.Center),
        )
    }

    SyncHiddenWindowState(
        windowState = mainWindowState,
        visible = mainWindowVisible,
        width = settings.mainWindowWidth,
        height = settings.mainWindowHeight,
        maximized = settings.mainWindowMaximized,
    )

    SyncHiddenImageViewerWindowState(
        windowState = imageViewerWindowState,
        visible = imageViewerVisible,
        width = settings.imageViewerWindowWidth,
        height = settings.imageViewerWindowHeight,
    )

    ObservePersistableWindowState(
        windowState = mainWindowState,
        windowKind = RootWindowKind.MAIN,
        currentWidth = settings.mainWindowWidth,
        currentHeight = settings.mainWindowHeight,
        currentMaximized = settings.mainWindowMaximized,
        enabled = persistMainWindowSize && mainWindowVisible,
        onWindowSizeChanged = onWindowSizeChanged,
    )

    ObservePersistableWindowState(
        windowState = imageViewerWindowState,
        windowKind = RootWindowKind.IMAGE_VIEWER,
        currentWidth = settings.imageViewerWindowWidth,
        currentHeight = settings.imageViewerWindowHeight,
        currentMaximized = settings.imageViewerWindowMaximized,
        enabled = imageViewerVisible,
        onWindowSizeChanged = onWindowSizeChanged,
    )

    return DesktopWindowStates(
        main = mainWindowState,
        imageViewer = imageViewerWindowState,
    )
}

/**
 * 在窗口隐藏期间将持久化设置中的尺寸与最大化状态同步到窗口状态。
 *
 * @param windowState 目标窗口状态。
 * @param visible 窗口当前是否可见。
 * @param width 设置中的目标浮动宽度（dp）。
 * @param height 设置中的目标浮动高度（dp）。
 * @param maximized 设置中的目标最大化状态。
 */
@Composable
internal fun SyncHiddenWindowState(
    windowState: WindowState,
    visible: Boolean,
    width: Int,
    height: Int,
    maximized: Boolean,
) {
    val latestVisible by rememberUpdatedState(visible)
    LaunchedEffect(width, height, maximized) {
        if (latestVisible) return@LaunchedEffect
        val targetSize = DpSize(width.dp, height.dp)
        val targetPlacement = if (maximized) WindowPlacement.Maximized else WindowPlacement.Floating
        if (windowState.size != targetSize) {
            windowState.size = targetSize
        }
        if (windowState.placement != targetPlacement) {
            windowState.placement = targetPlacement
        }
    }
}

/**
 * 在图片查看器隐藏或刚关闭时同步持久化浮动宽高、居中恢复位置，并将摆放模式重置为标准最大化，
 * 确保每次重新打开均以标准最大化窗口呈现（不遮挡系统任务栏），且点击标题栏还原按钮时稳定居中展开。
 *
 * @param windowState 图片查看器窗口状态。
 * @param visible 图片查看器当前是否可见。
 * @param width 设置中的目标浮动宽度（dp），供用户从最大化还原时恢复尺寸。
 * @param height 设置中的目标浮动高度（dp），供用户从最大化还原时恢复尺寸。
 */
@Composable
internal fun SyncHiddenImageViewerWindowState(
    windowState: WindowState,
    visible: Boolean,
    width: Int,
    height: Int,
) {
    LaunchedEffect(visible, width, height) {
        if (visible) return@LaunchedEffect
        val targetSize = DpSize(width.dp, height.dp)
        if (windowState.size != targetSize) {
            windowState.size = targetSize
        }
        val centeredPosition = WindowPosition.Aligned(Alignment.Center)
        if (windowState.position != centeredPosition) {
            windowState.position = centeredPosition
        }
        if (windowState.placement != WindowPlacement.Maximized) {
            windowState.placement = WindowPlacement.Maximized
        }
    }
}

/**
 * 修正 Compose Desktop 1.12.x 在 Windows 下首次显示窗口时，因 `setSizeSafely` 异步派发的 `COMPONENT_RESIZED`
 * 将初始 `WindowPlacement.Maximized` 覆写回 `Floating` 的时序竞态；并可选启用 DWM 隐身首帧机制消除打开闪烁。
 *
 * 当 [cloakUntilReady] 为 `true` 时：
 * 1. 先将原生 AWT/Swing 底色预设为纯黑，并在 `DISPLAYABILITY_CHANGED`（`ShowWindow` 上屏前）立即设置 `DWMWA_CLOAK`；
 * 2. 在合成器隐身期间完成 `MAXIMIZED_BOTH` 最大化与 Skiko 首帧提交；
 * 3. 首帧就绪后一次性解除 `DWMWA_CLOAK`，用户仅看到最终成型的最大化深色首帧，消除浮窗跳变与白底闪帧。
 *
 * @param window 当前原生 Compose 桌面窗口实例。
 * @param windowState 与当前窗口绑定的 Compose 窗口状态。
 * @param shouldStartMaximized 本次窗口创建并显示时是否应默认以标准最大化呈现。
 * @param cloakUntilReady 是否在窗口完成初始最大化与深色首帧绘制前通过 Windows DWM Cloak 屏蔽中间闪烁帧。
 */
@Composable
internal fun EnsureInitialMaximizedPlacement(
    window: ComposeWindow,
    windowState: WindowState,
    shouldStartMaximized: Boolean,
    cloakUntilReady: Boolean = false,
) {
    // 仅捕获当前原生窗口实例创建瞬间的目标摆放态，避免用户后续手动最大化/还原导致状态变化时重复触发。
    val startMaximized = remember(window) { shouldStartMaximized }
    val cloakSession = remember(window) { if (cloakUntilReady) InitialWindowCloakSession(window) else null }
    val maximizeApplied = remember(window) { AtomicBoolean(false) }

    val applyMaximizedOnce = remember(window, windowState, maximizeApplied) {
        {
            if (window.isDisplayable && window.isShowing && maximizeApplied.compareAndSet(false, true)) {
                if ((window.extendedState and Frame.MAXIMIZED_BOTH) == 0) {
                    windowState.placement = WindowPlacement.Maximized
                    window.extendedState = window.extendedState or Frame.MAXIMIZED_BOTH
                }
            }
        }
    }

    DisposableEffect(window) {
        val cleanupCloak = cloakSession?.install()
        val componentListener = if (startMaximized) {
            object : ComponentAdapter() {
                override fun componentShown(event: ComponentEvent?) {
                    // 排在首轮 COMPONENT_RESIZED 之后立即应用最大化，避免刚设置的 Maximized 被异步事件冲回 Floating。
                    SwingUtilities.invokeLater(applyMaximizedOnce)
                }
            }.also(window::addComponentListener)
        } else {
            null
        }
        onDispose {
            componentListener?.let(window::removeComponentListener)
            cleanupCloak?.invoke()
        }
    }

    LaunchedEffect(window) {
        if (!startMaximized && cloakSession == null) return@LaunchedEffect
        val safetyUncloakJob = cloakSession?.let { session ->
            launch {
                delay(INITIAL_UNCLOAK_SAFETY_LIMIT_MS)
                session.uncloakOnce()
            }
        }
        try {
            var waitedMs = 0L
            while (!window.isShowing && waitedMs < INITIAL_MAXIMIZE_WAIT_LIMIT_MS) {
                delay(INITIAL_MAXIMIZE_POLL_INTERVAL_MS)
                waitedMs += INITIAL_MAXIMIZE_POLL_INTERVAL_MS
            }
            if (!window.isShowing) return@LaunchedEffect
            withFrameNanos {}
            if (startMaximized) {
                applyMaximizedOnce()
                var settleChecks = 0
                while ((window.extendedState and Frame.MAXIMIZED_BOTH) == 0 &&
                    settleChecks < INITIAL_MAXIMIZE_SETTLE_POLLS
                ) {
                    delay(INITIAL_MAXIMIZE_POLL_INTERVAL_MS)
                    settleChecks += 1
                }
            }
            if (cloakSession != null) {
                // 等待最大化尺寸同步到 Skiko SwapChain 并完成深色首帧提交后再一次性显窗。
                withFrameNanos {}
                withFrameNanos {}
            }
        } finally {
            safetyUncloakJob?.cancel()
            cloakSession?.uncloakOnce()
        }
    }
}

/**
 * 观察窗口尺寸与最大化状态变化，并在有效时通知持久化回调。
 *
 * 最小化与全屏状态忽略，不覆盖浮动窗口宽高也不篡改窗口化最大化偏好；
 * 最大化状态仅更新最大化标记，不覆盖浮动窗口宽高；
 * 浮动状态下仅当宽高满足最小持久化阈值时才写回。
 *
 * @param windowState 待观察的桌面窗口状态。
 * @param windowKind 窗口类型标识。
 * @param currentWidth 当前已保存的浮动宽度。
 * @param currentHeight 当前已保存的浮动高度。
 * @param currentMaximized 当前已保存的最大化状态。
 * @param enabled 是否启用持久化监听。
 * @param onWindowSizeChanged 窗口尺寸或最大化状态变化回调。
 */
@Composable
internal fun ObservePersistableWindowState(
    windowState: WindowState,
    windowKind: RootWindowKind,
    currentWidth: Int,
    currentHeight: Int,
    currentMaximized: Boolean,
    enabled: Boolean = true,
    onWindowSizeChanged: (RootWindowKind, Int, Int, Boolean?) -> Unit,
) {
    val latestWidth by rememberUpdatedState(currentWidth)
    val latestHeight by rememberUpdatedState(currentHeight)
    val latestMaximized by rememberUpdatedState(currentMaximized)
    val latestOnWindowSizeChanged by rememberUpdatedState(onWindowSizeChanged)

    LaunchedEffect(windowState, enabled) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow {
            WindowGeometrySnapshot(
                size = windowState.size,
                placement = windowState.placement,
                isMinimized = windowState.isMinimized,
            )
        }.collect { snapshot ->
            if (snapshot.isMinimized || snapshot.placement == WindowPlacement.Fullscreen) return@collect
            val maximized = snapshot.placement == WindowPlacement.Maximized
            if (maximized) {
                if (!latestMaximized) {
                    latestOnWindowSizeChanged(windowKind, latestWidth, latestHeight, true)
                }
                return@collect
            }
            val width = snapshot.size.width
            val height = snapshot.size.height
            if (width == Dp.Unspecified || height == Dp.Unspecified) return@collect
            val widthDp = width.value.roundToInt()
            val heightDp = height.value.roundToInt()
            if (widthDp < MIN_PERSISTED_WINDOW_WIDTH || heightDp < MIN_PERSISTED_WINDOW_HEIGHT) return@collect
            if (latestWidth == widthDp && latestHeight == heightDp && !latestMaximized) return@collect
            latestOnWindowSizeChanged(windowKind, widthDp, heightDp, false)
        }
    }
}
