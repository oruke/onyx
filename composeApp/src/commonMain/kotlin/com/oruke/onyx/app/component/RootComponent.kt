package com.oruke.onyx.app.component

import com.oruke.onyx.vfs.api.OpenWithApp
import com.oruke.onyx.app.filesystem.ArchiveInfoRequest
import com.oruke.onyx.app.filesystem.ArchiveInfoResult
import com.oruke.onyx.vfs.api.FileContextMenuCommand
import com.oruke.onyx.vfs.api.FileContextMenuRequest
import com.oruke.onyx.vfs.api.FileContextMenuSection
import com.oruke.onyx.app.filesystem.FileHashRequest
import com.oruke.onyx.app.filesystem.FileHashResult
import com.oruke.onyx.app.filesystem.PreviewTextRequest
import com.oruke.onyx.app.filesystem.PreviewTextResult
import com.oruke.onyx.vfs.api.RemoteCredentialSavePolicy
import com.oruke.onyx.vfs.api.SystemMenuAction
import com.oruke.onyx.vfs.api.TransferConflictStrategy
import com.oruke.onyx.app.filesystem.VfsBreadcrumb
import com.oruke.onyx.vfs.api.VfsConnectionTestRequest
import com.oruke.onyx.vfs.api.VfsConnectionTestResult
import com.oruke.onyx.vfs.api.VfsProtocol
import com.oruke.onyx.vfs.api.VfsProviderCapability
import com.oruke.onyx.core.model.BackgroundTask
import com.oruke.onyx.core.model.AppLocale
import com.oruke.onyx.core.model.BatchRenameDraft
import com.oruke.onyx.core.model.FileTransferOperation
import com.oruke.onyx.core.model.I18nMessage
import com.oruke.onyx.core.model.ImageFitMode
import com.oruke.onyx.core.model.ImageViewerState
import com.oruke.onyx.core.model.OnyxSettings
import com.oruke.onyx.core.model.SidebarSectionKey
import com.oruke.onyx.core.model.PaneId
import com.oruke.onyx.core.model.PaneLayoutMode
import com.oruke.onyx.core.model.PaneRoleState
import com.oruke.onyx.core.model.RemoteConnectionProfile
import com.oruke.onyx.core.model.RemoteConnectionProtocol
import com.oruke.onyx.core.model.RemoteConnectionSavePolicy
import com.oruke.onyx.core.model.S3ConnectionConfig
import com.oruke.onyx.core.model.SearchScope
import com.oruke.onyx.core.model.SystemQuickAccessLocation
import com.oruke.onyx.core.model.VFile
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.StateFlow

internal data class RootState(
    /** 当前文件面板布局模式。 */
    val layoutMode: PaneLayoutMode,
    /** 双面板分隔位置比例。 */
    val paneSplitFraction: Float,
    /** 当前接收用户操作的面板。 */
    val activePane: PaneId,
    /** 主次面板当前角色关系。 */
    val paneRoles: PaneRoleState = PaneRoleState.fromSource(activePane),
    /** 主面板状态。 */
    val primaryPane: PaneState,
    /** 次面板状态。 */
    val secondaryPane: PaneState,
    /** 侧栏目录树状态。 */
    val sidebarTreeState: SidebarTreeState,
    /** 操作系统文件管理器提供的快速访问位置。 */
    val systemQuickAccessLocations: List<SystemQuickAccessLocation>,
    /** 当前应用设置。 */
    val settings: OnyxSettings,
    /** 会话恢复进度。 */
    val sessionRestoreState: SessionRestoreState,
    /** 当前根级对话框状态。 */
    val dialogState: RootDialogState?,
    /** 当前剪贴板是否包含可粘贴文件。 */
    val canPaste: Boolean,
    /** 后台任务快照。 */
    val tasks: List<BackgroundTask>,
    /** 是否显示预览面板。 */
    val showPreviewPane: Boolean = false,
    /** 文件搜索面板状态。 */
    val searchState: SearchPanelState = SearchPanelState(),
    /** 与完整搜索互相独立的快速打开状态。 */
    val quickOpenState: SearchPanelState = SearchPanelState(mode = SearchPanelMode.QUICK_OPEN),
    /** 可撤销与重做的文件操作历史状态。 */
    val operationHistoryState: OperationHistoryState = OperationHistoryState(),
    /** 由子窗口（如独立搜索窗口）请求主文件管理器窗口置前聚焦的递增信号。 */
    val windowActivationRequest: Long = 0L,
    /** 按面板隔离的窗口级地址栏聚焦请求递增信号，避免切换活动面板时误重放历史请求。 */
    val addressBarFocusRequests: Map<PaneId, Int> = emptyMap(),
)

