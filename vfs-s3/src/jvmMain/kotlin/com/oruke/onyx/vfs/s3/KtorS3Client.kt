package com.oruke.onyx.vfs.s3

import com.oruke.onyx.core.model.S3ConnectionConfig
import com.oruke.onyx.core.model.VFile
import com.oruke.onyx.vfs.api.TransferConflictStrategy
import com.oruke.onyx.vfs.api.VfsAuthContext
import com.oruke.onyx.vfs.api.VfsContentSource
import com.oruke.onyx.vfs.api.VfsProtocol
import com.oruke.onyx.vfs.api.VfsProviderCapability
import com.oruke.onyx.vfs.api.VfsProviderError
import com.oruke.onyx.vfs.api.VfsProviderException
import com.oruke.onyx.vfs.api.VfsRandomAccessHandle
import com.oruke.onyx.vfs.api.VfsRandomAccessMode
import com.oruke.onyx.vfs.api.withVfsCopySuffix
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * 基于 Ktor CIO 的 S3 客户端实现。
 *
 * @param httpClient 外部注入的 HTTP 客户端；为空时按需惰性创建带超时配置的 CIO 客户端。
 * @property signer AWS Signature V4 请求签名器。
 * @property parser S3 列表响应解析器。
 */
class KtorS3Client(
    httpClient: HttpClient? = null,
    private val signer: S3RequestSigner = S3RequestSigner(),
    private val parser: S3ListBucketResultParser = S3ListBucketResultParser(),
) : S3Client {
    /** 外部注入的客户端；为空时由本实例自行按需创建并在 close 时关闭。 */
    private val injectedHttpClient: HttpClient? = httpClient
    /** 仅当由本客户端自行惰性创建底层 CIO 客户端时才在 close 时释放。 */
    private val ownedHttpClient = lazy {
        HttpClient(CIO) {
            install(HttpTimeout) {
                connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                socketTimeoutMillis = DEFAULT_SOCKET_TIMEOUT_MS
            }
        }
    }

    /** 负责发起 S3 HTTP 请求的客户端，首次访问远程资源时才初始化。 */
    private val httpClient: HttpClient
        get() = injectedHttpClient ?: ownedHttpClient.value

    override fun close() {
        if (injectedHttpClient == null && ownedHttpClient.isInitialized()) {
            ownedHttpClient.value.close()
        }
    }

    override suspend fun testConnection(
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): Unit = withContext(Dispatchers.IO) {
        runS3Request(location.directoryLocation) {
            val request = signer.signListObjectsV2(
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
                continuationToken = null,
                maxKeys = 0,
            )
            val response = httpClient.get(request.url) {
                applyRequestTimeout(TEST_CONNECTION_TIMEOUT_MS)
                request.headers.forEach { (name, value) -> header(name, value) }
            }
            response.requireSuccess(location.directoryLocation)
        }
    }

    override suspend fun list(
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): List<VFile> = withContext(Dispatchers.IO) {
        runS3Request(location.directoryLocation) {
            val entries = mutableListOf<VFile>()
            var continuationToken: String? = null
            do {
                val request = signer.signListObjectsV2(
                    location = location,
                    authContext = authContext,
                    connectionConfig = connectionConfig,
                    continuationToken = continuationToken,
                )
                val response = httpClient.get(request.url) {
                    applyRequestTimeout(METADATA_REQUEST_TIMEOUT_MS)
                    request.headers.forEach { (name, value) -> header(name, value) }
                }
                val body = response.requireSuccess(location.directoryLocation)
                val page = parser.parse(body, location)
                entries += page.entries
                continuationToken = page.nextContinuationToken
            } while (continuationToken != null)
            entries
        }
    }

    /**
     * 使用 S3 ListObjectsV2 原生分页列出单页目录条目。
     *
     * @param location 当前目录位置。
     * @param pageSize 单页最大条目数。
     * @param pageToken S3 continuation token；第一页为 null。
     * @param authContext AWS 凭据。
     * @param connectionConfig Endpoint 与寻址配置。
     * @return 当前页条目与下一页 token。
     */
    override suspend fun listPage(
        location: S3Location,
        pageSize: Int,
        pageToken: String?,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): S3ListPage = withContext(Dispatchers.IO) {
        runS3Request(location.directoryLocation) {
            val request = signer.signListObjectsV2(
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
                continuationToken = pageToken,
                maxKeys = pageSize,
            )
            val response = httpClient.get(request.url) {
                applyRequestTimeout(METADATA_REQUEST_TIMEOUT_MS)
                request.headers.forEach { (name, value) -> header(name, value) }
            }
            val body = response.requireSuccess(location.directoryLocation)
            parser.parse(body, location)
        }
    }

    override suspend fun readFile(
        entry: VFile,
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): VfsContentSource = withContext(Dispatchers.IO) {
        VfsContentSource(
            name = entry.name,
            sizeBytes = entry.sizeBytes,
            chunks = flow {
                runS3Request(entry.location) {
                    val request = signer.signGetObject(
                        location = location,
                        authContext = authContext,
                        connectionConfig = connectionConfig,
                    )
                    // 使用 prepareGet + execute 维持真实分块流式传输，避免无回调 get() 先把整个对象全量缓冲进 JVM 堆导致 OOM。
                    httpClient.prepareGet(request.url) {
                        request.headers.forEach { (name, value) -> header(name, value) }
                    }.execute { response ->
                        response.requireObjectSuccess(entry.location)
                        val channel = response.bodyAsChannel()
                        val buffer = ByteArray(CONTENT_BUFFER_SIZE)
                        while (true) {
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read > 0) {
                                emit(buffer.copyOf(read))
                            }
                        }
                    }
                }
            }.flowOn(Dispatchers.IO),
        )
    }

    /**
     * 使用签名 Range 请求打开 S3 对象的只读随机访问句柄。
     *
     * @param location 已解析的 S3 对象位置。
     * @param mode 打开模式，仅支持只读。
     * @param authContext AWS 访问凭据。
     * @param connectionConfig S3 Endpoint 与兼容配置。
     * @return S3 随机访问句柄。
     */
    override suspend fun openRandomAccess(
        location: S3Location,
        mode: VfsRandomAccessMode,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): VfsRandomAccessHandle {
        val objectLocation = location.toLocation(location.objectKey, directory = false)
        if (mode != VfsRandomAccessMode.READ) {
            throw VfsProviderException(
                VfsProviderError.UnsupportedOperation(
                    protocol = VfsProtocol.S3,
                    location = objectLocation,
                    capability = VfsProviderCapability.WRITE_RANDOM_ACCESS,
                )
            )
        }
        return runS3Request(objectLocation) {
            KtorS3RandomAccessHandle.open(
                httpClient = httpClient,
                signer = signer,
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
            )
        }
    }

    override suspend fun writeFile(
        parentLocation: S3Location,
        name: String,
        chunks: Flow<ByteArray>,
        conflictStrategy: TransferConflictStrategy,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): VFile? = withContext(Dispatchers.IO) {
        val targetName = validateTargetName(name)
        val targetLocation = resolveWriteTargetLocation(
            parentLocation = parentLocation,
            name = targetName,
            conflictStrategy = conflictStrategy,
            authContext = authContext,
            connectionConfig = connectionConfig,
        ) ?: return@withContext null
        val objectLocation = targetLocation.toLocation(targetLocation.objectKey, directory = false)
        val writtenBytes = AtomicLong(0)
        runS3Request(objectLocation) {
            val request = signer.signPutObject(
                location = targetLocation,
                authContext = authContext,
                connectionConfig = connectionConfig,
            )
            val response = httpClient.request(request.url) {
                method = HttpMethod.Put
                request.headers.forEach { (headerName, value) -> header(headerName, value) }
                setBody(
                    object : OutgoingContent.WriteChannelContent() {
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            chunks.collect { chunk ->
                                writtenBytes.addAndGet(chunk.size.toLong())
                                channel.writeFully(chunk)
                            }
                        }
                    }
                )
            }
            response.requireMutationSuccess(objectLocation)
            targetLocation.toObjectVFile(
                name = targetLocation.objectKey.substringAfterLast('/'),
                parentLocation = parentLocation.directoryLocation,
                sizeBytes = writtenBytes.get(),
            )
        }
    }

    override suspend fun deleteObject(
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): Unit = withContext(Dispatchers.IO) {
        val objectLocation = location.toLocation(location.objectKey, directory = false)
        runS3Request(objectLocation) {
            val request = signer.signDeleteObject(
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
            )
            val response = httpClient.request(request.url) {
                method = HttpMethod.Delete
                applyRequestTimeout(METADATA_REQUEST_TIMEOUT_MS)
                request.headers.forEach { (headerName, value) -> header(headerName, value) }
            }
            response.requireDeleteSuccess(objectLocation)
        }
    }

    override suspend fun createDirectory(
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): Unit = withContext(Dispatchers.IO) {
        runS3Request(location.directoryLocation) {
            val request = signer.signPutObject(
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
            )
            val response = httpClient.request(request.url) {
                method = HttpMethod.Put
                applyRequestTimeout(METADATA_REQUEST_TIMEOUT_MS)
                request.headers.forEach { (headerName, value) -> header(headerName, value) }
                setBody(ByteArray(0))
            }
            response.requireMutationSuccess(location.directoryLocation)
        }
    }

    /**
     * 根据冲突策略解析 S3 写入目标对象。
     *
     * @param parentLocation 目标父目录位置。
     * @param name 目标文件名。
     * @param conflictStrategy 冲突处理策略。
     * @param authContext AWS 凭据。
     * @param connectionConfig Endpoint 与寻址配置。
     * @return 实际写入的目标对象位置；跳过时返回 `null`。
     */
    private suspend fun resolveWriteTargetLocation(
        parentLocation: S3Location,
        name: String,
        conflictStrategy: TransferConflictStrategy,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): S3Location? {
        val targetLocation = parentLocation.childObject(name)
        return when (conflictStrategy) {
            TransferConflictStrategy.OVERWRITE -> targetLocation
            TransferConflictStrategy.SKIP -> {
                if (objectExists(targetLocation, authContext, connectionConfig)) null else targetLocation
            }

            TransferConflictStrategy.KEEP_BOTH -> {
                var candidateName = name
                repeat(MAX_KEEP_BOTH_ATTEMPTS) { index ->
                    val candidate = parentLocation.childObject(candidateName)
                    if (!objectExists(candidate, authContext, connectionConfig)) {
                        return candidate
                    }
                    candidateName = name.withVfsCopySuffix(index + 1)
                }
                throw VfsProviderException(
                    VfsProviderError.AlreadyExists(
                        protocol = VfsProtocol.S3,
                        location = targetLocation.toLocation(targetLocation.objectKey, directory = false),
                    )
                )
            }
        }
    }

    /**
     * 使用 HEAD 判断 S3 对象是否存在。
     *
     * @param location 需要检查的对象位置。
     * @param authContext AWS 凭据。
     * @param connectionConfig Endpoint 与寻址配置。
     * @return `true` 表示对象已存在，`false` 表示对象不存在。
     */
    override suspend fun objectExists(
        location: S3Location,
        authContext: VfsAuthContext.AwsCredentials,
        connectionConfig: S3ConnectionConfig,
    ): Boolean {
        val objectLocation = location.toLocation(location.objectKey, directory = false)
        return runS3Request(objectLocation) {
            val request = signer.signHeadObject(
                location = location,
                authContext = authContext,
                connectionConfig = connectionConfig,
            )
            val response = httpClient.request(request.url) {
                method = HttpMethod.Head
                applyRequestTimeout(METADATA_REQUEST_TIMEOUT_MS)
                request.headers.forEach { (headerName, value) -> header(headerName, value) }
            }
            when (response.status) {
                HttpStatusCode.OK,
                HttpStatusCode.PartialContent,
                -> true
                HttpStatusCode.NotFound -> false
                else -> {
                    response.requireObjectSuccess(objectLocation)
                    true
                }
            }
        }
    }

    /** 仅当底层 HttpClient 已安装 HttpTimeout 插件时施加单请求超时，兼容测试注入 Mock HttpClient。 */
    private fun HttpRequestBuilder.applyRequestTimeout(timeoutMs: Long) {
        if (httpClient.pluginOrNull(HttpTimeout) != null) {
            timeout {
                requestTimeoutMillis = timeoutMs
            }
        }
    }

    /** 统一映射 S3 网络/超时/DNS/SSL/端点解析异常，保留协程取消与已结构化协议错误。 */
    private inline fun <T> runS3Request(location: String, block: () -> T): T {
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: VfsProviderException) {
            throw failure
        } catch (failure: HttpRequestTimeoutException) {
            throw failure.toS3NetworkException(location)
        } catch (failure: UnresolvedAddressException) {
            throw failure.toS3NetworkException(location)
        } catch (failure: SSLException) {
            throw failure.toS3NetworkException(location)
        } catch (failure: IOException) {
            throw failure.toS3NetworkException(location)
        } catch (failure: IllegalArgumentException) {
            throw failure.toS3NetworkException(location)
        }
    }

    /**
     * 校验 S3 对象写入的文件名。
     *
     * @param name 用户或源文件提供的文件名。
     * @return 去除首尾空白后的合法文件名。
     */
    private fun validateTargetName(name: String): String {
        val targetName = name.trim()
        if (targetName.isBlank() || '/' in targetName || '\\' in targetName) {
            throw VfsProviderException(
                VfsProviderError.UnsupportedOperation(
                    protocol = VfsProtocol.S3,
                    capability = VfsProviderCapability.WRITE_CONTENT,
                )
            )
        }
        return targetName
    }

    private companion object {
        const val CONTENT_BUFFER_SIZE = 64 * 1024
        const val MAX_KEEP_BOTH_ATTEMPTS = 10_000
        const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000L
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000L
        const val TEST_CONNECTION_TIMEOUT_MS = 15_000L
        const val METADATA_REQUEST_TIMEOUT_MS = 30_000L
    }
}
