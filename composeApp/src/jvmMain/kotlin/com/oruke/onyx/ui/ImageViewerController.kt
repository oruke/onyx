package com.oruke.onyx.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.IntSize
import com.github.panpf.zoomimage.compose.ZoomState
import com.oruke.onyx.app.filesystem.ImageLoadOutcome
import com.oruke.onyx.app.filesystem.ManagedBitmapRegistry
import com.oruke.onyx.core.model.ImageFitMode
import com.oruke.onyx.core.model.VFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 查看器读取原图时允许请求的最大边长。 */
private const val VIEWER_MAX_IMAGE_DIMENSION = 4096

/** 单次快捷缩放步进倍率。 */
private const val VIEWER_ZOOM_STEP_FACTOR = 1.25f

/** 单次图片旋转的角度。 */
private const val VIEWER_ROTATION_STEP_DEGREES = 90

/** 一周完整旋转的角度。 */
private const val VIEWER_FULL_ROTATION_DEGREES = 360

/** 显示加载指示器前的宽限延迟（毫秒），快速本地/缓存切图在阈值内完成时不显示任何 `…` 闪烁。 */
internal const val VIEWER_LOADING_INDICATOR_DELAY_MS = 180L

/** 当前图片就绪后延迟预热相邻图片的防抖时间（毫秒），避免长按方向键连切时浪费解码。 */
private const val VIEWER_PREFETCH_DEBOUNCE_MS = 35L

/** RGBA_8888 单像素字节数。 */
private const val VIEWER_RGBA_BYTES_PER_PIXEL = 4L

/** 当前图片像素体积超过 36 MiB 时跳过相邻预热，避免挤出 72 MiB 大图池中的当前图。 */
private const val VIEWER_PREFETCH_SINGLE_LIMIT_BYTES = 36L * 1024L * 1024L

/** 当前图片像素体积不超过 24 MiB 时同时预热前一张与后一张，否则仅预热下一张。 */
private const val VIEWER_PREFETCH_BOTH_LIMIT_BYTES = 24L * 1024L * 1024L

/** 图片查看器当前已加载图片与原图物理分辨率快照。 */
internal data class ViewerLoadedImageState(
    /** 当前是否正在加载目标图片数据。 */
    val isLoading: Boolean,
    /** 慢加载超过宽限延迟后是否叠加显示轻量加载提示，避免快速切图闪现 `…`。 */
    val showLoadingIndicator: Boolean,
    /** 当前画布应展示的结构化图片结果；切图加载期间保留上一张成功画面，直至新图就绪再原子替换。 */
    val loadOutcome: ImageLoadOutcome?,
    /** 当前 [loadOutcome] 对应的文件位置，用于在新图真正上屏的同一帧同步重置缩放与旋转。 */
    val displayedLocation: String?,
    /** 读取到的原图物理像素分辨率。 */
    val nativeResolution: IntSize?,
) {
    /** 加载成功时的位图实例，失败或尚未就绪时返回 `null`。 */
    val bitmap: ImageBitmap?
        get() = (loadOutcome as? ImageLoadOutcome.Loaded)?.bitmap

    /** 当前已加载位图的逻辑像素尺寸。 */
    val bitmapSize: IntSize?
        get() = bitmap?.let { IntSize(it.width, it.height) }
}

/**
 * 在查看器组合生命周期内加载高清图片、管理 Skia 位图引用计数并读取原图物理分辨率。
 *
 * 切图期间保留上一张已成功显示的位图直至新图解码完成再原子替换，且仅在加载超过
 * [VIEWER_LOADING_INDICATOR_DELAY_MS] 时才展示轻量加载提示，消除每次翻页必现的黑屏与 `…` 闪烁。
 *
 * @param currentFile 当前正在查看的图片文件。
 * @param retryToken 重试递增令牌，变化时强制重新加载。
 * @param loadThumbnail 回退缩略图加载函数。
 * @param readImageSize 原图物理分辨率读取函数。
 * @param loadViewerImage 查看器结构化高清原图加载函数。
 * @return 当前图片的无缝切换加载状态快照。
 */
