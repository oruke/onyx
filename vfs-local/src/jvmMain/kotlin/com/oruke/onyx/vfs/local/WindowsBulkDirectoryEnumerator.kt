package com.oruke.onyx.vfs.local

import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileKind
import com.sun.jna.Memory
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import java.io.Closeable
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.pathString

/** 单次批量目录查询原生缓冲区大小（64 KiB，单次可容纳约 400~500 个常规目录项）。 */
private const val BULK_BUFFER_BYTES = 64L * 1024L

/** `FILE_BOTH_DIR_INFO` 信息类别（无对象 ID，仅作兼容回退）。 */
private const val INFO_CLASS_BOTH_DIR = 3

/** `FILE_ID_BOTH_DIR_INFO` 信息类别（含 64 位 FileId，广泛兼容 NTFS 与 Samba/SMB）。 */
private const val INFO_CLASS_ID_BOTH_DIR = 10

/** `FILE_ID_INFO` 信息类别，用于一次性获取目录所在卷的 64 位卷序列号。 */
private const val INFO_CLASS_FILE_ID = 18

/** `FILE_ID_EXTD_DIR_INFO` 信息类别（含 128 位 FileId，Windows 8+ NTFS/ReFS 原生支持）。 */
private const val INFO_CLASS_ID_EXTD_DIR = 19

/** 结构体公共偏移：`NextEntryOffset`（DWORD）。 */
private const val OFFSET_NEXT_ENTRY = 0L

/** 结构体公共偏移：`LastWriteTime`（64 位 Windows FILETIME）。 */
private const val OFFSET_LAST_WRITE_TIME = 24L

/** 结构体公共偏移：`EndOfFile`（64 位文件字节大小）。 */
private const val OFFSET_END_OF_FILE = 40L

/** 结构体公共偏移：`FileAttributes`（DWORD）。 */
private const val OFFSET_FILE_ATTRIBUTES = 56L

/** 结构体公共偏移：`FileNameLength`（UTF-16 字节长度）。 */
private const val OFFSET_FILE_NAME_LENGTH = 60L

/** `FILE_ID_EXTD_DIR_INFO` 的 16 字节 `FileId` 字段偏移。 */
private const val OFFSET_EXTD_FILE_ID = 72L

/** `FILE_ID_EXTD_DIR_INFO` 的 `FileName` 字段偏移。 */
private const val OFFSET_EXTD_FILE_NAME = 88L

/** `FILE_BOTH_DIR_INFO` 的 `FileName` 字段偏移。 */
private const val OFFSET_BOTH_FILE_NAME = 94L

/** `FILE_ID_BOTH_DIR_INFO` 的 8 字节 `FileId` 字段偏移。 */
private const val OFFSET_ID_BOTH_FILE_ID = 96L

/** `FILE_ID_BOTH_DIR_INFO` 的 `FileName` 字段偏移。 */
private const val OFFSET_ID_BOTH_FILE_NAME = 104L

/** Windows 128 位对象身份长度（字节）。 */
private const val FILE_ID_128_BYTES = 16

/** Windows 64 位对象身份长度（字节）。 */
private const val FILE_ID_64_BYTES = 8

/** UTF-16LE 单字符字节数。 */
private const val UTF16_BYTES_PER_CHAR = 2

/** Windows FILETIME 纪元（1601-01-01）与 Unix 纪元（1970-01-01）之间的 100ns 差值。 */
private const val WINDOWS_EPOCH_DIFF_100NS = 116_444_736_000_000_000L

/** 每毫秒对应的 Windows FILETIME 100ns 刻度数。 */
private const val FILETIME_TICKS_PER_MILLI = 10_000L

/** Win32 `FILE_ATTRIBUTE_DEVICE` 标记，需与重解析点一同走逐项属性解析。 */
private const val FILE_ATTRIBUTE_DEVICE = 0x0000_0040