/**
 * 文件操作历史的可用状态。
 *
 * @property canUndo 当前是否存在可撤销操作。
 * @property canRedo 当前是否存在可重做操作。
 */
internal data class OperationHistoryState(
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
)

internal data class SidebarTreeState(
    val roots: List<SidebarTreeNode>,
)

internal data class SidebarTreeNode(
    val location: String,
    val label: String,
    val expanded: Boolean,
    val loadState: SidebarTreeNodeLoadState,
    val loadError: String? = null,
    val children: List<SidebarTreeNode> = emptyList(),
)

internal enum class SidebarTreeNodeLoadState {
    IDLE,
    LOADING,
    READY,
    FAILURE,
}

internal sealed interface SessionRestoreState {
    data object Loading : SessionRestoreState

    data object Ready : SessionRestoreState

    data class Failed(
        val reason: I18nMessage?,
    ) : SessionRestoreState
}

/** 无法移入系统回收站的原因分类。 */
internal enum class DeleteTrashUnavailableReason {
    /** 支持移入回收站。 */
    NONE,

    /** 当前操作系统平台不支持回收站能力。 */
    PLATFORM_UNSUPPORTED,

    /** 所选目标包含远程协议路径，不支持本地系统回收站。 */
    REMOTE_STORAGE,
}

/** 删除确认弹窗中的单条目可视化预览摘要，严格收敛到抽象字段不暴露底层文件系统对象。 */
internal data class DeletePreviewItem(
    /** 条目显示名称。 */
    val name: String,
    /** 是否为文件夹。 */
    val isDirectory: Boolean,
    /** 已知文件大小（字节），文件夹或未知时为 `null`。 */
    val sizeBytes: Long?,
    /** 所在父目录路径，用于单项确认或路径核对。 */
    val parentLocation: String? = null,
)

internal sealed interface RootDialogState {
    /** 删除所选条目的确认对话框状态，支持按能力在移入回收站与彻底删除之间切换。 */
    data class DeleteSelectionConfirmation(
        /** 当前是否以移入系统回收站方式执行；`false` 表示直接彻底删除。 */
        val moveToTrash: Boolean,
        /** 待删除的有效条目总数。 */
        val itemCount: Int,
        /** 是否因平台或存储限制导致回收站不可用。 */
        val trashUnavailable: Boolean,
        /** 是否允许用户在当前弹窗内切换移入回收站与彻底删除模式。 */
        val canSwitchToTrash: Boolean = false,
        /** 回收站不可用的具体原因。 */
        val trashUnavailableReason: DeleteTrashUnavailableReason = if (trashUnavailable) {
            DeleteTrashUnavailableReason.PLATFORM_UNSUPPORTED
        } else {
            DeleteTrashUnavailableReason.NONE
        },
        /** 用于弹窗预览的前若干条目标摘要。 */
        val previewEntries: List<DeletePreviewItem> = emptyList(),
        /** 待删除条目中的文件夹数量。 */
        val directoryCount: Int = 0,
        /** 待删除条目中的文件数量。 */
        val fileCount: Int = 0,
        /** 待删除文件中已知字节大小总和。 */
        val knownTotalBytes: Long = 0L,
    ) : RootDialogState

    /** 回收站内永久删除所选条目的强制确认对话框状态。 */
    data class TrashPermanentDeleteConfirmation(
        /** 发起删除操作的面板标识。 */
        val paneId: PaneId,
        /** 待永久删除的回收站条目 ID 集合。 */
        val entryIds: Set<String>,
        /** 待永久删除的条目数量。 */
        val itemCount: Int,
        /** 用于弹窗预览的前若干条目标摘要。 */
        val previewEntries: List<DeletePreviewItem> = emptyList(),
        /** 待永久删除条目中的文件夹数量。 */
        val directoryCount: Int = 0,
        /** 待永久删除条目中的文件数量。 */
        val fileCount: Int = 0,
        /** 待永久删除文件中已知字节大小总和。 */
        val knownTotalBytes: Long = 0L,
    ) : RootDialogState

    /**
     * 清空回收站的强制确认对话框状态。
     *
     * @property paneId 发起清空操作的面板标识。
     * @property itemCount 当前回收站内的条目总数。
     */
    data class EmptyTrashConfirmation(
        val paneId: PaneId,
        val itemCount: Int,
    ) : RootDialogState

    data class ConflictResolution(
        val sourceName: String,
        val targetLocation: String,
        val operation: FileTransferOperation,
        val currentIndex: Int,
        val total: Int,
    ) : RootDialogState

