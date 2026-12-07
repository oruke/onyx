package com.oruke.onyx.shared.filesystem

import com.oruke.onyx.core.model.DirectoryChange
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.DirectoryObservationService
import com.oruke.onyx.vfs.api.DirectoryWatchEvent
import com.oruke.onyx.vfs.api.DirectoryVerificationResult
import com.oruke.onyx.vfs.api.FileEntryLookup
import com.oruke.onyx.vfs.api.FileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/** 非活动目录快照的默认估算内存预算，单位字节（16 MiB）。 */
private const val DEFAULT_CACHED_BYTES = 16_777_216L

/** 非活动目录快照的默认最大目录数量。 */
private const val DEFAULT_MAX_CACHED_DIRECTORIES = 16

/** 非活动目录快照的默认最大条目总数。 */
private const val DEFAULT_MAX_CACHED_ENTRIES = 30_000

/**
 * 应用级目录内容存储；状态入口在所属主线程调用，I/O 在后台执行。
 *
 * 已知变化局部应用，未知变化重新校验。列表读取期间发生的修改使旧读取失效，
 * 防止慢请求把刚完成的删除或重命名覆盖回去。
 */
class DirectoryContentStore(
    /** 底层统一文件查询仓库。 */
    private val repository: FileRepository,
    /** 应用级主线程作用域，多个窗口共用同一实例。 */
    private val scope: CoroutineScope,
    /** 可选平台观察服务，测试和无观察平台可以只做按需校验。 */
    private val observationService: DirectoryObservationService? = null,
    /** 非活动目录的数量上限。 */
    private val maxCachedDirectories: Int = DEFAULT_MAX_CACHED_DIRECTORIES,
    /** 非活动快照的条目数量上限。 */
    private val maxCachedEntries: Int = DEFAULT_MAX_CACHED_ENTRIES,
    /** 非活动快照估算内存上限，包含元数据字符串和对象固定开销。 */
    private val maxCachedBytes: Long = DEFAULT_CACHED_BYTES,
) {
    /** 按最近使用顺序保存的目录记录，活动记录不参与淘汰。 */
    private val records = linkedMapOf<String, DirectoryRecord>()
    /** 全存储递增版本，缓存淘汰重建也不会把旧访问版本误当成新版本。 */
    private var nextRevision = 1L

    /**
     * 订阅规范化目录，同一目录共享读取和观察。
     * @param location 已规范化并包含连接身份的 VFS 目录位置。
     * @return 必须在离开目录时关闭的订阅。
     */
    fun subscribe(location: String): DirectorySubscription {
        val record = record(location)
        record.references++
        if (record.references == 1) {
            startObservation(location, record)
        }
        return DirectorySubscription(record.state) { release(location, record) }
    }

    /**
     * 用户主动刷新时校验内容，同时重新注册已经降级的观察，避免重试后仍等待轮询周期。
     * @param location 当前活动目录的规范化位置。
     */
    fun refresh(location: String) {
        val record = record(location)
        if (record.references > 0 && record.state.value.observationFailure != null) {
            record.observation?.cancel()
            startObservation(location, record)
        }
        load(location, force = true)
    }

    /**
     * 为首个订阅或显式重试建立观察；没有平台观察服务时执行按需读取。
     * @param location 规范化目录位置。
     * @param record 当前目录记录。
     */
    private fun startObservation(location: String, record: DirectoryRecord) {
        val observer = observationService
        if (observer == null) load(location) else {
            record.observation = scope.launch {
                observer.observe(location).collect { event -> acceptWatchEvent(location, record, event) }
            }
        }
    }

    /**
     * 获取可用内存快照，不执行 I/O，也不创建新的缓存记录。
     * @param location 规范化目录位置。
     * @return 已有状态；缓存已淘汰时为 null。
     */
    fun cached(location: String): DirectoryContentState? = records[location]?.state?.value

    /**
     * 等待指定目录的本次校验结束，失败保留旧内容但不会被误当成成功结果。
     * @param location 已规范化目录。
     * @return 已完成读取的共享内容状态。
     */
    suspend fun settled(location: String): DirectoryContentState {
        val record = record(location)
        if (record.dirty) load(location, force = true)
        // 静默校验不设置前台 refreshing，等待真实读取任务才能保证返回的是最新结果。
        while (record.loading?.isActive == true) record.loading?.join()
        return record.state.value
    }

    /**
     * 连接身份改变时清除同协议缓存并取消旧请求，旧账号的数据不能继续作为新连接快照。
     * @param location 已发生凭据、连接配置或显式重连变化的位置。
     */
    fun resetConnection(location: String) {
        val prefix = location.takeIf { it.contains("://") }?.substringBefore("://")?.plus("://")
        records.filterKeys { if (prefix == null) it == location else it.startsWith(prefix) }.forEach { (path, record) ->
            record.mutationRevision++
            record.loading?.cancel()
            record.loading = null
            record.streamingInitial = false
            record.batch?.cancel()
            record.batch = null
            record.pendingLocations.clear()
            record.dirty = true
            record.estimatedBytes = 0
            record.identityBytes = 0
            record.state.value = DirectoryContentState(revision = nextRevision++)
            if (record.references > 0) load(path, force = true)
        }
    }

    /**
     * 请求底层目录读取；并发请求共享当前读取。
     * @param location 规范化目录位置。
     * @param force 是否忽略已有快照，F5 使用 true。
     * @param background 是否为静默校验；已有内容时不发布加载状态，并合并正在进行的读取。
     * @return 无返回值，读取结果通过共享目录状态流发布。
     */
    @Suppress("TooGenericExceptionCaught") // 仓储边界既接受 Result 失败，也将意外抛出的异常转为可见状态。
    fun load(location: String, force: Boolean = false, background: Boolean = false) {
        val record = record(location)
        if (record.deferReadIfActive(force, background)) return
        if (!record.needsRead(force)) return
        val startRevision = record.mutationRevision
        val previous = record.state.value.entries
        val started = TimeSource.Monotonic.markNow()
        record.dirty = false
        record.streamingInitial = previous == null
        if (!background || previous == null) {
            record.state.value = record.state.value.copy(refreshing = true, failure = null)
        }
        record.loading = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // 1. 通过统一流式接口拉取目录：首次进入逐批上屏，已有快照则在后台全量累积后原子切换。
                val result = collectDirectoryStreamSnapshot(repository, location, previous) { entries, bytes ->
                    if (record.mutationRevision == startRevision) {
                        record.estimatedBytes = bytes
                        record.state.value = record.state.value.copy(
                            entries = entries,
                            refreshing = true,
                            failure = null,
                            revision = nextRevision++,
                        )
                    }
                }
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                record.streamingInitial = false
                // 2. 仅当枚举期间未发生新的用户提交修改时应用最终快照，否则标记脏状态触发后续复核。
                if (record.mutationRevision == startRevision) {
                    record.state.value = result.fold(
                        onSuccess = { snapshot ->
                            record.estimatedBytes = snapshot.estimatedBytes
                            val updated = record.state.value.withDirectorySnapshot(snapshot, nextRevision)
                            if (snapshot.changed) nextRevision++
                            record.identityBytes = updated.changeLog.estimatedIdentityBytes()
                            updated
                        },
                        onFailure = { failure ->
                            record.applyLoadFailure(previous, failure)
                            record.state.value
                        },
                    )
                    observationService?.onVerified(location,
                        result.toDirectoryVerificationResult(started.elapsedNow().inWholeMilliseconds))
                    result.getOrNull()?.change?.let { change ->
                        invalidate(change.invalidatedDescendants(records.keys))
                    }
                } else {
                    record.dirty = true
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                record.applyLoadFailure(previous, failure)
                observationService?.onVerified(location, DirectoryVerificationResult(false, false,
                    started.elapsedNow().inWholeMilliseconds))
            } finally {
                // 旧任务只清除自己的引用，不能移除后续导航启动的新请求。
                if (record.loading === currentCoroutineContext()[Job]) {
                    record.loading = null
                    record.streamingInitial = false
                    if (record.dirty && record.references > 0) {
                        load(location, force = true, background = !record.state.value.refreshing)
                    }
                    else if (record.state.value.refreshing) {
                        record.state.value = record.state.value.copy(refreshing = false)
                    }
                }
                trimCache()
            }
        }
        record.loading?.start()
    }

    /**
     * 标记操作触及的目录失效，后台标签在再次激活时读取新内容。
     * @param locations 需要校验的规范化目录集合。
     */
    fun invalidate(locations: Set<String>) {
        locations.forEach { location ->
            records[location]?.let { record ->
                record.mutationRevision++
                record.dirty = true
                if (record.references > 0) load(location, force = true, background = true)
            }
        }
    }

    /**
     * 应用已经提交的文件变化，不从任务成功状态猜测真实变更。
     * @param change 已确认增删、身份映射及不确定目录。
     */
    fun apply(change: DirectoryChange) {
        val parents = (change.removed.mapNotNull { it.parentLocation } +
            change.upserted.mapNotNull { it.parentLocation }).toSet()
        parents.forEach { parent ->
            val record = records[parent] ?: return@forEach
            val previous = record.state.value.entries
            if (previous == null) {
                record.mutationRevision++
                record.dirty = true
                return@forEach
            }
            val mutation = previous.applyDirectoryMutation(parent, change) ?: return@forEach
            record.mutationRevision++
            record.estimatedBytes += mutation.estimatedByteDelta
            val revision = nextRevision++
            val log = record.state.value.changeLog.appendIdentityChanges(revision, change.identityChanges)
            record.identityBytes = log.estimatedIdentityBytes()
            record.state.value = record.state.value.copy(entries = mutation.entries,
                failure = null,
                revision = revision, change = change, changeLog = log)
            // 首次读取尚未得到完整快照时不能用局部结果替代全目录。
            if (record.loading?.isActive == true) record.dirty = true
        }
        // 删除或重命名目录使其后代缓存失效，重新进入不能复用旧目录树。
        invalidate(change.invalidatedDescendants(records.keys))
        invalidate(change.invalidatedDirectories)
        trimCache()
    }

    /**
     * 处理统一观察事件，并按固定窗口合并条目查询，持续写入不会饿死更新。
     * @param location 被观察目录。
     * @param record 当前目录记录。
     * @param event 平台观察事件。
     */
    private fun acceptWatchEvent(location: String, record: DirectoryRecord, event: DirectoryWatchEvent) {
        when (event) {
            DirectoryWatchEvent.Ready -> {
                record.state.value = record.state.value.copy(observationFailure = null)
                load(location, force = true, background = true)
            }
            DirectoryWatchEvent.Invalidated -> invalidate(setOf(location))
            DirectoryWatchEvent.Verify -> load(location, force = true, background = true)
            is DirectoryWatchEvent.Unavailable -> {
                record.state.value = record.state.value.copy(observationFailure = event.failure)
                load(location, force = true, background = true)
            }
            is DirectoryWatchEvent.Changed -> {
                record.pendingLocations += event.location
                if (record.pendingLocations.size > MAX_EVENT_PATHS) {
                    record.pendingLocations.clear()
                    invalidate(setOf(location))
                } else if (record.batch?.isActive != true) {
                    record.batch = scope.launch(start = CoroutineStart.LAZY) {
                        delay(EVENT_BATCH_MILLIS)
                        val locations = record.pendingLocations.toList()
                        record.pendingLocations.clear()
                        try {
                            reconcileEntries(location, record, locations)
                        } finally {
                            // 连接重置或重新订阅可能已创建新批次，旧任务只能释放自己的引用。
                            if (record.batch === currentCoroutineContext()[Job]) {
                                record.batch = null
                                if (record.references > 0 && record.pendingLocations.isNotEmpty()) {
                                    acceptWatchEvent(location, record,
                                        DirectoryWatchEvent.Changed(record.pendingLocations.first()))
                                }
                            }
                        }
                    }
                    record.batch?.start()
                }
            }
        }
    }

    /**
     * 查询批次中条目的最终状态，读取错误与不支持均改为目录校验。
     * @param location 父目录位置。
     * @param record 目录记录。
     * @param locations 合并后的条目位置。
     */
    @Suppress("TooGenericExceptionCaught") // 观察查询边界保留取消，意外失败转为目录校验。
    private suspend fun reconcileEntries(location: String, record: DirectoryRecord, locations: List<String>) {
        // 首次流式读取尚未交付完整快照时不做局部差异核对，只标记脏状态待首轮流结束后自动复核。
        if (record.streamingInitial) {
            record.dirty = true
            return
        }
        val revision = record.mutationRevision
        val results = try {
            withContext(Dispatchers.IO) { locations.map { it to repository.query(it) } }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            record.state.value = record.state.value.copy(observationFailure = failure)
            invalidate(setOf(location))
            return
        }
        if (revision != record.mutationRevision) {
            record.pendingLocations.addAll(locations)
            return
        }
        val removed = mutableListOf<VFile>()
        val upserted = mutableListOf<VFile>()
        var invalid = false
        for ((path, result) in results) {
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            when (val lookup = result.getOrNull()) {
                is FileEntryLookup.Found -> upserted += lookup.entry
                FileEntryLookup.Missing -> record.state.value.entries?.firstOrNull { it.location == path }
                    ?.let(removed::add)
                else -> invalid = true
            }
        }
        if (invalid) invalidate(setOf(location)) else {
            val previous = record.state.value.entries.orEmpty()
            val observed = DirectoryChange(removed = removed, upserted = upserted)
            // 某些平台把改名拆成先新增后删除（或相反）的两批通知；先校验完整快照，不能发布丢失身份的半次改名。
            val change = withContext(Dispatchers.Default) {
                if (observed.requiresDirectoryIdentityVerification(previous)) null
                else detectDirectoryChangeIdentities(previous, observed)
            }
            // 身份计算期间用户操作可能已提交，旧批次必须重新查询，不能覆盖新结果。
            if (revision != record.mutationRevision) record.pendingLocations.addAll(locations)
            else if (change == null) invalidate(setOf(location))
            else apply(change)
        }
        // 查询期间到达的事件另起一批，不能因上一批尚未结束而遗留在集合中。
    }

    /**
     * 查找并更新目录的最近使用顺序。
     * @param location 规范化目录位置。
     * @return 当前目录记录。
     */
    private fun record(location: String): DirectoryRecord {
        val record = records.remove(location) ?: DirectoryRecord()
        records[location] = record
        return record
    }

    /**
     * 释放订阅，保留有界快照供历史导航立即恢复。
     * @param location 目录位置。
     * @param record 订阅对应的记录。
     */
    private fun release(location: String, record: DirectoryRecord) {
        record.references--
        if (record.references == 0) {
            // 释放观察期间无法知道外部变化，重新激活先显示缓存，再注册监听并校验。
            record.dirty = true
            record.observation?.cancel()
            record.observation = null
            record.batch?.cancel()
            record.batch = null
            if (record.pendingLocations.isNotEmpty()) record.dirty = true
            record.pendingLocations.clear()
            if (record.streamingInitial) {
                // 首次流式枚举尚未完成时立即取消扫描并丢弃不完整批次，避免离开大目录后继续占用磁盘与内存。
                record.loading?.cancel()
                record.loading = null
                record.streamingInitial = false
                record.estimatedBytes = 0
                record.state.value = record.state.value.copy(entries = null, refreshing = false)
            }
        }
        if (records[location] === record) trimCache()
    }

    /**
     * 主动清空全部无活跃订阅的历史目录快照，供窗口隐藏到托盘转入后台低功耗模式时释放内存。
     *
     * 当前仍有面板显示的活动目录（`references > 0`）不受影响，确保窗口秒起唤醒后首帧立即可用。
     */
    fun trimInactiveCaches() {
        val iterator = records.entries.iterator()
        while (iterator.hasNext()) {
            val (_, record) = iterator.next()
            if (record.references == 0) {
                iterator.remove()
                record.loading?.cancel()
            }
        }
    }

    /** 按非活动目录数量与条目总数淘汰快照，不影响可见目录。 */
    private fun trimCache() {
        val inactive = records.filterValues { it.references == 0 }
        var count = inactive.size
        var entries = inactive.values.sumOf { it.state.value.entries?.size ?: 0 }
        var bytes = inactive.values.sumOf { it.estimatedBytes + it.identityBytes }
        for ((location, record) in inactive) {
            if (count <= maxCachedDirectories && entries <= maxCachedEntries && bytes <= maxCachedBytes) break
            records.remove(location)
            record.loading?.cancel()
            entries -= record.state.value.entries?.size ?: 0
            bytes -= record.estimatedBytes + record.identityBytes
            count--
        }
    }

    /** 一个目录的可变任务和引用状态，只在存储所属线程访问。 */
    private class DirectoryRecord {
        /** 对外内容状态。 */
        val state = MutableStateFlow(DirectoryContentState())
        /** 可见订阅数量。 */
        var references = 0
        /** 是否必须重新校验。 */
        var dirty = true
        /** 文件变化代次。 */
        var mutationRevision = 0L
        /** 当前快照的估算内存占用。 */
        var estimatedBytes = 0L
        /** 身份变化日志的估算内存占用，同样计入非活动缓存预算。 */
        var identityBytes = 0L
        /** 当前目录列举任务。 */
        var loading: Job? = null
        /** 当前是否处于首次进入目录的增量流式枚举阶段（尚未收到完整快照）。 */
        var streamingInitial = false
        /** 当前底层观察任务。 */
        var observation: Job? = null
        /** 当前批次查询任务。 */
        var batch: Job? = null
        /** 合并窗口内待查询的条目。 */
        val pendingLocations = linkedSetOf<String>()

        /**
         * 判断已有快照是否足以满足本次读取，失效或首次进入必须读取。
         * @param force 是否显式要求重新校验。
         * @return 需要访问底层仓储时返回 true。
         */
        fun needsRead(force: Boolean): Boolean = force || dirty || state.value.entries == null

        /**
         * 合并正在执行的读取，前台强制刷新排队，后台定期校验不会堆积或取消在途请求。
         * @param force 是否要求忽略已有快照。
         * @param background 是否为静默校验。
         * @return 已存在活动读取时返回 true。
         */
        fun deferReadIfActive(force: Boolean, background: Boolean): Boolean {
            if (loading?.isActive != true) return false
            if (force && !background) { dirty = true; mutationRevision++ }
            return true
        }

        /**
         * 写入读取失败状态；若首次流式读取中途失败则清空半加载结果并标记脏状态以允许重试。
         *
         * @param previous 读取开始前的已有完整快照；首次读取为 `null`。
         * @param failure 失败原因。
         */
        fun applyLoadFailure(previous: List<VFile>?, failure: Throwable) {
            streamingInitial = false
            if (previous == null) {
                estimatedBytes = 0
                dirty = true
                state.value = state.value.copy(entries = null, refreshing = false, failure = failure)
            } else {
                state.value = state.value.copy(refreshing = false, failure = failure)
            }
        }
    }

    private companion object {
        /** 外部变化合并窗口。 */
        const val EVENT_BATCH_MILLIS = 250L
        /** 单批最多查询的条目，超过后改为一次目录校验。 */
        const val MAX_EVENT_PATHS = 256
    }
}
