@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.oruke.onyx.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.IntSize
import com.oruke.onyx.app.filesystem.ImageLoadOutcome
import com.oruke.onyx.core.model.AppLocale
import com.oruke.onyx.core.model.ImageViewerState
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.core.model.OnyxThemeMode
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileKind
import com.oruke.onyx.ui.theme.OnyxLocaleEnvironment
import com.oruke.onyx.ui.theme.OnyxWindowTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.Color
import org.jetbrains.skia.Surface

/**
 * 验证图片查看器零闪烁切图（保留上一张画面、延迟加载胶囊与相邻图后台静默预热）闭环。
 */
class ImageViewerSeamlessSwitchUiTest {
    /**
     * 校验翻页到慢加载图片时，画布继续保留上一张已显示图像（不闪黑屏），宽限延迟前不显示 `…`，
     * 超过延迟后才叠加轻量加载胶囊，新图解码完成后无缝替换并消除加载胶囊。
     */
    @Test
    fun switchingToSlowImageKeepsPreviousCanvasAndDelaysLoadingIndicator() =
        runDesktopComposeUiTest(width = 960, height = 640) {
            val locale = MutableStateFlow(AppLocale.SIMPLIFIED_CHINESE)
            val bitmap1 = createSolidViewerTestBitmap(320, 240, Color.makeRGB(40, 120, 200))
            val bitmap2 = createSolidViewerTestBitmap(320, 240, Color.makeRGB(200, 100, 40))
            val file1 = viewerTestFile("/photos/01.jpg", "01.jpg")
            val file2 = viewerTestFile("/photos/02.jpg", "02.jpg")
            val gateForSecond = CompletableDeferred<ImageLoadOutcome>()
            var currentIndex by mutableIntStateOf(0)

            setContent {
                OnyxLocaleEnvironment(locale) {
                    OnyxWindowTheme(OnyxSettings(themeMode = OnyxThemeMode.DARK)) {
                        OnyxTooltipHost {
                            val active = if (currentIndex == 0) file1 else file2
                            ImageViewerContent(
                                state = ImageViewerState(
                                    visible = true,
                                    currentFile = active,
                                    allImages = listOf(file1, file2),
                                    currentIndex = currentIndex,
                                ),
                                onClose = {},
                                onNext = { currentIndex = 1 },
                                onPrevious = { currentIndex = 0 },
                                onSetZoom = {},
                                onSetFitMode = {},
                                onRotate = {},
                                loadThumbnail = { _, _ -> bitmap1 },
                                readImageSize = { IntSize(320, 240) },
                                loadViewerImage = { entry, _ ->
                                    if (entry.location == file1.location) {
                                        ImageLoadOutcome.Loaded(bitmap1)
                                    } else {
                                        gateForSecond.await()
                                    }
                                },
                                showCloseButton = false,
                            )
                        }
                    }
                }
            }

            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(16)
            waitForIdle()
            onNodeWithTag("image-viewer-canvas").assertIsDisplayed()
            assertEquals(0, onAllNodesWithTag("image-viewer-loading-indicator").fetchSemanticsNodes().size)

            // 切到慢解码的第二张图：在 180ms 宽限期内必须保留上一张画布，且不得闪出加载提示。
            currentIndex = 1
            mainClock.advanceTimeBy(50)
            onNodeWithTag("image-viewer-canvas").assertIsDisplayed()
            assertEquals(0, onAllNodesWithTag("image-viewer-loading-indicator").fetchSemanticsNodes().size)

            // 超过 180ms 宽限期后才叠加轻量加载提示，且旧画布依然留在底层不黑屏。
            mainClock.advanceTimeBy(VIEWER_LOADING_INDICATOR_DELAY_MS)
            onNodeWithTag("image-viewer-canvas").assertIsDisplayed()
            onNodeWithTag("image-viewer-loading-indicator").assertIsDisplayed()

            // 第二张图解码完成：画布无缝切换且加载提示立即消失。
            gateForSecond.complete(ImageLoadOutcome.Loaded(bitmap2))
            mainClock.advanceTimeBy(32)
            onNodeWithTag("image-viewer-canvas").assertIsDisplayed()
            assertEquals(0, onAllNodesWithTag("image-viewer-loading-indicator").fetchSemanticsNodes().size)
        }

    /**
     * 校验当前图片加载完成后，查看器会在短暂防抖后静默预热下一张相邻图片进入缓存。
     */
    @Test
    fun prefetchesNextAdjacentImageAfterCurrentImageSettles() =
        runDesktopComposeUiTest(width = 800, height = 540) {
            val locale = MutableStateFlow(AppLocale.SIMPLIFIED_CHINESE)
            val bitmap = createSolidViewerTestBitmap(240, 180, Color.makeRGB(80, 160, 120))
            val files = listOf(
                viewerTestFile("/photos/01.jpg", "01.jpg"),
                viewerTestFile("/photos/02.jpg", "02.jpg"),
                viewerTestFile("/photos/03.jpg", "03.jpg"),
            )
            val requestedLocations = CopyOnWriteArrayList<String>()

            setContent {
                OnyxLocaleEnvironment(locale) {
                    OnyxWindowTheme(OnyxSettings(themeMode = OnyxThemeMode.DARK)) {
                        OnyxTooltipHost {
                            ImageViewerContent(
                                state = ImageViewerState(
                                    visible = true,
                                    currentFile = files[0],
                                    allImages = files,
                                    currentIndex = 0,
                                ),
                                onClose = {},
                                onNext = {},
                                onPrevious = {},
                                onSetZoom = {},
                                onSetFitMode = {},
                                onRotate = {},
                                loadThumbnail = { _, _ -> bitmap },
                                readImageSize = { IntSize(240, 180) },
                                loadViewerImage = { entry, _ ->
                                    requestedLocations += entry.location
                                    ImageLoadOutcome.Loaded(bitmap)
                                },
                                showCloseButton = false,
                            )
                        }
                    }
                }
            }

            mainClock.advanceTimeBy(120)
            waitForIdle()
            assertTrue(files[0].location in requestedLocations, "当前图片必须完成加载")
            assertTrue(files[1].location in requestedLocations, "当前图就绪后应静默预热下一张相邻图片")
        }
}

/**
 * 构造查看器回归测试用虚拟图片条目。
 *
 * @param location 条目位置。
 * @param name 文件名。
 * @return 图片 [VFile] 对象。
 */
private fun viewerTestFile(location: String, name: String): VFile = VFile(
    id = location,
    name = name,
    location = location,
    parentLocation = "/photos",
    kind = VFileKind.FILE,
    sizeBytes = 64_000L,
    modifiedAtEpochMillis = 1_700_000_000_000L,
    hidden = false,
    capabilities = emptySet(),
)

/**
 * 创建纯色 Skia 内存测试位图，避免依赖外部磁盘图片文件。
 *
 * @param width 位图宽度（像素）。
 * @param height 位图高度（像素）。
 * @param argb 填充颜色。
 * @return Compose [ImageBitmap] 实例。
 */
private fun createSolidViewerTestBitmap(width: Int, height: Int, argb: Int): ImageBitmap {
    return Surface.makeRasterN32Premul(width, height).use { surface ->
        surface.canvas.clear(argb)
        surface.makeImageSnapshot().toComposeImageBitmap()
    }
}