    data class CreateDirectories(
        val paneId: PaneId,
        val location: String,
        val draft: String,
        val error: CreateDirectoriesDialogError? = null,
    ) : RootDialogState

    data class Settings(
        /** 当前设置草稿。 */
        val draft: OnyxSettings,
        /** 打开设置窗口瞬间的原始快照，用于未保存脏态检测与按字段精准合并。 */
        val initialDraft: OnyxSettings = draft,
        /** 当前进程 JVM 堆内存快照与启动配置状态。 */
        val memoryStatus: com.oruke.onyx.app.filesystem.JvmMemoryStatus =
            com.oruke.onyx.app.filesystem.JvmMemoryStatus(),
    ) : RootDialogState

    /**
     * 网络位置管理窗口状态，独立于应用设置窗口保存远程连接配置。
     */
    data class RemoteConnections(
        val remoteConnectionDraft: RemoteConnectionDraft = RemoteConnectionDraft(),
        val editingRemoteConnectionId: String? = null,
        val remoteConnectionTestState: RemoteConnectionTestState = RemoteConnectionTestState.Idle,
        val remoteConnectionError: RemoteConnectionDialogError? = null,
        val saving: Boolean = false,
    ) : RootDialogState

    /** 批量重命名的规则草稿、预设与执行状态。 */
    data class BatchRename(
        /** 发起操作的文件面板。 */
        val paneId: PaneId,
        /** 当前待处理条目，保持组件给出的顺序。 */
        val entries: List<VFile>,
        /** 是否正在执行文件变更。 */
        val executing: Boolean = false,
        /** 正在执行批量重命名的后台任务 ID，用于执行态实时取消。 */
        val executingTaskId: String? = null,
        /** 已完成比例。 */
        val progress: Float = 0f,
        /** 已处理条目数量。 */
        val processedCount: Int = 0,
        /** 当前任务的进度详情。 */
        val currentDetail: String = "",
        /** 整批操作是否执行完成。 */
        val completed: Boolean = false,
        /** 文件执行失败信息，与表单校验错误区分。 */
        val errorMessage: I18nMessage? = null,
        /** 组件持有的表单草稿。 */
        val draft: BatchRenameDraft = BatchRenameDraft(),
        /** 组件规划后的完整名称预览。 */
        val renameResults: List<Pair<VFile, String>> = emptyList(),
        /** 按父目录分组的既有全部条目名快照，用于预览期检测与未选中兄弟文件的碰撞。 */
        val siblingNamesByParent: Map<String, Set<String>> = emptyMap(),
        /** 存在非法名称、重名或与目录既有文件碰撞的条目 ID 集合。 */
        val conflictEntryIds: Set<String> = emptySet(),
        /** 预览校验失败，失败时禁止执行。 */
        val validationMessage: I18nMessage? = null,
        /** 当前选中的已保存预设。 */
        val selectedPresetId: String? = null,
        /** 保存或覆盖预设使用的名称草稿。 */
        val presetName: String = "",
    ) : RootDialogState

    /**
     * 创建 ZIP 压缩包对话框状态。
     *
     * @property paneId 发起压缩操作的面板标识。
     * @property location 新归档写入的父目录位置。
     * @property entries 待打包的文件或目录。
     * @property draft 用户输入的归档名称草稿。
     * @property error 当前名称校验错误。
     */
    data class CreateZipArchive(
        /** 发起压缩操作的面板标识。 */
        val paneId: PaneId,
        /** 新归档写入的父目录位置。 */
        val location: String,
        /** 待打包的文件或目录。 */
        val entries: List<VFile>,
        /** 用户输入的归档名称草稿。 */
        val draft: String,
        /** 当前名称校验错误。 */
        val error: CreateZipArchiveDialogError? = null,
    ) : RootDialogState

    /** 压缩包密码输入对话框 */
    data class ArchivePassword(
        val archiveName: String,
        val error: I18nMessage? = null,
        /** 失败重试计数，每次错误递增以便 UI 在保留草稿时重新全选与聚焦。 */
        val attempt: Int = 0,
        /** 是否正在后台校验密码（防连击重复提交）。 */
        val verifying: Boolean = false,
        /** 当前密码请求的唯一标识，用于隔离并发队列中同名加密压缩包的密码草稿。 */
        val requestId: String = "",
    ) : RootDialogState

    data class RemoteCredentials(
        val paneId: PaneId,
        val protocol: VfsProtocol,
        val location: String,
        val draft: RemoteCredentialsDraft = RemoteCredentialsDraft(),
        val rejected: Boolean = false,
        val error: RemoteCredentialsDialogError? = null,
        val submitting: Boolean = false,
    ) : RootDialogState
}