@Composable
internal fun rememberLoadedViewerImage(
    currentFile: VFile,
    retryToken: Int,
    loadThumbnail: suspend (String, Int) -> ImageBitmap?,
    readImageSize: suspend (VFile) -> IntSize?,
    loadViewerImage: (suspend (VFile, Int) -> ImageLoadOutcome)?,
): ViewerLoadedImageState {
    var isLoading by remember { mutableStateOf(true) }
    var showLoadingIndicator by remember { mutableStateOf(false) }
    var displayedOutcome by remember { mutableStateOf<ImageLoadOutcome?>(null) }
    var displayedLocation by remember { mutableStateOf<String?>(null) }
    var displayedResolution by remember { mutableStateOf<IntSize?>(null) }
    var activeGeneration by remember { mutableLongStateOf(0L) }

    LaunchedEffect(currentFile.location, currentFile.modifiedAtEpochMillis, currentFile.sizeBytes, retryToken) {
        val myGeneration = activeGeneration + 1L
        activeGeneration = myGeneration
        isLoading = true
        // 若用户是在错误卡片上点击“重试”，立即显示加载反馈；普通翻页则延迟显示以避免快速切图闪烁。
        val isRetryingError = retryToken > 0 &&
            displayedLocation == currentFile.location &&
            displayedOutcome !is ImageLoadOutcome.Loaded
        showLoadingIndicator = isRetryingError
        val indicatorJob = if (isRetryingError) {
            null
        } else {
            launch {
                delay(VIEWER_LOADING_INDICATOR_DELAY_MS)
                if (activeGeneration == myGeneration) {
                    showLoadingIndicator = true
                }
            }
        }
        val resolutionDeferred = async {
            runCatching { readImageSize(currentFile) }.getOrNull()
        }
        try {
            val nextOutcome = if (loadViewerImage != null) {
                loadViewerImage(currentFile, VIEWER_MAX_IMAGE_DIMENSION)
            } else {
                val loaded = loadThumbnail(currentFile.location, VIEWER_MAX_IMAGE_DIMENSION)
                if (loaded != null) ImageLoadOutcome.Loaded(loaded) else ImageLoadOutcome.DecodeFailed()
            }
            val nextResolution = resolutionDeferred.await()
            if (activeGeneration == myGeneration) {
                displayedOutcome = nextOutcome
                displayedLocation = currentFile.location
                displayedResolution = nextResolution
            }
        } finally {
            indicatorJob?.cancel()
            resolutionDeferred.cancel()
            if (activeGeneration == myGeneration) {
                isLoading = false
                showLoadingIndicator = false
            }
        }
    }

    val bitmap = (displayedOutcome as? ImageLoadOutcome.Loaded)?.bitmap
    DisposableEffect(bitmap) {
        if (bitmap != null) {
            ManagedBitmapRegistry.retain(bitmap)
        }
        onDispose {
            if (bitmap != null) {
                ManagedBitmapRegistry.release(bitmap)
            }
        }
    }

    return ViewerLoadedImageState(
        isLoading = isLoading,
        showLoadingIndicator = showLoadingIndicator,
        loadOutcome = displayedOutcome,
        displayedLocation = displayedLocation,
        nativeResolution = displayedResolution,
    )
}

/**
 * 当前图片完成渲染后在后台静默预热相邻图片（优先下一张，内存充裕时再预热上一张）进入查看器大图缓存，
 * 让连续翻页命中内存缓存做到毫秒级零闪烁切换。
 *
 * @param allImages 当前目录可浏览的图片列表。
 * @param currentIndex 当前展示图片在 [allImages] 中的索引。
 * @param isCurrentLoading 当前图片是否仍在解码，加载期间不启动预热以防抢占解码信号量。
 * @param currentBitmap 当前已展示位图，用于评估是否仍有足够缓存空间承载相邻大图。
 * @param loadViewerImage 查看器结构化高清原图加载函数。
 */
