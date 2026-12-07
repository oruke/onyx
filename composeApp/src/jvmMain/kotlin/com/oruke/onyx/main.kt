package com.oruke.onyx

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.window.application
import com.oruke.onyx.app.OnyxLogger
import com.oruke.onyx.app.cache.OnyxStartupPreloader
import com.oruke.onyx.app.cache.PlatformMenuCacheMaintenanceService
import com.oruke.onyx.app.component.RootApplicationRuntime
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.app.component.rememberRootApplicationRuntime
import com.oruke.onyx.app.filesystem.MediaPreviewService
import com.oruke.onyx.app.filesystem.ThumbnailService
import com.oruke.onyx.app.platform.DesktopWindowManager
import com.oruke.onyx.app.platform.JvmProcessMemoryTrimmer
import com.oruke.onyx.app.platform.OnyxSingleInstanceManager
import com.oruke.onyx.app.platform.OnyxSingleInstanceRelay
import com.oruke.onyx.app.platform.OnyxStartupSplash
import com.oruke.onyx.app.platform.OnyxSystemTrayController
import com.oruke.onyx.app.platform.OnyxTrayHandle
import com.oruke.onyx.app.platform.StartupSplashStage
import com.oruke.onyx.app.platform.TrayMenuLabels
import com.oruke.onyx.app.platform.WindowsShortcutAppIdReconciler
import com.oruke.onyx.app.platform.WindowsTaskbarGroupingService
import com.oruke.onyx.app.platform.storage.JvmStorageDeviceService
import com.oruke.onyx.app.storage.OnyxDataDirectories
import com.oruke.onyx.vfs.api.StorageDeviceService
import com.oruke.onyx.ui.theme.OnyxDecoratedWindowTheme
import com.oruke.onyx.ui.theme.OnyxLocaleEnvironment
import kotlinx.coroutines.delay
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.tray_exit_app
import onyx.composeapp.generated.resources.tray_open_app
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.KoinIsolatedContext
import org.koin.compose.getKoin
import kotlin.system.exitProcess

/** 进程主入口启动时间戳（纳秒），用于度量启动各阶段耗时。 */
internal val processStartNanos: Long = System.nanoTime()

/** 纳秒转毫秒换算常量。 */
private const val NANOS_PER_MILLI = 1_000_000L

/** 构建期 AppCDS 训练运行首帧渲染后的短暂稳定等待时长（毫秒），确保主界面与核心服务类全部装载入归档。 */
private const val AOT_TRAINING_SETTLE_DELAY_MILLIS = 1_200L

/**
 * 计算自 `main()` 启动以来经过的毫秒数。
 *
 * @return 启动经过毫秒数。
 */
internal fun startupElapsedMillis(): Long = (System.nanoTime() - processStartNanos) / NANOS_PER_MILLI

/**
 * 启动 Onyx 桌面应用；若本机已有同版本常驻热实例则直接通过本地回环 IPC 毫秒级秒起唤醒并退出当前进程。
 *
 * @param args 命令行启动参数。
 * @return 无返回值。
 */
fun main(args: Array<String>) {
    val isAotTrainingRun = OnyxDataDirectories.isAotTrainingRun()
    if (!isAotTrainingRun && OnyxSingleInstanceManager.tryForwardToRunningInstance(args)) {
        exitProcess(0)
    }
    OnyxDesktopRuntime.start(args, isAotTrainingRun = isAotTrainingRun)
}

/**
 * 承载实际 Compose Desktop 与 Koin 运行时初始化，与 `MainKt` 分离以避免二次秒起转发进程触发重型类验证。
 */
private object OnyxDesktopRuntime {
    /**
     * 初始化日志、启动动画、早期单实例锁与后台预加载器并启动桌面应用窗口。
     *
     * @param args 命令行启动参数。
     * @param isAotTrainingRun 当前进程是否处于 Compose 构建期 AOT/AppCDS 训练运行模式。
     */
    @Suppress("TooGenericExceptionCaught")
    fun start(
        args: Array<String>,
        isAotTrainingRun: Boolean = false,
    ) {
        OnyxLogger.initialize()
        WindowsTaskbarGroupingService.initializeProcessIdentity()
        if (!isAotTrainingRun) {
            WindowsShortcutAppIdReconciler.reconcileInstalledShortcutsAsync()
            OnyxStartupSplash.showIfInteractive(args)
        }
        val singleInstanceRelay = OnyxSingleInstanceRelay()
        OnyxStartupPreloader.start()
        OnyxLogger.info("Startup", "进入 main()，已启动启动动画、早期单实例锁与后台并行预加载")
        try {
            launchOnyxApplication(args, singleInstanceRelay, isAotTrainingRun)
        } catch (failure: Throwable) {
            OnyxStartupSplash.dismiss()
            singleInstanceRelay.close()
            OnyxLogger.error("Startup", "应用启动失败", failure)
            throw failure
        }
    }

