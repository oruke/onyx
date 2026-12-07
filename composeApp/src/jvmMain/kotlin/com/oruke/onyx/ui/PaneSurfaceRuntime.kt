package com.oruke.onyx.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.oruke.onyx.app.component.PaneCommandController
import com.oruke.onyx.app.component.PaneCommandExecutionContext
import com.oruke.onyx.app.component.PaneCommandExternalActions
import com.oruke.onyx.app.component.PaneComponent
import com.oruke.onyx.app.component.PaneContextMenuCommandController
import com.oruke.onyx.app.component.PaneContextMenuExternalActions
import com.oruke.onyx.app.component.PaneIntent
import com.oruke.onyx.app.component.RootIntent
import com.oruke.onyx.app.component.PaneState
import com.oruke.onyx.app.filesystem.ArchiveInfoRequest
import com.oruke.onyx.app.filesystem.ArchiveInfoResult
import com.oruke.onyx.app.filesystem.FileHashRequest
import com.oruke.onyx.app.filesystem.FileHashResult
import com.oruke.onyx.app.filesystem.VfsBreadcrumb
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.ui.theme.FileDropZone
import com.oruke.onyx.ui.theme.TabDropZone
import com.oruke.onyx.ui.theme.key
import com.oruke.onyx.vfs.api.FileContextMenuSection
import com.oruke.onyx.core.model.FileLabelStyle
import com.oruke.onyx.core.model.UserCommandPlacement
import com.oruke.onyx.core.model.UserCommandDefinition
import com.oruke.onyx.core.model.isTrashLocation

/**
 * 面板视图所需的稳定状态、组件和跨组件动作。
 */
internal data class PaneSurfaceModel(
    /** 当前面板状态快照。 */
    val state: PaneState,
    /** 当前面板是否为活动面板。 */
    val active: Boolean,
    /** 面板业务组件。 */
    val component: PaneComponent,
    /** 需要根组件参与的面板动作。 */
    val actions: PaneActions,
    /** 当前生效的命令快捷键映射。 */
    val commandShortcuts: OnyxCommandShortcutMap,
    /** 当前目标是否允许粘贴。 */
    val canPaste: Boolean,
    /** 用户收藏的位置列表。 */
    val favoriteLocations: List<String>,
    /** 激活当前面板的回调。 */
    val onActivate: () -> Unit,
    /** 最近访问位置列表，供地址栏自动补全。 */
    val recentLocations: List<String> = emptyList(),
    /** 当前面板位置是否存在上级目录。 */
    val canGoUp: Boolean = true,
    /** 当前面板位置是否允许新建文件或目录。 */
    val canCreateEntries: Boolean = true,
    /** 全局模态浮层（Quick Open 或对话框）是否正在显示，关闭后自动归还面板焦点。 */
    val modalOverlayVisible: Boolean = false,
    /** 组件计算的文件着色，包含已展开子项。 */
    val fileLabels: Map<String, FileLabelStyle> = emptyMap(),
    /** 组件按展示入口筛选的用户命令。 */
    val userCommands: Map<UserCommandPlacement, List<UserCommandDefinition>> = emptyMap(),
    /** 主窗口由子窗口唤起置前聚焦时的递增编号，用于同步恢复活动面板键盘焦点。 */
    val windowActivationRequest: Long = 0L,
    /** 来自窗口级全局快捷键的地址栏聚焦请求递增编号。 */
    val addressBarFocusRequestId: Int = 0,
    /** 上报当前面板是否由文本输入框或局部右键菜单独占键盘输入，避免全局快捷键劫持输入。 */
    val onGlobalShortcutBlockChange: (Boolean) -> Unit = {},
)

/**
 * 面板 UI 使用的文件预览与路径服务。
 */
