package com.oruke.onyx.app.component

import com.oruke.onyx.app.component.delegate.FileActionDelegate
import com.oruke.onyx.app.filesystem.isComputerLocation
import com.oruke.onyx.app.filesystem.isSystemVirtualLocation
import com.oruke.onyx.core.model.DeleteMode
import com.oruke.onyx.core.model.FileTransferOperation
import com.oruke.onyx.core.model.I18nMessage
import com.oruke.onyx.core.model.LocalizedException
import com.oruke.onyx.core.model.MessageKey
import com.oruke.onyx.core.model.PaneId
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileKind
import com.oruke.onyx.core.model.isTrashLocation
import com.oruke.onyx.vfs.api.TrashMoveRecord
import com.oruke.onyx.vfs.archive.ArchiveService

/**
 * 将选中项传输到目录；压缩包内条目自动改为解压，目标为回收站时转为移入回收站。
 *
 * @param sourcePaneId 来源面板。
 * @param targetDirectoryLocation 目标目录位置。
 * @param operation 复制或移动操作。
 */
internal fun DefaultRootComponent.requestTransferSelectedToDirectory(
    sourcePaneId: PaneId,
    targetDirectoryLocation: String,
    operation: FileTransferOperation,
) {
    if (isTrashLocation(targetDirectoryLocation)) {
        if (operation == FileTransferOperation.MOVE) {
            requestDropEntriesToTrash(sourcePaneId)
        } else {
            showPaneOperationFailure(
                sourcePaneId,
                LocalizedException(I18nMessage(MessageKey.MSG_LOCATION_NOT_DIRECTORY, targetDirectoryLocation)),
            )
        }
        return
    }
    val sourceLocation = paneState(sourcePaneId).location
    if (isSystemVirtualLocation(sourceLocation)) return
    val sourceBaseLocation = sourceLocation.takeUnless(::isComputerLocation)
    val entries = selectedEntriesInPane(sourcePaneId)
    if (entries.isEmpty()) return
    val archiveEntries = entries.filter { entry -> ArchiveService.parseArchiveLocation(entry.location) != null }
    val localEntries = entries.filter { entry -> ArchiveService.parseArchiveLocation(entry.location) == null }
    if (archiveEntries.isNotEmpty()) {
        archiveActionDelegate.launchArchiveExtractToDirectory(archiveEntries, targetDirectoryLocation)
    }
    if (localEntries.isNotEmpty()) {
        fileTransferDelegate.requestTransferEntriesToDirectory(
            entries = localEntries,
            targetDirectoryLocation = targetDirectoryLocation,
            operation = operation,
            clearClipboardOnSuccess = false,
            sourceBaseLocation = sourceBaseLocation,
        )
    }
}

/** 删除确认弹窗最多直接预览的条目数量。 */
private const val DELETE_PREVIEW_MAX_ITEMS = 5

/** 待删除条目集合的聚合摘要信息。 */
internal data class DeleteSelectionSummary(
    /** 用于弹窗展示的前若干条目标预览。 */
    val previewEntries: List<DeletePreviewItem>,
    /** 文件夹数量。 */
    val directoryCount: Int,
    /** 文件数量。 */
    val fileCount: Int,
    /** 已知文件总字节大小。 */
    val knownTotalBytes: Long,
)

/**
 * 汇总待删除条目集合的类型统计、已知文件总大小与前若干条预览信息。
 *
 * @param entries 待删除条目列表。
 * @return 用于驱动删除确认弹窗展示的聚合摘要。
 */
internal fun summarizeDeleteEntries(entries: List<VFile>): DeleteSelectionSummary {
    var directoryCount = 0
    var fileCount = 0
    var knownTotalBytes = 0L
    entries.forEach { entry ->
        if (entry.kind == VFileKind.DIRECTORY) {
            directoryCount += 1
        } else {
            fileCount += 1
            entry.sizeBytes?.takeIf { size -> size >= 0L }?.let { size ->
                knownTotalBytes += size
            }
        }
    }
    val previewEntries = entries.take(DELETE_PREVIEW_MAX_ITEMS).map { entry ->
        DeletePreviewItem(
            name = entry.name,
            isDirectory = entry.kind == VFileKind.DIRECTORY,
            sizeBytes = if (entry.kind == VFileKind.DIRECTORY) null else entry.sizeBytes,
            parentLocation = entry.parentLocation,
        )
    }
    return DeleteSelectionSummary(
        previewEntries = previewEntries,
        directoryCount = directoryCount,
        fileCount = fileCount,
        knownTotalBytes = knownTotalBytes,
    )
}

/**
 * 请求删除指定面板中选中的条目，支持默认策略删除与显式跳过回收站的彻底删除。
 *
 * 任何不可逆的彻底删除（含显式彻底删除、永久删除设置或远程/平台不支持回收站回退）均强制弹出确认对话框；
 * 仅当可恢复地移入回收站且用户显式关闭删除确认时直接执行。
 *
 * @param paneId 删除来源面板。
 * @param forcePermanent 为 `true` 时直接以彻底删除模式发起，跳过回收站并强制弹窗确认。
 */
