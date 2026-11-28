@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.oruke.onyx.app.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.core.model.OnyxSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 桌面窗口状态管理测试，覆盖图片查看器默认全屏、退出全屏持久化隔离以及关闭重开恢复默认全屏的完整闭环。
 */
class DesktopWindowStatesTest {
    /** 验证图片查看器初始即默认全屏、全屏期不污染持久化设置，关闭重开后依然恢复默认全屏。 */
    @Test
    fun imageViewerDefaultsToFullscreenPreservesFloatingSizeAndResetsOnClose() =
        runDesktopComposeUiTest(width = 400, height = 300) {
            var settings by mutableStateOf(
                OnyxSettings(
                    imageViewerWindowWidth = 1280,
                    imageViewerWindowHeight = 760,
                    imageViewerWindowMaximized = false,
                ),
            )
            var imageViewerVisible by mutableStateOf(false)
            val sizeEvents = mutableListOf<SizeChangeRecord>()
            var capturedStates: DesktopWindowStates? = null

            setContent {
                capturedStates = rememberDesktopWindowStates(
                    settings = settings,
                    persistMainWindowSize = false,
                    mainWindowVisible = true,
                    imageViewerVisible = imageViewerVisible,
                    onWindowSizeChanged = { kind, width, height, maximized ->
                        sizeEvents += SizeChangeRecord(kind, width, height, maximized)
                        if (kind == RootWindowKind.IMAGE_VIEWER) {
                            settings = settings.copy(
                                imageViewerWindowWidth = width,
                                imageViewerWindowHeight = height,
                                imageViewerWindowMaximized = maximized ?: settings.imageViewerWindowMaximized,
                            )
                        }
                    },
                )
            }
            waitForIdle()

            val states = assertNotNull(capturedStates)
            assertEquals(WindowPlacement.Fullscreen, states.imageViewer.placement)
            assertEquals(DpSize(1280.dp, 760.dp), states.imageViewer.size)

            // 1. 打开图片查看器（处于默认全屏）：不触发任何尺寸或最大化状态污染写回
            imageViewerVisible = true
            waitForIdle()
            assertEquals(WindowPlacement.Fullscreen, states.imageViewer.placement)
            assertEquals(emptyList(), sizeEvents)

            // 2. 用户退出全屏并拖拽调整浮动尺寸：应正常回写新的浮动宽高与非最大化标记
            states.imageViewer.placement = WindowPlacement.Floating
            states.imageViewer.size = DpSize(1024.dp, 680.dp)
            waitForIdle()
            assertEquals(1024, settings.imageViewerWindowWidth)
            assertEquals(680, settings.imageViewerWindowHeight)
            assertEquals(false, settings.imageViewerWindowMaximized)

            // 3. 关闭图片查看器后自动重置为默认全屏，并保留刚保存的浮动宽高
            imageViewerVisible = false
            waitForIdle()
            assertEquals(WindowPlacement.Fullscreen, states.imageViewer.placement)
            assertEquals(DpSize(1024.dp, 680.dp), states.imageViewer.size)
        }

    /** 验证全屏切换在浮动、最大化与异常恢复目标之间均可正确往返。 */
    @Test
    fun toggleImageViewerFullscreenPlacementSwitchesCleanlyAcrossModes() {
        val floatingRestoreState = WindowState(placement = WindowPlacement.Fullscreen)
        val afterExitToFloating = toggleImageViewerFullscreenPlacement(
            window = null,
            windowState = floatingRestoreState,
            placementBeforeFullscreen = WindowPlacement.Floating,
        )
        assertEquals(WindowPlacement.Floating, floatingRestoreState.placement)
        assertEquals(WindowPlacement.Floating, afterExitToFloating)

        val afterEnterFullscreen = toggleImageViewerFullscreenPlacement(
            window = null,
            windowState = floatingRestoreState,
            placementBeforeFullscreen = afterExitToFloating,
        )
        assertEquals(WindowPlacement.Fullscreen, floatingRestoreState.placement)
        assertEquals(WindowPlacement.Floating, afterEnterFullscreen)

        val maximizedRestoreState = WindowState(placement = WindowPlacement.Fullscreen)
        val afterExitToMaximized = toggleImageViewerFullscreenPlacement(
            window = null,
            windowState = maximizedRestoreState,
            placementBeforeFullscreen = WindowPlacement.Maximized,
        )
        assertEquals(WindowPlacement.Maximized, maximizedRestoreState.placement)
        assertEquals(WindowPlacement.Maximized, afterExitToMaximized)

        val fallbackState = WindowState(placement = WindowPlacement.Fullscreen)
        val afterFallbackExit = toggleImageViewerFullscreenPlacement(
            window = null,
            windowState = fallbackState,
            placementBeforeFullscreen = WindowPlacement.Fullscreen,
        )
        assertEquals(WindowPlacement.Floating, fallbackState.placement)
        assertEquals(WindowPlacement.Floating, afterFallbackExit)
    }

    /** 记录测试中收到的窗口尺寸持久化回调事件。 */
    private data class SizeChangeRecord(
        /** 窗口类型标识。 */
        val kind: RootWindowKind,
        /** 上报的浮动宽度（dp）。 */
        val width: Int,
        /** 上报的浮动高度（dp）。 */
        val height: Int,
        /** 上报的最大化状态。 */
        val maximized: Boolean?,
    )
}
