// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.model.download

import dev.duoime.core.model.catalog.ModelArtifactSpec
import dev.duoime.core.model.catalog.ModelCatalogEntry
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Progress snapshot emitted during resumable multi-artifact model downloads.
 */
public data class ModelDownloadProgress(
    public val fileIndex: Int,
    public val totalFiles: Int,
    public val bytesDownloaded: Long,
    public val totalBytes: Long
) {
    public val fraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Failure categories emitted by [ResumableModelDownloader].
 */
public enum class ModelDownloadFailureReason {
    CONSENT_REQUIRED,
    UNSAFE_URL,
    NETWORK_ERROR,
    HTTP_ERROR,
    TIMEOUT,
    SIZE_LIMIT_EXCEEDED,
    SHA256_MISMATCH,
    IO_ERROR
}

/**
 * Outcome of downloading and SHA-256 verifying all artifacts in a [ModelCatalogEntry].
 */
public sealed interface ModelDownloadResult {
    public data class Success(public val files: Map<String, File>) : ModelDownloadResult

    public data class Failure(
        public val reason: ModelDownloadFailureReason,
        public val detail: String
    ) : ModelDownloadResult

    public data object Cancelled : ModelDownloadResult
}

/**
 * Shared pure-JVM HTTPS-only resumable model downloader supporting HTTP `Range` + `If-Range`
 * (`ETag` / `Last-Modified`), streaming SHA-256 verification, hard per-artifact byte caps, redirect
 * policy enforcement, and cooperative cancellation.
 */
public object ResumableModelDownloader {
    private const val CONNECT_TIMEOUT_MS: Int = 15_000
    private const val READ_TIMEOUT_MS: Int = 30_000
    private const val LOOPBACK_READ_SLICE_MS: Int = 300
    private const val NANOS_PER_MS: Long = 1_000_000L
    private const val MAX_REDIRECTS: Int = 5
    private const val BUFFER_BYTES: Int = 32 * 1024
    private const val PROGRESS_EMIT_INTERVAL_BYTES: Long = 128L * 1024L
    private const val HTTP_OK: Int = 200
    private const val HTTP_PARTIAL_CONTENT: Int = 206
    private const val HTTP_RANGE_NOT_SATISFIABLE: Int = 416
    private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    @Suppress("LongParameterList")
    public suspend fun downloadCatalogEntry(
        entry: ModelCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        preservePartialOnInterrupt: Boolean = true,
        onProgress: (ModelDownloadProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): ModelDownloadResult = downloadCatalogEntryInternal(
        entry = entry,
        destDir = destDir,
        licenseConsentAccepted = licenseConsentAccepted,
        preservePartialOnInterrupt = preservePartialOnInterrupt,
        onProgress = onProgress,
        ioDispatcher = ioDispatcher,
        allowLocalHttpForTesting = false
    )

    /**
     * Test-only loopback (`localhost` / `127.0.0.1` / `::1`) variant for sibling DuoIME module tests
     * running against an in-process `HttpServer`. Non-loopback cleartext HTTP remains blocked.
     */
    @Suppress("LongParameterList")
    public suspend fun downloadCatalogEntryForLoopbackTest(
        entry: ModelCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        preservePartialOnInterrupt: Boolean = true,
        onProgress: (ModelDownloadProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): ModelDownloadResult = downloadCatalogEntryInternal(
        entry = entry,
        destDir = destDir,
        licenseConsentAccepted = licenseConsentAccepted,
        preservePartialOnInterrupt = preservePartialOnInterrupt,
        onProgress = onProgress,
        ioDispatcher = ioDispatcher,
        allowLocalHttpForTesting = true
    )

    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    internal suspend fun downloadCatalogEntryInternal(
        entry: ModelCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        preservePartialOnInterrupt: Boolean = true,
        onProgress: (ModelDownloadProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        allowLocalHttpForTesting: Boolean = false
    ): ModelDownloadResult = withContext(ioDispatcher) {
        if (entry.requiresUpfrontConsent && !licenseConsentAccepted) {
            return@withContext ModelDownloadResult.Failure(
                ModelDownloadFailureReason.CONSENT_REQUIRED,
                "License consent is required before downloading ${entry.displayName}"
            )
        }
        var succeeded = false
        try {
            val result = runWithCancelWatchdog(entry, destDir, onProgress, allowLocalHttpForTesting)
            succeeded = result is ModelDownloadResult.Success
            result
        } catch (_: CancellationException) {
            ModelDownloadResult.Cancelled
        } catch (_: SocketTimeoutException) {
            mapOrCancelled(ModelDownloadFailureReason.TIMEOUT, "Download timed out")
        } catch (err: IOException) {
            mapOrCancelled(ModelDownloadFailureReason.NETWORK_ERROR, err.message ?: err::class.simpleName.orEmpty())
        } catch (err: Exception) {
            mapOrCancelled(ModelDownloadFailureReason.IO_ERROR, err.message ?: err::class.simpleName.orEmpty())
        } finally {
            if (!succeeded && !preservePartialOnInterrupt) {
                withContext(NonCancellable + ioDispatcher) {
                    if (destDir.exists()) destDir.deleteRecursively()
                }
            }
        }
    }

    private suspend fun mapOrCancelled(reason: ModelDownloadFailureReason, detail: String): ModelDownloadResult =
        if (!currentCoroutineContext().job.isActive) {
            ModelDownloadResult.Cancelled
        } else {
            ModelDownloadResult.Failure(reason, detail)
        }

    private suspend fun runWithCancelWatchdog(
        entry: ModelCatalogEntry,
        destDir: File,
        onProgress: (ModelDownloadProgress) -> Unit,
        allowLocalHttpForTesting: Boolean
    ): ModelDownloadResult = coroutineScope {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val activeSocket = AtomicReference<Socket?>(null)
        val cancelledFlag = AtomicBoolean(false)
        val completedFlag = AtomicBoolean(false)
        val session = DownloadSession(
            activeConn = activeConn,
            activeSocket = activeSocket,
            cancelledFlag = cancelledFlag,
            allowLocalHttpForTesting = allowLocalHttpForTesting,
            readSliceTimeoutMs = if (allowLocalHttpForTesting) LOOPBACK_READ_SLICE_MS else READ_TIMEOUT_MS
        )
        val cancelWatchdog = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completedFlag.get()) {
                    cancelledFlag.set(true)
                    runCatching { activeSocket.getAndSet(null)?.close() }
                    runCatching { activeConn.get()?.disconnect() }
                }
            }
        }
        try {
            downloadAllArtifacts(entry, destDir, onProgress, session)
        } finally {
            completedFlag.set(true)
            cancelWatchdog.cancel()
            runCatching { activeSocket.getAndSet(null)?.close() }
            runCatching { activeConn.getAndSet(null)?.disconnect() }
        }
    }

    private suspend fun downloadAllArtifacts(
        entry: ModelCatalogEntry,
        destDir: File,
        onProgress: (ModelDownloadProgress) -> Unit,
        session: DownloadSession
    ): ModelDownloadResult {
        if (!destDir.exists() && !destDir.mkdirs()) {
            return ModelDownloadResult.Failure(
                ModelDownloadFailureReason.IO_ERROR,
                "Failed to create download staging directory"
            )
        }
        val artifacts = entry.artifacts
        if (artifacts.isEmpty()) {
            return ModelDownloadResult.Failure(
                ModelDownloadFailureReason.IO_ERROR,
                "Catalog entry ${entry.modelId} has no artifacts"
            )
        }
        val totalExpected = artifacts.sumOf { it.expectedSizeBytes }
        val resolvedFiles = LinkedHashMap<String, File>(artifacts.size)
        var priorBytes = 0L

        for ((index, spec) in artifacts.withIndex()) {
            val targetFile = File(destDir, spec.targetFileName)
            val progressCtx = ArtifactProgressContext(index + 1, artifacts.size, priorBytes, totalExpected, onProgress)
            val err = ensureArtifactDownloaded(spec, targetFile, progressCtx, session)
            if (err != null) return err
            resolvedFiles[spec.targetFileName] = targetFile
            priorBytes += targetFile.length()
        }

        onProgress(ModelDownloadProgress(artifacts.size, artifacts.size, priorBytes, totalExpected))
        return ModelDownloadResult.Success(resolvedFiles)
    }

    private suspend fun ensureArtifactDownloaded(
        spec: ModelArtifactSpec,
        targetFile: File,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): ModelDownloadResult.Failure? {
        if (targetFile.isFile && targetFile.length() <= spec.maxBytes && matchesSha256(targetFile, spec.sha256Hex)) {
            cleanupPartFiles(targetFile)
            progressCtx.emit(targetFile.length())
            return null
        } else if (targetFile.exists()) {
            targetFile.delete()
        }

        val initial = ModelDownloadPolicy.validateUrlInternal(spec.url, session.allowLocalHttpForTesting)
        if (initial !is ModelDownloadUrlValidation.Valid) {
            return ModelDownloadResult.Failure(
                ModelDownloadFailureReason.UNSAFE_URL,
                (initial as ModelDownloadUrlValidation.Invalid).reason
            )
        }
        return downloadArtifactWithResume(initial.uri, spec, targetFile, progressCtx, session)
    }

    private suspend fun downloadArtifactWithResume(
        initialUri: URI,
        spec: ModelArtifactSpec,
        targetFile: File,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): ModelDownloadResult.Failure? {
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        val metaFile = File(targetFile.parentFile, "${targetFile.name}.part.meta")
        if (partFile.isFile && spec.expectedSizeBytes > 0L && partFile.length() >= spec.expectedSizeBytes) {
            if (partFile.length() == spec.expectedSizeBytes && matchesSha256(partFile, spec.sha256Hex)) {
                promotePartFile(partFile, metaFile, targetFile)
                progressCtx.emit(targetFile.length())
                return null
            }
            cleanupPartFiles(targetFile)
        }

        var retriedAfter416 = false
        var currentUri = initialUri
        var hops = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val resumeState = readResumeState(partFile, metaFile, spec.maxBytes)
            val hop = openAndStreamHop(currentUri, spec, partFile, metaFile, resumeState, progressCtx, session)
            when (hop) {
                is DownloadHop.Completed -> {
                    promotePartFile(partFile, metaFile, targetFile)
                    return null
                }
                is DownloadHop.RestartFromZero -> {
                    cleanupPartFiles(targetFile)
                    if (retriedAfter416) {
                        return ModelDownloadResult.Failure(ModelDownloadFailureReason.HTTP_ERROR, "HTTP 416")
                    }
                    retriedAfter416 = true
                    currentUri = initialUri
                    hops = 0
                }
                is DownloadHop.Failed -> return hop.failure
                is DownloadHop.Redirect -> {
                    if (hops >= MAX_REDIRECTS) {
                        return ModelDownloadResult.Failure(
                            ModelDownloadFailureReason.NETWORK_ERROR,
                            "Too many HTTPS redirects"
                        )
                    }
                    val next = ModelDownloadPolicy.resolveRedirectInternal(
                        currentUri,
                        hop.location,
                        session.allowLocalHttpForTesting
                    )
                    if (next !is ModelDownloadUrlValidation.Valid) {
                        return ModelDownloadResult.Failure(
                            ModelDownloadFailureReason.UNSAFE_URL,
                            (next as ModelDownloadUrlValidation.Invalid).reason
                        )
                    }
                    currentUri = next.uri
                    hops++
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun openAndStreamHop(
        uri: URI,
        spec: ModelArtifactSpec,
        partFile: File,
        metaFile: File,
        resumeState: ResumeState,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): DownloadHop {
        val conn = openConnection(uri, resumeState, session)
        session.activeConn.set(conn)
        if (session.cancelledFlag.get()) {
            closeActiveConnection(conn, session)
            throw CancellationException("Model download cancelled before I/O")
        }
        return try {
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            when {
                code in REDIRECT_CODES && !location.isNullOrBlank() -> {
                    closeQuietly(conn)
                    DownloadHop.Redirect(location)
                }
                code == HTTP_RANGE_NOT_SATISFIABLE && resumeState.offset > 0L -> {
                    closeQuietly(conn)
                    DownloadHop.RestartFromZero
                }
                code != HTTP_OK && code != HTTP_PARTIAL_CONTENT -> {
                    runCatching { conn.errorStream?.close() }
                    DownloadHop.Failed(ModelDownloadResult.Failure(ModelDownloadFailureReason.HTTP_ERROR, "HTTP $code"))
                }
                else -> handleSuccessResponse(
                    conn,
                    code,
                    spec,
                    partFile,
                    metaFile,
                    resumeState.offset,
                    progressCtx,
                    session
                )
            }
        } finally {
            closeActiveConnection(conn, session)
        }
    }

    private fun openConnection(uri: URI, resumeState: ResumeState, session: DownloadSession): HttpURLConnection =
        (uri.toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = session.readSliceTimeoutMs
            useCaches = false
            setRequestProperty("User-Agent", "DuoIME-ModelDownloader")
            if (this is HttpsURLConnection) {
                sslSocketFactory = TrackingSSLSocketFactory(
                    delegate = HttpsURLConnection.getDefaultSSLSocketFactory(),
                    activeSocket = session.activeSocket
                )
            }
            if (resumeState.offset > 0L) {
                setRequestProperty("Range", "bytes=${resumeState.offset}-")
                resumeState.ifRangeValidator?.let { setRequestProperty("If-Range", it) }
            }
        }

    private fun closeActiveConnection(conn: HttpURLConnection, session: DownloadSession) {
        runCatching { session.activeSocket.getAndSet(null)?.close() }
        runCatching { conn.disconnect() }
        session.activeConn.compareAndSet(conn, null)
    }

    private fun closeQuietly(conn: HttpURLConnection) {
        runCatching { (conn.errorStream ?: conn.inputStream)?.close() }
    }

    @Suppress("LongParameterList")
    private suspend fun handleSuccessResponse(
        conn: HttpURLConnection,
        code: Int,
        spec: ModelArtifactSpec,
        partFile: File,
        metaFile: File,
        requestedOffset: Long,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): DownloadHop {
        val isPartialAppend = code == HTTP_PARTIAL_CONTENT && requestedOffset > 0L
        validateSuccessHeaders(conn, spec, partFile.parentFile, isPartialAppend, requestedOffset)
            ?.let { return it }

        val contentLen = conn.contentLengthLong
        val startOffset = if (isPartialAppend) requestedOffset else 0L
        saveValidatorMeta(conn, metaFile, isPartialAppend = isPartialAppend)
        val digest = if (!isPartialAppend) MessageDigest.getInstance("SHA-256") else null
        val copyResult =
            readStreamSafely(conn, spec, partFile, isPartialAppend, startOffset, digest, progressCtx, session)
        if (copyResult is CopyResult.Failed) {
            if (copyResult.failure.reason == ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED) {
                cleanupPartFiles(partFile.parentFile, spec.targetFileName)
            }
            return DownloadHop.Failed(copyResult.failure)
        }
        val receivedThisHop = (copyResult as CopyResult.Completed).totalWritten - startOffset
        if (contentLen > 0L && receivedThisHop < contentLen) {
            return DownloadHop.Failed(
                ModelDownloadResult.Failure(
                    ModelDownloadFailureReason.NETWORK_ERROR,
                    "Connection closed early after $receivedThisHop of $contentLen bytes"
                )
            )
        }
        return verifyCompletedSha256(spec, partFile, digest)
    }

    @Suppress("LongParameterList")
    private suspend fun readStreamSafely(
        conn: HttpURLConnection,
        spec: ModelArtifactSpec,
        partFile: File,
        isPartialAppend: Boolean,
        startOffset: Long,
        digest: MessageDigest?,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): CopyResult {
        val input = conn.inputStream
        var completedCleanly = false
        try {
            val result = FileOutputStream(partFile, isPartialAppend).use { output ->
                copyBounded(input, output, spec, startOffset, digest, progressCtx, session)
            }
            completedCleanly = result is CopyResult.Completed
            return result
        } finally {
            if (!completedCleanly) {
                runCatching { session.activeSocket.getAndSet(null)?.close() }
                runCatching { conn.disconnect() }
            }
            runCatching { input.close() }
        }
    }

    private fun validateSuccessHeaders(
        conn: HttpURLConnection,
        spec: ModelArtifactSpec,
        parentDir: File?,
        isPartialAppend: Boolean,
        requestedOffset: Long
    ): DownloadHop.Failed? {
        if (isPartialAppend && !isValidContentRangePrefix(conn.getHeaderField("Content-Range"), requestedOffset)) {
            cleanupPartFiles(parentDir, spec.targetFileName)
            return DownloadHop.Failed(
                ModelDownloadResult.Failure(
                    ModelDownloadFailureReason.HTTP_ERROR,
                    "Invalid Content-Range on 206 response"
                )
            )
        }
        val expectedRemainingLimit = if (isPartialAppend) spec.maxBytes - requestedOffset else spec.maxBytes
        if (conn.contentLengthLong > expectedRemainingLimit) {
            cleanupPartFiles(parentDir, spec.targetFileName)
            return DownloadHop.Failed(
                ModelDownloadResult.Failure(
                    ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
                    "${spec.targetFileName} exceeds ${spec.maxBytes} byte cap"
                )
            )
        }
        return null
    }

    private fun verifyCompletedSha256(spec: ModelArtifactSpec, partFile: File, digest: MessageDigest?): DownloadHop {
        val actualSha = digest?.digest()?.toLowerHex() ?: sha256HexFile(partFile)
        if (!actualSha.equals(spec.sha256Hex.trim(), ignoreCase = true)) {
            cleanupPartFiles(partFile.parentFile, spec.targetFileName)
            return DownloadHop.Failed(
                ModelDownloadResult.Failure(
                    ModelDownloadFailureReason.SHA256_MISMATCH,
                    "SHA-256 mismatch for ${spec.targetFileName}"
                )
            )
        }
        return DownloadHop.Completed
    }

    @Suppress("LongParameterList")
    private suspend fun copyBounded(
        input: java.io.InputStream,
        output: FileOutputStream,
        spec: ModelArtifactSpec,
        startOffset: Long,
        digest: MessageDigest?,
        progressCtx: ArtifactProgressContext,
        session: DownloadSession
    ): CopyResult {
        val buffer = ByteArray(BUFFER_BYTES)
        var written = startOffset
        var lastReported = startOffset
        var lastProgressNs = System.nanoTime()
        progressCtx.emit(written)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = try {
                input.read(buffer)
            } catch (timeout: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                if (session.cancelledFlag.get()) {
                    throw CancellationException("Model download cancelled")
                }
                if ((System.nanoTime() - lastProgressNs) / NANOS_PER_MS >= READ_TIMEOUT_MS.toLong()) {
                    throw timeout
                }
                continue
            }
            if (read < 0) break
            if (read > 0) {
                lastProgressNs = System.nanoTime()
            }
            written += read
            if (written > spec.maxBytes) {
                return CopyResult.Failed(
                    ModelDownloadResult.Failure(
                        ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
                        "${spec.targetFileName} exceeded ${spec.maxBytes} byte cap while streaming"
                    )
                )
            }
            digest?.update(buffer, 0, read)
            output.write(buffer, 0, read)
            if (written - lastReported >= PROGRESS_EMIT_INTERVAL_BYTES) {
                lastReported = written
                progressCtx.emit(written)
            }
        }
        output.flush()
        progressCtx.emit(written)
        return CopyResult.Completed(written)
    }

    private fun readResumeState(partFile: File, metaFile: File, maxBytes: Long): ResumeState {
        if (!partFile.isFile) return ResumeState(0L, null)
        val len = partFile.length()
        if (len <= 0L || len >= maxBytes) {
            partFile.delete()
            metaFile.delete()
            return ResumeState(0L, null)
        }
        val validator = if (metaFile.isFile) metaFile.readText(Charsets.UTF_8).trim().ifEmpty { null } else null
        return ResumeState(len, validator)
    }

    private fun saveValidatorMeta(conn: HttpURLConnection, metaFile: File, isPartialAppend: Boolean) {
        val validator = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
            ?: conn.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
        if (validator != null) {
            metaFile.writeText(validator, Charsets.UTF_8)
        } else if (!isPartialAppend && metaFile.exists()) {
            metaFile.delete()
        }
    }

    private fun isValidContentRangePrefix(header: String?, expectedStart: Long): Boolean {
        val normalized = header?.trim() ?: return false
        return normalized.startsWith("bytes $expectedStart-")
    }

    private fun promotePartFile(partFile: File, metaFile: File, targetFile: File) {
        metaFile.delete()
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun cleanupPartFiles(targetFile: File) {
        cleanupPartFiles(targetFile.parentFile, targetFile.name)
    }

    private fun cleanupPartFiles(parentDir: File?, fileName: String) {
        if (parentDir == null) return
        File(parentDir, "$fileName.part").delete()
        File(parentDir, "$fileName.part.meta").delete()
    }

    private fun matchesSha256(file: File, expectedHex: String): Boolean =
        sha256HexFile(file).equals(expectedHex.trim(), ignoreCase = true)

    private fun sha256HexFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    private class DownloadSession(
        val activeConn: AtomicReference<HttpURLConnection?>,
        val activeSocket: AtomicReference<Socket?>,
        val cancelledFlag: AtomicBoolean,
        val allowLocalHttpForTesting: Boolean,
        val readSliceTimeoutMs: Int
    )

    private class TrackingSSLSocketFactory(
        private val delegate: SSLSocketFactory,
        private val activeSocket: AtomicReference<Socket?>
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket = record(delegate.createSocket())

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            record(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket = record(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            record(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket = record(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            record(delegate.createSocket(address, port, localAddress, localPort))

        private fun record(socket: Socket): Socket {
            activeSocket.set(socket)
            return socket
        }
    }

    private data class ResumeState(
        val offset: Long,
        val ifRangeValidator: String?
    )

    private class ArtifactProgressContext(
        val fileIndex: Int,
        val totalFiles: Int,
        val priorBytes: Long,
        val totalExpectedBytes: Long,
        val onProgress: (ModelDownloadProgress) -> Unit
    ) {
        fun emit(currentFileBytes: Long) {
            onProgress(
                ModelDownloadProgress(
                    fileIndex = fileIndex,
                    totalFiles = totalFiles,
                    bytesDownloaded = priorBytes + currentFileBytes,
                    totalBytes = totalExpectedBytes
                )
            )
        }
    }

    private sealed interface CopyResult {
        data class Completed(val totalWritten: Long) : CopyResult

        data class Failed(val failure: ModelDownloadResult.Failure) : CopyResult
    }

    private sealed interface DownloadHop {
        data object Completed : DownloadHop

        data object RestartFromZero : DownloadHop

        data class Redirect(val location: String) : DownloadHop

        data class Failed(val failure: ModelDownloadResult.Failure) : DownloadHop
    }
}

private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
    val hex = "0123456789abcdef"
    for (b in this@toLowerHex) {
        val v = b.toInt() and 0xFF
        append(hex[v ushr 4])
        append(hex[v and 0x0F])
    }
}
