@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.oruke.onyx.app.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import com.oruke.onyx.app.component.RootWindowKind
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.ui.theme.OnyxDecoratedWindowTheme
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.math.abs
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import org.jetbrains.jewel.window.DecoratedWindow
import org.jetbrains.jewel.window.TitleBar
import org.jetbrains.jewel.window.newFullscreenControls

/**
 * 桌面窗口状态管理测试，覆盖图片查看器默认标准最大化、还原浮动持久化隔离、关闭后居中重置以及精简运行时回归闭环。
 */
class DesktopWindowStatesTest {
    /** 验证图片查看器初始即默认标准最大化且浮动位置居中，调整浮动尺寸后关闭重开仍恢复最大化与居中定位。 */
    @Test
    fun imageViewerDefaultsToMaximizedPreservesFloatingSizeAndCentersOnClose() =
        runDesktopComposeUiTest(width = 400, height = 300) {
            var settings by mutableStateOf(
                OnyxSettings(
                    imageViewerWindowWidth = 1280,
                    imageViewerWindowHeight = 760,
                    imageViewerWindowMaximized = true,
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
            assertEquals(WindowPlacement.Maximized, states.imageViewer.placement)
            assertEquals(DpSize(1280.dp, 760.dp), states.imageViewer.size)
            assertEquals(WindowPosition.Aligned(Alignment.Center), states.imageViewer.position)

            // 1. 打开图片查看器（处于默认标准最大化）：不触发浮动宽高覆写
            imageViewerVisible = true
            waitForIdle()
            assertEquals(WindowPlacement.Maximized, states.imageViewer.placement)
            assertEquals(emptyList(), sizeEvents)

            // 2. 用户点击标题栏还原并拖拽调整浮动尺寸与位置：应正常回写新的浮动宽高
            states.imageViewer.placement = WindowPlacement.Floating
            states.imageViewer.position = WindowPosition.Absolute(40.dp, 40.dp)
            states.imageViewer.size = DpSize(1024.dp, 680.dp)
            waitForIdle()
            assertEquals(1024, settings.imageViewerWindowWidth)
            assertEquals(680, settings.imageViewerWindowHeight)
            assertEquals(false, settings.imageViewerWindowMaximized)

            // 3. 关闭图片查看器后自动重置为标准最大化与居中恢复位，同时保留刚保存的浮动宽高
            imageViewerVisible = false
            waitForIdle()
            assertEquals(WindowPlacement.Maximized, states.imageViewer.placement)
            assertEquals(WindowPosition.Aligned(Alignment.Center), states.imageViewer.position)
            assertEquals(DpSize(1024.dp, 680.dp), states.imageViewer.size)
        }

    /**
     * 验证 `composeApp/build.gradle.kts` 声明的精简运行时模块集合足以支撑 Jewel 全屏标题栏与核心协议依赖，
     * 防止打包后精简 Runtime 缺失 `jdk.unsupported` 导致打开全屏图片查看器时抛出 `MacUtil` 初始化异常。
     */
    @Test
    fun packagedRuntimeModulesSupportJewelFullscreenAndCoreDependencies() {
        val buildScriptPath = resolveComposeAppBuildScript()
        val declaredModules = extractDeclaredRuntimeModules(buildScriptPath.readText())
        val requiredModules = listOf(
            "java.sql",
            "jdk.unsupported",
            "java.management",
            "java.security.jgss",
            "java.naming",
        )
        requiredModules.forEach { moduleName ->
            assertTrue(
                moduleName in declaredModules,
                "composeApp/build.gradle.kts 必须显式声明打包运行时模块 $moduleName，实际声明=$declaredModules",
            )
        }

        val effectiveLimitModules = (PACKAGED_RUNTIME_BASE_MODULES + declaredModules).distinct().joinToString(",")
        val probeResult = runLimitedModulesRuntimeProbe(effectiveLimitModules)
        assertEquals(
            0,
            probeResult.exitCode,
            "精简模块运行时（--limit-modules $effectiveLimitModules）探针执行失败：\n${probeResult.output}",
        )
        assertTrue(
            probeResult.output.contains(PACKAGED_RUNTIME_PROBE_OK),
            "精简模块运行时探针未输出成功标记：\n${probeResult.output}",
        )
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

/** 精简运行时探针子进程执行结果。 */
private data class RuntimeProbeResult(
    /** 进程退出码。 */
    val exitCode: Int,
    /** 合并后的标准输出与标准错误文本。 */
    val output: String,
)

/** 精简运行时子进程探针成功标记。 */
private const val PACKAGED_RUNTIME_PROBE_OK = "PACKAGED_RUNTIME_PROBE_OK"

/** 精简运行时子进程最大等待秒数。 */
private const val RUNTIME_PROBE_TIMEOUT_SECONDS = 30L

/** Compose Desktop `jpackage` 默认静态推导出的基础运行时模块集合。 */
private val PACKAGED_RUNTIME_BASE_MODULES = listOf(
    "java.base",
    "java.datatransfer",
    "java.xml",
    "java.prefs",
    "java.desktop",
    "java.logging",
    "java.transaction.xa",
    "jdk.crypto.ec",
)

/**
 * 定位 `composeApp/build.gradle.kts` 构建脚本路径（兼容从仓库根目录或 `composeApp` 子目录启动测试）。
 *
 * @return 解析后的构建脚本绝对路径。
 */
private fun resolveComposeAppBuildScript(): Path {
    val candidates = listOf(
        Path.of("build.gradle.kts"),
        Path.of("composeApp", "build.gradle.kts"),
    )
    return candidates
        .map { candidate -> candidate.toAbsolutePath().normalize() }
        .first { path -> path.exists() }
}

/**
 * 从 `composeApp/build.gradle.kts` 中解析 `nativeDistributions.modules(...)` 显式声明的模块名集合。
 *
 * @param scriptText 构建脚本全文。
 * @return 声明的 JDK 模块名集合。
 */
private fun extractDeclaredRuntimeModules(scriptText: String): Set<String> {
    val modulesBlockRegex = Regex("""modules\s*\(([^)]*)\)""", setOf(RegexOption.DOT_MATCHES_ALL))
    val stringLiteralRegex = Regex(""""([^"]+)"""")
    return modulesBlockRegex.findAll(scriptText)
        .flatMap { block -> stringLiteralRegex.findAll(block.groupValues[1]) }
        .map { match -> match.groupValues[1] }
        .toSet()
}

/**
 * 在模拟打包产物的 `--limit-modules` 受限 JVM 子进程中执行 Jewel 全屏与核心模块加载探针。
 *
 * 使用 `@argfile` 传递 classpath，避免 Windows 下长依赖路径触及命令行长度上限。
 *
 * @param limitModules 逗号分隔的受限模块列表。
 * @return 子进程退出码与输出文本。
 */
private fun runLimitedModulesRuntimeProbe(limitModules: String): RuntimeProbeResult {
    val javaHome = Path.of(System.getProperty("java.home"))
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val javaExecutable = javaHome.resolve("bin").resolve(if (isWindows) "java.exe" else "java")
    val classpath = System.getProperty("java.class.path")
    val argFile = Files.createTempFile("onyx-runtime-probe-", ".args")
    try {
        val escapedClasspath = classpath.replace("\\", "\\\\").replace("\"", "\\\"")
        Files.writeString(
            argFile,
            "--limit-modules\n$limitModules\n-cp\n\"$escapedClasspath\"\n",
        )
        val process = ProcessBuilder(
            javaExecutable.toString(),
            "@${argFile.toAbsolutePath()}",
            PackagedRuntimeJewelFullscreenProbe::class.java.name,
        )
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { reader -> reader.readText() }
        val finished = process.waitFor(RUNTIME_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return RuntimeProbeResult(exitCode = -1, output = "探针进程超时：\n$output")
        }
        return RuntimeProbeResult(exitCode = process.exitValue(), output = output)
    } finally {
        Files.deleteIfExists(argFile)
    }
}

/**
 * 供 `--limit-modules` 受限子进程执行的验证入口，实测精简运行时可安全初始化 Jewel 全屏路径及关键模块类，
 * 并在具备桌面显示环境时真实挂载全屏 `DecoratedWindow` + `TitleBar` 完成渲染、切回浮动与安全关闭全链路。
 */
internal object PackagedRuntimeJewelFullscreenProbe {
    /** 全屏首帧渲染后等待切回窗口化模式的毫秒数。 */
    private const val FULLSCREEN_SETTLE_DELAY_MS = 300L

    /** 窗口卸载后等待退出应用的毫秒数。 */
    private const val UNMOUNT_SETTLE_DELAY_MS = 150L

    /** 默认浮动窗口测试宽度（dp）。 */
    private const val PROBE_FLOATING_WIDTH_DP = 1000

    /** 默认浮动窗口测试高度（dp）。 */
    private const val PROBE_FLOATING_HEIGHT_DP = 640

    /** 浮动还原窗口中心点与屏幕工作区中心允许的最大偏差（像素）。 */
    private const val CENTER_TOLERANCE_PX = 80

    /** 浮动还原窗口宽高与预期尺寸允许的最大偏差（像素）。 */
    private const val SIZE_TOLERANCE_PX = 60

    /**
     * 加载 Jewel `MacUtil` 与各协议运行时依赖类，并在非 headless 环境下依次演练：
     * 1. 图片查看器默认标准最大化打开 -> 模拟点击标题栏还原按钮 -> 验证不进入独占全屏且浮动窗口稳定居中；
     * 2. 受限模块运行时中全屏 `DecoratedWindow` + `TitleBar` 排版与卸载无 `MacUtil` 崩溃。
     *
     * @param args 命令行参数（未使用）。
     */
    @JvmStatic
    fun main(args: Array<String>) {
        // 1. 验证 Jewel 全屏标题栏路径触发的 MacUtil / UnsafeAccessing 初始化不再抛出 NoClassDefFoundError
        Class.forName("org.jetbrains.jewel.window.utils.macos.MacUtil")
        // 2. 验证精简运行时中各关键依赖模块（SQLite、Ktor、jcifs-ng、BouncyCastle）均可用
        Class.forName("java.sql.DriverManager")
        Class.forName("java.lang.management.ManagementFactory")
        Class.forName("org.ietf.jgss.GSSManager")
        Class.forName("javax.naming.Context")

        if (!GraphicsEnvironment.isHeadless()) {
            verifyRealMaximizedAndRestoreCentering()
            verifyRealFullscreenDecoratedWindowLifecycle()
        }
        println(PACKAGED_RUNTIME_PROBE_OK)
        exitProcess(0)
    }

    /**
     * 真实模拟图片查看器以标准最大化打开并点击标题栏还原按钮后的实际几何位置与尺寸，
     * 确保既不触发独占全屏遮挡任务栏，还原后也稳定落在屏幕居中而非乱跳。
     */
    private fun verifyRealMaximizedAndRestoreCentering() {
        val uncaught = AtomicReference<Throwable?>(null)
        Thread.setDefaultUncaughtExceptionHandler { _, throwable -> uncaught.compareAndSet(null, throwable) }
        var restoredFailure: String? = null
        application(exitProcessOnExit = false) {
            var visible by remember { mutableStateOf(true) }
            val windowState = remember {
                WindowState(
                    placement = WindowPlacement.Maximized,
                    size = DpSize(PROBE_FLOATING_WIDTH_DP.dp, PROBE_FLOATING_HEIGHT_DP.dp),
                    position = WindowPosition.Aligned(Alignment.Center),
                )
            }
            OnyxDecoratedWindowTheme(OnyxSettings()) {
                if (visible) {
                    DecoratedWindow(
                        onCloseRequest = { visible = false },
                        title = "Onyx Maximized Restore Probe",
                        state = windowState,
                    ) {
                        EnsureInitialMaximizedPlacement(
                            window = window,
                            windowState = windowState,
                            shouldStartMaximized = true,
                            cloakUntilReady = true,
                        )
                        TitleBar { _ -> Box(Modifier.fillMaxSize()) }
                        Box(Modifier.fillMaxSize())
                        LaunchedEffect(Unit) {
                            repeat(12) {
                                if (window.isShowing && (window.extendedState and Frame.MAXIMIZED_BOTH) != 0) {
                                    return@repeat
                                }
                                delay(100)
                            }
                            delay(FULLSCREEN_SETTLE_DELAY_MS)
                            val maxBounds = window.bounds
                            val fullScreenWindow = window.graphicsConfiguration?.device?.fullScreenWindow
                            val isMaximized = (window.extendedState and Frame.MAXIMIZED_BOTH) != 0
                            val darkSurfaceApplied =
                                window.background == java.awt.Color.BLACK &&
                                    window.contentPane?.background == java.awt.Color.BLACK
                            println(
                                "MAXIMIZED_STAGE isVisible=${window.isVisible} bounds=$maxBounds " +
                                    "extendedState=${window.extendedState} statePlacement=${windowState.placement} " +
                                    "fullScreen=$fullScreenWindow darkSurface=$darkSurfaceApplied",
                            )
                            if (fullScreenWindow != null) {
                                restoredFailure = "标准最大化不应触发独占全屏: $fullScreenWindow"
                            } else if (!darkSurfaceApplied) {
                                restoredFailure =
                                    "图片查看器原生底色未设为纯黑: bg=${window.background} content=${window.contentPane?.background}"
                            } else if (!isMaximized) {
                                restoredFailure = "窗口未进入标准最大化状态: extendedState=${window.extendedState}"
                            } else {
                                // 模拟用户点击 Windows 标题栏右上角还原按钮（❐）
                                window.extendedState = Frame.NORMAL
                                delay(FULLSCREEN_SETTLE_DELAY_MS)
                                val workArea = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                                val restored = window.bounds
                                val expectedCx = workArea.x + workArea.width / 2
                                val expectedCy = workArea.y + workArea.height / 2
                                val actualCx = restored.x + restored.width / 2
                                val actualCy = restored.y + restored.height / 2
                                println(
                                    "RESTORED_STAGE bounds=$restored workArea=$workArea " +
                                        "centerDelta=(${actualCx - expectedCx}, ${actualCy - expectedCy})",
                                )
                                if (abs(actualCx - expectedCx) > CENTER_TOLERANCE_PX ||
                                    abs(actualCy - expectedCy) > CENTER_TOLERANCE_PX
                                ) {
                                    restoredFailure =
                                        "还原后未居中: restored=$restored workArea=$workArea"
                                } else if (abs(restored.width - PROBE_FLOATING_WIDTH_DP) > SIZE_TOLERANCE_PX ||
                                    abs(restored.height - PROBE_FLOATING_HEIGHT_DP) > SIZE_TOLERANCE_PX
                                ) {
                                    restoredFailure =
                                        "还原后尺寸异常: restored=$restored expected=${PROBE_FLOATING_WIDTH_DP}x" +
                                        "$PROBE_FLOATING_HEIGHT_DP"
                                }
                            }
                            visible = false
                        }
                    }
                } else {
                    LaunchedEffect(Unit) {
                        delay(UNMOUNT_SETTLE_DELAY_MS)
                        exitApplication()
                    }
                }
            }
        }
        uncaught.get()?.let { failure -> throw failure }
        restoredFailure?.let { message -> error(message) }
    }

    /**
     * 在受限模块运行时中真实启动一个默认全屏的 Jewel `DecoratedWindow` + `TitleBar`，
     * 依次验证全屏首帧排版、切回浮动模式、卸载销毁全流程无 `MacUtil` 或 `layout state is not idle` 异常。
     */
    private fun verifyRealFullscreenDecoratedWindowLifecycle() {
        val uncaught = AtomicReference<Throwable?>(null)
        Thread.setDefaultUncaughtExceptionHandler { _, throwable -> uncaught.compareAndSet(null, throwable) }
        application(exitProcessOnExit = false) {
            var visible by remember { mutableStateOf(true) }
            val windowState = remember { WindowState(placement = WindowPlacement.Fullscreen) }
            OnyxDecoratedWindowTheme(OnyxSettings()) {
                if (visible) {
                    DecoratedWindow(
                        onCloseRequest = { visible = false },
                        title = "Onyx Fullscreen Probe",
                        state = windowState,
                    ) {
                        TitleBar(modifier = Modifier.newFullscreenControls()) { _ ->
                            Box(Modifier.fillMaxSize())
                        }
                        Box(Modifier.fillMaxSize())
                        LaunchedEffect(Unit) {
                            delay(FULLSCREEN_SETTLE_DELAY_MS)
                            windowState.placement = WindowPlacement.Floating
                            delay(UNMOUNT_SETTLE_DELAY_MS)
                            visible = false
                        }
                    }
                } else {
                    LaunchedEffect(Unit) {
                        delay(UNMOUNT_SETTLE_DELAY_MS)
                        exitApplication()
                    }
                }
            }
        }
        uncaught.get()?.let { failure -> throw failure }
    }
}
