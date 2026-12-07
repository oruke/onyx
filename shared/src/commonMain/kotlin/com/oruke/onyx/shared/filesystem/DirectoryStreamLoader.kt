package com.oruke.onyx.shared.filesystem

import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.FileRepository
import com.oruke.onyx.vfs.api.listAsStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * 沿用统一流式接口拉取目录快照；首次读取时将中间批次即时回调给存储层呈现首屏，
 * 已有完整快照的刷新则在后台静默累积完成后一次性核对差异，避免列表退回半加载态。
 *
 * @param repository 统一文件仓储。
 * @param location 需要读取的规范化目录位置。
 * @param previous 本次读取开始前的完整快照；首次读取为 `null`。
 * @param onIntermediateBatch 首次读取收到非最终非空批次时在调用方线程触发的回调，
 *   入参依次为当前已累积的不可变条目快照及估算元数据字节数。
 * @return 完成全量收集并核对后的目录快照结果；读取异常时返回失败结果。
 */
@Suppress("TooGenericExceptionCaught") // 仓储边界保留协程取消，其余流式读取异常转为显式失败结果供存储层展示。
internal suspend fun collectDirectoryStreamSnapshot(
    repository: FileRepository,
    location: String,
    previous: List<VFile>?,
    onIntermediateBatch: (entries: List<VFile>, estimatedBytes: Long) -> Unit,
): Result<DirectoryContentSnapshot> {
    val accumulated = ArrayList<VFile>()
    var estimatedBytes = 0L
    return try {
        // 1. 强制上游目录流在 Dispatchers.IO 执行，collect 回调保留在存储主线程避免并发状态竞态。
        repository.listAsStream(location)
            .flowOn(Dispatchers.IO)
            .collect { batch ->
                if (batch.addedEntries.isNotEmpty()) {
                    accumulated.addAll(batch.addedEntries)
                    if (previous == null && !batch.isFinal) {
                        estimatedBytes += batch.addedEntries.sumOf { entry -> entry.estimatedMetadataBytes() }
                        onIntermediateBatch(accumulated.toList(), estimatedBytes)
                    }
                }
            }
        // 2. 在后台计算线程池完成最终快照差异与对象身份核对，避免万级条目阻塞主线程。
        val snapshot = withContext(Dispatchers.Default) {
            reconcileDirectorySnapshot(previous, accumulated)
        }
        Result.success(snapshot)
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Throwable) {
        Result.failure(failure)
    }
}
