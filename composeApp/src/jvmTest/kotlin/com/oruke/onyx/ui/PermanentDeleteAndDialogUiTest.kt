@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.oruke.onyx.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.oruke.onyx.app.component.DeletePreviewItem
import com.oruke.onyx.app.component.DeleteTrashUnavailableReason
import com.oruke.onyx.app.component.PaneCommand
import com.oruke.onyx.app.component.RootDialogState
import com.oruke.onyx.app.component.summarizeDeleteEntries
import com.oruke.onyx.core.model.AppLocale
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.core.model.OnyxThemeMode
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileCapability
import com.oruke.onyx.core.model.VFileKind
import com.oruke.onyx.ui.theme.OnyxLocaleEnvironment
import com.oruke.onyx.ui.theme.OnyxWindowTheme
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.flow.MutableStateFlow
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.action_delete_permanently
import onyx.composeapp.generated.resources.action_move_to_trash
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 彻底删除命令快捷键、目标摘要统计与删除确认对话框 UI 交互及双主题渲染验收测试。
 */
class PermanentDeleteAndDialogUiTest {
    /** 验证彻底删除命令默认快捷键为 `Shift+Delete`，且与面板命令与命令注册表双向对齐。 */
    @Test
    fun permanentDeleteCommandRegistersShiftDeleteShortcutAndMapsToPaneCommand() {
        assertEquals(
            OnyxShortcut(OnyxShortcutKey.DELETE, setOf(OnyxShortcutModifier.SHIFT)),
            OnyxCommand.DeletePermanently.defaultShortcut,
        )
        assertEquals(PaneCommand.DELETE_PERMANENTLY, OnyxCommand.DeletePermanently.toPaneCommand())
        assertEquals(OnyxCommand.DeletePermanently, PaneCommand.DELETE_PERMANENTLY.toOnyxCommand())
        assertTrue(
            OnyxCommandRegistry.paneCommands.any { spec -> spec.command == OnyxCommand.DeletePermanently },
            "命令注册表应包含彻底删除命令以支持命令面板与快捷键设置",
        )
    }

    /** 验证待删除条目摘要正确统计文件夹数、文件数、已知字节大小并截断预览列表至 5 项。 */
    @Test
    fun summarizeDeleteEntriesComputesCountsSizeAndPreviewLimit() {
        val entries = listOf(
            sampleEntry("d1", "logs", VFileKind.DIRECTORY, null),
            sampleEntry("f1", "a.bin", VFileKind.FILE, 1024L),
            sampleEntry("f2", "b.bin", VFileKind.FILE, 2048L),
            sampleEntry("f3", "c.bin", VFileKind.FILE, 4096L),
            sampleEntry("f4", "d.bin", VFileKind.FILE, 8192L),
            sampleEntry("f5", "e.bin", VFileKind.FILE, 16384L),
        )
        val summary = summarizeDeleteEntries(entries)
        assertEquals(1, summary.directoryCount)
        assertEquals(5, summary.fileCount)
        assertEquals(1024L + 2048L + 4096L + 8192L + 16384L, summary.knownTotalBytes)
        assertEquals(5, summary.previewEntries.size)
        assertTrue(summary.previewEntries.first().isDirectory)
    }

