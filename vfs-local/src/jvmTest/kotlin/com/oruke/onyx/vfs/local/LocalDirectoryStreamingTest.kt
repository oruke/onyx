package com.oruke.onyx.vfs.local

import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.DirectoryListingBatch
import com.oruke.onyx.vfs.api.VfsProtocol
import com.oruke.onyx.vfs.api.VfsProviderError
import com.oruke.onyx.vfs.api.VfsProviderException
import com.sun.jna.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 本地目录流式分批枚举、取消释放及 Windows 单次属性查询回归测试。
 */
class LocalDirectoryStreamingTest {
    /**
     * 校验大目录流式列举会分多批发射非最终批次，并以 `isFinal = true` 结束，最终全集与全量 `list()` 完全一致。
     */
    @Test
    fun streamsLargeDirectoryInMultipleBatchesMatchingFullList() = runBlocking {
        val dir = createTempDirectory("onyx-stream-large-")
        try {
            val fileCount = 260
            val subDirCount = 10
            repeat(fileCount) { index ->
                Files.writeString(dir.resolve("file-${index.toString().padStart(4, '0')}.txt"), "v$index")
            }
            repeat(subDirCount) { index ->
                Files.createDirectory(dir.resolve("folder-${index.toString().padStart(2, '0')}"))
            }

            val batches: List<DirectoryListingBatch> = streamLocalDirectory(
                location = dir.toString(),
                initialBatchSize = 50,
                followupBatchSize = 80,
                initialFlushMillis = 60_000L,
                followupFlushMillis = 60_000L,
            ).toList()

            assertTrue(batches.size >= 4, "应拆分为多个增量批次，实际批次数=${batches.size}")
            assertTrue(batches.dropLast(1).all { !it.isFinal }, "除末批外所有批次必须标记 isFinal = false")
            assertTrue(batches.last().isFinal, "最后一个批次必须标记 isFinal = true")
            assertEquals(50, batches.first().addedEntries.size, "首批大小应精准命中 initialBatchSize")

            val streamedEntries = batches.flatMap { it.addedEntries }.associateBy { it.id }
            val fullEntries = JvmLocalFileProvider().list(dir.toString()).getOrThrow().associateBy { it.id }
            assertEquals(fileCount + subDirCount, streamedEntries.size)
            assertEquals(fullEntries, streamedEntries, "流式合并后的全部条目元数据必须与 list() 完全一致")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验空目录仍会明确发射单个 `isFinal = true` 空批次，不会挂起上层加载态。
     */
    @Test
    fun streamsEmptyDirectoryWithSingleFinalBatch() = runBlocking {
        val dir = createTempDirectory("onyx-stream-empty-")
        try {
            val batches = JvmLocalFileProvider().listStream(dir.toString()).toList()
            assertEquals(1, batches.size)
            assertTrue(batches.single().addedEntries.isEmpty())
            assertTrue(batches.single().isFinal)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验下游在首个批次到达后即取消收集时，流式枚举立即中止并返回首个非最终批次。
     */
    @Test
    fun stopsImmediatelyWhenCollectorCancelsAfterFirstBatch() = runBlocking {
        val dir = createTempDirectory("onyx-stream-cancel-")
        try {
            repeat(240) { index ->
                Files.writeString(dir.resolve("entry-$index.txt"), "payload")
            }

            val firstBatch = streamLocalDirectory(
                location = dir.toString(),
                initialBatchSize = 40,
                followupBatchSize = 80,
                initialFlushMillis = 60_000L,
                followupFlushMillis = 60_000L,
            ).first()

            assertFalse(firstBatch.isFinal)
            assertEquals(40, firstBatch.addedEntries.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验不存在目录在流式接口中同样映射为结构化 [VfsProviderError.NotFound] 错误。
     */
    @Test
    fun mapsMissingDirectoryToStructuredNotFoundError() = runBlocking {
        val parent = createTempDirectory("onyx-stream-missing-")
        val missing = parent.resolve("does-not-exist")
        try {
            val exception = assertFailsWith<VfsProviderException> {
                JvmLocalFileProvider().listStream(missing.toString()).toList()
            }
            val error = assertIs<VfsProviderError.NotFound>(exception.error)
            assertEquals(VfsProtocol.LOCAL, error.protocol)
        } finally {
            parent.toFile().deleteRecursively()
        }
    }

    /**
     * 校验 Windows `DosFileAttributes` 单次属性查询优化保持与 `Files.isHidden` 一致的隐藏语义。
     */
    @Test
    fun preservesHiddenFlagForRegularDotAndWindowsDosHiddenFiles() {
        val dir = createTempDirectory("onyx-dos-hidden-")
        try {
            val visibleFile = Files.writeString(dir.resolve("visible.txt"), "ok")
            val dotFile = Files.writeString(dir.resolve(".dot-hidden"), "ok")
            val dosHiddenFile = Files.writeString(dir.resolve("win-hidden.txt"), "ok")
            if (Platform.isWindows()) {
                Files.setAttribute(dosHiddenFile, "dos:hidden", true)
            }

            assertFalse(visibleFile.toLocalVFile(dir).hidden)
            assertTrue(dotFile.toLocalVFile(dir).hidden)
            if (Platform.isWindows()) {
                assertTrue(dosHiddenFile.toLocalVFile(dir).hidden, "Windows DOS 隐藏属性必须被准确识别")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 校验 Windows Win32 批量目录枚举器产出的全部条目（含普通文件、空文件、子目录、中日文名称与隐藏文件）
     * 与逐文件 `toLocalVFile()` 在 `identityKey`、大小、修改时间、隐藏标志与能力集合上逐字段 100% 一致。
     */
    @Test
    fun windowsBulkEnumeratorMatchesSingleFileToLocalVFileFieldByField() = runBlocking {
        if (!Platform.isWindows()) return@runBlocking
        val dir = createTempDirectory("onyx-win-bulk-parity-")
        try {
            val normalizedDir = dir.toAbsolutePath().normalize()
            Files.writeString(normalizedDir.resolve("empty.txt"), "")
            Files.writeString(normalizedDir.resolve("写真と日本語_01.jpg"), "a".repeat(2_048))
            Files.writeString(normalizedDir.resolve(".dot-config"), "secret")
            val dosHidden = Files.writeString(normalizedDir.resolve("dos-hidden.bin"), "xyz")
            Files.setAttribute(dosHidden, "dos:hidden", true)
            Files.createDirectory(normalizedDir.resolve("子目录_folder"))

            val bulkEntries = mutableListOf<VFile>()
            val usedBulk = WindowsBulkDirectoryEnumerator.enumerateIfSupported(
                directory = normalizedDir,
                listingDirectory = normalizedDir,
                normalizedParentLocation = normalizedDir.pathString,
                skipMissingSpecialEntries = false,
                onEntry = { entry -> bulkEntries.add(entry) },
            )
            assertTrue(usedBulk, "Windows 本地 NTFS 目录必须命中批量快速枚举通道")

            val expectedById = Files.newDirectoryStream(normalizedDir).use { stream ->
                stream.map { child -> child.toLocalVFile(normalizedDir, normalizedDir.pathString) }
                    .associateBy { it.id }
            }
            val actualById = bulkEntries.associateBy { it.id }
            assertEquals(expectedById.keys, actualById.keys)
            expectedById.forEach { (id, expected) ->
                val actual = actualById.getValue(id)
                assertEquals(expected, actual, "条目 $id 的 Win32 批量元数据必须与单文件解析完全一致")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
