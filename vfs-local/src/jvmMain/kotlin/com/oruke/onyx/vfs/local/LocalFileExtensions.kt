package com.oruke.onyx.vfs.local

import com.oruke.onyx.core.model.LocalizedException
import com.oruke.onyx.core.model.OnyxError
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.core.model.VFileCapability
import com.oruke.onyx.core.model.VFileKind
import com.oruke.onyx.vfs.api.VfsProviderError
import com.oruke.onyx.vfs.api.VfsProviderException
import com.oruke.onyx.vfs.api.VfsProtocol
import com.sun.jna.Platform
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributes
import kotlin.io.path.name
import kotlin.io.path.pathString

/** 本地可列举目录共享的不可变能力集合，避免万级条目重复分配集合实例。 */
internal val LOCAL_LISTABLE_DIR_CAPABILITIES: Set<VFileCapability> = setOf(
    VFileCapability.READ_METADATA,
    VFileCapability.RENAME,
    VFileCapability.DELETE,
    VFileCapability.LIST_CHILDREN,
)

/** 本地普通文件共享的不可变能力集合，避免万级条目重复分配集合实例。 */
internal val LOCAL_REGULAR_FILE_CAPABILITIES: Set<VFileCapability> = setOf(
    VFileCapability.READ_METADATA,
    VFileCapability.RENAME,
    VFileCapability.DELETE,
    VFileCapability.READ_CONTENT,
    VFileCapability.WRITE_CONTENT,
)

/** 本地不可列举目录或特殊条目共享的不可变能力集合。 */
internal val LOCAL_BASE_ENTRY_CAPABILITIES: Set<VFileCapability> = setOf(
    VFileCapability.READ_METADATA,
    VFileCapability.RENAME,
    VFileCapability.DELETE,
)

/**
 * 使用入口自身的元数据构造统一文件对象，挂载目标失效不影响父目录列项。
 *
 * @param parent 父目录路径。
 * @param normalizedParentLocation 可选预先规范化的父目录字符串，批量列举目录时传入以复用同一字符串对象。
 * @return 对应的 VFS 文件对象。
 */
internal fun Path.toLocalVFile(
    parent: Path,
    normalizedParentLocation: String = parent.toAbsolutePath().normalize().pathString,
): VFile {
    // Junction 的目标可能离线，不能用跟随目标的 size、时间或存在性判断替代入口属性。
    val attributes = readEntryAttributesNoFollow()
    val directory = attributes.isDirectory || (attributes.isSymbolicLink && Files.isDirectory(this))
    val isListableDirectory = directory && LocalDirectoryAccess.isListable(this)
    val normalizedPath = toAbsolutePath().normalize()
    val normalizedLocation = normalizedPath.pathString
    val fileName = name.ifBlank { normalizedLocation }
    val capabilities = when {
        isListableDirectory -> LOCAL_LISTABLE_DIR_CAPABILITIES
        attributes.isRegularFile || (attributes.isSymbolicLink && Files.isRegularFile(this)) ->
            LOCAL_REGULAR_FILE_CAPABILITIES
        else -> LOCAL_BASE_ENTRY_CAPABILITIES
    }
    val hiddenByAttribute = if (attributes is DosFileAttributes) {
        // 与 OpenJDK WindowsFileSystemProvider.isHidden 语义对齐：卷根路径（nameCount == 0）不视为隐藏项。
        normalizedPath.nameCount > 0 && attributes.isHidden
    } else {
        runCatching { Files.isHidden(this) }.getOrDefault(false)
    }
    return VFile(
        id = normalizedLocation,
        // 使用文件系统对象身份追踪路径变化；硬链接歧义由共享目录层排除。
        identityKey = normalizedPath.readLocalIdentityKey(attributes),
        name = fileName,
        location = normalizedLocation,
        parentLocation = normalizedParentLocation,
        kind = if (directory) VFileKind.DIRECTORY else VFileKind.FILE,
        sizeBytes = if (directory || attributes.isSymbolicLink || attributes.isOther) null else attributes.size(),
        modifiedAtEpochMillis = attributes.lastModifiedTime().toMillis(),
        hidden = hiddenByAttribute || fileName.startsWith("."),
        capabilities = capabilities,
    )
}

/**
 * 一次系统调用读取入口自身属性；Windows 优先读取 [DosFileAttributes] 以合并隐藏属性判断，减少万级目录列举时的 Win32 往返。
 *
 * @return 不跟随符号链接目标的入口属性。
 */
private fun Path.readEntryAttributesNoFollow(): BasicFileAttributes {
    if (Platform.isWindows()) {
        val dosAttributes = try {
            Files.readAttributes(this, DosFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: UnsupportedOperationException) {
            // 非 DOS/NTFS 文件系统视图回退到基础属性读取。
            null
        }
        if (dosAttributes != null) return dosAttributes
    }
    return Files.readAttributes(this, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
}

/**
 * 将本地文件操作失败统一映射为 Onyx 错误异常。
 *
 * @return 保留成功值或替换失败类型后的结果。
 */
internal fun <T> Result<T>.mapLocalError(): Result<T> {
    return exceptionOrNull()?.let { failure ->
        if (failure is CancellationException) throw failure
        Result.failure(failure.toLocalFailure())
    } ?: this
}

/**
 * 将可识别的本地文件异常转换为结构化 VFS 异常。
 *
 * @return 可本地化业务异常、结构化 VFS 异常或兼容现有调用方的通用本地异常。
 */
internal fun Throwable.toLocalFailure(): Throwable {
    val errorMessage = message ?: localizedMessage
    return when (this) {
        // 业务校验已经携带消息键，重新封装为普通 I/O 异常会丢失本地化信息。
        is LocalizedException -> this
        is AccessDeniedException -> VfsProviderException(
            VfsProviderError.PermissionDenied(
                protocol = VfsProtocol.LOCAL,
                location = file ?: errorMessage,
                reason = reason,
            )
        )

        is NoSuchFileException -> VfsProviderException(
            VfsProviderError.NotFound(
                protocol = VfsProtocol.LOCAL,
                location = file ?: errorMessage,
            )
        )

        is FileAlreadyExistsException -> VfsProviderException(
            VfsProviderError.AlreadyExists(
                protocol = VfsProtocol.LOCAL,
                location = file ?: errorMessage,
            )
        )

        else -> toLocalOnyxError().toException()
    }
}

/**
 * 将 JVM 文件异常映射为统一 Onyx 错误。
 *
 * @return 统一错误模型。
 */
private fun Throwable.toLocalOnyxError(): OnyxError {
    val errorMessage = message ?: localizedMessage
    return when (this) {
        is AccessDeniedException -> OnyxError.AccessDenied(errorMessage ?: "Access denied")
        is NoSuchFileException -> OnyxError.InvalidLocation(errorMessage ?: "Invalid location")
        is IllegalArgumentException -> OnyxError.InvalidLocation(errorMessage ?: "Invalid location")
        is IOException -> OnyxError.IoFailure(errorMessage ?: "I/O failure")
        else -> OnyxError.IoFailure(errorMessage ?: "Unexpected I/O failure")
    }
}

/**
 * 将统一错误转换为当前文件仓库契约使用的异常。
 *
 * @return 携带用户可读信息的异常。
 */
private fun OnyxError.toException(): IllegalStateException {
    return IllegalStateException(message)
}
