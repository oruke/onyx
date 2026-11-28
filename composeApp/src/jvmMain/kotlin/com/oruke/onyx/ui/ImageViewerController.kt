package com.oruke.onyx.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 查看器读取原图时允许请求的最大边长。 */
private const val VIEWER_MAX_IMAGE_DIMENSION = 4096

/** 单次快捷缩放步进倍率。 */
private const val VIEWER_ZOOM_STEP_FACTOR = 1.25f

/** 单次图片旋转的角度。 */
private const val VIEWER_ROTATION_STEP_DEGREES = 90

/** 一周完整旋转的角度。 */
private const val VIEWER_FULL_ROTATION_DEGREES = 360

/** 图片查看器当前已加载图片与原图物理分辨率快照。 */
internal data class ViewerLoadedImageState(
    /** 当前是否正在加载图片数据。 */
    val isLoading: Boolean,
    /** 结构化图片加载结果（成功或具体失败原因）。 */
    val loadOutcome: ImageLoadOutcome?,
    /** 读取到的原图物理像素分辨率。 */
    val nativeResolution: IntSize?,
) {
    /** 加载成功时的位图实例，失败或加载中返回 `null`。 */
    val bitmap: ImageBitmap?
        get() = (loadOutcome as? ImageLoadOutcome.Loaded)?.bitmap

    /** 当前已加载位图的逻辑像素尺寸。 */
    val bitmapSize: IntSize?
        get() = bitmap?.let { IntSize(it.width, it.height) }
}

/**
 * 在查看器组合生命周期内加载高清图片、管理 Skia 位图引用计数并读取原图物理分辨率。
 *
 * @param currentFile 当前正在查看的图片文件。
 * @param retryToken 重试递增令牌，变化时强制重新加载。
 * @param loadThumbnail 回退缩略图加载函数。
 * @param readImageSize 原图物理分辨率读取函数。
 * @param loadViewerImage 查看器结构化高清原图加载函数。
 * @return 当前图片的加载状态快照。
 */
@Composable
internal fun rememberLoadedViewerImage(
    currentFile: VFile,
    retryToken: Int,
    loadThumbnail: suspend (String, Int) -> ImageBitmap?,
    readImageSize: suspend (VFile) -> IntSize?,
    loadViewerImage: (suspend (VFile, Int) -> ImageLoadOutcome)?,
): ViewerLoadedImageState {
    var isLoading by remember(currentFile.location, retryToken) { mutableStateOf(true) }
    var loadOutcome by remember(currentFile.location, retryToken) { mutableStateOf<ImageLoadOutcome?>(null) }
    LaunchedEffect(currentFile.location, currentFile.modifiedAtEpochMillis, currentFile.sizeBytes, retryToken) {
        isLoading = true
        loadOutcome = if (loadViewerImage != null) {
            loadViewerImage(currentFile, VIEWER_MAX_IMAGE_DIMENSION)
        } else {
            val loaded = loadThumbnail(currentFile.location, VIEWER_MAX_IMAGE_DIMENSION)
            if (loaded != null) ImageLoadOutcome.Loaded(loaded) else ImageLoadOutcome.DecodeFailed()
        }
        isLoading = false
    }
    val bitmap = (loadOutcome as? ImageLoadOutcome.Loaded)?.bitmap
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

    var nativeResolution by remember(currentFile.location, retryToken) { mutableStateOf<IntSize?>(null) }
    LaunchedEffect(currentFile.location, currentFile.modifiedAtEpochMillis, currentFile.sizeBytes, retryToken) {
        nativeResolution = readImageSize(currentFile)
    }

    return ViewerLoadedImageState(
        isLoading = isLoading,
        loadOutcome = loadOutcome,
        nativeResolution = nativeResolution,
    )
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
        Key.F11 -> actions.onToggleFullscreen
        else -> null
    }
    if (handler == null) return false
    handler()
    return true
}