internal enum class CreateDirectoriesDialogError {
    EMPTY_INPUT,
    INVALID_PATH,
}

/** ZIP 归档名称输入对话框的校验错误。 */
internal enum class CreateZipArchiveDialogError {
    /** 未输入归档名称。 */
    EMPTY_INPUT,

    /** 归档名称包含路径分隔符或跨平台非法字符。 */
    INVALID_NAME,
}

internal data class RemoteCredentialsDraft(
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val savePolicy: RemoteCredentialSavePolicy = RemoteCredentialSavePolicy.SESSION,
)

internal enum class RemoteCredentialsDialogError {
    USERNAME_EMPTY,
    SYSTEM_KEYRING_UNAVAILABLE,
    CREDENTIAL_SAVE_FAILED,
}

/** 网络位置编辑草稿，密钥仅保留在当前窗口内存中。 */
internal data class RemoteConnectionDraft(
    /** 用户可见连接名称。 */
    val name: String = "",
    /** 连接协议。 */
    val protocol: RemoteConnectionProtocol = RemoteConnectionProtocol.SMB,
    /** 远程位置。 */
    val location: String = "",
    /** 用户名或 S3 Access Key ID。 */
    val username: String = "",
    /** 密码或 S3 Secret Access Key。 */
    val secret: String = "",
    /** 用户是否实际修改过密钥字段，用于区分“保持原密码”和“写入空密码”。 */
    val secretChanged: Boolean = false,
    /** SMB 域。 */
    val domain: String = "",
    /** S3 兼容服务专属连接参数。 */
    val s3Config: S3ConnectionConfig = S3ConnectionConfig(),
    /** 凭据保存策略。 */
    val savePolicy: RemoteConnectionSavePolicy = RemoteConnectionSavePolicy.SESSION,
)

internal sealed interface RemoteConnectionTestState {
    data object Idle : RemoteConnectionTestState

    data object Testing : RemoteConnectionTestState

    /** 连接可用及已验证能力，供界面按当前语言展示。 */
    data class Reachable(
        /** 已验证的协议能力；由界面按当前语言生成展示文案。 */
        val capabilities: Set<VfsProviderCapability>,
    ) : RemoteConnectionTestState

    data class Failed(
        val reason: I18nMessage,
    ) : RemoteConnectionTestState
}

internal enum class RemoteConnectionDialogError {
    NAME_EMPTY,
    LOCATION_EMPTY,
    LOCATION_INVALID,
    S3_ENDPOINT_INVALID,
    S3_REGION_EMPTY,
    USERNAME_EMPTY,
    SECRET_EMPTY,
    SYSTEM_KEYRING_UNAVAILABLE,
    CREDENTIAL_SAVE_FAILED,
}

internal sealed interface RootIntent {
    /** 在指定面板上下文中执行用户命令，菜单可提供显式目标条目。 */
    data class ExecuteUserCommand(
        /** 命令来源面板。 */
        val paneId: PaneId,
        /** 持久化命令标识。 */
        val id: String,
        /** 右键上下文目标；为空时使用面板当前选择。 */
        val entries: List<VFile>? = null,
    ) : RootIntent

    /** 更新组件批量重命名草稿并重新计算预览。 */
    data class UpdateBatchRenameDraft(
        /** 包含规则与序号输入的完整草稿。 */
        val draft: BatchRenameDraft,
    ) : RootIntent

    /** 选择一个已保存的批量重命名预设。 */
    data class LoadBatchRenamePreset(
        /** 要恢复到编辑器的预设标识。 */
        val id: String,
    ) : RootIntent

    /** 更新预设名称草稿。 */
    data class UpdateBatchRenamePresetName(
        /** 待保存的预设显示名称。 */
        val name: String,
    ) : RootIntent

    /** 将当前规则保存为预设或覆盖当前选中预设。 */
    data object SaveBatchRenamePreset : RootIntent

    /** 保留当前规则，清除选中记录以另存为独立预设。 */
    data object NewBatchRenamePreset : RootIntent

    /** 删除当前选中预设，保留正在编辑的规则。 */
    data object DeleteBatchRenamePreset : RootIntent
    data class SetLayoutMode(
        val mode: PaneLayoutMode,
    ) : RootIntent

    data class SetPaneSplitFraction(
        val fraction: Float,
    ) : RootIntent

    data object OpenSettings : RootIntent

    data class UpdateSettingsDraft(
        val draft: OnyxSettings,
    ) : RootIntent

    data object CleanupInvalidLocations : RootIntent

    /** 清空缩略图磁盘缓存并刷新设置页占用显示。 */
    data object ClearThumbnailDiskCache : RootIntent

    data object OpenRemoteConnections : RootIntent

