package com.oruke.onyx.app.platform

import androidx.compose.ui.graphics.asSkiaBitmap
import com.oruke.onyx.app.cache.OnyxStartupPreloader
import com.oruke.onyx.app.cache.pendingDirectoryPreloadCountForTest
import com.oruke.onyx.app.cache.putPreloadedDirectoryForTest
import com.oruke.onyx.app.component.delegate.FileOperationHistoryDelegate
import com.oruke.onyx.app.component.delegate.TaskOrchestrator
import com.oruke.onyx.app.filesystem.JvmArchiveEntryOpenService
import com.oruke.onyx.app.filesystem.JvmThumbnailService
import com.oruke.onyx.app.filesystem.ManagedBitmapRegistry
import com.oruke.onyx.core.model.BackgroundTask
import com.oruke.onyx.core.model.BackgroundTaskKind
import com.oruke.onyx.core.model.BackgroundTaskStatus
import com.oruke.onyx.core.model.I18nMessage
import com.oruke.onyx.core.model.MessageKey
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileCapability
import com.oruke.onyx.core.model.VFileKind
import com.oruke.onyx.vfs.api.ExternalOpenService
import com.oruke.onyx.vfs.api.FileCommandService
import com.oruke.onyx.vfs.api.FileRepository
import com.oruke.onyx.vfs.api.SystemFileMaterializer
import com.oruke.onyx.vfs.api.TransferConflictStrategy
import com.oruke.onyx.vfs.archive.ArchiveService
import com.oruke.onyx.vfs.local.JvmLocalFileProvider
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * 针对多轮实机排查发现的真实内存/线程/原生位图/临时文件泄漏补齐闭环回归验证。
 */
class MemoryLeakDeepFixRegressionTest {

