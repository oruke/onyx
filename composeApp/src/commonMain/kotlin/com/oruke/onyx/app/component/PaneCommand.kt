package com.oruke.onyx.app.component

import com.oruke.onyx.core.model.isTrashLocation

/**
 * 面板级命令 ID，用于让快捷键、工具栏、命令面板和右键菜单共享同一套状态判断。
 */
internal enum class PaneCommand {
    OPEN_SELECTION,
    OPEN_SELECTION_IN_NEW_TAB,
    OPEN_SELECTION_IN_NEW_WINDOW,
    RENAME_SELECTION,
    NEW_FILE,
    NEW_DIRECTORY,
    DELETE_SELECTION,
    DELETE_PERMANENTLY,
    COPY_SELECTION,
    CUT_SELECTION,
    PASTE,
    UNDO_LAST_OPERATION,
    REDO_LAST_OPERATION,
    REFRESH,
    CLOSE_MENU,
    FILTER,
    CREATE_DIRECTORIES,
    SELECT_ALL,
    GO_UP,
    TOGGLE_FAVORITE,
    OPEN_SETTINGS,
    COMMAND_PALETTE,
}

/** 面板命令执行时需要从 Root 或跨面板状态注入的能力。 */
internal data class PaneCommandExternalActions(
    /** 进入批量新建目录流程。 */
    val onBeginCreateDirectory: () -> Unit,
    /** 暂存当前面板选择项为复制源。 */
    val onCopySelection: () -> Unit,
    /** 暂存当前面板选择项为移动源。 */
    val onCutSelection: () -> Unit,
    /** 将剪贴板或暂存文件操作粘贴到当前面板。 */
    val onPaste: () -> Unit,
    /** 撤销上一条文件操作。 */
    val onUndo: () -> Unit,
    /** 重做上一条文件操作。 */
    val onRedo: () -> Unit,
    /** 请求删除当前面板选择项。 */
    val onDeleteSelection: () -> Unit,
    /** 请求跳过回收站彻底删除当前面板选择项。 */
    val onDeletePermanently: () -> Unit = {},
    /** 切换指定路径的收藏状态。 */
    val onToggleFavoriteLocation: (String) -> Unit,
    /** 打开设置界面。 */
    val onOpenSettings: () -> Unit,
)

/**
 * 面板命令状态判断需要的跨组件上下文。
 *
 * @property canPaste 当前是否允许粘贴。
 * @property canUndo 当前是否允许撤销。
 * @property canRedo 当前是否允许重做。
 * @property canCreateEntries 当前位置是否允许新建文件或目录（排除只读归档、虚拟集合及加载失败目录）。
 * @property canGoUp 当前位置是否存在可导航的父级目录。
 */
internal data class PaneCommandExecutionContext(
    val canPaste: Boolean,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val canCreateEntries: Boolean = true,
    val canGoUp: Boolean = true,
)

/**
 * 面板命令控制器，集中处理命令启用状态与执行分发。
 *
 * @property state 当前面板状态快照。
 * @property component 面板组件，用于派发面板内 intent。
 * @property executionContext 跨组件命令状态上下文。
 * @property externalActions 需要 Root 或跨面板能力参与的动作集合。
 */