    data class UpdateRemoteConnectionDraft(
        val draft: RemoteConnectionDraft,
    ) : RootIntent

    data class EditRemoteConnection(
        val profile: RemoteConnectionProfile,
    ) : RootIntent

    data object NewRemoteConnection : RootIntent

    data object SaveRemoteConnectionDraft : RootIntent

    data object TestRemoteConnectionDraft : RootIntent

    /** 取消正在进行的远程连接测试。 */
    data object CancelRemoteConnectionTest : RootIntent

    /** 校验并规范化当前编辑草稿地址后在活动面板打开。 */
    data object OpenRemoteConnectionDraft : RootIntent

    data class DeleteRemoteConnection(
        val id: String,
    ) : RootIntent

    data class OpenRemoteConnection(
        val location: String,
    ) : RootIntent

    /** 请求聚焦当前活动面板地址栏（由窗口级全局快捷键触发）。 */
    data object FocusActivePaneAddressBar : RootIntent

    data class ActivatePane(
        val paneId: PaneId,
    ) : RootIntent

    data class UpdateSettings(
        val settings: OnyxSettings,
    ) : RootIntent

    /** 只更新指定窗口尺寸与最大化状态，不携带可能已经过时的整份设置。 */
    data class UpdateWindowSize(
        /** 本次调整的窗口。 */
        val windowKind: RootWindowKind,
        /** 窗口逻辑宽度。 */
        val width: Int,
        /** 窗口逻辑高度。 */
        val height: Int,
        /** 窗口是否处于最大化状态；不适用或未变化时为空。 */
        val maximized: Boolean? = null,
    ) : RootIntent

    data class OpenLocationInActivePane(
        val location: String,
    ) : RootIntent

    /** 在活动面板的新标签页中打开指定位置（侧栏右键菜单等场景）。 */
    data class OpenLocationInNewTab(
        val location: String,
    ) : RootIntent

    /** 复制指定目录或文件路径到系统剪贴板。 */
    data class CopyLocationPath(
        val location: String,
    ) : RootIntent

    /** 使用系统默认应用打开指定文件（如图片查看器解码失败时外部打开）。 */
    data class OpenExternalFile(
        val entry: VFile,
    ) : RootIntent

    data class ToggleFavoriteLocation(
        val location: String,
    ) : RootIntent

    data class ToggleSidebarTreeNode(
        val location: String,
    ) : RootIntent

    data class ToggleSidebarSection(
        val section: SidebarSectionKey,
    ) : RootIntent

    data class RetrySidebarTreeNode(
        val location: String,
    ) : RootIntent

    data class BeginCreateDirectoriesInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class UpdateCreateDirectoriesDraft(
        val draft: String,
    ) : RootIntent

    data object ConfirmDialog : RootIntent

    data object DismissDialog : RootIntent

    data class ResolveConflict(
        val strategy: TransferConflictStrategy,
        val applyToAll: Boolean,
    ) : RootIntent

    data class MoveTab(
        val sourcePaneId: PaneId,
        val tabId: String,
        val targetPaneId: PaneId,
        val targetIndex: Int,
    ) : RootIntent

    data object RefreshActivePane : RootIntent

    data object TogglePreviewPane : RootIntent

    /** 显式关闭右侧预览与元数据面板。 */
    data object ClosePreviewPane : RootIntent

    /** 调整并持久化右侧预览与元数据面板宽度（单位 dp）。 */
    data class SetPreviewPaneWidth(
        val widthDp: Int,
    ) : RootIntent

    /** 切换并持久化右侧面板模式（预览 / 元数据）。 */
    data class SetPreviewPaneMode(
        val mode: com.oruke.onyx.core.model.PreviewPaneMode,
    ) : RootIntent

    data object ShowSearchPanel : RootIntent

    data object CloseSearchPanel : RootIntent

    data object ShowQuickOpen : RootIntent

    data object CloseQuickOpen : RootIntent

    /** 更新快速打开的查询，不触碰完整搜索。 */
    data class UpdateQuickOpenQuery(
        /** 快速打开的独立查询文本。 */
        val query: String,
    ) : RootIntent

    /** 执行快速打开查询。 */
    data object ExecuteQuickOpen : RootIntent

    /** 在快速打开的来源面板打开结果。 */
    data class OpenQuickOpenResult(
        /** 要通过来源面板打开的条目。 */
        val entry: VFile,
    ) : RootIntent

    /** 在快速打开的来源面板定位结果。 */
    data class OpenQuickOpenResultInFolder(
        /** 要在父目录定位并选中的条目。 */
        val entry: VFile,
    ) : RootIntent

