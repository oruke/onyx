package com.oruke.onyx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.rememberDialogState
import com.oruke.onyx.app.component.RootDialogState
import com.oruke.onyx.core.model.FileTransferOperation
import com.oruke.onyx.vfs.api.TransferConflictStrategy
import com.oruke.onyx.ui.theme.LocalOnyxPalette
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.ui.component.Text
import onyx.composeapp.generated.resources.Res
import onyx.composeapp.generated.resources.action_close_window
import onyx.composeapp.generated.resources.action_keep_both
import onyx.composeapp.generated.resources.action_overwrite
import onyx.composeapp.generated.resources.action_skip
import onyx.composeapp.generated.resources.label_conflict_resolution_message
import onyx.composeapp.generated.resources.label_conflict_resolution_title
import onyx.composeapp.generated.resources.label_operation_copy
import onyx.composeapp.generated.resources.label_operation_move
import onyx.composeapp.generated.resources.message_apply_to_remaining_conflicts

@Composable
internal fun ConflictResolutionDialog(
    state: RootDialogState.ConflictResolution,
    onResolve: (TransferConflictStrategy, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var applyToAll by remember(state.sourceName, state.currentIndex, state.total) { mutableStateOf(false) }
    // 0=取消, 1=跳过, 2=保留两者, 3=覆盖
    var focusedButton by remember { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val operationLabel = stringResource(
        if (state.operation == FileTransferOperation.COPY) {
            Res.string.label_operation_copy
        } else {
            Res.string.label_operation_move
        }
    )
    val dialogTitle = stringResource(Res.string.label_conflict_resolution_title, state.currentIndex, state.total)
    OnyxDialogWindow(
        onCloseRequest = onDismiss,
        title = dialogTitle,
        state = rememberDialogState(width = 460.dp, height = 250.dp),
        resizable = false,
        windowName = "onyx-conflict-resolution",
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(LocalOnyxPalette.current.appBackground)
                .padding(14.dp)
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    handleConflictDialogKeyEvent(
                        event = event,
                        focusedButton = focusedButton,
                        applyToAll = applyToAll,
                        onFocusChange = { focusedButton = it },
                        onResolve = onResolve,
                        onDismiss = onDismiss,
                    )
                },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(modifier = Modifier.weight(1f, fill = true)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = operationLabel,
                        fontSize = 11.sp,
                        color = LocalOnyxPalette.current.mutedForeground,
                    )
                    Text(
                        text = stringResource(
                            Res.string.label_conflict_resolution_message,
                            state.sourceName,
                            state.targetLocation,
                        ),
                        fontSize = 12.sp,
                        color = LocalOnyxPalette.current.foreground,
                    )
                    ApplyToAllToggle(
                        checked = applyToAll,
                        text = stringResource(Res.string.message_apply_to_remaining_conflicts),
                        onToggle = { applyToAll = !applyToAll },
                    )
                }
            }
            ConflictResolutionActions(
                focusedButton = focusedButton,
                applyToAll = applyToAll,
                onResolve = onResolve,
                onDismiss = onDismiss,
            )
        }
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
    }
}

/**
 * 绘制冲突解决窗口的四个动作按钮。
 *
 * @param focusedButton 当前键盘焦点按钮索引。
 * @param applyToAll 是否应用到剩余冲突。
 * @param onResolve 冲突策略回调。
 * @param onDismiss 关闭回调。
 */
@Composable
private fun ConflictResolutionActions(
    focusedButton: Int,
    applyToAll: Boolean,
    onResolve: (TransferConflictStrategy, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DialogTextButton(
            text = stringResource(Res.string.action_close_window),
            onClick = onDismiss,
            focused = focusedButton == 0,
        )
        DialogTextButton(
            text = stringResource(Res.string.action_skip),
            onClick = { onResolve(TransferConflictStrategy.SKIP, applyToAll) },
            focused = focusedButton == 1,
        )
        DialogTextButton(
            text = stringResource(Res.string.action_keep_both),
            onClick = { onResolve(TransferConflictStrategy.KEEP_BOTH, applyToAll) },
            focused = focusedButton == 2,
        )
        DialogTextButton(
            text = stringResource(Res.string.action_overwrite),
            emphasized = true,
            onClick = { onResolve(TransferConflictStrategy.OVERWRITE, applyToAll) },
            focused = focusedButton == LAST_CONFLICT_ACTION_INDEX,
        )
    }
}

/**
 * 处理破坏性确认对话框的键盘事件：`Tab` 在取消（0）与确认（1）之间循环切换，支持主/小键盘回车与 Esc。
 */
internal fun handleDestructiveDialogKeyEvent(
    event: KeyEvent,
    focusedButton: Int,
    onFocusChange: (Int) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.Escape -> {
            onDismiss()
            true
        }

        Key.Enter, Key.NumPadEnter -> {
            if (focusedButton == 1) onConfirm() else onDismiss()
            true
        }

        Key.Tab -> {
            onFocusChange((focusedButton + 1) % DESTRUCTIVE_ACTION_COUNT)
            true
        }

        Key.DirectionLeft -> {
            onFocusChange((focusedButton - 1).coerceAtLeast(0))
            true
        }

        Key.DirectionRight -> {
            onFocusChange((focusedButton + 1).coerceAtMost(DESTRUCTIVE_ACTION_COUNT - 1))
            true
        }

        else -> false
    }
}

/**
 * 处理文件冲突解决对话框的键盘事件：`Tab` / `Shift+Tab` 在四个动作间循环切换，支持主/小键盘回车与 Esc。
 */
internal fun handleConflictDialogKeyEvent(
    event: KeyEvent,
    focusedButton: Int,
    applyToAll: Boolean,
    onFocusChange: (Int) -> Unit,
    onResolve: (TransferConflictStrategy, Boolean) -> Unit,
    onDismiss: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.Escape -> {
            onDismiss()
            true
        }

        Key.Enter, Key.NumPadEnter -> {
            when (focusedButton) {
                0 -> onDismiss()
                1 -> onResolve(TransferConflictStrategy.SKIP, applyToAll)
                2 -> onResolve(TransferConflictStrategy.KEEP_BOTH, applyToAll)
                LAST_CONFLICT_ACTION_INDEX -> onResolve(TransferConflictStrategy.OVERWRITE, applyToAll)
            }
            true
        }

        Key.Tab -> {
            val total = LAST_CONFLICT_ACTION_INDEX + 1
            val step = if (event.isShiftPressed) total - 1 else 1
            onFocusChange((focusedButton + step) % total)
            true
        }

        Key.DirectionLeft -> {
            onFocusChange((focusedButton - 1).coerceAtLeast(0))
            true
        }

        Key.DirectionRight -> {
            onFocusChange((focusedButton + 1).coerceAtMost(LAST_CONFLICT_ACTION_INDEX))
            true
        }

        else -> false
    }
}

private const val DESTRUCTIVE_ACTION_COUNT = 2
private const val LAST_CONFLICT_ACTION_INDEX = 3
