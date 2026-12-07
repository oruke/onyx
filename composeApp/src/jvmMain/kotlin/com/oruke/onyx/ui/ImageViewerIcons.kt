package com.oruke.onyx.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke

/** 45 度角的正/余弦值（`1 / sqrt(2)`），用于计算旋转图标箭头端点坐标。 */
private const val COS_45_DEG = 0.70710677f

/** 适应窗口图标外框描边占图标边长的比例。 */
private const val FIT_ICON_STROKE_RATIO = 0.075f

/** 适应窗口图标外框内边距占图标边长的比例。 */
private const val FIT_ICON_INSET_RATIO = 0.13f

/** 适应窗口图标圆角半径占图标边长的比例。 */
private const val FIT_ICON_CORNER_RATIO = 0.14f

/** 适应窗口图标太阳圆点半径占图标边长的比例。 */
private const val FIT_ICON_SUN_RADIUS_RATIO = 0.075f

/** 适应窗口图标太阳圆点水平位置比例。 */
private const val FIT_ICON_SUN_X_RATIO = 0.71f

/** 适应窗口图标太阳圆点垂直位置比例。 */
private const val FIT_ICON_SUN_Y_RATIO = 0.30f

/** 适应窗口图标山峦左侧起点距底边比例。 */
private const val FIT_ICON_LEFT_BASE_RATIO = 0.18f

/** 适应窗口图标主峰水平位置比例。 */
private const val FIT_ICON_MAIN_PEAK_X_RATIO = 0.35f

/** 适应窗口图标主峰垂直位置比例。 */
private const val FIT_ICON_MAIN_PEAK_Y_RATIO = 0.44f

/** 适应窗口图标山谷水平位置比例。 */
private const val FIT_ICON_VALLEY_X_RATIO = 0.56f

/** 适应窗口图标山谷距底边比例。 */
private const val FIT_ICON_VALLEY_BOTTOM_RATIO = 0.24f

/** 适应窗口图标次峰水平位置比例。 */
private const val FIT_ICON_SECONDARY_PEAK_X_RATIO = 0.72f

/** 适应窗口图标次峰垂直位置比例。 */
private const val FIT_ICON_SECONDARY_PEAK_Y_RATIO = 0.54f

/** 适应窗口图标山峦右侧终点距底边比例。 */
private const val FIT_ICON_RIGHT_BASE_RATIO = 0.20f

/** 矢量图标最小描边宽度（像素）。 */
private const val MIN_ICON_STROKE_PX = 1.1f

/**
 * 绘制与 JetBrains ExpUI 线性风格一致的 90° 顺/逆时针旋转单色矢量图标。
 *
 * @param clockwise 为 `true` 时绘制顺时针旋转图标，否则绘制逆时针旋转图标。
 * @param tint 图标描边颜色。
 * @param modifier 图标尺寸与布局修饰符。
 */
@Composable
internal fun ImageRotateIcon(
    clockwise: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val arrowPath = remember { Path() }
    Canvas(modifier = modifier) {
        val strokeWidth = (size.minDimension * 0.072f).coerceAtLeast(1.1f)
        val radius = size.minDimension * 0.365f
        val cx = size.width / 2f
        val cy = size.height * 0.52f
        val arcTopLeft = Offset(cx - radius, cy - radius)
        val arcSize = Size(radius * 2f, radius * 2f)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val diag = radius * COS_45_DEG
        val barb = size.minDimension * 0.175f

        arrowPath.rewind()
        if (clockwise) {
            drawArc(
                color = tint,
                startAngle = 35f,
                sweepAngle = 280f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = stroke,
            )
            val tip = Offset(cx + diag, cy - diag)
            arrowPath.moveTo(tip.x - barb, tip.y)
            arrowPath.lineTo(tip.x, tip.y)
            arrowPath.lineTo(tip.x, tip.y - barb)
            drawPath(path = arrowPath, color = tint, style = stroke)
        } else {
            drawArc(
                color = tint,
                startAngle = 145f,
                sweepAngle = -280f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = stroke,
            )
            val tip = Offset(cx - diag, cy - diag)
            arrowPath.moveTo(tip.x + barb, tip.y)
            arrowPath.lineTo(tip.x, tip.y)
            arrowPath.lineTo(tip.x, tip.y - barb)
            drawPath(path = arrowPath, color = tint, style = stroke)
        }
    }
}

/**
 * 绘制「图片适应窗口」单色线性矢量图标：以圆角画框搭配居中双峰山峦与高光太阳，
 * 直观传达“让图片画面完整铺满当前画布”，与系统标题栏的窗口最大化/还原按钮彻底区分。
 *
 * @param tint 图标描边与填充颜色。
 * @param modifier 图标尺寸与布局修饰符。
 */
@Composable
internal fun ImageFitToWindowIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val landscapePath = remember { Path() }
    Canvas(modifier = modifier) {
        val dim = size.minDimension
        val strokeWidth = (dim * FIT_ICON_STROKE_RATIO).coerceAtLeast(MIN_ICON_STROKE_PX)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = dim * FIT_ICON_INSET_RATIO
        val left = inset
        val top = inset
        val frameWidth = size.width - inset * 2f
        val frameHeight = size.height - inset * 2f
        val right = left + frameWidth
        val bottom = top + frameHeight
        val corner = dim * FIT_ICON_CORNER_RATIO

        drawRoundRect(
            color = tint,
            topLeft = Offset(left, top),
            size = Size(frameWidth, frameHeight),
            cornerRadius = CornerRadius(corner, corner),
            style = stroke,
        )
        drawCircle(
            color = tint,
            radius = dim * FIT_ICON_SUN_RADIUS_RATIO,
            center = Offset(left + frameWidth * FIT_ICON_SUN_X_RATIO, top + frameHeight * FIT_ICON_SUN_Y_RATIO),
        )

        val edgePad = strokeWidth * 0.5f
        landscapePath.rewind()
        landscapePath.moveTo(left + edgePad, bottom - frameHeight * FIT_ICON_LEFT_BASE_RATIO)
        landscapePath.lineTo(
            left + frameWidth * FIT_ICON_MAIN_PEAK_X_RATIO,
            top + frameHeight * FIT_ICON_MAIN_PEAK_Y_RATIO,
        )
        landscapePath.lineTo(
            left + frameWidth * FIT_ICON_VALLEY_X_RATIO,
            bottom - frameHeight * FIT_ICON_VALLEY_BOTTOM_RATIO,
        )
        landscapePath.lineTo(
            left + frameWidth * FIT_ICON_SECONDARY_PEAK_X_RATIO,
            top + frameHeight * FIT_ICON_SECONDARY_PEAK_Y_RATIO,
        )
        landscapePath.lineTo(right - edgePad, bottom - frameHeight * FIT_ICON_RIGHT_BASE_RATIO)
        drawPath(path = landscapePath, color = tint, style = stroke)
    }
}
