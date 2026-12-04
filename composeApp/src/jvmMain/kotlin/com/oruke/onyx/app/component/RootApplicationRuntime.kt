package com.oruke.onyx.app.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.oruke.onyx.app.OnyxLogger
import com.oruke.onyx.app.cache.OnyxStartupPreloader
import com.oruke.onyx.app.component.delegate.ClipboardManager
import com.oruke.onyx.app.component.delegate.SessionManager
import com.oruke.onyx.app.component.delegate.TaskOrchestrator
import com.oruke.onyx.app.filesystem.ManagedBitmapRegistry
import com.oruke.onyx.app.filesystem.MediaPreviewService
import com.oruke.onyx.app.filesystem.ThumbnailService
import com.oruke.onyx.app.platform.JvmApplicationLocaleController
import com.oruke.onyx.app.filesystem.JvmTextClipboardService
import com.oruke.onyx.app.filesystem.VfsPathService
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.ui.SystemFileIconLoader
import com.oruke.onyx.ui.SystemMenuIconBitmapLoader
import com.oruke.onyx.vfs.api.SessionRepository
import com.oruke.onyx.vfs.api.SettingsRepository
import com.oruke.onyx.vfs.api.TaskPersistenceRepository
import com.oruke.onyx.vfs.api.TextClipboardService
import com.oruke.onyx.vfs.api.FileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.compose.getKoin

/**
 * 所有文件管理器窗口共享的应用级运行时。
 *
 * 后台任务不能随任意单个窗口销毁，剪贴板与设置也必须在窗口之间保持一致。
 */
