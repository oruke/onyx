package com.oruke.onyx.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.oruke.onyx.app.component.PaneComponent
import com.oruke.onyx.app.component.PaneEntriesState
import com.oruke.onyx.app.component.PaneState
import com.oruke.onyx.app.component.RootComponent
import com.oruke.onyx.app.component.RootIntent
import com.oruke.onyx.app.component.RootState
import com.oruke.onyx.app.component.TrashContextMenuAction
import com.oruke.onyx.core.model.PaneId
import com.oruke.onyx.core.model.UserCommandPlacement
import com.oruke.onyx.vfs.api.FileContextMenuRequest

/**
 * PaneSurface 的绑定调用，将 RootComponent + PaneId 的重复参数封装为单次调用。
 *
 * 之前每个布局模式都复制粘贴 40+ 行 PaneSurface 参数，唯一差异仅在 PaneId。
 * 此函数统一绑定所有回调，消除冗余。
 *
 * @param paneId 待渲染的面板标识。
 * @param state 根组件当前状态。
 * @param rootComponent 根组件业务接口。
 * @param modifier 面板布局修饰符。
 * @param dragBindings 标签与文件拖放绑定。
 */
@Composable
internal fun BoundPaneSurface(
    paneId: PaneId,
    state: RootState,
    rootComponent: RootComponent,
    modifier: Modifier = Modifier,
    dragBindings: PaneDragBindings,
    onGlobalShortcutBlockChange: (Boolean) -> Unit = {},
) {
    val paneState: PaneState = when (paneId) {
        PaneId.PRIMARY -> state.primaryPane
        PaneId.SECONDARY -> state.secondaryPane
    }
    val paneComponent: PaneComponent = when (paneId) {
        PaneId.PRIMARY -> rootComponent.primaryPane
        PaneId.SECONDARY -> rootComponent.secondaryPane
    }

    fun dispatch(intent: RootIntent) {
        rootComponent.dispatch(intent)
    }

    val actions = PaneActions(
        onUserCommand = { id, entries -> dispatch(RootIntent.ExecuteUserCommand(paneId, id, entries)) },
        onDeleteSelection = { dispatch(RootIntent.RequestDeleteSelectedInPane(paneId)) },
        onDeletePermanently = { dispatch(RootIntent.RequestDeleteSelectedInPane(paneId, permanent = true)) },
        onExtractSelection = { dispatch(RootIntent.ExtractSelectedInPane(paneId)) },
        onExtractToDirectory = { dispatch(RootIntent.ExtractToDirectoryInPane(paneId)) },
        onExtractSmart = { dispatch(RootIntent.ExtractSmartInPane(paneId)) },
        onCreateZipArchive = { dispatch(RootIntent.BeginCreateZipArchiveInPane(paneId)) },
        onBatchRename = { dispatch(RootIntent.BatchRenameInPane(paneId)) },
        onCopySelection = { dispatch(RootIntent.StageCopySelectedInPane(paneId)) },
        onCutSelection = { dispatch(RootIntent.StageCutSelectedInPane(paneId)) },
        onPaste = { dispatch(RootIntent.RequestPasteIntoPane(paneId)) },
        canUndo = state.operationHistoryState.canUndo,
        canRedo = state.operationHistoryState.canRedo,
        onUndo = { dispatch(RootIntent.UndoLastFileOperation) },
        onRedo = { dispatch(RootIntent.RedoLastFileOperation) },
        onBeginCreateDirectory = { dispatch(RootIntent.BeginCreateDirectoriesInPane(paneId)) },
        onToggleFavoriteLocation = { location -> dispatch(RootIntent.ToggleFavoriteLocation(location)) },
        onOpenSettings = { dispatch(RootIntent.OpenSettings) },
        onShowQuickOpen = { dispatch(RootIntent.ShowQuickOpen) },
        onShowSearchPanel = { dispatch(RootIntent.ShowSearchPanel) },
        onTogglePreviewPane = { dispatch(RootIntent.TogglePreviewPane) },
        supportsContextMenuOpenWith = rootComponent::supportsContextMenuOpenWith,
        onFileContextMenuCommand = { command, entries ->
            dispatch(RootIntent.ExecuteFileContextMenuCommand(command, entries))
        },
        onOpenTerminal = { location -> dispatch(RootIntent.OpenTerminalAt(location)) },
        isArchiveFileName = rootComponent::isArchiveFileName,
        isImageFileName = rootComponent::isImageFileName,
        onQueryContextMenuSections = { request: FileContextMenuRequest ->
            rootComponent.listContextMenuSections(request)
        },
        onTrashAction = { action ->
            when (action) {
                is TrashContextMenuAction.Restore ->
                    dispatch(RootIntent.RestoreSelectedTrashItems(paneId, action.entryIds))
                TrashContextMenuAction.RestoreAll ->
                    dispatch(RootIntent.RestoreAllTrashItems(paneId))
                is TrashContextMenuAction.OpenOriginalLocation ->
                    dispatch(RootIntent.OpenTrashItemOriginalLocation(paneId, action.entry))
                is TrashContextMenuAction.DeletePermanently ->
                    dispatch(RootIntent.RequestPermanentDeleteTrashItems(paneId, action.entryIds))
                is TrashContextMenuAction.CopyOriginalPath ->
                    dispatch(RootIntent.CopyTrashItemOriginalPaths(paneId, action.entries))
                TrashContextMenuAction.EmptyTrash ->
                    dispatch(RootIntent.RequestEmptyTrash(paneId))
            }
        },
    )
    val commandShortcuts = remember(state.settings.commandShortcutOverrides) {
        commandShortcutMapFromSettings(state.settings.commandShortcutOverrides)
    }

    PaneSurface(
        model = PaneSurfaceModel(
            state = paneState,
            active = state.activePane == paneId,
            userCommands = UserCommandPlacement.entries.associateWith(rootComponent::userCommandsForPlacement),
            component = paneComponent,
            actions = actions,
            commandShortcuts = commandShortcuts,
            canPaste = state.canPaste,
            favoriteLocations = state.settings.favoriteLocations,
            recentLocations = state.settings.recentLocations,
            canGoUp = rootComponent.canGoUp(paneState.location),
            canCreateEntries = rootComponent.canCreateEntries(paneState.location) &&
                paneState.entriesState !is PaneEntriesState.Failure,
            modalOverlayVisible = state.quickOpenState.visible || state.dialogState != null,
            onActivate = { dispatch(RootIntent.ActivatePane(paneId)) },
            windowActivationRequest = state.windowActivationRequest,
            addressBarFocusRequestId = state.addressBarFocusRequests[paneId] ?: 0,
            onGlobalShortcutBlockChange = onGlobalShortcutBlockChange,
            fileLabels = remember(
                paneState.entriesState,
                paneState.inlineExpandedEntries,
                state.settings.fileLabelRules,
            ) {
                rootComponent.matchFileLabels(
                    (paneState.entriesState as? PaneEntriesState.Ready)?.entries.orEmpty() +
                        paneState.inlineExpandedEntries.values.flatMap { it.entries.orEmpty() },
                )
            },
        ),
        dragBindings = dragBindings,
        services = PaneSurfaceServices(
            loadThumbnail = rootComponent::loadThumbnail,
            loadArchiveThumbnail = rootComponent::loadArchiveThumbnail,
            readFileHash = rootComponent::readFileHash,
            readArchiveInfo = rootComponent::readArchiveInfo,
            buildBreadcrumbs = rootComponent::buildBreadcrumbs,
            suggestAddressLocations = rootComponent::suggestAddressLocations,
            peekCachedThumbnail = rootComponent::peekCachedThumbnail,
            peekCachedArchiveThumbnail = rootComponent::peekCachedArchiveThumbnail,
            loadVersionedThumbnail = rootComponent::loadThumbnail,
            loadVersionedArchiveThumbnail = rootComponent::loadArchiveThumbnail,
        ),
        modifier = modifier,
    )
}
