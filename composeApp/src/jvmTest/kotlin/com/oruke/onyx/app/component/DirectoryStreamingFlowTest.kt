package com.oruke.onyx.app.component

import com.oruke.onyx.app.cache.OnyxStartupPreloader
import com.oruke.onyx.app.cache.exceedsStartupPreloadLimit
import com.oruke.onyx.app.cache.preloadInitialDirectories
import com.oruke.onyx.app.filesystem.ProviderBackedFileRepository
import com.oruke.onyx.core.model.AppSessionSnapshot
import com.oruke.onyx.core.model.DetailsColumn
import com.oruke.onyx.core.model.DetailsSort
import com.oruke.onyx.core.model.PaneId
import com.oruke.onyx.core.model.PaneLayoutMode
import com.oruke.onyx.core.model.PaneSessionSnapshot
import com.oruke.onyx.core.model.SortDirection
import com.oruke.onyx.core.model.TabSessionSnapshot
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.ViewMode
import com.oruke.onyx.shared.filesystem.DirectoryContentStore
import com.oruke.onyx.vfs.api.DirectoryListingBatch
import com.oruke.onyx.vfs.api.FileEntryLookup
import com.oruke.onyx.vfs.api.StreamingFileRepository
import com.oruke.onyx.vfs.api.VfsProviderRegistry
import com.oruke.onyx.vfs.local.JvmLocalFileProvider
import com.oruke.onyx.vfs.local.LocalVfsProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 端到端验证目录流式分批刷新、离开目录即时取消回收、刷新无闪烁保护、启动预加载大目录熔断以及 JVM 瘦身参数配置。
 */
