package com.oruke.onyx.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.oruke.onyx.app.component.DeletePreviewItem
import com.oruke.onyx.core.model.decodeSfmDisplayText
import com.oruke.onyx.ui.theme.LocalOnyxPalette
import com.oruke.onyx.ui.theme.formatFileSize
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.action_cancel_task
import onyx.composeapp.generated.resources.label_delete_dialog_keyboard_hint
import onyx.composeapp.generated.resources.label_delete_dialog_more_items
import onyx.composeapp.generated.resources.label_delete_dialog_skip_trash_toggle
import onyx.composeapp.generated.resources.label_delete_dialog_summary_files_only
import onyx.composeapp.generated.resources.label_delete_dialog_summary_folders_files
import onyx.composeapp.generated.resources.label_delete_dialog_summary_folders_only
import onyx.composeapp.generated.resources.label_delete_dialog_summary_includes_folders_hint
import onyx.composeapp.generated.resources.label_delete_dialog_summary_known_size
import onyx.composeapp.generated.resources.label_directory_badge
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.ui.component.CheckboxRow
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/**
 * 渲染删除确认弹窗顶部语义图标徽章、主标题与后果提示。
 *
 * @param presentation 删除确认展示模型。
 */
@Composable
internal fun DeleteDialogHeader(presentation: DeleteDialogPresentation) {
    val palette = LocalOnyxPalette.current
    val badgeBg by animateColorAsState(
        targetValue = if (presentation.destructive) {
            palette.error.copy(alpha = DESTRUCTIVE_BADGE_BG_ALPHA)
        } else {
            palette.accent.copy(alpha = TRASH_BADGE_BG_ALPHA)
        },
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )
    val badgeBorder by animateColorAsState(
        targetValue = if (presentation.destructive) {
            palette.error.copy(alpha = DESTRUCTIVE_BADGE_BORDER_ALPHA)
        } else {
            palette.accent.copy(alpha = TRASH_BADGE_BORDER_ALPHA)
        },
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )
    val badgeTint by animateColorAsState(
        targetValue = if (presentation.destructive) palette.error else palette.accent,
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )
    val consequenceColor by animateColorAsState(
        targetValue = if (presentation.destructive) palette.errorForeground else palette.mutedForeground,
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(badgeBg)
                .border(1.dp, badgeBorder, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (presentation.destructive) {
                PermanentDeleteWarningIcon(tint = badgeTint, modifier = Modifier.size(18.dp))
            } else {
                Icon(
                    key = AllIconsKeys.General.Delete,
                    contentDescription = null,
                    tint = badgeTint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = presentation.heading,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.foreground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("delete-dialog-heading"),
            )
            Text(
                text = presentation.consequence,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = consequenceColor,
                modifier = Modifier.testTag("delete-dialog-consequence"),
            )
        }
    }
}

/**
 * 渲染受影响目标的文件/文件夹构成摘要与可滚动条目清单，防止多选或重名路径误删。
 *
 * @param presentation 删除确认展示模型。
 * @param modifier 布局修饰符。
 */
@Composable
internal fun DeleteTargetManifest(
    presentation: DeleteDialogPresentation,
    modifier: Modifier = Modifier,
) {
    val palette = LocalOnyxPalette.current
    val scrollState = rememberScrollState()
    val summaryText = formatDeleteSummaryMeta(presentation)
    val singleParent = presentation.previewEntries.singleOrNull()
        ?.takeIf { presentation.itemCount == 1 }
        ?.parentLocation
        ?.takeIf(String::isNotBlank)
    val remainingCount = (presentation.itemCount - presentation.previewEntries.size).coerceAtLeast(0)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("delete-dialog-target-manifest")
            .clip(RoundedCornerShape(6.dp))
            .background(palette.surface)
            .border(1.dp, palette.outlineVariant, RoundedCornerShape(6.dp)),
    ) {
        if (summaryText.isNotEmpty() || singleParent != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surfaceVariant)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (summaryText.isNotEmpty()) {
                    Text(
                        text = summaryText,
                        fontSize = 11.sp,
                        color = palette.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (singleParent != null) {
                    Text(
                        text = singleParent.decodeSfmDisplayText(),
                        fontSize = 11.sp,
                        color = palette.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(palette.outlineVariant))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = MANIFEST_MAX_HEIGHT_DP.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                presentation.previewEntries.forEach { item ->
                    DeleteManifestRow(item = item)
                }
                if (remainingCount > 0) {
                    Text(
                        text = stringResource(Res.string.label_delete_dialog_more_items, remainingCount),
                        fontSize = 11.sp,
                        color = palette.mutedForeground,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (scrollState.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 2.dp),
                )
            }
        }
    }
}

/**
 * 渲染删除确认弹窗内实时切换「移到回收站 / 彻底删除」的模式开关条。
 *
 * @param checked 当前是否勾选了彻底删除模式。
 * @param onToggle 切换勾选状态回调。
 */
@Composable
internal fun DeletePermanentModeSwitch(
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val palette = LocalOnyxPalette.current
    val containerBg by animateColorAsState(
        targetValue = if (checked) palette.error.copy(alpha = TOGGLE_DESTRUCTIVE_BG_ALPHA) else palette.surfaceVariant,
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )
    val containerBorder by animateColorAsState(
        targetValue = if (checked) {
            palette.error.copy(alpha = TOGGLE_DESTRUCTIVE_BORDER_ALPHA)
        } else {
            palette.outlineVariant
        },
        animationSpec = tween(durationMillis = DELETE_MODE_TRANSITION_MS),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(containerBg)
            .border(1.dp, containerBorder, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CheckboxRow(
            text = stringResource(Res.string.label_delete_dialog_skip_trash_toggle),
            checked = checked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.testTag("delete-dialog-permanent-toggle"),
        )
    }
}

/**
 * 渲染删除确认弹窗底部快捷键提示与取消/确认操作按钮栏。
 *
 * @param confirmLabel 确认按钮文案。
 * @param destructive 当前是否为高危不可逆删除动作。
 * @param focusedButton 当前键盘焦点按钮索引（0 = 取消，1 = 确认）。
 * @param onConfirm 确认执行回调。
 * @param onDismiss 取消回调。
 */
@Composable
internal fun DeleteDialogFooter(
    confirmLabel: String,
    destructive: Boolean,
    focusedButton: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalOnyxPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.surfaceVariant.copy(alpha = FOOTER_SURFACE_ALPHA))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.label_delete_dialog_keyboard_hint),
            fontSize = 11.sp,
            color = palette.mutedForeground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        DialogTextButton(
            text = stringResource(Res.string.action_cancel_task),
            onClick = onDismiss,
            focused = focusedButton == 0,
            modifier = Modifier.testTag("delete-dialog-cancel-button"),
        )
        DialogTextButton(
            text = confirmLabel,
            emphasized = true,
            destructive = destructive,
            onClick = onConfirm,
            focused = focusedButton == 1,
            modifier = Modifier.testTag("delete-dialog-confirm-button"),
        )
    }
}