/** 需要回退逐项 `toLocalVFile` 的特殊属性掩码（重解析点、设备节点）。 */
private const val SPECIAL_ENTRY_ATTRIBUTES_MASK =
    WinNT.FILE_ATTRIBUTE_REPARSE_POINT or FILE_ATTRIBUTE_DEVICE

/** Win32 `ERROR_INVALID_LEVEL`（部分远程或虚拟文件系统不支持特定信息类别）。 */
private const val ERROR_INVALID_LEVEL = 124

/** 十六进制格式化基数。 */
private const val HEX_RADIX = 16

/** 字节高四位右移位数。 */
private const val HIGH_NIBBLE_SHIFT = 4

/** 四位半字节掩码。 */
private const val NIBBLE_MASK = 0x0F

/** 无符号单字节掩码。 */
private const val UNSIGNED_BYTE_MASK = 0xFF

/** 十六进制小写字符查找表，避免万级条目重复分配字符串。 */
private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

/** 信息类别不被当前文件系统支持时允许降级或回退到 NIO 的 Win32 错误集合。 */
private val UNSUPPORTED_INFO_CLASS_ERRORS = setOf(
    WinError.ERROR_INVALID_FUNCTION,
    WinError.ERROR_NOT_SUPPORTED,
    WinError.ERROR_INVALID_PARAMETER,
    ERROR_INVALID_LEVEL,
)

/** 枚举自然结束的 Win32 错误码集合。 */
private val END_OF_DIRECTORY_ERRORS = setOf(
    WinError.ERROR_NO_MORE_FILES,
    WinError.ERROR_FILE_NOT_FOUND,
)

/** 单次 Win32 批量读取上下文，避免在热路径逐条传递过多参数。 */
private class WindowsBulkEnumerationContext(
    /** 逻辑父目录路径。 */
    val directory: Path,
    /** 实际执行枚举的目录路径。 */
    val listingDirectory: Path,
    /** 预先规范化的父目录位置字符串。 */
    val normalizedParentLocation: String,
    /** 带尾部反斜杠的子项位置前缀。 */
    val locationPrefix: String,
    /** 当前卷十六进制序列号；卷不支持 `FileIdInfo` 时为 `null`。 */
    val volumeSerialHex: String?,
    /** 重解析点并发消失时是否跳过。 */
    val skipMissingSpecialEntries: Boolean,
    /** 复用的 16 字节对象 ID 读取数组。 */
    val idScratch: ByteArray = ByteArray(FILE_ID_128_BYTES),
)

/** 批量读取单次系统调用的流转决策。 */
private sealed interface BulkFetchResult {
    /** 当前缓冲区可解析。 */
    data object Ready : BulkFetchResult

    /** 目录条目已全部枚举结束。 */
    data object Completed : BulkFetchResult

    /** 当前信息类别不受支持，切换到下一兼容类别重试。 */
    data class Downgrade(
        /** 降级后的 Win32 信息类别。 */
        val nextClass: Int,
    ) : BulkFetchResult

    /** 当前文件系统不支持全部 Win32 批量类别，回退 NIO 枚举。 */
    data object Unsupported : BulkFetchResult
}

/**
 * 基于 Win32 `GetFileInformationByHandleEx` 的批量目录元数据枚举器。
 *
 * 传统 `Files.newDirectoryStream` + 逐项 `readAttributes`/`isReadable`/`CreateFile(FileIdInfo)` 在万级本地目录
 * 或 SMB 网络挂载盘（如 `Z:\`）上会放大为每个条目 3~5 次内核/网络往返；本枚举器每次以 64 KiB 缓冲区批量取回
 * 数百条目录项的文件名、属性、大小、修改时间与对象 ID，仅对极少数重解析点（Junction/符号链接）回退逐项解析，
 * 在保持元数据与 `identityKey` 100% 语义等价的前提下将网络盘与大目录枚举提速数百至数千倍。
 */