    /** 更新快速打开的选中结果。 */
    data class SetQuickOpenSelectedIndex(
        /** 快速打开结果列表中的目标索引。 */
        val index: Int,
    ) : RootIntent

    /** 更新完整搜索的选中结果。 */
    data class SetSearchSelectedIndex(
        /** 完整搜索结果列表中的目标索引。 */
        val index: Int,
    ) : RootIntent

    /** 设置完整搜索的高级筛选区域可见性。 */
    data class SetSearchAdvancedFiltersExpanded(
        /** 高级条件区域是否展开。 */
        val expanded: Boolean,
    ) : RootIntent

    /** 明确允许或禁止当前搜索包含网络位置。 */
    data class SetSearchIncludeRemoteLocations(
        /** 是否明确允许本会话扫描网络位置。 */
        val include: Boolean,
    ) : RootIntent

    /** 设置在独立搜索窗口打开或定位结果后是否保持窗口开启。 */
    data class SetSearchKeepWindowOpen(
        /** 是否保持搜索窗口开启。 */
        val keepOpen: Boolean,
    ) : RootIntent

    /** 从独立搜索窗口主动唤起并聚焦所属主文件管理器窗口。 */
    data object FocusMainWindowFromSearch : RootIntent

    /** 显式把完整搜索绑定到当前活动目录。 */
    data object UseCurrentDirectoryForSearch : RootIntent

    data class UpdateSearchQuery(
        val query: String,
    ) : RootIntent

    data object ExecuteSearch : RootIntent

    data object CancelSearch : RootIntent

    data class OpenSearchResult(
        val entry: VFile,
    ) : RootIntent

    data object OpenSearchResultsAsCollection : RootIntent

    data class OpenSearchResultInFolder(
        val entry: VFile,
    ) : RootIntent

    data class UpdateSearchScope(
        val scope: SearchScope,
    ) : RootIntent

    data class UpdateSearchFilters(
        val filters: SearchFilters,
    ) : RootIntent

    data object ClearSearchHistory : RootIntent

    data class StageCopySelectedInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class StageCutSelectedInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class RequestPasteIntoPane(
        val paneId: PaneId,
    ) : RootIntent

    data class RequestTransferSelectedToDirectory(
        val sourcePaneId: PaneId,
        val targetDirectoryLocation: String,
        val operation: FileTransferOperation,
    ) : RootIntent

    data class RequestTransferSourceToDestination(
        val operation: FileTransferOperation,
    ) : RootIntent

    /** 请求删除指定面板中选中的条目，可选强制跳过回收站直接彻底删除。 */
    data class RequestDeleteSelectedInPane(
        /** 发起删除操作的面板标识。 */
        val paneId: PaneId,
        /** 为 `true` 时直接以彻底删除模式发起，跳过回收站并强制弹窗确认。 */
        val permanent: Boolean = false,
    ) : RootIntent

    /** 在删除确认对话框内切换「移到回收站」与「彻底删除」模式。 */
    data object ToggleDeleteDialogPermanentMode : RootIntent

    /** 还原指定面板中选中的回收站条目（可显式指定右键目标 ID 集合）。 */
    data class RestoreSelectedTrashItems(
        val paneId: PaneId,
        val entryIds: Set<String>? = null,
    ) : RootIntent

    /** 还原回收站内的全部可还原条目。 */
    data class RestoreAllTrashItems(
        val paneId: PaneId,
    ) : RootIntent

    /** 请求永久删除回收站中的指定或当前选中条目（始终弹出确认对话框）。 */
    data class RequestPermanentDeleteTrashItems(
        val paneId: PaneId,
        val entryIds: Set<String>? = null,
    ) : RootIntent

    /** 请求清空回收站（始终弹出确认对话框）。 */
    data class RequestEmptyTrash(
        val paneId: PaneId,
    ) : RootIntent

    /** 在指定面板中打开回收站条目的原始所在目录。 */
    data class OpenTrashItemOriginalLocation(
        val paneId: PaneId,
        val entry: VFile,
    ) : RootIntent

    /** 将回收站条目的原始路径复制到系统文本剪贴板。 */
    data class CopyTrashItemOriginalPaths(
        val paneId: PaneId,
        val entries: List<VFile>? = null,
    ) : RootIntent

    data class ExtractSelectedInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class ExtractToDirectoryInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class ExtractSmartInPane(
        val paneId: PaneId,
    ) : RootIntent

    /**
     * 打开 ZIP 压缩包名称输入对话框。
     *
     * @property paneId 发起操作的面板标识。
     */
    data class BeginCreateZipArchiveInPane(
        /** 发起操作的面板标识。 */
        val paneId: PaneId,
    ) : RootIntent