/**
 * 渲染受影响目标清单中的单行文件或文件夹预览。
 *
 * @param item 单条待删除目标摘要。
 */
@Composable
private fun DeleteManifestRow(item: DeletePreviewItem) {
    val palette = LocalOnyxPalette.current
    val metaText = when {
        item.isDirectory -> stringResource(Res.string.label_directory_badge)
        item.sizeBytes != null -> formatFileSize(item.sizeBytes)
        else -> ""
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = if (item.isDirectory) AllIconsKeys.Nodes.Folder else AllIconsKeys.FileTypes.Any_type,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = item.name.decodeSfmDisplayText(),
            fontSize = 12.sp,
            color = palette.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (metaText.isNotEmpty()) {
            Text(
                text = metaText,
                fontSize = 11.sp,
                color = palette.mutedForeground,
                maxLines = 1,
            )
        }
    }
}

/**
 * 绘制与 JetBrains ExpUI 线性风格一致的三角形警示矢量图标，用于彻底删除与清空回收站警示徽章。
 *
 * @param tint 图标描边颜色。
 * @param modifier 尺寸与布局修饰符。
 */
@Composable
private fun PermanentDeleteWarningIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val strokeWidth = (size.minDimension * WARNING_STROKE_RATIO).coerceAtLeast(WARNING_MIN_STROKE_PX)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val pad = strokeWidth * WARNING_PADDING_MULTIPLIER
        val centerX = size.width / 2f
        val triangle = Path().apply {
            moveTo(centerX, pad)
            lineTo(size.width - pad, size.height - pad)
            lineTo(pad, size.height - pad)
            close()
        }
        drawPath(path = triangle, color = tint, style = stroke)
        drawLine(
            color = tint,
            start = Offset(centerX, size.height * WARNING_STEM_TOP_RATIO),
            end = Offset(centerX, size.height * WARNING_STEM_BOTTOM_RATIO),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = tint,
            radius = strokeWidth * WARNING_DOT_RADIUS_MULTIPLIER,
            center = Offset(centerX, size.height * WARNING_DOT_CENTER_RATIO),
        )
    }
}