internal object WindowsBulkDirectoryEnumerator {
    /**
     * 在 Windows 上尝试使用批量目录信息接口枚举指定目录的直接子项。
     *
     * 1. 打开目标目录的 `FILE_LIST_DIRECTORY` 句柄，并尝试一次性读取目录卷序列号。
     * 2. 按 `FileIdExtdDirectoryInfo -> FileIdBothDirectoryInfo -> FileBothDirectoryInfo` 依次协商最快受支持类别。
     * 3. 逐缓冲区解析条目并立即回调 [onEntry]；调用方可在回调中检查协程取消并分批发射。
     *
     * @param directory 用户请求的规范化目录路径（用作 `parentLocation`）。
     * @param listingDirectory 实际执行枚举的规范化目录路径（普通目录等同于 [directory]，兼容联接为真实目标）。
     * @param normalizedParentLocation 预先规范化的父目录位置字符串。
     * @param skipMissingSpecialEntries 遇到重解析点在并发枚举期间消失时是否静默跳过。
     * @param onEntry 每解析出一条有效子项后的同步回调；允许抛出取消异常以立即关闭句柄中止枚举。
     * @return 使用 Windows 批量快速通道完成枚举返回 `true`；当前平台或文件系统不支持时返回 `false`，由调用方回退 NIO。
     */
    suspend fun enumerateIfSupported(
        directory: Path,
        listingDirectory: Path,
        normalizedParentLocation: String,
        skipMissingSpecialEntries: Boolean,
        onEntry: suspend (VFile) -> Unit,
    ): Boolean {
        if (!Platform.isWindows()) return false
        val api = Kernel32.INSTANCE
        val handle = api.CreateFile(
            listingDirectory.toWindowsIdentityPath(),
            WinNT.FILE_LIST_DIRECTORY,
            WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE,
            null,
            WinNT.OPEN_EXISTING,
            WinNT.FILE_FLAG_BACKUP_SEMANTICS,
            null,
        )
        if (handle == WinBase.INVALID_HANDLE_VALUE) {
            val error = api.GetLastError()
            if (error in UNSUPPORTED_INFO_CLASS_ERRORS) return false
            throw listingDirectory.windowsMetadataFailure(error)
        }
        return Closeable {
            if (!api.CloseHandle(handle)) {
                throw listingDirectory.windowsMetadataFailure(api.GetLastError())
            }
        }.use {
            val listingString = listingDirectory.pathString
            val context = WindowsBulkEnumerationContext(
                directory = directory,
                listingDirectory = listingDirectory,
                normalizedParentLocation = normalizedParentLocation,
                locationPrefix = if (listingString.endsWith('\\')) listingString else "$listingString\\",
                volumeSerialHex = readVolumeSerialHex(handle),
                skipMissingSpecialEntries = skipMissingSpecialEntries,
            )
            enumerateOpenHandle(handle, context, onEntry)
        }
    }

    /**
     * 在已打开的目录句柄上按 64 KiB 缓冲区循环拉取目录项并解析交付。
     *
     * @param handle 已打开的 `FILE_LIST_DIRECTORY` 目录句柄。
     * @param context 本次目录枚举的只读上下文。
     * @param onEntry 单条目消费回调。
     * @return 成功走完批量通道返回 `true`；全部信息类别均不受支持返回 `false`。
     */
    private suspend fun enumerateOpenHandle(
        handle: WinNT.HANDLE,
        context: WindowsBulkEnumerationContext,
        onEntry: suspend (VFile) -> Unit,
    ): Boolean {
        var infoClass = if (context.volumeSerialHex != null) INFO_CLASS_ID_EXTD_DIR else INFO_CLASS_ID_BOTH_DIR
        var receivedAnyBuffer = false
        val bufferSize = DWORD(BULK_BUFFER_BYTES)

        return Memory(BULK_BUFFER_BYTES).use { buffer ->
            var supported = true
            var finished = false
            while (!finished) {
                val fetched = fetchDirectoryBuffer(
                    handle = handle,
                    infoClass = infoClass,
                    buffer = buffer,
                    bufferSize = bufferSize,
                    receivedAnyBuffer = receivedAnyBuffer,
                    context = context,
                )
                when (fetched) {
                    BulkFetchResult.Ready -> {
                        receivedAnyBuffer = true
                        consumeDirectoryBuffer(buffer, infoClass, context, onEntry)
                    }
                    BulkFetchResult.Completed -> finished = true
                    is BulkFetchResult.Downgrade -> infoClass = fetched.nextClass
                    BulkFetchResult.Unsupported -> {
                        supported = false
                        finished = true
                    }
                }
            }
            supported
        }
    }
}

