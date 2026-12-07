package com.oruke.onyx.ui

import com.oruke.onyx.app.component.TrashContextMenuAction
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.FileContextMenuCommand
import com.oruke.onyx.vfs.api.FileContextMenuRequest
import com.oruke.onyx.vfs.api.FileContextMenuSection

/**
 * 面板级的 RootComponent 操作打包。
 *
 * PaneSurface 需要的回调分两类：
 * 1. PaneComponent 自身方法 — 已通过 `component` 参数直接调用
 * 2. 需要 RootComponent 参与的跨面板操作 — 由此类打包
 *
 * 此类消除了 PaneSurface 参数列表中 20+ 个独立回调的散列传参。
 */
internal data class PaneActions(
    /** 在根组件执行指定自定义命令，菜单可显式指定目标文件。 */
    val onUserCommand: (String, List<VFile>?) -> Unit = { _, _ -> },
    /** 请求删除当前选择项（遵循删除模式设置）。 */
    val onDeleteSelection: () -> Unit,
    /** 请求跳过回收站直接彻底删除当前选择项。 */
    val onDeletePermanently: () -> Unit = {},
    val onExtractSelection: () -> Unit,
    val onExtractToDirectory: () -> Unit,
    val onExtractSmart: () -> Unit,
    /** 将当前选择项压缩为 ZIP 文件。 */
    val onCreateZipArchive: () -> Unit,
    val onBatchRename: () -> Unit,
    val onCopySelection: () -> Unit,
    val onCutSelection: () -> Unit,
    val onPaste: () -> Unit,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit,
    val onBeginCreateDirectory: () -> Unit,
    val onToggleFavoriteLocation: (String) -> Unit,
    val onOpenSettings: () -> Unit,
    val onShowQuickOpen: () -> Unit = {},
    val onShowSearchPanel: () -> Unit = {},
    /** 切换右侧预览/检查器面板显示状态。 */
    val onTogglePreviewPane: () -> Unit = {},
    val supportsContextMenuOpenWith: (VFile) -> Boolean,
    val onFileContextMenuCommand: (FileContextMenuCommand, List<VFile>) -> Unit,
    val onOpenTerminal: (String) -> Unit,
    val isArchiveFileName: (String) -> Boolean,
    val isImageFileName: (String) -> Boolean,
    val onQueryContextMenuSections: (suspend (FileContextMenuRequest) -> List<FileContextMenuSection>)? = null,
    /** 执行回收站专属菜单或顶部操作栏动作。 */
    val onTrashAction: (TrashContextMenuAction) -> Unit = {},
)
