package com.oruke.onyx.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke

/** 45 度角的正/余弦值（`1 / sqrt(2)`），用于计算旋转图标箭头端点坐标。 */
private const val COS_45_DEG = 0.70710677f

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
            val arrowPath = Path().apply {
                moveTo(tip.x - barb, tip.y)
                lineTo(tip.x, tip.y)
                lineTo(tip.x, tip.y - barb)
            }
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
            val arrowPath = Path().apply {
                moveTo(tip.x + barb, tip.y)
                lineTo(tip.x, tip.y)
                lineTo(tip.x, tip.y - barb)
            }
            drawPath(path = arrowPath, color = tint, style = stroke)
        }
    }
}

/**
 * 绘制与 JetBrains ExpUI 线性风格一致的进入/退出全屏四角矢量图标。
 *
 * @param isFullscreen 当前是否处于全屏状态；为 `true` 时绘制内收四角，为 `false` 时绘制外扩四角。
 * @param tint 图标描边颜色。
 * @param modifier 图标尺寸与布局修饰符。
 */
@Composable
internal fun ImageFullscreenIcon(
    isFullscreen: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val strokeWidth = (size.minDimension * 0.075f).coerceAtLeast(1.1f)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = size.minDimension * 0.16f
        val arm = size.minDimension * 0.24f
        val left = inset
        val top = inset
        val right = size.width - inset
        val bottom = size.height - inset
        val path = Path().apply {
            if (isFullscreen) {
                moveTo(left, top + arm)
                lineTo(left + arm, top + arm)
                lineTo(left + arm, top)
                moveTo(right, top + arm)
                lineTo(right - arm, top + arm)
                lineTo(right - arm, top)
                moveTo(left, bottom - arm)
                lineTo(left + arm, bottom - arm)
                lineTo(left + arm, bottom)
                moveTo(right, bottom - arm)
                lineTo(right - arm, bottom - arm)
                lineTo(right - arm, bottom)
            } else {
                moveTo(left, top + arm)
                lineTo(left, top)
                lineTo(left + arm, top)
                moveTo(right - arm, top)
                lineTo(right, top)
                lineTo(right, top + arm)
                moveTo(left, bottom - arm)
                lineTo(left, bottom)
                lineTo(left + arm, bottom)
                moveTo(right - arm, bottom)
                lineTo(right, bottom)
                lineTo(right, bottom - arm)
            }
        }
        drawPath(path = path, color = tint, style = stroke)
    }
}