internal class PaneCommandController(
    private val state: PaneState,
    private val component: PaneComponent,
    private val executionContext: PaneCommandExecutionContext,
    private val externalActions: PaneCommandExternalActions,
) {
    /**
     * 派发面板 intent。
     *
     * @param intent 面板内 intent。
     */
    fun dispatch(intent: PaneIntent) {
        component.dispatch(intent)
    }

    /**
     * 打开当前面板的过滤输入框。
     */
    fun openFilterInput() {
        dispatch(PaneIntent.ShowFilterInput)
    }

    /**
     * 关闭当前面板的过滤输入框并清空过滤文本。
     */
    fun closeFilterInput() {
        dispatch(PaneIntent.HideFilterInput(clearQuery = true))
    }

    /**
     * 判断命令在当前面板状态下是否可执行。
     *
     * @param command 待判断的面板命令。
     * @return 可执行时返回 `true`。
     */
    fun isEnabled(command: PaneCommand): Boolean {
        if (state.entriesState is ComputerEntriesState) return computerCommandEnabled(state, command)
        if (isTrashLocation(state.location)) return trashCommandEnabled(state, executionContext, command)
        val selectedCount = state.selectedEntryIds.size
        return when (command) {
            PaneCommand.OPEN_SELECTION,
            PaneCommand.RENAME_SELECTION -> selectedCount == 1

            PaneCommand.OPEN_SELECTION_IN_NEW_TAB,
            PaneCommand.OPEN_SELECTION_IN_NEW_WINDOW -> selectedCount == 1 && selectedBrowsableDirectoryCount() == 1

            PaneCommand.DELETE_SELECTION,
            PaneCommand.DELETE_PERMANENTLY,
            PaneCommand.COPY_SELECTION,
            PaneCommand.CUT_SELECTION -> selectedCount > 0

            PaneCommand.PASTE -> executionContext.canPaste
            PaneCommand.UNDO_LAST_OPERATION -> executionContext.canUndo
            PaneCommand.REDO_LAST_OPERATION -> executionContext.canRedo
            PaneCommand.CLOSE_MENU,
            PaneCommand.CREATE_DIRECTORIES -> false

            PaneCommand.NEW_FILE,
            PaneCommand.NEW_DIRECTORY -> executionContext.canCreateEntries

            PaneCommand.GO_UP -> executionContext.canGoUp

            PaneCommand.REFRESH,
            PaneCommand.FILTER,
            PaneCommand.SELECT_ALL,
            PaneCommand.TOGGLE_FAVORITE,
            PaneCommand.OPEN_SETTINGS,
            PaneCommand.COMMAND_PALETTE -> true
        }
    }

    /**
     * 执行面板命令。
     *
     * @param command 待执行的面板命令。
     * @return 命令已处理时返回 `true`。
     */
    @Suppress("CyclomaticComplexMethod") // 穷举命令到单一动作的路由表，不包含嵌套业务分支。
    fun execute(command: PaneCommand): Boolean {
        return when (command) {
            PaneCommand.OPEN_SELECTION -> executeIfEnabled(command) {
                dispatch(PaneIntent.OpenSelectedEntry)
            }

            PaneCommand.OPEN_SELECTION_IN_NEW_TAB -> executeIfEnabled(command) {
                dispatch(PaneIntent.OpenSelectedInNewTab)
            }

            PaneCommand.OPEN_SELECTION_IN_NEW_WINDOW -> executeIfEnabled(command) {
                dispatch(PaneIntent.OpenSelectedInNewWindow)
            }

            PaneCommand.RENAME_SELECTION -> executeIfEnabled(command) {
                dispatch(PaneIntent.BeginRename)
            }

            PaneCommand.NEW_DIRECTORY -> executeIfEnabled(command) {
                externalActions.onBeginCreateDirectory()
            }

            PaneCommand.NEW_FILE -> executeIfEnabled(command) {
                dispatch(PaneIntent.BeginCreateFile)
            }

            PaneCommand.COPY_SELECTION -> executeIfEnabled(command) {
                externalActions.onCopySelection()
            }

            PaneCommand.CUT_SELECTION -> executeIfEnabled(command) {
                externalActions.onCutSelection()
            }

            PaneCommand.PASTE -> {
                if (state.entriesState is ComputerEntriesState || isTrashLocation(state.location)) {
                    false
                } else {
                    // 系统内容可能刚被外部程序重写；键盘命令必须实时读取，不能被较早的按钮快照拦截。
                    externalActions.onPaste()
                    true
                }
            }

            PaneCommand.UNDO_LAST_OPERATION -> executeIfEnabled(command) {
                externalActions.onUndo()
            }

            PaneCommand.REDO_LAST_OPERATION -> executeIfEnabled(command) {
                externalActions.onRedo()
            }

            PaneCommand.DELETE_SELECTION -> executeIfEnabled(command) {
                externalActions.onDeleteSelection()
            }

            PaneCommand.DELETE_PERMANENTLY -> executeIfEnabled(command) {
                externalActions.onDeletePermanently()
            }

            PaneCommand.FILTER -> {
                openFilterInput()
                true
            }

            PaneCommand.REFRESH -> {
                dispatch(PaneIntent.Refresh)
                true
            }

            PaneCommand.SELECT_ALL -> {
                dispatch(PaneIntent.SelectAll)
                true
            }

            PaneCommand.GO_UP -> executeIfEnabled(command) {
                dispatch(PaneIntent.GoUp)
            }

            PaneCommand.TOGGLE_FAVORITE -> {
                externalActions.onToggleFavoriteLocation(state.location)
                true
            }

            PaneCommand.OPEN_SETTINGS -> {
                externalActions.onOpenSettings()
                true
            }

            PaneCommand.COMMAND_PALETTE -> {
                dispatch(PaneIntent.ShowCommandPalette)
                true
            }

            PaneCommand.CLOSE_MENU,
            PaneCommand.CREATE_DIRECTORIES -> false
        }
    }

    /**
     * 统计当前选中且允许枚举子项的目录数量。
     *
     * @return 当前选中项中可浏览目录的数量。
     */
    private fun selectedBrowsableDirectoryCount(): Int {
        val readyEntries = state.entriesState as? PaneEntriesState.Ready ?: return 0
        val allEntries = if (state.inlineExpandedEntries.isEmpty()) {
            readyEntries.entries
        } else {
            readyEntries.entries + state.inlineExpandedEntries.values.flatMap { it.entries.orEmpty() }
        }
        return allEntries.count { entry ->
            entry.id in state.selectedEntryIds && entry.isBrowsableDirectory()
        }
    }

    /**
     * 只在命令启用时执行动作，保证快捷键、工具栏和命令面板不绕过状态来源。
     *
     * @param command 待执行命令。
     * @param action 具体命令动作。
     * @return 动作已执行时返回 `true`。
     */
    private fun executeIfEnabled(
        command: PaneCommand,
        action: () -> Unit,
    ): Boolean {
        if (!isEnabled(command)) return false
        action()
        return true
    }

}