internal data class PaneSurfaceServices(
    /** 加载普通文件缩略图。 */
    val loadThumbnail: suspend (String, Int) -> ImageBitmap?,
    /** 加载压缩包内容缩略图。 */
    val loadArchiveThumbnail: suspend (String, Int) -> ImageBitmap?,
    /** 读取文件哈希。 */
    val readFileHash: suspend (FileHashRequest) -> FileHashResult,
    /** 读取压缩包信息。 */
    val readArchiveInfo: suspend (ArchiveInfoRequest) -> ArchiveInfoResult,
    /** 将位置解析为面包屑。 */
    val buildBreadcrumbs: (String) -> List<VfsBreadcrumb>,
    /** 地址栏路径自动补全建议服务。 */
    val suggestAddressLocations: suspend (String, List<String>) -> List<String> = { _, _ -> emptyList() },
    /** 同步查询内存中的图片缩略图。 */
    val peekCachedThumbnail: (String, Int, Long?, Long?) -> ImageBitmap? = { _, _, _, _ -> null },
    /** 同步查询内存中的压缩包封面缩略图。 */
    val peekCachedArchiveThumbnail: (String, Int, Long?, Long?) -> ImageBitmap? = { _, _, _, _ -> null },
    /** 加载带版本指纹的图片缩略图。 */
    val loadVersionedThumbnail: (suspend (String, Int, Long?, Long?) -> ImageBitmap?)? = null,
    /** 加载带版本指纹的压缩包封面缩略图。 */
    val loadVersionedArchiveThumbnail: (suspend (String, Int, Long?, Long?) -> ImageBitmap?)? = null,
)

/**
 * 面板 Composable 生命周期内的瞬时交互状态。
 *
 * @param inlineEditActive 初始时是否正在进行内联编辑。
 */
internal class PaneSurfaceUiState(inlineEditActive: Boolean) {
    /** 是否显示当前右键菜单。 */
    var contextMenuVisible by mutableStateOf(false)

    /** 地址栏是否正在文本编辑。 */
    var addressBarEditing by mutableStateOf(false)

    /** 递增触发地址栏进入编辑并全选的外部请求编号（如 `Ctrl+L` / `Alt+D`）。 */
    var addressBarFocusRequestId by mutableStateOf(0)

    /** 过滤输入框是否持有焦点。 */
    var filterFocused by mutableStateOf(false)

    /** 上一次组合时是否存在内联编辑。 */
    var inlineEditWasActive by mutableStateOf(inlineEditActive)

    /** 上一次效应同步时筛选框是否处于可见且持有焦点的状态。 */
    var filterWasFocused by mutableStateOf(false)

    /** 上一次效应同步时命令面板是否可见。 */
    var commandPaletteWasVisible by mutableStateOf(false)

    /** 上一次效应同步时右键菜单是否可见。 */
    var contextMenuWasVisible by mutableStateOf(false)

    /** 上一次效应同步时地址栏是否正在编辑。 */
    var addressBarWasEditing by mutableStateOf(false)

    /** 上一次效应同步时全局浮层（Quick Open 或对话框）是否可见。 */
    var modalOverlayWasVisible by mutableStateOf(false)

    /** 当前可见网格视图的列数（用于画廊/此电脑 2D 方向键步长）。 */
    var gridColumnCount by mutableStateOf(1)

    /** 当前视口完整可见的条目数量（用于 PageUp / PageDown 翻页步长）。 */
    var viewportPageSize by mutableStateOf(DEFAULT_VIEWPORT_PAGE_STEP)

    /** 右键菜单在面板内的锚点。 */
    var contextMenuOffset by mutableStateOf(IntOffset.Zero)

    /** 当前右键菜单作用的条目 ID。 */
    var contextMenuEntryIds by mutableStateOf<Set<String>>(emptySet())

    /** 平台菜单异步结果的版本标识。 */
    var contextMenuQueryToken by mutableStateOf(0)

    /** 当前平台菜单分组。 */
    var contextMenuSections by mutableStateOf<List<FileContextMenuSection>>(emptyList())

    /** 当前面板的窗口坐标范围。 */
    var paneBounds by mutableStateOf<IntRect?>(null)

    /** 标签栏最近注册的放置区域。 */
    var tabBarDropZone by mutableStateOf<TabDropZone?>(null)
}

/**
 * 面板视图运行时控制器，集中提供命令、菜单、焦点和拖放状态变更。
 */