@Suppress("TooGenericExceptionCaught") // 后台预热属机会性优化，非取消异常静默吞掉，真实错误留待用户切入时显式展示。
@Composable
internal fun rememberImageViewerPrefetch(
    allImages: List<VFile>,
    currentIndex: Int,
    isCurrentLoading: Boolean,
    currentBitmap: ImageBitmap?,
    loadViewerImage: (suspend (VFile, Int) -> ImageLoadOutcome)?,
) {
    LaunchedEffect(allImages, currentIndex, isCurrentLoading, loadViewerImage) {
        if (isCurrentLoading || loadViewerImage == null || allImages.size <= 1) return@LaunchedEffect
        val bitmapBytes = currentBitmap?.let { bmp ->
            bmp.width.toLong() * bmp.height.toLong() * VIEWER_RGBA_BYTES_PER_PIXEL
        } ?: 0L
        if (bitmapBytes > VIEWER_PREFETCH_SINGLE_LIMIT_BYTES) return@LaunchedEffect
        delay(VIEWER_PREFETCH_DEBOUNCE_MS)
        val targets = buildList {
            allImages.getOrNull(currentIndex + 1)?.let(::add)
            if (bitmapBytes <= VIEWER_PREFETCH_BOTH_LIMIT_BYTES) {
                allImages.getOrNull(currentIndex - 1)?.let(::add)
            }
        }
        targets.forEach { neighbor ->
            try {
                loadViewerImage(neighbor, VIEWER_MAX_IMAGE_DIMENSION)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // 预热失败不影响当前浏览，用户真实切到该图时会展示结构化错误卡片。
            }
        }
    }
}

/**
 * 管理图片查看器的防漂移缩放、适应窗口、1:1 原图尺寸及旋转命令执行。
 */
internal class ImageViewerTransformController(
    /** ZoomImage 缩放状态实例。 */
    private val zoomState: ZoomState,
    /** 执行缩放与旋转动画的协程作用域。 */
    private val coroutineScope: CoroutineScope,
    /** 同步缩放倍率到业务状态的回调。 */
    private val onSetZoom: (Float) -> Unit,
    /** 同步视图适配模式到业务状态的回调。 */
    private val onSetFitMode: (ImageFitMode) -> Unit,
    /** 同步旋转方向到业务状态的回调。 */
    private val onRotate: (Boolean) -> Unit,
) {
    /** 尚未播完动画的目标缩放倍率，避免连续按键读取陈旧动画帧。 */
    private var pendingTargetScale: Float? = null

    /**
     * 切换图片时清空未完成的缩放目标并复位 ZoomImage 变换矩阵。
     */
    suspend fun resetForNewImage() {
        pendingTargetScale = null
        zoomState.zoomable.reset()
    }

    /**
     * 按步进系数放大当前图片。
     */
    fun zoomIn() {
        applyZoomStep(VIEWER_ZOOM_STEP_FACTOR)
    }

    /**
     * 按步进系数缩小当前图片。
     */
    fun zoomOut() {
        applyZoomStep(1f / VIEWER_ZOOM_STEP_FACTOR)
    }

    /**
     * 将图片缩放至完整适应当前视口大小。
     */
    fun fitWindow() {
        val target = zoomState.zoomable.minScale
        pendingTargetScale = target
        coroutineScope.launch {
            zoomState.zoomable.scale(targetScale = target, animated = true)
            if (pendingTargetScale == target) pendingTargetScale = null
            onSetFitMode(ImageFitMode.FIT_WINDOW)
        }
    }

    /**
     * 将图片缩放至真实 1:1 原图物理像素大小。
     *
     * @param actualSizeScale 预先计算好的真实 1:1 目标倍率。
     */
    fun actualSize(actualSizeScale: Float) {
        pendingTargetScale = actualSizeScale
        coroutineScope.launch {
            zoomState.zoomable.scale(targetScale = actualSizeScale, animated = true)
            if (pendingTargetScale == actualSizeScale) pendingTargetScale = null
            onSetFitMode(ImageFitMode.ACTUAL_SIZE)
        }
    }

    /**
     * 顺时针或逆时针旋转图片 90 度。
     *
     * @param clockwise 为 `true` 时顺时针旋转，否则逆时针旋转。
     */
    fun rotate(clockwise: Boolean) {
        pendingTargetScale = null
        coroutineScope.launch {
            val delta = if (clockwise) VIEWER_ROTATION_STEP_DEGREES else -VIEWER_ROTATION_STEP_DEGREES
            val rotation = (
                zoomState.zoomable.transform.rotation.toInt() + delta + VIEWER_FULL_ROTATION_DEGREES
                ) % VIEWER_FULL_ROTATION_DEGREES
            zoomState.zoomable.rotate(rotation)
            onRotate(clockwise)
        }
    }

    /**
     * 基于防漂移目标倍率计算并应用单步缩放动画。
     *
     * @param factor 单次缩放乘数因子。
     */
    private fun applyZoomStep(factor: Float) {
        val target = resolveNextStepZoomScale(
            currentScale = zoomState.zoomable.transform.scaleX,
            pendingTargetScale = pendingTargetScale,
            factor = factor,
            minScale = zoomState.zoomable.minScale,
            maxScale = zoomState.zoomable.maxScale,
        )
        pendingTargetScale = target
        coroutineScope.launch {
            zoomState.zoomable.scale(targetScale = target, animated = true)
            if (pendingTargetScale == target) pendingTargetScale = null
            onSetZoom(target)
        }
    }
}