    /**
     * 验证删除确认对话框 UI 的移入回收站态、勾选切换至彻底删除高危态、默认安全取消焦点防误触，
     * 并输出深色与浅色主题真实 Skia 截图供视觉验收。
     */
    @Test
    fun deleteConfirmationDialogRendersManifestSwitchesModeSafelyAndCapturesThemes() =
        runDesktopComposeUiTest(width = 468, height = 396) {
            val locale = MutableStateFlow(AppLocale.SIMPLIFIED_CHINESE)
            var themeMode by mutableStateOf(OnyxThemeMode.DARK)
            var state by mutableStateOf(
                RootDialogState.DeleteSelectionConfirmation(
                    moveToTrash = true,
                    itemCount = 7,
                    trashUnavailable = false,
                    canSwitchToTrash = true,
                    trashUnavailableReason = DeleteTrashUnavailableReason.NONE,
                    previewEntries = listOf(
                        DeletePreviewItem("build-artifacts", isDirectory = true, sizeBytes = null),
                        DeletePreviewItem("release-1.4.20.msi", isDirectory = false, sizeBytes = 84_934_656L),
                        DeletePreviewItem("crash-dump.hprof", isDirectory = false, sizeBytes = 214_748_364L),
                        DeletePreviewItem("notes.md", isDirectory = false, sizeBytes = 4_820L),
                        DeletePreviewItem("poster.jpg", isDirectory = false, sizeBytes = 381_440L),
                    ),
                    directoryCount = 1,
                    fileCount = 6,
                    knownTotalBytes = 300_069_280L,
                ),
            )
            var confirmCount by mutableIntStateOf(0)
            var dismissCount by mutableIntStateOf(0)

            setContent {
                OnyxLocaleEnvironment(locale) {
                    OnyxWindowTheme(OnyxSettings(themeMode = themeMode)) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            DeleteConfirmationDialogContent(
                                presentation = rememberDeleteSelectionPresentation(state),
                                onTogglePermanentMode = {
                                    state = state.copy(moveToTrash = !state.moveToTrash)
                                },
                                onConfirm = { confirmCount += 1 },
                                onDismiss = { dismissCount += 1 },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            val moveToTrashLabel = getString(Res.string.action_move_to_trash)
            val deletePermanentlyLabel = getString(Res.string.action_delete_permanently)

            onNodeWithTag("delete-confirmation-dialog").assertIsDisplayed()
            onNodeWithTag("delete-dialog-target-manifest").assertIsDisplayed()
            onNodeWithTag("delete-dialog-permanent-toggle").assertIsDisplayed()
            onNodeWithText(moveToTrashLabel).assertIsDisplayed()
            onNodeWithText("build-artifacts").assertIsDisplayed()
            onNodeWithText("以及其余 2 个项目…").assertIsDisplayed()
            saveScreenshot(onRoot().captureToImage().toAwtImage(), "01-delete-trash-dark.png")

            // 点击切换条进入彻底删除模式，确认按钮与视觉警示同步切换
            onNodeWithTag("delete-dialog-permanent-toggle").performClick()
            waitForIdle()
            onNodeWithText(deletePermanentlyLabel).assertIsDisplayed()
            saveScreenshot(onRoot().captureToImage().toAwtImage(), "02-delete-permanent-dark.png")

            // 安全焦点护栏：彻底删除模式下默认焦点落在取消按钮，直接回车不会误删
            onRoot().performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(1, dismissCount)
            assertEquals(0, confirmCount)

            // Tab 切到确认按钮后回车触发彻底删除
            onRoot().performKeyInput {
                pressKey(Key.Tab)
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertEquals(1, confirmCount)

            // 切换到浅色主题抓图核验浅色模式对比度与红底危险按钮可读性
            themeMode = OnyxThemeMode.LIGHT
            waitForIdle()
            saveScreenshot(onRoot().captureToImage().toAwtImage(), "03-delete-permanent-light.png")
        }

    private fun sampleEntry(id: String, name: String, kind: VFileKind, size: Long?): VFile = VFile(
        id = id,
        name = name,
        location = "C:\\demo\\$name",
        parentLocation = "C:\\demo",
        kind = kind,
        sizeBytes = size,
        modifiedAtEpochMillis = 1_700_000_000_000L,
        hidden = false,
        capabilities = setOf(VFileCapability.DELETE, VFileCapability.READ_CONTENT),
    )

    private fun saveScreenshot(image: BufferedImage, fileName: String) {
        val outDir = File("build/delete-dialog-screenshots").apply { mkdirs() }
        ImageIO.write(image, "png", File(outDir, fileName))
    }
}
