package com.oruke.onyx.vfs.api

import com.oruke.onyx.core.model.VFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * 流式目录列举的单个增量批次。
 */
data class DirectoryListingBatch(
    /** 本批次新读取到的目录子项，按增量追加语义交付上层。 */
    val addedEntries: List<VFile>,
    /** 是否为本次目录列举的最后一个批次；收到 `true` 时表示已完成全量枚举。 */
    val isFinal: Boolean,
)

/**
 * 支持按批次流式列举目录的 VFS provider，避免大目录必须等待全量枚举完成后才能呈现首屏。
 */
interface StreamingVfsProvider : VfsProvider {
    /**
     * 以增量批次 Flow 列出目录直接子项；下游取消收集时应立即释放底层目录句柄。
     *
     * @param location 需要列出的 VFS 目录位置。
     * @return 增量目录批次流，最后一个批次标记 `isFinal = true`；失败时以异常终止流。
     */
    fun listStream(location: String): Flow<DirectoryListingBatch>
}

/**
 * 支持按增量批次流式列举目录的统一文件仓储，与 [FileRepository] 保持能力隔离以兼容 Kotlin 委托包装器。
 */
interface StreamingFileRepository : FileRepository {
    /**
     * 以增量批次流式读取指定位置的直接子项。
     *
     * @param location 需要列出的 VFS 位置。
     * @return 增量目录批次流，最后一个批次标记 `isFinal = true`；失败时以异常终止流。
     */
    fun listStream(location: String): Flow<DirectoryListingBatch>
}

/**
 * 统一按流式批次读取目录；仓储实现 [StreamingFileRepository] 时走原生流式读取，否则回退为单批全量读取。
 *
 * @param location 需要列出的 VFS 位置。
 * @return 增量目录批次流，最后一个批次标记 `isFinal = true`；失败时以异常终止流。
 */
fun FileRepository.listAsStream(location: String): Flow<DirectoryListingBatch> {
    return if (this is StreamingFileRepository) {
        listStream(location)
    } else {
        flow {
            emit(DirectoryListingBatch(addedEntries = list(location).getOrThrow(), isFinal = true))
        }
    }
}