internal class PaneSurfaceRuntime(
    /** 面板状态与动作模型。 */
    val model: PaneSurfaceModel,
    /** 标签及文件拖放绑定。 */
    val dragBindings: PaneDragBindings,
    /** 文件预览与路径服务。 */
    val services: PaneSurfaceServices,
    /** 当前组合的瞬时 UI 状态。 */
    val ui: PaneSurfaceUiState,
    /** 面板主键盘焦点请求器。 */
    val focusRequester: FocusRequester,
    /** 过滤输入框焦点请求器。 */
    val filterFocusRequester: FocusRequester,
    /** 面板命令控制器。 */
    val commands: PaneCommandController,
    /** 面板右键菜单命令控制器。 */
    val menuCommands: PaneContextMenuCommandController,
    /** 平台右键菜单动作加载器。 */
    val platformActionLoader: PaneContextMenuPlatformActionLoader,
) {
    /** 当前面板状态。 */
    val state: PaneState
        get() = model.state

    /**
     * 派发面板 intent。
     *
     * @param intent 待处理的面板 intent。
     */
    fun dispatch(intent: PaneIntent) {
        commands.dispatch(intent)
    }

    /**
     * 执行统一 UI 命令。
     *
     * @param command 待执行命令。
     * @return 命令已处理时返回 `true`。
     */
    fun executeCommand(command: OnyxCommand): Boolean {
        val paneCommand = command.toPaneCommand()
        if (paneCommand != null) {
            return commands.execute(paneCommand)
        }
        return when (command) {
            OnyxCommand.QuickOpen -> {
                model.actions.onShowQuickOpen()
                true
            }

            OnyxCommand.ShowSearchPanel -> {
                model.actions.onShowSearchPanel()
                true
            }

            OnyxCommand.FocusAddressBar -> {
                focusAddressBar()
                true
            }

            OnyxCommand.TogglePreviewPane -> {
                model.actions.onTogglePreviewPane()
                true
            }

            else -> false
        }
    }

    /** 请求地址栏进入文本编辑态并全选路径，同步标记编辑中以防浮层关闭效应抢回焦点。 */
    fun focusAddressBar() {
        model.onActivate()
        ui.contextMenuVisible = false
        ui.addressBarEditing = true
        ui.addressBarFocusRequestId += 1
    }

    /**
     * 判断统一 UI 命令当前是否可用。
     *
     * @param command 待判断命令。
     * @return 命令可执行时返回 `true`。
     */
    fun isCommandEnabled(command: OnyxCommand): Boolean {
        val paneCommand = command.toPaneCommand()
        if (paneCommand != null) {
            return commands.isEnabled(paneCommand)
        }
        return when (command) {
            OnyxCommand.QuickOpen,
            OnyxCommand.ShowSearchPanel,
            OnyxCommand.FocusAddressBar,
            OnyxCommand.TogglePreviewPane -> true

            else -> false
        }
    }

    /** 打开过滤输入框。 */
    fun openFilterInput() {
        commands.openFilterInput()
    }

    /** 关闭过滤输入框并把键盘焦点还给文件面板。 */
    fun closeFilterInput() {
        commands.closeFilterInput()
        ui.filterFocused = false
        focusRequester.requestFocus()
    }

    /** 用当前面板边界更新标签栏放置区域。 */
    fun reportTabDropZone() {
        val zone = ui.tabBarDropZone ?: return
        dragBindings.tabDropZones[state.paneId] = zone.copy(bounds = ui.paneBounds ?: zone.bounds)
    }

    /**
     * 注册文件放置区域。
     *
     * @param zone 文件放置区域。
     */
    fun updateFileDropZone(zone: FileDropZone) {
        dragBindings.fileDropZones[zone.key] = zone
    }

    /**
     * 注销已离屏或销毁的文件放置区域，避免残留幽灵热区误收拖放文件。
     *
     * @param zoneKey 放置区域注册键。
     */
    fun removeFileDropZone(zoneKey: String) {
        dragBindings.fileDropZones.remove(zoneKey)
    }

    /**
     * 清理当前面板注册的全部标签与文件放置热区（例如双栏切单栏隐藏副面板时）。
     */
    fun clearPaneDropZones() {
        val paneId = state.paneId
        dragBindings.tabDropZones.remove(paneId)
        val staleKeys = dragBindings.fileDropZones.entries
            .filter { (_, zone) -> !zone.isSidebarTarget && zone.paneId == paneId }
            .map { (key, _) -> key }
        staleKeys.forEach { key -> dragBindings.fileDropZones.remove(key) }
    }

    /**
     * 展示文件条目的右键菜单，并启动平台菜单查询。
     *
     * @param entryId 右键命中的条目 ID。
     * @param entrySelected 命中条目是否已选中。
     * @param pointerPosition 菜单锚点位置。
     * @param readyEntries 当前面板已加载条目。
     */
    fun showEntryContextMenu(
        entryId: String,
        entrySelected: Boolean,
        pointerPosition: IntOffset,
        readyEntries: List<VFile>,
    ) {
        model.onActivate()
        ui.contextMenuVisible = false
        ui.contextMenuOffset = pointerPosition
        val targetIds = if (entrySelected && state.selectedEntryIds.isNotEmpty()) {
            state.selectedEntryIds
        } else {
            setOf(entryId)
        }
        ui.contextMenuEntryIds = targetIds
        ui.contextMenuSections = emptyList()
        val nextToken = ui.contextMenuQueryToken + 1
        ui.contextMenuQueryToken = nextToken
        if (isTrashLocation(state.location)) {
            if (!entrySelected) dispatch(PaneIntent.SelectEntry(entryId))
            ui.contextMenuVisible = true
            return
        }
        platformActionLoader.load(
            targetEntries = readyEntries.filter { entry -> entry.id in targetIds },
            token = nextToken,
        )
        if (!entrySelected) dispatch(PaneIntent.SelectEntry(entryId))
    }

    /**
     * 展示文件列表空白区域的右键菜单。
     *
     * @param pointerPosition 菜单锚点位置。
     */
    fun showBlankContextMenu(pointerPosition: IntOffset) {
        ui.contextMenuVisible = false
        ui.contextMenuOffset = pointerPosition
        ui.contextMenuEntryIds = emptySet()
        ui.contextMenuSections = emptyList()
        ui.contextMenuQueryToken += 1
        ui.contextMenuVisible = true
    }
}