    /**
     * 更新 ZIP 压缩包名称草稿。
     *
     * @property draft 用户输入的名称草稿。
     */
    data class UpdateZipArchiveNameDraft(
        /** 用户输入的名称草稿。 */
        val draft: String,
    ) : RootIntent

    data class SubmitArchivePassword(
        val password: String,
    ) : RootIntent

    data class UpdateRemoteCredentialsDraft(
        val draft: RemoteCredentialsDraft,
    ) : RootIntent

    data object SubmitRemoteCredentials : RootIntent

    data class BatchRenameInPane(
        val paneId: PaneId,
    ) : RootIntent

    data class ExecuteBatchRename(
        val paneId: PaneId,
        val renameMap: List<Pair<VFile, String>>,
    ) : RootIntent

    data class ResetBatchRenameForContinue(
        val paneId: PaneId,
    ) : RootIntent

    data class DismissTask(
        val taskId: String,
    ) : RootIntent

    data class CancelTask(
        val taskId: String,
    ) : RootIntent

    data class PauseTask(
        val taskId: String,
    ) : RootIntent

    data class ResumeTask(
        val taskId: String,
    ) : RootIntent

    data class RetryTask(
        val taskId: String,
    ) : RootIntent

    /** 清理已成功或已取消的任务，保留失败记录与活动任务。 */
    data object ClearFinishedTasks : RootIntent

    data object UndoLastFileOperation : RootIntent

    data object RedoLastFileOperation : RootIntent

    data class OpenImageViewer(
        val file: VFile,
        val allImages: List<VFile>,
    ) : RootIntent

    data object CloseImageViewer : RootIntent

    data object ImageViewerNext : RootIntent

    data object ImageViewerPrevious : RootIntent

    data class ImageViewerSetZoom(
        val factor: Float,
    ) : RootIntent

    data class ImageViewerSetFitMode(
        val mode: ImageFitMode,
    ) : RootIntent

    data class ImageViewerRotate(
        val clockwise: Boolean,
    ) : RootIntent

    data class OpenWithApp(
        val entry: VFile,
        val app: com.oruke.onyx.vfs.api.OpenWithApp,
    ) : RootIntent

    data class OpenWithChooser(
        val entry: VFile,
    ) : RootIntent

    data class ExecuteSystemMenuAction(
        val action: SystemMenuAction,
        val entries: List<VFile>,
    ) : RootIntent

    data class ExecuteFileContextMenuCommand(
        val command: FileContextMenuCommand,
        val entries: List<VFile>,
    ) : RootIntent

    data class OpenTerminalAt(
        val location: String,
    ) : RootIntent

    /** 立即刷盘保存当前设置与会话快照（用于主窗口隐藏转入后台常驻时持久化）。 */
    data object FlushPersistedState : RootIntent
}

/** 平台菜单、打开方式、拖放和连接测试能力。 */
internal interface RootPlatformServices {
    /** 当前宿主平台是否具备可用的回收站支持。 */
    val isTrashSupported: Boolean
        get() = false

    suspend fun listOpenWithApps(entry: VFile): List<OpenWithApp>

    fun supportsOpenWith(entry: VFile): Boolean

    suspend fun listSystemMenuActions(entries: List<VFile>): List<SystemMenuAction>

    fun supportsContextMenuOpenWith(entry: VFile): Boolean

    suspend fun listContextMenuSections(request: FileContextMenuRequest): List<FileContextMenuSection>

    fun prepareExternalDrag(entries: List<VFile>): Boolean

    suspend fun testRemoteConnection(request: VfsConnectionTestRequest): VfsConnectionTestResult
}

/** 路径展示、文件类型识别和预览读取能力。 */
internal interface RootPresentationServices {

    fun isArchiveFileName(fileName: String): Boolean

    fun isImageFileName(fileName: String): Boolean

    fun isTextPreviewFileName(fileName: String): Boolean

    /** 判断文件名是否为受支持的音频文件。 */
    fun isAudioFileName(fileName: String): Boolean = false

    /** 判断文件名是否为受支持的视频文件。 */
    fun isVideoFileName(fileName: String): Boolean = false

    fun locationLabel(location: String): String

    fun buildBreadcrumbs(location: String): List<VfsBreadcrumb>

    /**
     * 判断指定位置是否存在可导航的上级目录。
     *
     * @param location 当前面板浏览位置。
     * @return 存在上级位置时返回 `true`。
     */
    fun canGoUp(location: String): Boolean = true

    /**
     * 判断指定位置是否允许新建文件或目录（排除虚拟位置、只读压缩包及文件集合）。
     *
     * @param location 当前面板浏览位置。
     * @return 允许创建条目时返回 `true`。
     */
    fun canCreateEntries(location: String): Boolean = true

