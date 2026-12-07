package com.oruke.onyx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberDialogState
import com.oruke.onyx.app.component.DeletePreviewItem
import com.oruke.onyx.app.component.DeleteTrashUnavailableReason
import com.oruke.onyx.app.component.RootDialogState
import com.oruke.onyx.core.model.decodeSfmDisplayText
import com.oruke.onyx.ui.theme.LocalOnyxPalette
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.action_delete_permanently
import onyx.composeapp.generated.resources.action_move_to_trash
import onyx.composeapp.generated.resources.action_trash_delete_permanently
import onyx.composeapp.generated.resources.action_trash_empty
import onyx.composeapp.generated.resources.label_delete_dialog_consequence_permanent
import onyx.composeapp.generated.resources.label_delete_dialog_consequence_remote
import onyx.composeapp.generated.resources.label_delete_dialog_consequence_trash
import onyx.composeapp.generated.resources.label_delete_dialog_consequence_trash_unavailable
import onyx.composeapp.generated.resources.label_delete_dialog_heading_permanent_multiple
import onyx.composeapp.generated.resources.label_delete_dialog_heading_permanent_single
import onyx.composeapp.generated.resources.label_delete_dialog_heading_trash_multiple
import onyx.composeapp.generated.resources.label_delete_dialog_heading_trash_single
import onyx.composeapp.generated.resources.label_delete_dialog_title_permanent
import onyx.composeapp.generated.resources.label_delete_dialog_title_trash
import onyx.composeapp.generated.resources.label_trash_empty_consequence
import onyx.composeapp.generated.resources.label_trash_empty_consequence_unknown
import onyx.composeapp.generated.resources.label_trash_empty_title
import onyx.composeapp.generated.resources.label_trash_permanent_delete_confirmation
import onyx.composeapp.generated.resources.label_trash_permanent_delete_title
import org.jetbrains.compose.resources.stringResource

/** 删除确认弹窗的内容展示模型，统一承载常规删除、彻底删除、回收站永久删除与清空回收站。 */
internal data class DeleteDialogPresentation(
    /** 窗口标题栏标题。 */
    val windowTitle: String,
    /** 弹窗内主问题标题。 */
    val heading: String,
    /** 操作后果说明文案。 */
    val consequence: String,
    /** 确认按钮主动作文案。 */
    val confirmLabel: String,
    /** 是否属于不可逆的彻底删除高危动作。 */
    val destructive: Boolean,
    /** 受影响条目总数。 */
    val itemCount: Int,
    /** 最多前若干条目标预览摘要。 */
    val previewEntries: List<DeletePreviewItem> = emptyList(),
    /** 受影响文件夹数量。 */
    val directoryCount: Int = 0,
    /** 受影响文件数量。 */
    val fileCount: Int = 0,
    /** 已知文件字节大小总和。 */
    val knownTotalBytes: Long = 0L,
    /** 是否展示「跳过回收站，彻底删除」交互切换条。 */
    val showPermanentToggle: Boolean = false,
    /** 模式切换条当前是否处于彻底删除勾选态。 */
    val permanentToggleChecked: Boolean = false,
)

/** 删除确认弹窗的交互回调集合。 */
internal data class DeleteDialogCallbacks(
    /** 切换移入回收站与彻底删除模式。 */
    val onTogglePermanentMode: () -> Unit = {},
    /** 确认执行删除动作。 */
    val onConfirm: () -> Unit,
    /** 取消并关闭确认弹窗。 */
    val onDismiss: () -> Unit,
)

/**
 * 确认删除选定项目的模态对话框，支持在可用时直接切换移入回收站与彻底删除模式。
 *
 * @param state 删除确认状态快照。
 * @param onTogglePermanentMode 切换移入回收站与彻底删除模式的回调。
 * @param onConfirm 确认执行删除回调。
 * @param onDismiss 取消/关闭对话框回调。
 */
@Composable
internal fun ConfirmationDialog(
    state: RootDialogState.DeleteSelectionConfirmation,
    onTogglePermanentMode: () -> Unit = {},
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val presentation = rememberDeleteSelectionPresentation(state)
    DeleteConfirmationModal(
        presentation = presentation,
        callbacks = DeleteDialogCallbacks(
            onTogglePermanentMode = onTogglePermanentMode,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        ),
    )
}

/**
 * 回收站永久删除所选条目的强制确认对话框。
 *
 * @param state 永久删除确认状态。
 * @param onConfirm 确认永久删除回调。
 * @param onDismiss 取消/关闭回调。
 */