class DirectoryStreamingFlowTest {
    /**
     * 校验首次进入大目录时，[DirectoryContentStore] 在底层仍在枚举期间即可发布中间批次（`refreshing = true`），
     * 流结束后发布完整快照并将 `refreshing` 置为 `false`。
     */
    @Test
    fun initialStreamingPublishesIntermediateBatchesBeforeCompletion() = runBlocking {
        val dir = createTempDirectory("onyx-store-stream-init-")
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            withContext(Dispatchers.IO) {
                repeat(450) { index ->
                    Files.writeString(dir.resolve("img-${index.toString().padStart(4, '0')}.jpg"), "img-$index")
                }
            }
            val provider = JvmLocalFileProvider()
            val firstBatchPublished = CompletableDeferred<Unit>()
            val allowContinue = CompletableDeferred<Unit>()
            val gatedRepo = GatedStreamingLocalRepository(
                delegate = provider,
                onAfterFirstNonFinalBatch = {
                    firstBatchPublished.complete(Unit)
                    allowContinue.await()
                },
            )
            val store = DirectoryContentStore(gatedRepo, storeScope)
            withContext(Dispatchers.Main) {
                val subscription = store.subscribe(dir.toString())
                try {
                    withTimeout(5_000) { firstBatchPublished.await() }
                    val partial = withTimeout(5_000) {
                        subscription.state.first { state ->
                            val count = state.entries?.size ?: 0
                            count in 1 until 450 && state.refreshing
                        }
                    }
                    assertTrue(partial.refreshing, "中间批次到达后仍应保持 refreshing = true")
                    assertTrue(assertNotNull(partial.entries).size in 1 until 450)

                    allowContinue.complete(Unit)
                    val completed = withTimeout(5_000) {
                        subscription.state.first { state -> state.entries?.size == 450 && !state.refreshing }
                    }
                    assertEquals(450, assertNotNull(completed.entries).size)
                    assertFalse(completed.refreshing)
                } finally {
                    subscription.close()
                }
            }
        } finally {
            storeScope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验首次流式枚举中途用户离开目录（释放最后一个订阅）时，底层枚举流立即被取消且半成品批次被丢弃，
     * 再次进入目录时能够完整读取全部条目。
     */
    @Test
    fun releasingSubscriberMidStreamCancelsScanAndDiscardsPartialSnapshot() = runBlocking {
        val dir = createTempDirectory("onyx-store-stream-cancel-")
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            withContext(Dispatchers.IO) {
                repeat(450) { index ->
                    Files.writeString(dir.resolve("doc-${index.toString().padStart(4, '0')}.txt"), "d$index")
                }
            }
            val provider = JvmLocalFileProvider()
            val firstBatchSeen = CompletableDeferred<Unit>()
            val neverRelease = CompletableDeferred<Unit>()
            val streamCancelled = CompletableDeferred<Unit>()
            val enableGate = AtomicBoolean(true)
            val gatedRepo = GatedStreamingLocalRepository(
                delegate = provider,
                onAfterFirstNonFinalBatch = {
                    if (enableGate.get()) {
                        firstBatchSeen.complete(Unit)
                        try {
                            neverRelease.await()
                        } finally {
                            streamCancelled.complete(Unit)
                        }
                    }
                },
            )
            val store = DirectoryContentStore(gatedRepo, storeScope)
            withContext(Dispatchers.Main) {
                val subscription = store.subscribe(dir.toString())
                withTimeout(5_000) { firstBatchSeen.await() }
                withTimeout(5_000) {
                    subscription.state.first { state -> (state.entries?.size ?: 0) in 1 until 450 }
                }

                // 模拟用户在流式加载中途切走目录，应立即取消扫描并丢弃半加载列表。
                subscription.close()
                withTimeout(5_000) { streamCancelled.await() }
                assertNull(store.cached(dir.toString())?.entries, "离开半加载大目录后不得将残缺列表留作缓存快照")

                // 再次进入时应从头完整加载 450 项。
                enableGate.set(false)
                val secondVisit = store.subscribe(dir.toString())
                try {
                    val settled = withTimeout(5_000) {
                        secondVisit.state.first { state -> state.entries?.size == 450 && !state.refreshing }
                    }
                    assertEquals(450, assertNotNull(settled.entries).size)
                } finally {
                    secondVisit.close()
                }
            }
        } finally {
            storeScope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验目录已有完整快照后触发 F5 刷新时，中间流式批次不会把可见列表覆盖退化为不完整子集，
     * 而是等全量流完成后一次性原子更新。
     */
    @Test
    fun refreshingExistingSnapshotDoesNotReplaceCompleteListWithPartialBatch() = runBlocking {
        val dir = createTempDirectory("onyx-store-stream-refresh-")
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            withContext(Dispatchers.IO) {
                repeat(420) { index ->
                    Files.writeString(dir.resolve("keep-${index.toString().padStart(4, '0')}.txt"), "k$index")
                }
            }
            val provider = JvmLocalFileProvider()
            val gateEnabled = AtomicBoolean(false)
            val refreshBatchReached = CompletableDeferred<Unit>()
            val allowRefreshFinish = CompletableDeferred<Unit>()
            val gatedRepo = GatedStreamingLocalRepository(
                delegate = provider,
                onAfterFirstNonFinalBatch = {
                    if (gateEnabled.get()) {
                        refreshBatchReached.complete(Unit)
                        allowRefreshFinish.await()
                    }
                },
            )
            val store = DirectoryContentStore(gatedRepo, storeScope)
            withContext(Dispatchers.Main) {
                val subscription = store.subscribe(dir.toString())
                try {
                    withTimeout(5_000) {
                        subscription.state.first { state -> state.entries?.size == 420 && !state.refreshing }
                    }
                    withContext(Dispatchers.IO) {
                        repeat(15) { index -> Files.writeString(dir.resolve("added-$index.txt"), "new") }
                    }
                    gateEnabled.set(true)
                    store.refresh(dir.toString())
                    withTimeout(5_000) { refreshBatchReached.await() }

                    // 刷新中途可见快照必须维持完整 420 项，绝不闪烁成首批 200 项。
                    assertEquals(420, subscription.state.value.entries?.size)
                    assertTrue(subscription.state.value.refreshing)

                    allowRefreshFinish.complete(Unit)
                    val refreshed = withTimeout(5_000) {
                        subscription.state.first { state -> state.entries?.size == 435 && !state.refreshing }
                    }
                    assertEquals(435, assertNotNull(refreshed.entries).size)
                } finally {
                    subscription.close()
                }
            }
        } finally {
            storeScope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验启动期预加载大目录熔断器会跳过超阈值大目录而保留小目录预加载，
     * 且 [ProviderBackedFileRepository.listStream] 可对大目录无缝走底层流式通道。
     */
    @Test
    fun startupPreloaderSkipsLargeDirectoryAndRepositoryFallsBackToStreaming() = runBlocking {
        val workspace = createTempDirectory("onyx-preload-cap-")
        val smallDir = Files.createDirectory(workspace.resolve("small"))
        val largeDir = Files.createDirectory(workspace.resolve("large"))
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            withContext(Dispatchers.IO) {
                repeat(5) { idx -> Files.writeString(smallDir.resolve("s-$idx.txt"), "ok") }
                repeat(25) { idx -> Files.writeString(largeDir.resolve("l-$idx.txt"), "ok") }
            }
            assertFalse(exceedsStartupPreloadLimit(smallDir, maxEntries = 10))
            assertTrue(exceedsStartupPreloadLimit(largeDir, maxEntries = 10))

            val session = AppSessionSnapshot(
                layoutMode = PaneLayoutMode.DUAL_VERTICAL,
                paneSplitFraction = 0.5f,
                activePane = PaneId.PRIMARY,
                primaryPane = PaneSessionSnapshot(
                    activeTabId = "t1",
                    tabs = listOf(createTestTabSnapshot(id = "t1", location = smallDir.toString())),
                ),
                secondaryPane = PaneSessionSnapshot(
                    activeTabId = "t2",
                    tabs = listOf(createTestTabSnapshot(id = "t2", location = largeDir.toString())),
                ),
            )
            val preloaded = ConcurrentHashMap<String, Deferred<Result<List<VFile>>>>()
            preloadInitialDirectories(ioScope, preloaded, session, maxEntries = 10)

            assertTrue(preloaded.containsKey(smallDir.toString()), "中小目录应正常进入启动期预加载")
            assertFalse(preloaded.containsKey(largeDir.toString()), "超阈值大目录必须熔断跳过，避免启动尖峰")
            assertEquals(5, preloaded.getValue(smallDir.toString()).await().getOrThrow().size)

            val localProvider = LocalVfsProvider(JvmLocalFileProvider())
            val repository = ProviderBackedFileRepository(
                providerRegistry = VfsProviderRegistry(listOf(localProvider)),
                useStartupPreload = true,
            )
            OnyxStartupPreloader.clearUnusedPreloads()
            val streamedCount = repository.listStream(largeDir.toString()).toList().sumOf { it.addedEntries.size }
            assertEquals(25, streamedCount)
        } finally {
            ioScope.cancel()
            workspace.toFile().deleteRecursively()
        }
    }

    /**
     * 校验 `composeApp/build.gradle.kts` 已保留面向桌面端瘦身与防 C2 编译器原生内存分配失败的 JVM 参数。
     */
    @Test
    fun buildGradleRetainsJvmMemorySlimmingAndCrashHardeningFlags() {
        val buildFile = resolveComposeAppBuildFile()
        val content = Files.readString(buildFile)
        val requiredFlags = listOf(
            "-Xms32m",
            "-Xss512k",
            "-XX:CICompilerCount=2",
            "-XX:ReservedCodeCacheSize=96m",
            "-XX:HeapBaseMinAddress=4g",
        )
        requiredFlags.forEach { flag ->
            assertTrue(flag in content, "composeApp/build.gradle.kts 缺少瘦身 JVM 参数: $flag")
        }
    }
}

/**
 * 构造用于会话预加载测试的最小标签页快照。
 *
 * @param id 标签页 ID。
 * @param location 标签页对应的本地目录位置。
 * @return 标签页会话快照。
 */
private fun createTestTabSnapshot(
    id: String,
    location: String,
): TabSessionSnapshot = TabSessionSnapshot(
    id = id,
    location = location,
    detailsColumns = listOf(DetailsColumn.NAME, DetailsColumn.SIZE, DetailsColumn.MODIFIED),
    detailsColumnWeights = emptyMap(),
    detailsSort = DetailsSort(DetailsColumn.NAME, SortDirection.ASCENDING),
    showHiddenItems = false,
    viewMode = ViewMode.DETAILS,
    filterQuery = "",
    backStack = emptyList(),
    forwardStack = emptyList(),
)

/**
 * 定位 `composeApp/build.gradle.kts`，兼容从项目根或子模块目录运行测试。
 *
 * @return `composeApp/build.gradle.kts` 的绝对路径。
 */
private fun resolveComposeAppBuildFile(): Path {
    val candidates = listOf(
        Path.of("build.gradle.kts"),
        Path.of("composeApp/build.gradle.kts"),
    )
    return candidates.first { Files.isRegularFile(it) }.toAbsolutePath().normalize()
}

/**
 * 在真实 [JvmLocalFileProvider.listStream] 外仅增加首个中间批次后的同步闸门，用于确定性验证流式中间态与取消行为。
 */
private class GatedStreamingLocalRepository(
    /** 真实本地文件仓储。 */
    private val delegate: JvmLocalFileProvider,
    /** 收到第一个非最终批次后触发的受控异步钩子。 */
    private val onAfterFirstNonFinalBatch: suspend () -> Unit,
) : StreamingFileRepository {
    /** 记录流式枚举被启动的次数。 */
    val streamStarts = AtomicInteger(0)

    override suspend fun list(location: String): Result<List<VFile>> = delegate.list(location)

    override suspend fun query(location: String): Result<FileEntryLookup> = delegate.query(location)

    override fun defaultLocation(): String = delegate.defaultLocation()

    override fun listStream(location: String): Flow<DirectoryListingBatch> = flow {
        streamStarts.incrementAndGet()
        var gatedOnce = false
        delegate.listStream(location).collect { batch ->
            emit(batch)
            if (!batch.isFinal && !gatedOnce) {
                gatedOnce = true
                onAfterFirstNonFinalBatch()
            }
        }
    }
}