    /**
     * 为地址栏自动补全返回匹配的路径候选列表。
     *
     * @param input 用户当前输入的路径草稿。
     * @param knownLocations 收藏、最近访问和当前面板已知目录位置。
     * @return 匹配建议路径列表。
     */
    suspend fun suggestAddressLocations(
        input: String,
        knownLocations: List<String>,
    ): List<String> = emptyList()

    fun resolveTransferOperation(sourceLocation: String, targetLocation: String): FileTransferOperation

    suspend fun loadTextPreview(request: PreviewTextRequest): PreviewTextResult

    suspend fun readFileHash(request: FileHashRequest): FileHashResult

    suspend fun readArchiveInfo(request: ArchiveInfoRequest): ArchiveInfoResult

    /** 同步查询内存缓存中的图片缩略图，避免画廊与预览命中缓存时闪屏。 */
    fun peekCachedThumbnail(
        location: String,
        maxDimension: Int,
        modifiedAtEpochMillis: Long? = null,
        sizeBytes: Long? = null,
    ): ImageBitmap? = null

    /** 同步查询内存缓存中的压缩包封面缩略图。 */
    fun peekCachedArchiveThumbnail(
        location: String,
        maxDimension: Int,
        modifiedAtEpochMillis: Long? = null,
        sizeBytes: Long? = null,
    ): ImageBitmap? = null

    suspend fun loadThumbnail(location: String, maxDimension: Int): ImageBitmap?

    /** 加载带修改时间与大小指纹的图片缩略图，同名覆盖后自动刷新缓存。 */
    suspend fun loadThumbnail(
        location: String,
        maxDimension: Int,
        modifiedAtEpochMillis: Long?,
        sizeBytes: Long?,
    ): ImageBitmap? = loadThumbnail(location, maxDimension)

    suspend fun loadArchiveThumbnail(location: String, maxDimension: Int): ImageBitmap?

    /** 加载带修改时间与大小指纹的压缩包封面缩略图。 */
    suspend fun loadArchiveThumbnail(
        location: String,
        maxDimension: Int,
        modifiedAtEpochMillis: Long?,
        sizeBytes: Long?,
    ): ImageBitmap? = loadArchiveThumbnail(location, maxDimension)

    /** 加载独立图片查看器位图并返回结构化失败原因。 */
    suspend fun loadViewerImage(
        entry: VFile,
        maxDimension: Int,
    ): com.oruke.onyx.app.filesystem.ImageLoadOutcome {
        val loaded = loadThumbnail(
            location = entry.location,
            maxDimension = maxDimension,
            modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
            sizeBytes = entry.sizeBytes,
        )
        return if (loaded != null) {
            com.oruke.onyx.app.filesystem.ImageLoadOutcome.Loaded(loaded)
        } else {
            com.oruke.onyx.app.filesystem.ImageLoadOutcome.DecodeFailed()
        }
    }

    suspend fun readImageSize(entry: VFile): IntSize?

    /** 读取音视频文件的结构化媒体元数据。 */
    suspend fun readMediaMetadata(entry: VFile): com.oruke.onyx.app.filesystem.MediaMetadataResult =
        com.oruke.onyx.app.filesystem.MediaMetadataResult.ToolUnavailable

    /** 按时长比例抽取视频关键帧作为预览位图。 */
    suspend fun loadVideoFrame(
        entry: VFile,
        positionRatio: Float,
        durationMillis: Long?,
        maxDimension: Int,
    ): ImageBitmap? = null

    /** 读取音频内嵌专辑封面图。 */
    suspend fun loadAudioCover(
        entry: VFile,
        maxDimension: Int,
    ): ImageBitmap? = null

    /** 右侧预览面板内置轻量音频试听播放器。 */
    val audioPreviewPlayer: com.oruke.onyx.app.filesystem.AudioPreviewPlayer
        get() = com.oruke.onyx.app.filesystem.NoOpAudioPreviewPlayer
}

/** 根组件状态、子面板和统一意图入口。 */
internal interface RootComponent : RootPlatformServices, RootPresentationServices, RootCustomizationServices {
    /** 应用级语言环境就绪信号，所有窗口只消费该信号。 */
    val resourceLocale: StateFlow<AppLocale>

    val state: StateFlow<RootState>
    val imageViewerState: StateFlow<ImageViewerState>
    val primaryPane: PaneComponent
    val secondaryPane: PaneComponent

    /** 所有文件管理器窗口共享的任务中心。 */
    val taskCenter: TaskCenterComponent

    fun dispatch(intent: RootIntent)

}