    /**
     * 校验 Windows Shell 快速访问枚举完成后立即终止 JNA `ComThread`，不永久残留 OS 线程。
     */
    @Test
    fun windowsQuickAccessSourceTerminatesComThreadAfterLoad() {
        if (currentDesktopOperatingSystem() != DesktopOperatingSystem.WINDOWS) return
        val beforeCount = countNamedThreads("Default Factory COM Thread")
        val source = WindowsShellQuickAccessSource()
        repeat(3) {
            source.loadLocations()
        }
        // 给单线程 Executor 短暂收尾窗口后再检查线程数，确保已全部退出。
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline &&
            countNamedThreads("Default Factory COM Thread") > beforeCount
        ) {
            Thread.sleep(50L)
        }
        val afterCount = countNamedThreads("Default Factory COM Thread")
        assertTrue(
            afterCount <= beforeCount,
            "枚举 Windows 快速访问后不得泄漏 Default Factory COM Thread (before=$beforeCount, after=$afterCount)",
        )
    }

    /**
     * 校验 [JvmExternalFileDragService] 卸载后清空保留的 AWT 鼠标事件、屏蔽跨窗口鼠标事件，
     * 且未执行拖放时不因 `uninstall()` 反向创建临时根目录。
     */
    @Test
    fun externalFileDragServiceClearsRetainedMouseEventsAndIsolatesWindows() {
        if (GraphicsEnvironment.isHeadless()) return
        val service = JvmExternalFileDragService(NoOpMaterializer)
        var mainFrame: JFrame? = null
        var otherFrame: JFrame? = null
        try {
            val mainPanel = JPanel()
            val otherPanel = JPanel()
            SwingUtilities.invokeAndWait {
                mainFrame = JFrame("drag-main").apply {
                    add(mainPanel)
                    pack()
                }
                otherFrame = JFrame("drag-other").apply {
                    add(otherPanel)
                    pack()
                }
                service.install(checkNotNull(mainFrame))
            }
            val queue = Toolkit.getDefaultToolkit().systemEventQueue
            SwingUtilities.invokeAndWait {
                // 另一窗口的鼠标按下不应被当前窗口拖放服务捕获。
                queue.postEvent(
                    MouseEvent(otherPanel, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 5, 5, 1, false),
                )
            }
            SwingUtilities.invokeAndWait { }
            assertFalse(service.hasRetainedMouseEventsForTest(), "不得捕获其他窗口的鼠标事件")

            SwingUtilities.invokeAndWait {
                queue.postEvent(
                    MouseEvent(mainPanel, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 5, 5, 1, false),
                )
            }
            SwingUtilities.invokeAndWait { }
            assertTrue(service.hasRetainedMouseEventsForTest(), "应捕获当前宿主窗口的鼠标按下事件")

            SwingUtilities.invokeAndWait {
                service.uninstall()
            }
            assertFalse(service.hasRetainedMouseEventsForTest(), "uninstall 必须清空已捕获鼠标事件以释放旧窗口引用")
        } finally {
            service.dispose()
            SwingUtilities.invokeAndWait {
                mainFrame?.dispose()
                otherFrame?.dispose()
            }
        }
    }

    /**
     * 校验 [TaskOrchestrator] 支持按窗口归属注销失败任务重试闭包，并在内存中封顶已结束终态任务条数。
     */
    @Test
    fun taskOrchestratorUnregistersOwnerRetryHandlersAndCapsTerminalTasks() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val orchestrator = TaskOrchestrator(scope)
            var ownerARetried = false
            var ownerBRetried = false

            orchestrator.appendTask(sampleTask("task-a", BackgroundTaskStatus.FAILED))
            orchestrator.registerRetryHandler("task-a", ownerId = "window-a") { ownerARetried = true }
            orchestrator.appendTask(sampleTask("task-b", BackgroundTaskStatus.FAILED))
            orchestrator.registerRetryHandler("task-b", ownerId = "window-b") { ownerBRetried = true }

            // 模拟关闭 window-a 后注销其重试闭包，同时保持 window-b 可正常重试。
            orchestrator.unregisterRetryHandlersForOwner("window-a")
            assertFalse(orchestrator.tasks.value.single { it.id == "task-a" }.canRetry)
            assertTrue(orchestrator.tasks.value.single { it.id == "task-b" }.canRetry)

            orchestrator.retryTask("task-a")
            assertFalse(ownerARetried, "已关闭窗口的重试回调不得被保留或触发")
            orchestrator.retryTask("task-b")
            assertTrue(ownerBRetried, "存活窗口的重试回调应继续生效")

            // 追加 1 条活跃任务 + 230 条已结束任务，验证活跃任务保留且终态任务受 200 条上限约束。
            orchestrator.appendTask(sampleTask("active-running", BackgroundTaskStatus.RUNNING))
            repeat(230) { idx ->
                orchestrator.appendTask(sampleTask("done-$idx", BackgroundTaskStatus.FAILED))
            }
            val remaining = orchestrator.tasks.value
            assertTrue(remaining.any { it.id == "active-running" }, "活跃任务不得被淘汰")
            val terminalCount = remaining.count { it.status == BackgroundTaskStatus.FAILED }
            assertEquals(200, terminalCount, "内存终态任务数应封顶为 200 条")
        } finally {
            scope.cancel()
        }
    }

    /**
     * 校验 4096×4096 大图可正常进入看图器缓存池不触发 48 MiB 拒收竞态，且关闭看图器调用 `clearViewerCache()` 即时释放原生位图。
     */
    @Test
    fun viewerCacheAccepts4096ImageAndClearViewerCacheClosesNativeBitmap() = runBlocking {
        val tempDir = Files.createTempDirectory("onyx-viewer-4k-test-")
        try {
            val imagePath = tempDir.resolve("huge-4k.png")
            val buffered = BufferedImage(4096, 4096, BufferedImage.TYPE_INT_ARGB)
            ImageIO.write(buffered, "png", imagePath.toFile())

            val service = JvmThumbnailService(
                contentServices = listOf(JvmLocalFileProvider()),
                archiveService = ArchiveService(),
                diskCache = null,
            )
            val entry = VFile(
                id = imagePath.toString(),
                name = "huge-4k.png",
                location = imagePath.toString(),
                parentLocation = tempDir.toString(),
                kind = VFileKind.FILE,
                sizeBytes = Files.size(imagePath),
                modifiedAtEpochMillis = Files.getLastModifiedTime(imagePath).toMillis(),
                hidden = false,
                capabilities = setOf(VFileCapability.READ_CONTENT),
            )
            val outcome = service.loadViewerImage(entry, maxDimension = 4096)
            val loaded = assertIs<com.oruke.onyx.app.filesystem.ImageLoadOutcome.Loaded>(outcome)
            assertEquals(1, service.viewerCache.size(), "4096px 大图应正常缓存而不被立即拒收")
            assertFalse(loaded.bitmap.asSkiaBitmap().isClosed, "入池后原生位图应保持存活")

            service.clearViewerCache()
            assertEquals(0, service.viewerCache.size(), "关闭看图器后应立即清空看图器缓存")
            assertTrue(loaded.bitmap.asSkiaBitmap().isClosed, "clearViewerCache 应即时关闭无 UI 引用的原生位图")
        } finally {
            deleteQuietly(tempDir)
        }
    }

    /**
     * 校验 [JvmArchiveEntryOpenService] 使用流式解压与受控有界会话目录（不调用 `deleteOnExit`），
     * 超出上限时自动淘汰旧会话并在空文件/缺失条目失败时立即清理临时目录。
     */
    @Test
    fun archiveEntryOpenServiceStreamsAndBoundsTempSessions() = runBlocking {
        val tempDir = Files.createTempDirectory("onyx-archive-open-test-")
        val sessionRoot = tempDir.resolve("sessions")
        try {
            val zipPath = tempDir.resolve("bundle.zip")
            ZipOutputStream(FileOutputStream(zipPath.toFile())).use { zos ->
                zos.putNextEntry(ZipEntry("docs/hello.txt"))
                zos.write("hello streaming archive".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("docs/empty.txt"))
                zos.closeEntry()
            }
            val openedLocations = mutableListOf<String>()
            val service = JvmArchiveEntryOpenService(
                archiveService = ArchiveService(),
                externalOpenService = object : ExternalOpenService {
                    override suspend fun open(entry: VFile): Result<Unit> {
                        openedLocations += entry.location
                        return Result.success(Unit)
                    }
                },
                tempRootDirectory = sessionRoot,
            )

            val validEntry = VFile(
                id = "archive-entry",
                name = "hello.txt",
                location = ArchiveService.archiveLocation(zipPath.toString(), "docs/hello.txt"),
                parentLocation = ArchiveService.archiveLocation(zipPath.toString(), "docs"),
                kind = VFileKind.FILE,
                sizeBytes = 23L,
                modifiedAtEpochMillis = 0L,
                hidden = false,
                capabilities = setOf(VFileCapability.READ_CONTENT),
            )
            repeat(36) {
                val opened = service.openArchiveEntry(validEntry).getOrThrow()
                assertEquals("hello streaming archive", Files.readString(Path.of(opened.location)))
            }
            val retainedSessions = Files.list(sessionRoot).use { it.count() }
            assertTrue(retainedSessions <= 32L, "临时解压会话目录应受 32 条上限裁剪，实际=$retainedSessions")

            val emptyEntry = validEntry.copy(
                name = "empty.txt",
                location = ArchiveService.archiveLocation(zipPath.toString(), "docs/empty.txt"),
            )
            assertTrue(service.openArchiveEntry(emptyEntry).isFailure)
        } finally {
            deleteQuietly(tempDir)
        }
    }

    /**
     * 校验 [OnyxStartupPreloader.clearUnusedPreloads] 可取消并释放未消费目录快照，
     * 且 [FileOperationHistoryDelegate] 在累计条目超预算时淘汰旧批次并保留最新操作可撤销。
     */
    @Test
    fun startupPreloaderClearsUnusedDirectoriesAndOperationHistoryBoundsTotalItems() {
        val pending = CompletableDeferred<Result<List<VFile>>>()
        OnyxStartupPreloader.putPreloadedDirectoryForTest("/test/unconsumed-dir", pending)
        assertTrue(OnyxStartupPreloader.pendingDirectoryPreloadCountForTest() >= 1)
        OnyxStartupPreloader.clearUnusedPreloads()
        assertEquals(0, OnyxStartupPreloader.pendingDirectoryPreloadCountForTest())
        assertTrue(pending.isCancelled, "未消费预加载任务应随 clearUnusedPreloads 一并取消")

        val delegate = FileOperationHistoryDelegate(
            fileCommandService = NoOpFileCommandService,
            fileRepository = NoOpFileRepository,
        )
        // 连续写入 4 批、每批 4000 条重命名记录（总计 16,000 > 10,000 上限），应裁剪更早批次但仍保持最新可撤销。
        repeat(4) { batchIdx ->
            val renamePairs = (0 until 4_000).map { i ->
                val entry = VFile(
                    id = "f-$batchIdx-$i",
                    name = "old-$i.txt",
                    location = "/tmp/b$batchIdx/old-$i.txt",
                    parentLocation = "/tmp/b$batchIdx",
                    kind = VFileKind.FILE,
                    sizeBytes = 1L,
                    modifiedAtEpochMillis = 0L,
                    hidden = false,
                    capabilities = emptySet(),
                )
                entry to "new-$i.txt"
            }
            delegate.recordBatchRename(renamePairs)
        }
        assertTrue(delegate.state.value.canUndo)
        assertEquals(setOf("/tmp/b3"), delegate.affectedDirectories(redo = false))
    }

    private fun countNamedThreads(name: String): Int {
        return Thread.getAllStackTraces().keys.count { thread -> thread.isAlive && thread.name == name }
    }

    private fun sampleTask(id: String, status: BackgroundTaskStatus): BackgroundTask {
        return BackgroundTask(
            id = id,
            kind = BackgroundTaskKind.COPY,
            title = I18nMessage(MessageKey.MSG_STRING_LITERAL, id),
            status = status,
            detail = I18nMessage(MessageKey.MSG_STRING_LITERAL, id),
        )
    }

    private fun deleteQuietly(root: Path) {
        runCatching {
            if (!Files.exists(root)) return
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { path -> Files.deleteIfExists(path) }
            }
        }
    }

    private object NoOpMaterializer : SystemFileMaterializer {
        override fun supports(entry: VFile): Boolean = false
        override suspend fun materialize(entry: VFile): Result<VFile> = Result.failure(UnsupportedOperationException())
    }

    private object NoOpFileRepository : FileRepository {
        override fun defaultLocation(): String = "/"
        override suspend fun list(location: String): Result<List<VFile>> = Result.success(emptyList())
    }

    private object NoOpFileCommandService : FileCommandService {
        override suspend fun createDirectory(parentLocation: String, name: String): Result<VFile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun createFile(parentLocation: String, name: String): Result<VFile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun rename(entry: VFile, targetName: String): Result<VFile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun delete(entries: List<VFile>): Result<Unit> = Result.success(Unit)

        override suspend fun copy(
            entries: List<VFile>,
            targetDirectoryLocation: String,
            conflictStrategy: TransferConflictStrategy,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun move(
            entries: List<VFile>,
            targetDirectoryLocation: String,
            conflictStrategy: TransferConflictStrategy,
        ): Result<Unit> = Result.success(Unit)
    }
}