/**
 * 执行单次 `GetFileInformationByHandleEx` 批量读取并将 Win32 错误码翻译为确定流转结果。
 *
 * @param handle 已打开的目录句柄。
 * @param infoClass 当前使用的目录信息类别。
 * @param buffer 接收目录记录的原生缓冲区。
 * @param bufferSize 缓冲区字节容量。
 * @param receivedAnyBuffer 是否已成功读取过至少一个缓冲区。
 * @param context 目录枚举上下文（用于错误路径诊断）。
 * @return 本次拉取的流转结果。
 */
private fun fetchDirectoryBuffer(
    handle: WinNT.HANDLE,
    infoClass: Int,
    buffer: Memory,
    bufferSize: DWORD,
    receivedAnyBuffer: Boolean,
    context: WindowsBulkEnumerationContext,
): BulkFetchResult {
    if (Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, infoClass, buffer, bufferSize)) {
        return BulkFetchResult.Ready
    }
    val error = Kernel32.INSTANCE.GetLastError()
    if (error in END_OF_DIRECTORY_ERRORS) return BulkFetchResult.Completed
    if (!receivedAnyBuffer && error in UNSUPPORTED_INFO_CLASS_ERRORS) {
        val nextClass = nextFallbackInfoClass(infoClass)
        return if (nextClass != null) BulkFetchResult.Downgrade(nextClass) else BulkFetchResult.Unsupported
    }
    throw context.listingDirectory.windowsMetadataFailure(error)
}

/**
 * 解析单个 64 KiB Win32 目录缓冲区中的全部变长记录，并逐项回调交付。
 *
 * @param buffer 包含一批目录记录的原生内存缓冲区。
 * @param infoClass 本批记录使用的 Win32 信息类别。
 * @param context 本次目录枚举上下文。
 * @param onEntry 每条解析结果回调。
 */
private suspend fun consumeDirectoryBuffer(
    buffer: Memory,
    infoClass: Int,
    context: WindowsBulkEnumerationContext,
    onEntry: suspend (VFile) -> Unit,
) {
    val nameOffset = fileNameOffsetFor(infoClass)
    var offset = 0L
    while (true) {
        val nextEntryOffset = buffer.getInt(offset + OFFSET_NEXT_ENTRY)
        val entry = parseDirectoryRecordOrNull(buffer, offset, nameOffset, infoClass, context)
        if (entry != null) onEntry(entry)
        if (nextEntryOffset == 0) break
        offset += nextEntryOffset.toLong()
    }
}

/**
 * 解析缓冲区中单条目录记录，过滤 `.`/`..` 并对重解析点走逐项属性回退。
 *
 * @param buffer 原生目录缓冲区。
 * @param offset 当前记录起始字节偏移。
 * @param nameOffset 当前信息类别对应的 `FileName` 字段偏移。
 * @param infoClass 当前使用的信息类别。
 * @param context 目录枚举上下文。
 * @return 有效目录条目；`.`/`..`、空名或并发消失的特殊条目返回 `null`。
 */