    /**
     * 创建 Compose 应用生命周期并装配预热依赖、主题、单实例热驻留服务与多窗口管理器。
     *
     * @param args 命令行启动参数。
     * @param singleInstanceRelay 早期单实例 IPC 中继器。
     * @param isAotTrainingRun 当前进程是否处于构建期 AOT/AppCDS 训练运行模式。
     * @return 无返回值。
     */
    private fun launchOnyxApplication(
        args: Array<String>,
        singleInstanceRelay: OnyxSingleInstanceRelay,
        isAotTrainingRun: Boolean,
    ) = application {
        OnyxStartupSplash.updateStage(StartupSplashStage.INITIALIZING_UI)
        val koinApplication = remember { OnyxStartupPreloader.obtainKoinApplication() }
        DisposableEffect(koinApplication) {
            onDispose {
                koinApplication.close()
            }
        }
        KoinIsolatedContext(context = koinApplication) {
            val koin = getKoin()
            val applicationRuntime = rememberRootApplicationRuntime()
            val appSettings by applicationRuntime.settings.collectAsState()

            OnyxDecoratedWindowTheme(appSettings) {
                val windowManager = remember {
                    DesktopWindowManager(
                        keepPrimaryWindowResident = false,
                        primaryWindowInitiallyVisible = !OnyxSingleInstanceManager.isBackgroundLaunch(args),
                        initialPrimaryLocation = OnyxSingleInstanceManager.extractInitialLocation(args),
                    )
                }
                BindDesktopLifecycleAndTray(
                    applicationRuntime = applicationRuntime,
                    windowManager = windowManager,
                    singleInstanceRelay = singleInstanceRelay,
                    isAotTrainingRun = isAotTrainingRun,
                    onExitApplication = ::exitApplication,
                )
                val openDirectoryInNewWindow = remember(windowManager) {
                    { location: String ->
                        windowManager.openDirectory(location)
                        Unit
                    }
                }
                val closeWindow = remember(windowManager) {
                    { windowId: Long ->
                        if (windowManager.closeWindow(windowId)) exitApplication()
                    }
                }
                val consumePendingOpenLocation = remember(windowManager) {
                    { windowId: Long ->
                        windowManager.consumePendingOpenLocation(windowId)
                    }
                }
                val platformMenuCacheMaintenanceService = remember {
                    koin.get<PlatformMenuCacheMaintenanceService>()
                }
                val storageDeviceService = remember {
                    koin.get<StorageDeviceService>()
                }
                val thumbnailService = remember {
                    koin.get<ThumbnailService>()
                }
                val mediaPreviewService = remember {
                    koin.get<MediaPreviewService>()
                }
                val hasVisibleWindow = windowManager.windows.any { request -> request.visible }

                // 所有窗口隐藏转入托盘常驻时暂停剪贴板、目录校验、盘符轮询并裁剪可重建缓存；
                // 延迟触发一次 GC 与 Windows 工作集回收（唤醒回前台时协程自动取消，不影响响应）。
                LaunchedEffect(hasVisibleWindow) {
                    applicationRuntime.setForegroundActive(hasVisibleWindow)
                    (storageDeviceService as? JvmStorageDeviceService)?.setForegroundActive(hasVisibleWindow)
                    if (!hasVisibleWindow) {
                        applicationRuntime.trimCachesForBackground(
                            thumbnailService = thumbnailService,
                            mediaPreviewService = mediaPreviewService,
                        )
                        JvmProcessMemoryTrimmer.reclaimAfterEnteringBackground()
                    }
                }

                // 仅在前台存在可见窗口时运行平台右键菜单注册表/目录监听，隐藏入托盘后立即释放监听句柄与唤醒循环。
                LaunchedEffect(platformMenuCacheMaintenanceService, hasVisibleWindow) {
                    if (hasVisibleWindow) {
                        platformMenuCacheMaintenanceService.runUntilCancelled()
                    }
                }

                TaskCenterWindow(
                    taskCenter = applicationRuntime.taskCenter,
                    settings = applicationRuntime.settings,
                    resourceLocale = applicationRuntime.resourceLocale,
                    onWindowSizeChanged = { width, height, maximized ->
                        applicationRuntime.updateWindowSize(
                            RootWindowKind.TASK_CENTER,
                            width,
                            height,
                            maximized,
                        )
                    },
                )

                windowManager.windows.forEach { request ->
                    key(request.id) {
                        DesktopFileManagerWindow(
                            request = request,
                            applicationRuntime = applicationRuntime,
                            onOpenDirectoryInNewWindow = openDirectoryInNewWindow,
                            onCloseRequest = closeWindow,
                            onConsumePendingOpenLocation = consumePendingOpenLocation,
                        )
                    }
                }
            }
        }
    }

