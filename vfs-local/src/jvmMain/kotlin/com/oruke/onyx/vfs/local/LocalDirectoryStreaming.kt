package com.oruke.onyx.vfs.local

import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.DirectoryListingBatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.pathString

/** 首批流式发射的默认条目阈值，让大目录在数毫秒内即可渲染首屏。 */
internal const val DEFAULT_INITIAL_STREAM_BATCH_SIZE = 200

/** 后续稳态流式发射的默认条目阈值，减少万级目录上的中间快照拷贝与重排次数。 */
internal const val DEFAULT_FOLLOWUP_STREAM_BATCH_SIZE = 1_000

/** 首批流式发射的最长等待时间（毫秒），慢网络盘场景下也能及时输出首屏内容。 */
internal const val DEFAULT_INITIAL_STREAM_FLUSH_MILLIS = 60L

/** 后续流式发射的最长等待时间（毫秒）。 */
internal const val DEFAULT_FOLLOWUP_STREAM_FLUSH_MILLIS = 120L

/** 纳秒转毫秒换算系数。 */
private const val STREAM_NANOS_PER_MILLI = 1_000_000L

/**
 * 本地目录分批流式枚举实现：Windows 优先走 Win32 `GetFileInformationByHandleEx` 批量缓冲通道，
 * 其他平台或不受支持的虚拟文件系统自动回退到 `Files.newDirectoryStream`。
 *
 * 1. 先在 `Dispatchers.IO` 校验目录存在性与可读枚举路径。
 * 2. 逐项接收元数据并在每项之间检查协程活跃状态，确保用户切走目录时立即中止并关闭目录句柄。
 * 3. 按“首批小批快速首屏 + 后续稳态大批”发射增量批次，结束时始终发射 `isFinal = true` 批次。
 *
 * @param location 本地目录位置。
 * @param initialBatchSize 首个非最终批次的条目数上限。
 * @param followupBatchSize 后续非最终批次的条目数上限。
 * @param initialFlushMillis 首个批次的时间刷新阈值（毫秒）。
 * @param followupFlushMillis 后续批次的时间刷新阈值（毫秒）。
 * @return 在 I/O 调度器执行的增量目录批次流。
 */
@Suppress("TooGenericExceptionCaught") // 目录流边界需保留协程取消并将任意底层 I/O 异常统一映射为结构化本地错误。
internal fun streamLocalDirectory(
    location: String,
    initialBatchSize: Int = DEFAULT_INITIAL_STREAM_BATCH_SIZE,
    followupBatchSize: Int = DEFAULT_FOLLOWUP_STREAM_BATCH_SIZE,
    initialFlushMillis: Long = DEFAULT_INITIAL_STREAM_FLUSH_MILLIS,
    followupFlushMillis: Long = DEFAULT_FOLLOWUP_STREAM_FLUSH_MILLIS,
): Flow<DirectoryListingBatch> = flow {
    require(initialBatchSize > 0) { "initialBatchSize must be positive" }
    require(followupBatchSize > 0) { "followupBatchSize must be positive" }
    val coroutineContext = currentCoroutineContext()
    try {
        // 1. 解析并校验目标目录及可枚举路径。
        val directory = Path.of(location).normalize().toAbsolutePath()
        LocalPathOperations.ensurePathExists(directory)
        require(Files.isDirectory(directory)) { "$location is not a directory" }
        val listingDirectory = LocalDirectoryAccess.resolveForListing(directory)
            .getOrElse { directory }
        val normalizedParentLocation = directory.pathString

        // 2. 分批发射目录子项：Windows 优先使用 64 KiB 批量目录读取，其他环境无缝回退 NIO DirectoryStream。
        val buffer = ArrayList<VFile>(initialBatchSize)
        var emittedAnyBatch = false
        var batchStartedNanos = System.nanoTime()

        suspend fun acceptEntry(entry: VFile) {
            coroutineContext.ensureActive()
            buffer.add(entry)
            val targetSize = if (emittedAnyBatch) followupBatchSize else initialBatchSize
            val flushThresholdNanos =
                (if (emittedAnyBatch) followupFlushMillis else initialFlushMillis) * STREAM_NANOS_PER_MILLI
            val elapsedNanos = System.nanoTime() - batchStartedNanos
            if (buffer.size >= targetSize || elapsedNanos >= flushThresholdNanos) {
                emit(DirectoryListingBatch(addedEntries = buffer.toList(), isFinal = false))
                buffer.clear()
                emittedAnyBatch = true
                batchStartedNanos = System.nanoTime()
            }
        }

        val usedWindowsBulk = WindowsBulkDirectoryEnumerator.enumerateIfSupported(
            directory = directory,
            listingDirectory = listingDirectory,
            normalizedParentLocation = normalizedParentLocation,
            skipMissingSpecialEntries = true,
            onEntry = ::acceptEntry,
        )
        if (!usedWindowsBulk) {
            Files.newDirectoryStream(listingDirectory).use { stream ->
                for (child in stream) {
                    coroutineContext.ensureActive()
                    val entry = readStreamChildOrNull(child, directory, normalizedParentLocation)
                    if (entry != null) acceptEntry(entry)
                }
            }
        }
        // 3. 始终发射最终批次以显式结束目录流（包含空目录和恰好整批边界的场景）。
        emit(DirectoryListingBatch(addedEntries = buffer.toList(), isFinal = true))
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Throwable) {
        throw failure.toLocalFailure()
    }
}.flowOn(Dispatchers.IO)

/**
 * 读取 NIO 回退流式枚举过程中的单个子项元数据；枚举期间刚被删除的瞬态文件返回 `null` 以避免中断整个大目录加载。
 *
 * @param child 当前枚举到的子项路径。
 * @param directory 父目录路径。
 * @param normalizedParentLocation 已规范化的父目录位置字符串。
 * @return 解析成功的统一文件对象；子项在枚举期间消失时返回 `null`。
 */
private fun readStreamChildOrNull(
    child: Path,
    directory: Path,
    normalizedParentLocation: String,
): VFile? {
    return try {
        child.toLocalVFile(directory, normalizedParentLocation)
    } catch (_: NoSuchFileException) {
        null
    }
}