/**
 * 为当前组合构建面板运行时控制器，并保留需要跨重组维持的焦点与菜单状态。
 *
 * @param model 面板状态与动作模型。
 * @param dragBindings 标签及文件拖放绑定。
 * @param services 文件预览与路径服务。
 * @return 当前组合可使用的面板运行时控制器。
 */
@Composable
internal fun rememberPaneSurfaceRuntime(
    model: PaneSurfaceModel,
    dragBindings: PaneDragBindings,
    services: PaneSurfaceServices,
): PaneSurfaceRuntime {
    val ui = remember { PaneSurfaceUiState(model.state.inlineEditState != null) }
    val focusRequester = remember { FocusRequester() }
    val filterFocusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    val commands = PaneCommandController(
        state = model.state,
        component = model.component,
        executionContext = PaneCommandExecutionContext(
            canPaste = model.canPaste,
            canUndo = model.actions.canUndo,
            canRedo = model.actions.canRedo,
            canCreateEntries = model.canCreateEntries,
            canGoUp = model.canGoUp,
        ),
        externalActions = PaneCommandExternalActions(
            onBeginCreateDirectory = model.actions.onBeginCreateDirectory,
            onCopySelection = model.actions.onCopySelection,
            onCutSelection = model.actions.onCutSelection,
            onPaste = model.actions.onPaste,
            onUndo = model.actions.onUndo,
            onRedo = model.actions.onRedo,
            onDeleteSelection = model.actions.onDeleteSelection,
            onDeletePermanently = model.actions.onDeletePermanently,
            onToggleFavoriteLocation = model.actions.onToggleFavoriteLocation,
            onOpenSettings = model.actions.onOpenSettings,
        ),
    )
    val menuCommands = PaneContextMenuCommandController(
        paneCommandController = commands,
        externalActions = PaneContextMenuExternalActions(
            onBatchRename = model.actions.onBatchRename,
            onExtractSelection = model.actions.onExtractSelection,
            onExtractToDirectory = model.actions.onExtractToDirectory,
            onExtractSmart = model.actions.onExtractSmart,
            onCreateZipArchive = model.actions.onCreateZipArchive,
            onFileContextMenuCommand = model.actions.onFileContextMenuCommand,
            onOpenTerminal = model.actions.onOpenTerminal,
            onUserCommand = model.actions.onUserCommand,
            onTrashCommand = model.actions.onTrashAction,
        ),
    )
    val platformActionLoader = PaneContextMenuPlatformActionLoader(
        coroutineScope = coroutineScope,
        actions = model.actions,
        onShowContextMenu = { ui.contextMenuVisible = true },
        isLatestToken = { token -> ui.contextMenuQueryToken == token },
        onSectionsLoaded = { sections -> ui.contextMenuSections = sections },
    )
    return PaneSurfaceRuntime(
        model,
        dragBindings,
        services,
        ui,
        focusRequester,
        filterFocusRequester,
        commands,
        menuCommands,
        platformActionLoader,
    )
}

/** 视口布局尚未完成测量时的默认 PageUp/PageDown 翻页步长。 */
private const val DEFAULT_VIEWPORT_PAGE_STEP = 10