internal class RootApplicationRuntime(
    /** 应用级协程作用域。 */
    private val scope: CoroutineScope,
    /** 所有窗口共享的后台任务编排器。 */
    val taskOrchestrator: TaskOrchestrator,
    /** 所有窗口共享的文件剪贴板。 */
    val clipboardManager: ClipboardManager,
    /** 所有窗口共享的设置与会话持久化管理器。 */
    val sessionManager: SessionManager,
    /** 所有窗口共享的即时设置状态。 */
    val settings: MutableStateFlow<OnyxSettings>,
    /** 统一系统文本剪贴板服务。 */
    textClipboardService: TextClipboardService = JvmTextClipboardService(),
) {
    /** 所有窗口共享的目录内容存储，按实际依赖首次创建。 */
    private var sharedDirectoryStore: com.oruke.onyx.shared.filesystem.DirectoryContentStore? = null

    /** 当前是否存在任意可见窗口；为 `false` 表示所有窗口已隐藏到托盘进入低功耗热驻留。 */
    private val mutableForeground = MutableStateFlow(true)

    /** 供剪贴板、目录校验等应用级后台循环共享的前台活跃态流。 */
    val isForeground: StateFlow<Boolean> = mutableForeground.asStateFlow()

    /**
     * 获取应用级目录存储，窗口关闭不会终止其他窗口的观察和读取。
     * @param repository 当前应用统一文件仓储。
     * @param pathService 统一路径解析服务。
     * @return 当前应用唯一目录内容存储。
     */
    fun directories(repository: FileRepository, pathService: VfsPathService):
        com.oruke.onyx.shared.filesystem.DirectoryContentStore {
        return sharedDirectoryStore ?: com.oruke.onyx.shared.filesystem.DirectoryContentStore(
            repository,
            scope,
            com.oruke.onyx.app.filesystem.JvmDirectoryObservationService(
                pathService = pathService,
                isForeground = isForeground,
            ),
        ).also { sharedDirectoryStore = it }
    }
    /** 唯一负责更新 JVM 资源语言的应用级控制器。 */
    private val localeController = JvmApplicationLocaleController(settings)

    /** 已完成语言环境切换的共享资源更新信号。 */
    val resourceLocale = localeController.appliedLocale

    init {
        // 在恢复设置和创建窗口前绑定唯一语言入口，旧窗口重组不能覆盖最新偏好。
        localeController.bind(scope)
        clipboardManager.bind(scope, isForeground)
    }

    /**
     * 更新应用级前台活跃状态，驱动剪贴板监控与目录定期校验在后台托盘驻留时自动休眠。
     *
     * @param active 是否仍有任意可见的文件管理器窗口。
     */
    fun setForegroundActive(active: Boolean) {
        mutableForeground.value = active
    }

    /**
     * 当所有窗口隐藏到系统托盘后主动清理可重建的位图与历史目录缓存，降低常驻堆与原生 Skia 内存占用。
     *
     * @param thumbnailService 缩略图与看图器位图缓存服务。
     * @param mediaPreviewService 音视频抽帧与元数据缓存服务。
     */
    fun trimCachesForBackground(
        thumbnailService: ThumbnailService,
        mediaPreviewService: MediaPreviewService,
    ) {
        thumbnailService.clearCache()
        mediaPreviewService.clearCache()
        sharedDirectoryStore?.trimInactiveCaches()
        OnyxStartupPreloader.clearUnusedPreloads()
        SystemFileIconLoader.trimInstanceCache()
        SystemMenuIconBitmapLoader.clearCache()
        // 必须在清空全部位图缓存之后刷清延迟关闭队列，确保图标与缩略图原生 Skia 像素一次释放完毕。
        ManagedBitmapRegistry.flushPendingCloses()
        OnyxLogger.info("Startup", "应用进入后台热驻留，已暂停后台轮询并释放可重建位图与历史目录缓存")
    }

    /** 所有窗口共享的任务中心，不随任何单个文件管理器窗口关闭。 */
    val taskCenter: TaskCenterComponent = DefaultTaskCenterComponent(
        taskOrchestrator = taskOrchestrator,
        settings = settings,
        onUpdateAutoCloseWhenFinished = ::updateTaskCenterAutoClose,
        textClipboardService = textClipboardService,
        componentScope = scope,
    )

    /**
     * 更新任务窗口完成后自动关闭偏好并持久化到设置存储。
     *
     * @param enabled 是否启用自动关闭。
     */
    fun updateTaskCenterAutoClose(enabled: Boolean) {
        val next = settings.value.copy(autoCloseTaskCenterWhenFinished = enabled)
        if (next == settings.value) return
        settings.value = next
        scope.launch {
            sessionManager.saveSettings(next)
        }
    }

    /**
     * 更新应用级独立窗口（如任务中心）尺寸与最大化状态并持久化到设置存储。
     *
     * @param windowKind 目标窗口类型。
     * @param width 窗口逻辑宽度。
     * @param height 窗口逻辑高度。
     * @param maximized 窗口是否处于最大化状态。
     */
    fun updateWindowSize(
        windowKind: RootWindowKind,
        width: Int,
        height: Int,
        maximized: Boolean? = null,
    ) {
        val next = settings.value.withWindowSize(
            RootIntent.UpdateWindowSize(windowKind, width, height, maximized),
        )
        if (next == settings.value) return
        settings.value = next
        scope.launch {
            sessionManager.saveSettings(next)
        }
    }

    /**
     * 结束应用级后台工作。
     *
     * @return 无返回值。
     */
    fun close() {
        scope.cancel()
    }
}

/**
 * 创建并按 Compose 应用生命周期管理共享根运行时。
 *
 * @return 当前应用实例唯一的共享运行时。
 */
@Composable
internal fun rememberRootApplicationRuntime(): RootApplicationRuntime {
    val koin = getKoin()
    val runtime = remember {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        RootApplicationRuntime(
            scope = scope,
            taskOrchestrator = TaskOrchestrator(
                scope = scope,
                taskRepository = koin.get<TaskPersistenceRepository>(),
            ),
            clipboardManager = ClipboardManager(koin.get<FileRepository>(), koin.get<VfsPathService>()),
            sessionManager = SessionManager(
                settingsRepository = koin.get<SettingsRepository>(),
                sessionRepository = koin.get<SessionRepository>(),
            ),
            settings = MutableStateFlow(OnyxSettings()),
            textClipboardService = koin.get<TextClipboardService>(),
        )
    }
    DisposableEffect(runtime) {
        onDispose(runtime::close)
    }
    return runtime
}