@Composable
internal fun TrashPermanentDeleteConfirmationDialog(
    state: RootDialogState.TrashPermanentDeleteConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val singleName = state.previewEntries.singleOrNull()?.takeIf { state.itemCount == 1 }?.name?.decodeSfmDisplayText()
    val heading = if (singleName != null) {
        stringResource(Res.string.label_delete_dialog_heading_permanent_single, singleName)
    } else {
        stringResource(Res.string.label_delete_dialog_heading_permanent_multiple, state.itemCount)
    }
    DeleteConfirmationModal(
        presentation = DeleteDialogPresentation(
            windowTitle = stringResource(Res.string.label_trash_permanent_delete_title),
            heading = heading,
            consequence = stringResource(Res.string.label_trash_permanent_delete_confirmation, state.itemCount),
            confirmLabel = stringResource(Res.string.action_trash_delete_permanently),
            destructive = true,
            itemCount = state.itemCount,
            previewEntries = state.previewEntries,
            directoryCount = state.directoryCount,
            fileCount = state.fileCount,
            knownTotalBytes = state.knownTotalBytes,
        ),
        callbacks = DeleteDialogCallbacks(onConfirm = onConfirm, onDismiss = onDismiss),
    )
}

/**
 * 清空回收站全部条目的强制确认对话框。
 *
 * @param state 清空回收站确认状态。
 * @param onConfirm 确认清空回调。
 * @param onDismiss 取消/关闭回调。
 */
@Composable
internal fun EmptyTrashConfirmationDialog(
    state: RootDialogState.EmptyTrashConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val consequence = if (state.itemCount > 0) {
        stringResource(Res.string.label_trash_empty_consequence, state.itemCount)
    } else {
        stringResource(Res.string.label_trash_empty_consequence_unknown)
    }
    DeleteConfirmationModal(
        presentation = DeleteDialogPresentation(
            windowTitle = stringResource(Res.string.label_trash_empty_title),
            heading = stringResource(Res.string.label_trash_empty_title),
            consequence = consequence,
            confirmLabel = stringResource(Res.string.action_trash_empty),
            destructive = true,
            itemCount = state.itemCount,
        ),
        callbacks = DeleteDialogCallbacks(onConfirm = onConfirm, onDismiss = onDismiss),
    )
}

/**
 * 根据 [RootDialogState.DeleteSelectionConfirmation] 组合国际化标题、后果说明与确认按钮文案。
 *
 * @param state 当前删除确认对话框状态。
 * @return 可直接渲染的展示模型。
 */
@Composable
internal fun rememberDeleteSelectionPresentation(
    state: RootDialogState.DeleteSelectionConfirmation,
): DeleteDialogPresentation {
    val isPermanent = !state.moveToTrash
    val singleName = state.previewEntries.singleOrNull()?.takeIf { state.itemCount == 1 }?.name?.decodeSfmDisplayText()
    val windowTitle = stringResource(
        if (isPermanent) Res.string.label_delete_dialog_title_permanent else Res.string.label_delete_dialog_title_trash,
    )
    val heading = when {
        isPermanent && singleName != null ->
            stringResource(Res.string.label_delete_dialog_heading_permanent_single, singleName)
        isPermanent ->
            stringResource(Res.string.label_delete_dialog_heading_permanent_multiple, state.itemCount)
        singleName != null ->
            stringResource(Res.string.label_delete_dialog_heading_trash_single, singleName)
        else ->
            stringResource(Res.string.label_delete_dialog_heading_trash_multiple, state.itemCount)
    }
    val consequence = when {
        !isPermanent -> stringResource(Res.string.label_delete_dialog_consequence_trash)
        state.trashUnavailableReason == DeleteTrashUnavailableReason.REMOTE_STORAGE ->
            stringResource(Res.string.label_delete_dialog_consequence_remote)
        state.trashUnavailableReason == DeleteTrashUnavailableReason.PLATFORM_UNSUPPORTED || state.trashUnavailable ->
            stringResource(Res.string.label_delete_dialog_consequence_trash_unavailable)
        else -> stringResource(Res.string.label_delete_dialog_consequence_permanent)
    }
    val confirmLabel = stringResource(
        if (isPermanent) Res.string.action_delete_permanently else Res.string.action_move_to_trash,
    )
    return DeleteDialogPresentation(
        windowTitle = windowTitle,
        heading = heading,
        consequence = consequence,
        confirmLabel = confirmLabel,
        destructive = isPermanent,
        itemCount = state.itemCount,
        previewEntries = state.previewEntries,
        directoryCount = state.directoryCount,
        fileCount = state.fileCount,
        knownTotalBytes = state.knownTotalBytes,
        showPermanentToggle = state.canSwitchToTrash,
        permanentToggleChecked = isPermanent,
    )
}

/**
 * 渲染带沉浸式标题栏的删除确认模态窗口。
 *
 * @param presentation 删除确认弹窗展示模型。
 * @param callbacks 对话框交互回调集合。
 */
