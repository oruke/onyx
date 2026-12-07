package com.oruke.onyx.app.filesystem

import com.oruke.onyx.app.cache.OnyxStartupPreloader
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.DirectoryListingBatch
import com.oruke.onyx.vfs.api.FileEntryLookup
import com.oruke.onyx.vfs.api.QueryableVfsProvider
import com.oruke.onyx.vfs.api.StreamingFileRepository
import com.oruke.onyx.vfs.api.VfsProviderRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * 基于 Provider 注册表路由目录读取的统一文件仓库。
 *
 * @param providerRegistry 负责按协议定位具体文件系统实现的 Provider 注册表。
 * @param useStartupPreload 是否在启动首屏首次读取时消费 [OnyxStartupPreloader] 预加载的目录条目。
 */
class ProviderBackedFileRepository(
    /** 负责按协议定位具体文件系统实现的 Provider 注册表。 */
    private val providerRegistry: VfsProviderRegistry,
    /** 是否启用启动期首屏目录预加载结果消费。 */
    private val useStartupPreload: Boolean = false,
) : StreamingFileRepository {
    override suspend fun list(location: String): Result<List<VFile>> {
        val preloaded = if (useStartupPreload) OnyxStartupPreloader.consumePreloadedDirectory(location) else null
        return awaitActivePreloadOrNull(preloaded) ?: providerRegistry.list(location)
    }

    /**
     * 以增量批次流式读取目录；命中启动期中小目录预加载结果时直接单批交付，大目录或常规访问透传至底层流式 Provider。
     *
     * @param location 需要列出的 VFS 位置。
     * @return 增量目录批次流，最后一个批次标记 `isFinal = true`。
     */
    override fun listStream(location: String): Flow<DirectoryListingBatch> = flow {
        val preloaded = if (useStartupPreload) OnyxStartupPreloader.consumePreloadedDirectory(location) else null
        val preloadedResult = awaitActivePreloadOrNull(preloaded)
        if (preloadedResult != null) {
            emit(DirectoryListingBatch(addedEntries = preloadedResult.getOrThrow(), isFinal = true))
        } else {
            emitAll(providerRegistry.listStream(location))
        }
    }

    /**
     * 按统一 Provider 能力查询条目，不支持时保留显式降级结果。
     * @param location 条目 VFS 位置。
     * @return 单项查询结果或 Provider 路由失败。
     */
    override suspend fun query(location: String): Result<FileEntryLookup> {
        val provider = providerRegistry.providerFor(location).getOrElse { return Result.failure(it) }
        return (provider as? QueryableVfsProvider)?.query(location)
            ?: Result.success(FileEntryLookup.Unsupported)
    }

    override fun defaultLocation(): String = providerRegistry.defaultLocation()
}

/**
 * 等待有效的启动期目录预加载任务；若预加载任务因 TTL 清理独立取消而当前调用协程仍活跃，则返回 `null` 回退实时列举。
 *
 * @param preloaded 启动期预加载任务。
 * @return 可用的预加载结果；未命中或预加载已独立取消时返回 `null`。
 */
private suspend fun awaitActivePreloadOrNull(
    preloaded: Deferred<Result<List<VFile>>>?,
): Result<List<VFile>>? {
    if (preloaded == null || preloaded.isCancelled) return null
    return try {
        preloaded.await()
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    }
}
