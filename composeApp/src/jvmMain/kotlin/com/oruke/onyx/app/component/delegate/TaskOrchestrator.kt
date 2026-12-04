package com.oruke.onyx.app.component.delegate

import com.oruke.onyx.vfs.api.TaskPersistenceRepository
import com.oruke.onyx.core.model.BackgroundTask
import com.oruke.onyx.core.model.BackgroundTaskStatus
import com.oruke.onyx.core.model.I18nMessage
import com.oruke.onyx.core.model.MessageKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 后台任务生命周期管理器。
 *
 * 持有所有后台任务的状态列表，以及每个任务对应的 Job 和暂停标志。
 * 提供 append / update / dismiss / cancel / pause / resume / clearAll 等操作。
 */
class TaskOrchestrator(
    private val scope: CoroutineScope,
    taskRepository: TaskPersistenceRepository? = null,
) {
    private val _tasks = MutableStateFlow<List<BackgroundTask>>(emptyList())
    val tasks: StateFlow<List<BackgroundTask>> = _tasks.asStateFlow()

    /** 每个任务对应的 coroutine Job — 取消 Job 即取消任务执行。 */
    private val taskJobs = mutableMapOf<String, Job>()

    /** 每个任务的暂停标志 — 任务协程应周期性检查此标志来实现暂停功能。 */
    private val taskPauseFlags = mutableMapOf<String, MutableStateFlow<Boolean>>()

    /** 仍在并发队列等待许可的任务集合，用于区分排队中恢复与运行中恢复。 */
    private val queuedTaskIds = mutableSetOf<String>()

    /** 在排队阶段被主动暂停的任务集合；这些任务不得占用全局并发许可，防止饿死后续正常任务。 */
    private val pausedWhileQueuedIds = mutableSetOf<String>()

    /** 失败任务的重试入口。重试会清理旧任务并重新发起同一业务请求，按窗口归属标记以便关窗时释放闭包引用。 */
    private val taskRetryHandlers = mutableMapOf<String, RegisteredRetryHandler>()

    /** 已注册重试处理器及其可选所属窗口标识。 */
    private data class RegisteredRetryHandler(
        /** 注册该重试回调的窗口归属标识；关闭对应窗口时用于批量注销，防止钉死整棵根组件树。 */
        val ownerId: String?,
        /** 重试回调动作。 */
        val action: () -> Unit,
    )

    /** 后台任务并发许可，保证 QUEUED 状态不是只用于展示。 */
    private val taskConcurrency = Semaphore(MAX_CONCURRENT_RUNNING_TASKS)

    /** 任务缓存读写协调器；未配置仓储时保持纯内存模式。 */
    private val taskPersistence = taskRepository?.let { repository ->
        TaskPersistenceCoordinator(scope, repository)
    }

    /** 新后台任务提交监听器；仅在新任务入队时同步通知，缓存恢复与进度刷新不触发。 */
    private val taskAppendedListeners = mutableListOf<(BackgroundTask) -> Unit>()

    init {
        taskPersistence?.restore(::mergePersistedTasks)
    }

    /**
     * 注册新后台任务入队监听。
     *
     * @param listener 新任务加入顶部后的同步回调。
     */
    fun addTaskAppendedListener(listener: (BackgroundTask) -> Unit) {
        taskAppendedListeners += listener
    }

    /**
     * 将新任务插入任务列表顶部。
     *
     * @param task 新后台任务。
     */
    fun appendTask(task: BackgroundTask) {
        val resolvedTask = if (!task.canRetry && task.id in taskRetryHandlers) {
            task.copy(canRetry = true)
        } else {
            task
        }
        replaceTasks(listOf(resolvedTask) + _tasks.value)
        taskAppendedListeners.toList().forEach { listener -> listener(resolvedTask) }
    }

    /**
     * 更新后台任务的执行状态与进度字段。
     *
     * @param taskId 任务 id。
     * @param status 新任务状态。
     * @param detail 新状态详情。
     * @param progress 可选进度比例。
     * @param processedCount 可选已处理条目数。
     * @param processedBytes 可选已处理字节数。
     * @param totalBytes 可选总字节数。
     * @param bytesPerSecond 最近采样窗口内的传输速度。
     * @param estimatedRemainingSeconds 按当前速度估算的剩余秒数。
     */
    fun updateTask(
        taskId: String,
        status: BackgroundTaskStatus,
        detail: I18nMessage,
        progress: Float? = null,
        processedCount: Int? = null,
        processedBytes: Long? = null,
        totalBytes: Long? = null,
        bytesPerSecond: Long? = null,
        estimatedRemainingSeconds: Long? = null,
    ) {
        val paused = taskPauseFlags[taskId]?.value == true
        val effectiveStatus = if (status == BackgroundTaskStatus.RUNNING && paused) {
            BackgroundTaskStatus.PAUSED
        } else {
            status
        }
        replaceTasks(_tasks.value.map { task ->
            if (task.id == taskId) {
                task.copy(
                    status = effectiveStatus,
                    detail = detail,
                    progress = progress,
                    processedCount = processedCount ?: task.processedCount,
                    processedBytes = processedBytes ?: task.processedBytes,
                    totalBytes = totalBytes ?: task.totalBytes,
                    bytesPerSecond = if (effectiveStatus == BackgroundTaskStatus.PAUSED) null else bytesPerSecond,
                    estimatedRemainingSeconds = if (effectiveStatus == BackgroundTaskStatus.PAUSED) {
                        null
                    } else {
                        estimatedRemainingSeconds
                    },
                )
            } else {
                task
            }
        })
    }

    /**
     * 使用转换函数更新指定任务。
     *
     * @param taskId 任务 id。
     * @param transform 任务状态转换函数。
     */
    fun updateTaskFields(taskId: String, transform: (BackgroundTask) -> BackgroundTask) {
        replaceTasks(_tasks.value.map { task ->
            if (task.id == taskId) transform(task) else task
        })
    }

    /**
     * 绑定任务与协程 Job。
     *
     * @param taskId 任务 id。
     * @param job 任务协程。
     */
    fun registerJob(taskId: String, job: Job) {
        taskJobs[taskId] = job
    }

    /**
     * 启动受并发队列约束的后台任务。
     *
     * @param taskId 后台任务 id。
     * @param block 真正的任务执行逻辑；只有拿到并发许可后才会进入。
     * @return 已注册的 coroutine Job。
     */
    fun launchQueuedTask(
        taskId: String,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        var enteredExecution = false
        queuedTaskIds.add(taskId)
        val job = scope.launch {
            try {
                while (true) {
                    if (taskId in pausedWhileQueuedIds) {
                        val pauseFlag = taskPauseFlags[taskId]
                        if (pauseFlag != null && pauseFlag.value) {
                            pauseFlag.first { paused -> !paused }
                        }
                    }
                    var executed = false
                    taskConcurrency.withPermit {
                        val pauseFlag = taskPauseFlags[taskId]
                        // 若在等待并发许可期间被排队暂停，立即释放许可回到外层等待恢复，避免饿死后续未暂停任务。
                        if (taskId in pausedWhileQueuedIds && pauseFlag?.value == true) {
                            return@withPermit
                        }
                        queuedTaskIds.remove(taskId)
                        pausedWhileQueuedIds.remove(taskId)
                        if (pauseFlag != null && pauseFlag.value) {
                            pauseFlag.first { paused -> !paused }
                        }
                        enteredExecution = true
                        block()
                        executed = true
                    }
                    if (executed) break
                }
            } finally {
                queuedTaskIds.remove(taskId)
                pausedWhileQueuedIds.remove(taskId)
                if (!enteredExecution) {
                    unregisterJob(taskId)
                    updateTask(
                        taskId = taskId,
                        status = BackgroundTaskStatus.CANCELLED,
                        detail = I18nMessage(MessageKey.MSG_CANCELLED),
                        progress = null,
                    )
                }
            }
        }
        registerJob(taskId, job)
        return job
    }

    /**
     * 解除任务 Job 和暂停标志注册。
     *
     * @param taskId 任务 id。
     */
    fun unregisterJob(taskId: String) {
        queuedTaskIds.remove(taskId)
        pausedWhileQueuedIds.remove(taskId)
        taskJobs.remove(taskId)
        taskPauseFlags.remove(taskId)
    }

    /**
     * 注册任务重试动作。
     *
     * @param taskId 任务 id。
     * @param retry 重试动作。
     */
    fun registerRetryHandler(taskId: String, retry: () -> Unit) {
        registerRetryHandler(taskId = taskId, ownerId = null, retry = retry)
    }

    /**
     * 注册绑定所属窗口生命周期的任务重试动作；窗口销毁时可按 [ownerId] 统一解绑，防止闭包钉死已关闭窗口。
     *
     * @param taskId 任务 id。
     * @param ownerId 所属窗口或根组件归属标识；应用级无主回调可传 `null`。
     * @param retry 重试动作。
     */
    fun registerRetryHandler(taskId: String, ownerId: String?, retry: () -> Unit) {
        taskRetryHandlers[taskId] = RegisteredRetryHandler(ownerId = ownerId, action = retry)
        updateTaskFields(taskId) { task -> if (task.canRetry) task else task.copy(canRetry = true) }
    }

    /**
     * 注销指定窗口注册的全部失败/取消任务重试闭包，并将对应任务标记为不可重试，释放对已销毁根组件的强引用。
     *
     * @param ownerId 已销毁窗口的归属标识。
     */
    fun unregisterRetryHandlersForOwner(ownerId: String) {
        val removedTaskIds = mutableSetOf<String>()
        val iterator = taskRetryHandlers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.ownerId == ownerId) {
                removedTaskIds += entry.key
                iterator.remove()
            }
        }
        if (removedTaskIds.isEmpty()) return
        replaceTasks(
            _tasks.value.map { task ->
                if (task.id in removedTaskIds && task.canRetry) {
                    task.copy(canRetry = false)
                } else {
                    task
                }
            },
        )
    }

    /**
     * 获取或创建任务暂停标志。
     *
     * @param taskId 任务 id。
     * @return 可观察暂停标志。
     */
    fun getOrCreatePauseFlag(taskId: String): MutableStateFlow<Boolean> {
        return taskPauseFlags.getOrPut(taskId) { MutableStateFlow(false) }
    }

    /**
     * 从活动列表移除任务并归档其最终状态。
     *
     * @param taskId 任务 id。
     */
    fun dismissTask(taskId: String) {
        val removedTask = _tasks.value.firstOrNull { task -> task.id == taskId }?.withArchivedStatus()
        queuedTaskIds.remove(taskId)
        pausedWhileQueuedIds.remove(taskId)
        taskJobs.remove(taskId)?.cancel()
        taskPauseFlags.remove(taskId)
        taskRetryHandlers.remove(taskId)
        taskPersistence?.archive(listOfNotNull(removedTask))
        replaceTasks(_tasks.value.filterNot { task -> task.id == taskId })
    }

    /**
     * 取消指定任务协程。
     *
     * @param taskId 任务 id。
     */
    fun cancelTask(taskId: String) {
        taskJobs[taskId]?.cancel()
    }

    /**
     * 将处于运行中或排队中的可暂停任务标记为暂停；终态任务不会复活，排队期暂停不占并发许可。
     *
     * @param taskId 任务 id。
     */
    fun pauseTask(taskId: String) {
        val existingTask = _tasks.value.firstOrNull { task -> task.id == taskId } ?: return
        if (existingTask.status != BackgroundTaskStatus.RUNNING && existingTask.status != BackgroundTaskStatus.QUEUED) {
            return
        }
        val pauseFlag = taskPauseFlags[taskId]
            ?: if (existingTask.canPause) getOrCreatePauseFlag(taskId) else return
        if (taskId in queuedTaskIds) {
            pausedWhileQueuedIds.add(taskId)
        }
        pauseFlag.value = true
        updateTaskFields(taskId) { task ->
            task.copy(
                status = BackgroundTaskStatus.PAUSED,
                bytesPerSecond = null,
                estimatedRemainingSeconds = null,
            )
        }
    }

    /**
     * 恢复已暂停任务；非暂停状态忽略，若任务仍在并发排队等待许可，则恢复为 QUEUED，否则恢复为 RUNNING。
     *
     * @param taskId 任务 id。
     */
    fun resumeTask(taskId: String) {
        val existingTask = _tasks.value.firstOrNull { task -> task.id == taskId } ?: return
        if (existingTask.status != BackgroundTaskStatus.PAUSED) return
        val pauseFlag = taskPauseFlags[taskId] ?: return
        pausedWhileQueuedIds.remove(taskId)
        pauseFlag.value = false
        val nextStatus = if (taskId in queuedTaskIds) {
            BackgroundTaskStatus.QUEUED
        } else {
            BackgroundTaskStatus.RUNNING
        }
        updateTaskFields(taskId) { task ->
            task.copy(
                status = nextStatus,
                bytesPerSecond = null,
                estimatedRemainingSeconds = null,
            )
        }
    }

    /**
     * 移除失败任务并执行已注册的重试动作。
     *
     * @param taskId 任务 id。
     */
    fun retryTask(taskId: String) {
        val retry = taskRetryHandlers[taskId]?.action ?: return
        dismissTask(taskId)
        retry()
    }

    /**
     * 取消、归档并清空全部活动任务。
     */
    fun clearAllTasks() {
        val removedTasks = _tasks.value.map { task -> task.withArchivedStatus() }
        queuedTaskIds.clear()
        pausedWhileQueuedIds.clear()
        taskJobs.values.forEach { job -> job.cancel() }
        taskJobs.clear()
        taskPauseFlags.clear()
        taskRetryHandlers.clear()
        taskPersistence?.archive(removedTasks)
        replaceTasks(emptyList())
    }

    /**
     * 任务完成 5 秒后自动从列表中移除。
     */
    fun scheduleAutoCleanup(taskId: String) {
        scope.launch {
            delay(TASK_RETRY_HANDLER_RETENTION_MS)
            taskRetryHandlers.remove(taskId)
            val task = _tasks.value.firstOrNull { current -> current.id == taskId }
            if (task != null) {
                taskPersistence?.archive(listOf(task.withArchivedStatus()))
                replaceTasks(_tasks.value.filterNot { current -> current.id == taskId })
            }
        }
    }

    private fun replaceTasks(tasks: List<BackgroundTask>) {
        // 内存中始终保留全部活跃任务，并封顶已结束终态任务数，防止多日运行后任务列表与失败重试闭包无界增长。
        val boundedTasks: List<BackgroundTask>
        val overflowedTerminalTasks = mutableListOf<BackgroundTask>()
        var retainedTerminalCount = 0
        if (tasks.size <= MAX_PERSISTED_TASKS) {
            boundedTasks = tasks
        } else {
            boundedTasks = buildList(MAX_PERSISTED_TASKS) {
                for (task in tasks) {
                    if (task.status.isActive()) {
                        add(task)
                    } else if (retainedTerminalCount < MAX_PERSISTED_TASKS) {
                        retainedTerminalCount += 1
                        add(task)
                    } else {
                        overflowedTerminalTasks += task
                    }
                }
            }
        }
        if (overflowedTerminalTasks.isNotEmpty()) {
            overflowedTerminalTasks.forEach { evicted ->
                taskRetryHandlers.remove(evicted.id)
                taskJobs.remove(evicted.id)
                taskPauseFlags.remove(evicted.id)
            }
            taskPersistence?.archive(overflowedTerminalTasks.map { evicted -> evicted.withArchivedStatus() })
        }
        _tasks.value = boundedTasks
        taskPersistence?.schedule(boundedTasks.take(MAX_PERSISTED_TASKS))
    }

    /**
     * 合并缓存恢复的任务，并把上次异常退出时的活动状态收敛为已取消。
     *
     * @param persistedTasks 缓存中的任务快照。
     */
    private fun mergePersistedTasks(persistedTasks: List<BackgroundTask>) {
        if (persistedTasks.isEmpty()) return
        val currentIds = _tasks.value.map { task -> task.id }.toSet()
        val restoredTasks = persistedTasks
            .map { task -> task.withRestoredStatus() }
            .filterNot { task -> task.id in currentIds }
        if (restoredTasks.isNotEmpty()) {
            replaceTasks((restoredTasks + _tasks.value).take(MAX_PERSISTED_TASKS))
        }
    }

    private fun BackgroundTask.withRestoredStatus(): BackgroundTask {
        return when (status) {
            BackgroundTaskStatus.QUEUED,
            BackgroundTaskStatus.RUNNING,
            BackgroundTaskStatus.PAUSED -> copy(
                status = BackgroundTaskStatus.CANCELLED,
                canRetry = false,
                detail = I18nMessage(MessageKey.MSG_CANCELLED),
                progress = null,
                bytesPerSecond = null,
                estimatedRemainingSeconds = null,
            )

            else -> if (canRetry) copy(canRetry = false) else this
        }
    }

    private fun BackgroundTask.withArchivedStatus(): BackgroundTask {
        return if (status.isActive()) {
            copy(
                status = BackgroundTaskStatus.CANCELLED,
                canRetry = false,
                detail = I18nMessage(MessageKey.MSG_CANCELLED),
                progress = null,
                bytesPerSecond = null,
                estimatedRemainingSeconds = null,
            )
        } else if (canRetry) {
            copy(canRetry = false)
        } else {
            this
        }
    }

    private fun BackgroundTaskStatus.isActive(): Boolean {
        return this == BackgroundTaskStatus.QUEUED ||
            this == BackgroundTaskStatus.RUNNING ||
            this == BackgroundTaskStatus.PAUSED
    }

    private companion object {
        /** 持久化任务历史的最大条数。 */
        const val MAX_PERSISTED_TASKS = 200
        /** 同时运行的后台任务上限。 */
        const val MAX_CONCURRENT_RUNNING_TASKS = 2
        /** 完成任务后继续保留重试处理器的时长。 */
        const val TASK_RETRY_HANDLER_RETENTION_MS = 5_000L
    }
}