@Composable
private fun DeleteConfirmationModal(
    presentation: DeleteDialogPresentation,
    callbacks: DeleteDialogCallbacks,
) {
    val dialogHeight = resolveDeleteDialogHeight(presentation)
    OnyxDialogWindow(
        onCloseRequest = callbacks.onDismiss,
        title = presentation.windowTitle,
        state = rememberDialogState(width = DELETE_DIALOG_WIDTH_DP.dp, height = dialogHeight),
        resizable = false,
        windowName = "onyx-confirmation",
    ) {
        DeleteConfirmationDialogContent(
            presentation = presentation,
            onTogglePermanentMode = callbacks.onTogglePermanentMode,
            onConfirm = callbacks.onConfirm,
            onDismiss = callbacks.onDismiss,
        )
    }
}

/**
 * 删除确认对话框内容主体，独立暴露以便桌面 UI 渲染与交互测试直接承载验证。
 *
 * 默认焦点始终落在安全「取消」按钮上；切换至高危彻底删除模式时自动将焦点拉回「取消」，
 * 防止误按回车导致不可逆数据丢失。
 *
 * @param presentation 删除确认展示模型。
 * @param onTogglePermanentMode 切换移入回收站与彻底删除模式的回调。
 * @param onConfirm 确认删除回调。
 * @param onDismiss 取消删除回调。
 */
@Composable
internal fun DeleteConfirmationDialogContent(
    presentation: DeleteDialogPresentation,
    onTogglePermanentMode: () -> Unit = {},
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalOnyxPalette.current
    // 0 = 取消（默认安全焦点），1 = 确认
    var focusedButton by remember { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(presentation.destructive) {
        if (presentation.destructive) {
            focusedButton = 0
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("delete-confirmation-dialog")
            .background(palette.appBackground)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                handleDestructiveDialogKeyEvent(
                    event = event,
                    focusedButton = focusedButton,
                    onFocusChange = { focusedButton = it },
                    onConfirm = onConfirm,
                    onDismiss = onDismiss,
                )
            },
    ) {
        Column(
            modifier = Modifier
                .weight(1f, fill = true)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DeleteDialogHeader(presentation = presentation)
            if (presentation.previewEntries.isNotEmpty()) {
                DeleteTargetManifest(
                    presentation = presentation,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (presentation.showPermanentToggle) {
                DeletePermanentModeSwitch(
                    checked = presentation.permanentToggleChecked,
                    onToggle = {
                        onTogglePermanentMode()
                        focusRequester.requestFocus()
                    },
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(palette.outlineVariant),
        )
        DeleteDialogFooter(
            confirmLabel = presentation.confirmLabel,
            destructive = presentation.destructive,
            focusedButton = focusedButton,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
}

/**
 * 按预览行数与切换条显隐计算最紧凑舒适的对话框高度，避免空洞留白或底部按钮被挤出。
 *
 * @param presentation 删除确认展示模型。
 * @return 推荐对话框总高度。
 */
private fun resolveDeleteDialogHeight(presentation: DeleteDialogPresentation): Dp {
    val previewCount = presentation.previewEntries.size
    val hasMoreRow = presentation.itemCount > previewCount
    val manifestExtra = if (previewCount == 0) {
        0
    } else {
        val visibleRows = previewCount.coerceAtMost(MAX_INLINE_MANIFEST_ROWS) + if (hasMoreRow) 1 else 0
        val singleParentExtra = if (presentation.itemCount == 1 &&
            !presentation.previewEntries.singleOrNull()?.parentLocation.isNullOrBlank()
        ) {
            SINGLE_PARENT_LINE_EXTRA_DP
        } else {
            0
        }
        MANIFEST_CHROME_EXTRA_DP + visibleRows * MANIFEST_ROW_HEIGHT_DP + singleParentExtra
    }
    val toggleExtra = if (presentation.showPermanentToggle) PERMANENT_TOGGLE_EXTRA_DP else 0
    return (BASE_DELETE_DIALOG_HEIGHT_DP + manifestExtra + toggleExtra)
        .coerceIn(BASE_DELETE_DIALOG_HEIGHT_DP, MAX_DELETE_DIALOG_HEIGHT_DP)
        .dp
}

private const val DELETE_DIALOG_WIDTH_DP = 468
private const val BASE_DELETE_DIALOG_HEIGHT_DP = 198
private const val MAX_DELETE_DIALOG_HEIGHT_DP = 416
private const val MANIFEST_CHROME_EXTRA_DP = 46
private const val MANIFEST_ROW_HEIGHT_DP = 24
private const val SINGLE_PARENT_LINE_EXTRA_DP = 16
private const val PERMANENT_TOGGLE_EXTRA_DP = 44
private const val MAX_INLINE_MANIFEST_ROWS = 5