/**
 * 格式化待删除条目的构成计数与已知文件总大小摘要文本。
 *
 * @param presentation 删除确认展示模型。
 * @return 本地化摘要字符串，无有效统计时返回空串。
 */
@Composable
private fun formatDeleteSummaryMeta(presentation: DeleteDialogPresentation): String {
    val countPart = when {
        presentation.directoryCount > 0 && presentation.fileCount > 0 ->
            stringResource(
                Res.string.label_delete_dialog_summary_folders_files,
                presentation.directoryCount,
                presentation.fileCount,
            )
        presentation.directoryCount > 0 ->
            stringResource(Res.string.label_delete_dialog_summary_folders_only, presentation.directoryCount)
        presentation.fileCount > 0 ->
            stringResource(Res.string.label_delete_dialog_summary_files_only, presentation.fileCount)
        else -> ""
    }
    val sizePart = if (presentation.fileCount > 0 && presentation.knownTotalBytes > 0L) {
        val formattedSize = stringResource(
            Res.string.label_delete_dialog_summary_known_size,
            formatFileSize(presentation.knownTotalBytes),
        )
        if (presentation.directoryCount > 0) {
            val hint = stringResource(Res.string.label_delete_dialog_summary_includes_folders_hint)
            "$formattedSize ($hint)"
        } else {
            formattedSize
        }
    } else {
        ""
    }
    return listOf(countPart, sizePart).filter(String::isNotBlank).joinToString(" · ")
}

private const val MANIFEST_MAX_HEIGHT_DP = 148
private const val DELETE_MODE_TRANSITION_MS = 140
private const val DESTRUCTIVE_BADGE_BG_ALPHA = 0.14f
private const val TRASH_BADGE_BG_ALPHA = 0.12f
private const val DESTRUCTIVE_BADGE_BORDER_ALPHA = 0.36f
private const val TRASH_BADGE_BORDER_ALPHA = 0.30f
private const val TOGGLE_DESTRUCTIVE_BG_ALPHA = 0.08f
private const val TOGGLE_DESTRUCTIVE_BORDER_ALPHA = 0.30f
private const val FOOTER_SURFACE_ALPHA = 0.55f
private const val WARNING_STROKE_RATIO = 0.085f
private const val WARNING_MIN_STROKE_PX = 1.35f
private const val WARNING_PADDING_MULTIPLIER = 1.1f
private const val WARNING_STEM_TOP_RATIO = 0.37f
private const val WARNING_STEM_BOTTOM_RATIO = 0.64f
private const val WARNING_DOT_RADIUS_MULTIPLIER = 0.65f
private const val WARNING_DOT_CENTER_RATIO = 0.78f