internal fun DefaultRootComponent.requestDeleteSelectedInPane(
    paneId: PaneId,
    forcePermanent: Boolean = false,
) {
    if (isTrashLocation(paneState(paneId).location)) {
        requestPermanentDeleteTrashItems(paneId)
        return
    }
    val selectedEntries = selectedEntriesInPane(paneId)
    if (selectedEntries.isEmpty()) return

    val hasRemoteEntries = selectedEntries.any { entry -> entry.location.contains("://") }
    val trashUnavailableReason = when {
        hasRemoteEntries -> DeleteTrashUnavailableReason.REMOTE_STORAGE
        !trashService.isSupported -> DeleteTrashUnavailableReason.PLATFORM_UNSUPPORTED
        else -> DeleteTrashUnavailableReason.NONE
    }
    val canMoveToTrash = trashUnavailableReason == DeleteTrashUnavailableReason.NONE
    val requestedPermanent = forcePermanent || settings.value.deleteMode == DeleteMode.PERMANENT
    val willMoveToTrash = !requestedPermanent && canMoveToTrash
    val trashUnavailable = !requestedPermanent && !canMoveToTrash

    val request = FileActionDelegate.PendingDeleteRequest(paneId, selectedEntries, willMoveToTrash)
    // 不可逆的彻底删除始终要求二次确认；仅可撤销的回收站移动遵循 confirmBeforeDelete 开关。
    if (willMoveToTrash && !settings.value.confirmBeforeDelete) {
        fileActionDelegate.executeDeleteRequest(request)
        return
    }
    val summary = summarizeDeleteEntries(selectedEntries)
    fileActionDelegate.setPendingDeleteRequest(request)
    dialogState.value = RootDialogState.DeleteSelectionConfirmation(
        moveToTrash = willMoveToTrash,
        itemCount = selectedEntries.size,
        trashUnavailable = trashUnavailable,
        canSwitchToTrash = canMoveToTrash,
        trashUnavailableReason = if (willMoveToTrash) DeleteTrashUnavailableReason.NONE else trashUnavailableReason,
        previewEntries = summary.previewEntries,
        directoryCount = summary.directoryCount,
        fileCount = summary.fileCount,
        knownTotalBytes = summary.knownTotalBytes,
    )
    syncImmediateRootState()
}

/**
 * 在删除确认对话框打开期间切换「移到回收站」与「彻底删除」模式，并同步更新待执行删除请求。
 */
internal fun DefaultRootComponent.toggleDeleteDialogPermanentMode() {
    val currentDialog = dialogState.value as? RootDialogState.DeleteSelectionConfirmation ?: return
    if (!currentDialog.canSwitchToTrash) return
    val pending = fileActionDelegate.pendingDeleteRequest ?: return
    val nextMoveToTrash = !currentDialog.moveToTrash
    fileActionDelegate.setPendingDeleteRequest(pending.copy(moveToTrash = nextMoveToTrash))
    dialogState.value = currentDialog.copy(
        moveToTrash = nextMoveToTrash,
        trashUnavailable = false,
        trashUnavailableReason = DeleteTrashUnavailableReason.NONE,
    )
    syncImmediateRootState()
}

/**
 * 记录单文件重命名历史。
 *
 * @param source 原条目。
 * @param renamed 重命名后条目。
 */
internal fun DefaultRootComponent.recordRenameOperation(source: VFile, renamed: VFile) {
    fileOperationHistoryFacade.recordRenameOperation(source, renamed)
}

/** @param renameMap 批量重命名原条目与目标名称。 */
internal fun DefaultRootComponent.recordBatchRenameOperation(renameMap: List<Pair<VFile, String>>) {
    fileOperationHistoryFacade.recordBatchRenameOperation(renameMap)
}

/**
 * 记录移动操作历史。
 *
 * @param entries 被移动条目。
 * @param targetDirectoryLocation 根目标目录。
 * @param entryTargetDirectories 按条目 ID 指定的实际落盘父目录。
 * @param directorySteps 中间目录步骤。
 * @param createdDirectories 本次移动新建的中间目录。
 */
internal fun DefaultRootComponent.recordMoveOperation(
    entries: List<VFile>,
    targetDirectoryLocation: String,
    entryTargetDirectories: Map<String, String> = emptyMap(),
    directorySteps: List<com.oruke.onyx.shared.usecase.TransferDirectoryStep> = emptyList(),
    createdDirectories: List<VFile> = emptyList(),
) {
    fileOperationHistoryFacade.recordMoveOperation(
        entries = entries,
        targetDirectoryLocation = targetDirectoryLocation,
        entryTargetDirectories = entryTargetDirectories,
        directorySteps = directorySteps,
        createdDirectories = createdDirectories,
    )
}

/** @param records 回收站移动记录。 */
internal fun DefaultRootComponent.recordTrashDeleteOperation(records: List<TrashMoveRecord>) {
    fileOperationHistoryFacade.recordTrashDeleteOperation(records)
}

/**
 * 读取面板有效选中条目：在保留整目录选择能力的同时，对仅选中部分子项的内联展开父目录自动裁剪。
 *
 * @param paneId 面板 ID。
 * @return 去重与父子裁剪后的有效选中条目。
 */
internal fun DefaultRootComponent.selectedEntriesInPane(paneId: PaneId): List<VFile> {
    return paneState(paneId).effectiveSelectedEntries()
}