    /**
     * 绑定桌面系统托盘、单实例 IPC 唤醒回调以及构建期 AppCDS 训练运行的自动退出钩子。
     *
     * @param applicationRuntime 根级应用运行时，用于读取设置与区域文案。
     * @param windowManager 桌面多窗口管理器。
     * @param singleInstanceRelay 早期单实例 IPC 中继器。
     * @param isAotTrainingRun 是否处于 Compose 构建期 AOT/AppCDS 训练运行模式。
     * @param onExitApplication 优雅退出整个桌面应用的回调。
     */
    @Composable
    private fun BindDesktopLifecycleAndTray(
        applicationRuntime: RootApplicationRuntime,
        windowManager: DesktopWindowManager,
        singleInstanceRelay: OnyxSingleInstanceRelay,
        isAotTrainingRun: Boolean,
        onExitApplication: () -> Unit,
    ) {
        val appSettings by applicationRuntime.settings.collectAsState()
        var trayLabels by remember {
            mutableStateOf(
                TrayMenuLabels(
                    openLabel = "Open Onyx",
                    exitLabel = "Exit Onyx",
                ),
            )
        }
        // 仅用极小独立局部子树解析托盘菜单本地化文案，避免语言切换销毁重建 windowManager 与 singleInstanceRelay。
        OnyxLocaleEnvironment(applicationRuntime.resourceLocale) {
            val localizedOpen = stringResource(Res.string.tray_open_app)
            val localizedExit = stringResource(Res.string.tray_exit_app)
            val nextLabels = TrayMenuLabels(openLabel = localizedOpen, exitLabel = localizedExit)
            SideEffect {
                if (trayLabels != nextLabels) {
                    trayLabels = nextLabels
                }
            }
        }
        var trayHandle by remember { mutableStateOf<OnyxTrayHandle?>(null) }

        // 仅当系统托盘真实安装成功且用户开启关闭到托盘时才允许后台驻留，防止无托盘环境下关窗后永远无法唤回。
        SideEffect {
            windowManager.keepPrimaryWindowResident =
                !isAotTrainingRun && appSettings.closeToTray && (trayHandle?.installed == true)
        }
        DisposableEffect(windowManager) {
            if (isAotTrainingRun) {
                onDispose {
                    singleInstanceRelay.close()
                }
            } else {
                singleInstanceRelay.bindWindowCallbacks(
                    onActivate = { location ->
                        windowManager.activatePrimaryWindow(location)
                    },
                    onShutdown = onExitApplication,
                )
                val installedHandle = OnyxSystemTrayController.install(
                    labels = trayLabels,
                    onOpenWindow = { windowManager.activatePrimaryWindow() },
                    onExitApplication = onExitApplication,
                )
                trayHandle = installedHandle
                windowManager.keepPrimaryWindowResident = appSettings.closeToTray && installedHandle.installed
                if (!installedHandle.installed) {
                    windowManager.activatePrimaryWindow()
                }
                onDispose {
                    trayHandle = null
                    installedHandle.close()
                    singleInstanceRelay.close()
                }
            }
        }
        // 构建期 AppCDS 训练运行在首帧渲染与核心类加载稳定后优雅退出，使 HotSpot 写出 app.jsa 归档。
        if (isAotTrainingRun) {
            LaunchedEffect(Unit) {
                withFrameNanos { }
                delay(AOT_TRAINING_SETTLE_DELAY_MILLIS)
                OnyxLogger.info("Startup", "构建期 AppCDS 训练运行完成，正在退出以写出 app.jsa")
                onExitApplication()
            }
        }
        LaunchedEffect(trayHandle, trayLabels) {
            trayHandle?.updateLabels(trayLabels)
        }
    }
}