/**
 * 创建与当前图片路径绑定的 [ImageViewerTransformController]。
 *
 * @param imageKey 当前图片唯一位置标识，切换图片时自动复位变换状态。
 * @param zoomState ZoomImage 缩放状态。
 * @param onSetZoom 缩放倍率同步回调。
 * @param onSetFitMode 视图适配模式同步回调。
 * @param onRotate 旋转方向同步回调。
 * @return 与当前组合绑定的变换控制器。
 */
@Composable
internal fun rememberImageViewerTransformController(
    imageKey: String,
    zoomState: ZoomState,
    onSetZoom: (Float) -> Unit,
    onSetFitMode: (ImageFitMode) -> Unit,
    onRotate: (Boolean) -> Unit,
): ImageViewerTransformController {
    val coroutineScope = rememberCoroutineScope()
    val controller = remember(zoomState, coroutineScope, onSetZoom, onSetFitMode, onRotate) {
        ImageViewerTransformController(
            zoomState = zoomState,
            coroutineScope = coroutineScope,
            onSetZoom = onSetZoom,
            onSetFitMode = onSetFitMode,
            onRotate = onRotate,
        )
    }
    LaunchedEffect(imageKey, controller) {
        controller.resetForNewImage()
    }
    return controller
}

/**
 * 分发图片查看器全局快捷键到统一的工具栏动作集合。
 *
 * @param event 拦截到的键盘预览事件。
 * @param actions 图片查看器统一交互回调集合。
 * @return 若快捷键已被查看器消费则返回 `true`，否则返回 `false`。
 */
internal fun handleImageViewerKeyEvent(
    event: KeyEvent,
    actions: ImageViewerToolbarActions,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val handler: (() -> Unit)? = when (event.key) {
        Key.Escape -> actions.onClose
        Key.DirectionRight -> actions.onNext
        Key.DirectionLeft -> actions.onPrevious
        Key.Equals, Key.NumPadAdd -> actions.onZoomIn
        Key.Minus, Key.NumPadSubtract -> actions.onZoomOut
        Key.Zero, Key.NumPad0 -> actions.onFitWindow
        Key.One, Key.NumPad1 -> actions.onActualSize
        Key.R -> if (event.isShiftPressed) actions.onRotateCcw else actions.onRotateCw
        else -> null
    }
    if (handler == null) return false
    handler()
    return true
}