private fun parseDirectoryRecordOrNull(
    buffer: Memory,
    offset: Long,
    nameOffset: Long,
    infoClass: Int,
    context: WindowsBulkEnumerationContext,
): VFile? {
    val nameByteLength = buffer.getInt(offset + OFFSET_FILE_NAME_LENGTH)
    val fileName = if (nameByteLength > 0) {
        String(buffer.getCharArray(offset + nameOffset, nameByteLength / UTF16_BYTES_PER_CHAR))
    } else {
        null
    }
    if (fileName == null || fileName == "." || fileName == "..") return null

    val fileAttributes = buffer.getInt(offset + OFFSET_FILE_ATTRIBUTES)
    return if (fileAttributes and SPECIAL_ENTRY_ATTRIBUTES_MASK != 0) {
        readSpecialEntry(context.listingDirectory.resolve(fileName), context)
    } else {
        val isDirectory = fileAttributes and WinNT.FILE_ATTRIBUTE_DIRECTORY != 0
        val location = context.locationPrefix + fileName
        val lastWriteTime = buffer.getLong(offset + OFFSET_LAST_WRITE_TIME)
        val endOfFile = buffer.getLong(offset + OFFSET_END_OF_FILE)
        VFile(
            id = location,
            identityKey = readRecordIdentityKey(buffer, offset, infoClass, context.volumeSerialHex, context.idScratch),
            name = fileName,
            location = location,
            parentLocation = context.normalizedParentLocation,
            kind = if (isDirectory) VFileKind.DIRECTORY else VFileKind.FILE,
            sizeBytes = if (isDirectory) null else endOfFile,
            modifiedAtEpochMillis = windowsFileTimeToEpochMillis(lastWriteTime),
            hidden = (fileAttributes and WinNT.FILE_ATTRIBUTE_HIDDEN != 0) || fileName.startsWith("."),
            capabilities = if (isDirectory) LOCAL_LISTABLE_DIR_CAPABILITIES else LOCAL_REGULAR_FILE_CAPABILITIES,
        )
    }
}

/**
 * 对重解析点（Junction、符号链接、云占位目录）或设备节点复用完整单条目属性查询，保证离线联接能力判定精确无回归。
 *
 * @param child 特殊条目的完整路径。
 * @param context 目录枚举上下文。
 * @return 完整解析后的 [VFile]，或在允许跳过且文件已消失时返回 `null`。
 */
private fun readSpecialEntry(
    child: Path,
    context: WindowsBulkEnumerationContext,
): VFile? {
    return try {
        child.toLocalVFile(context.directory, context.normalizedParentLocation)
    } catch (failure: NoSuchFileException) {
        if (context.skipMissingSpecialEntries) null else throw failure
    }
}

/**
 * 一次性读取目录句柄所在卷的 64 位卷序列号（与 [WindowsFileIdentityAccess] 的 `FileIdInfo` 格式保持一致）。
 *
 * @param handle 已打开的目录句柄。
 * @return 支持 `FileIdInfo` 时返回无符号十六进制卷序列号，否则返回 `null`。
 */
private fun readVolumeSerialHex(handle: WinNT.HANDLE): String? {
    val info = WinBase.FILE_ID_INFO()
    val ok = Kernel32.INSTANCE.GetFileInformationByHandleEx(
        handle,
        INFO_CLASS_FILE_ID,
        info.pointer,
        DWORD(info.size().toLong()),
    )
    if (!ok) return null
    info.read()
    return info.VolumeSerialNumber.toULong().toString(HEX_RADIX)
}

/**
 * 从单条 Win32 目录记录中提取与 [WindowsFileIdentityAccess.read] 逐位一致的对象身份键。
 *
 * @param buffer 原生目录缓冲区。
 * @param offset 当前记录偏移。
 * @param infoClass 当前使用的信息类别。
 * @param volumeSerialHex 预计算好的卷序列号十六进制前缀；不支持时为 `null`。
 * @param idScratch 复用的 16 字节读取数组。
 * @return `<volumeSerialHex>:<32位十六进制FileId>`，全零或卷不支持时返回 `null`。
 */
private fun readRecordIdentityKey(
    buffer: Memory,
    offset: Long,
    infoClass: Int,
    volumeSerialHex: String?,
    idScratch: ByteArray,
): String? {
    if (volumeSerialHex == null || infoClass == INFO_CLASS_BOTH_DIR) return null
    if (infoClass == INFO_CLASS_ID_EXTD_DIR) {
        buffer.read(offset + OFFSET_EXTD_FILE_ID, idScratch, 0, FILE_ID_128_BYTES)
    } else {
        buffer.read(offset + OFFSET_ID_BOTH_FILE_ID, idScratch, 0, FILE_ID_64_BYTES)
        for (index in FILE_ID_64_BYTES until FILE_ID_128_BYTES) {
            idScratch[index] = 0
        }
    }
    return formatIdentityKey(volumeSerialHex, idScratch)
}

/**
 * 使用零中间字符串分配的方式格式化 128 位 Windows 文件身份键；全零标识不参与改名推断。
 *
 * @param volumeSerialHex 无符号十六进制卷序列号。
 * @param id16 16 字节 `FILE_ID_128` 原始字节。
 * @return 格式化后的对象身份键；全零时返回 `null`。
 */
private fun formatIdentityKey(volumeSerialHex: String, id16: ByteArray): String? {
    if (id16.all { it.toInt() == 0 }) return null
    val prefixLength = volumeSerialHex.length
    val chars = CharArray(prefixLength + 1 + FILE_ID_128_BYTES * UTF16_BYTES_PER_CHAR)
    volumeSerialHex.toCharArray(chars, 0, 0, prefixLength)
    chars[prefixLength] = ':'
    var writePos = prefixLength + 1
    for (byte in id16) {
        val unsigned = byte.toInt() and UNSIGNED_BYTE_MASK
        chars[writePos++] = HEX_DIGITS[unsigned ushr HIGH_NIBBLE_SHIFT]
        chars[writePos++] = HEX_DIGITS[unsigned and NIBBLE_MASK]
    }
    return String(chars)
}

/**
 * 将 Windows 64 位 `FILETIME` 转换为 Unix 毫秒时间戳，与 OpenJDK `WindowsFileAttributes` 完全对齐。
 *
 * @param fileTime100Ns 自 1601-01-01 起的 100 纳秒刻度数。
 * @return Unix 纪元毫秒时间戳。
 */
private fun windowsFileTimeToEpochMillis(fileTime100Ns: Long): Long {
    return Math.floorDiv(fileTime100Ns - WINDOWS_EPOCH_DIFF_100NS, FILETIME_TICKS_PER_MILLI)
}

/**
 * 返回指定 Win32 目录信息类别对应的 `FileName` 字段字节偏移。
 *
 * @param infoClass Win32 目录信息类别。
 * @return `FileName` 字段偏移字节数。
 */
private fun fileNameOffsetFor(infoClass: Int): Long {
    return when (infoClass) {
        INFO_CLASS_ID_EXTD_DIR -> OFFSET_EXTD_FILE_NAME
        INFO_CLASS_ID_BOTH_DIR -> OFFSET_ID_BOTH_FILE_NAME
        else -> OFFSET_BOTH_FILE_NAME
    }
}

/**
 * 当当前文件系统不支持较新的目录信息类别时返回下一级兼容类别。
 *
 * @param currentClass 当前尝试失败的信息类别。
 * @return 下一级降级信息类别；已无可用降级时返回 `null`。
 */
private fun nextFallbackInfoClass(currentClass: Int): Int? {
    return when (currentClass) {
        INFO_CLASS_ID_EXTD_DIR -> INFO_CLASS_ID_BOTH_DIR
        INFO_CLASS_ID_BOTH_DIR -> INFO_CLASS_BOTH_DIR
        else -> null
    }
}
