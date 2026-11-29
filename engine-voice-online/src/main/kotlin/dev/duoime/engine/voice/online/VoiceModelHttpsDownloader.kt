// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
 * Curated offline ONNX ASR models available for optional HTTPS download in the `online` flavor.
 */
public enum class VoiceDownloadableModelId {
    SENSE_VOICE_SMALL,
    PARAFORMER_ZH
}

/**
 * Single pinned file downloaded over HTTPS with mandatory streaming SHA-256 verification.
 */
public data class VoiceDownloadFileSpec(
    public val targetFileName: String,
    public val url: String,
    public val sha256Hex: String,
    public val expectedSizeBytes: Long,
    public val maxBytes: Long
)

/**
 * Catalog entry describing a pinned 2-file offline ASR model (`model.int8.onnx` + `tokens.txt`).
 */
public data class VoiceDownloadCatalogEntry(
    public val id: VoiceDownloadableModelId,
    public val displayName: String,
    public val pinnedCommit: String,
    public val requiresFunAsrLicenseConsent: Boolean,
    public val modelFile: VoiceDownloadFileSpec,
    public val tokensFile: VoiceDownloadFileSpec
) {
    public val totalExpectedBytes: Long
        get() = modelFile.expectedSizeBytes + tokensFile.expectedSizeBytes
}

/**
 * Progress snapshot emitted during verified 2-file HTTPS download.
 */
public data class VoiceDownloadProgress(
    public val fileIndex: Int,
    public val totalFiles: Int,
    public val bytesDownloaded: Long,
    public val totalBytes: Long
) {
    public val fraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Failure categories for [VoiceModelHttpsDownloader].
 */
public enum class VoiceDownloadFailureReason {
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
 * Result of downloading and SHA-256 verifying both model files into a staging directory.
 */
public sealed interface VoiceDownloadResult {
    public data class Success(
        public val modelFile: File,
        public val tokensFile: File
    ) : VoiceDownloadResult

    public data class Failure(
        public val reason: VoiceDownloadFailureReason,
        public val detail: String
    ) : VoiceDownloadResult

    public data object Cancelled : VoiceDownloadResult
}

/**
 * Direct 2-file HTTPS-only offline model downloader (`model.int8.onnx` + `tokens.txt`) with pinned
 * Hugging Face commits, streaming SHA-256 digest verification, hard byte caps (`320 MiB` / `8 MiB`),
 * HTTPS-only redirect validation, and guaranteed cleanup on failure or cancellation.
 *
 * Cleartext `http://` is ALWAYS forbidden for model downloads, even when the user enables
 * local-network HTTP for self-hosted STT/LLM endpoints.
 */
public object VoiceModelHttpsDownloader {
    public const val MAX_MODEL_BYTES: Long = 320L * 1024L * 1024L
    public const val MAX_TOKENS_BYTES: Long = 8L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS: Int = 15_000
    private const val READ_TIMEOUT_MS: Int = 30_000
    private const val MAX_REDIRECTS: Int = 5
    private const val BUFFER_BYTES: Int = 32 * 1024
    private const val PROGRESS_EMIT_INTERVAL_BYTES: Long = 128L * 1024L
    private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    public val SENSE_VOICE_SMALL: VoiceDownloadCatalogEntry = VoiceDownloadCatalogEntry(
        id = VoiceDownloadableModelId.SENSE_VOICE_SMALL,
        displayName = "SenseVoice-Small",
        pinnedCommit = "2365baeacb507f821a0c8120fcee3d484dba7a07",
        requiresFunAsrLicenseConsent = true,
        modelFile = VoiceDownloadFileSpec(
            targetFileName = "model.onnx",
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17" +
                "/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/model.int8.onnx",
            sha256Hex = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            expectedSizeBytes = 239_233_841L,
            maxBytes = MAX_MODEL_BYTES
        ),
        tokensFile = VoiceDownloadFileSpec(
            targetFileName = "tokens.txt",
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17" +
                "/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/tokens.txt",
            sha256Hex = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
            expectedSizeBytes = 315_894L,
            maxBytes = MAX_TOKENS_BYTES
        )
    )

    public val PARAFORMER_ZH: VoiceDownloadCatalogEntry = VoiceDownloadCatalogEntry(
        id = VoiceDownloadableModelId.PARAFORMER_ZH,
        displayName = "Paraformer-zh",
        pinnedCommit = "def027084691107096b5ebba69785756d63de6c5",
        requiresFunAsrLicenseConsent = false,
        modelFile = VoiceDownloadFileSpec(
            targetFileName = "model.onnx",
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14" +
                "/resolve/def027084691107096b5ebba69785756d63de6c5/model.int8.onnx",
            sha256Hex = "f36a0433bcf096bd6d6f11b80a3ac8bed110bdca632fe0d731df8d1a84475945",
            expectedSizeBytes = 243_371_218L,
            maxBytes = MAX_MODEL_BYTES
        ),
        tokensFile = VoiceDownloadFileSpec(
            targetFileName = "tokens.txt",
            url = "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14" +
                "/resolve/def027084691107096b5ebba69785756d63de6c5/tokens.txt",
            sha256Hex = "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
            expectedSizeBytes = 75_756L,
            maxBytes = MAX_TOKENS_BYTES
        )
    )

    public fun catalogEntry(id: VoiceDownloadableModelId): VoiceDownloadCatalogEntry = when (id) {
        VoiceDownloadableModelId.SENSE_VOICE_SMALL -> SENSE_VOICE_SMALL
        VoiceDownloadableModelId.PARAFORMER_ZH -> PARAFORMER_ZH
    }

    /**
     * Downloads and SHA-256 verifies both files of [entry] strictly over HTTPS into [destDir].
     * Entries requiring FunASR MODEL_LICENSE v1.1 consent fail closed unless
     * [licenseConsentAccepted] is explicitly `true`.
     */
    public suspend fun downloadModelFiles(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        onProgress: (VoiceDownloadProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VoiceDownloadResult = downloadModelFilesInternal(
        entry = entry,
        destDir = destDir,
        licenseConsentAccepted = licenseConsentAccepted,
        onProgress = onProgress,
        ioDispatcher = ioDispatcher,
        allowLocalHttpForTesting = false
    )

    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    internal suspend fun downloadModelFilesInternal(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        onProgress: (VoiceDownloadProgress) -> Unit,
        ioDispatcher: CoroutineDispatcher,
        allowLocalHttpForTesting: Boolean
    ): VoiceDownloadResult = withContext(ioDispatcher) {
        if (entry.requiresFunAsrLicenseConsent && !licenseConsentAccepted) {
            return@withContext VoiceDownloadResult.Failure(
                VoiceDownloadFailureReason.CONSENT_REQUIRED,
                "License consent is required before downloading ${entry.displayName}"
            )
        }
        var succeeded = false
        try {
            val result = runDownloadWithCancelWatchdog(entry, destDir, onProgress, allowLocalHttpForTesting)
            succeeded = result is VoiceDownloadResult.Success
            result
        } catch (_: CancellationException) {
            VoiceDownloadResult.Cancelled
        } catch (_: SocketTimeoutException) {
            mapOrCancelled(VoiceDownloadFailureReason.TIMEOUT, "Download timed out")
        } catch (err: IOException) {
            mapOrCancelled(VoiceDownloadFailureReason.NETWORK_ERROR, err.message ?: err::class.simpleName.orEmpty())
        } catch (err: Exception) {
            mapOrCancelled(VoiceDownloadFailureReason.IO_ERROR, err.message ?: err::class.simpleName.orEmpty())
        } finally {
            if (!succeeded) {
                withContext(NonCancellable + ioDispatcher) {
                    if (destDir.exists()) destDir.deleteRecursively()
                }
            }
        }
    }

    private suspend fun mapOrCancelled(reason: VoiceDownloadFailureReason, detail: String): VoiceDownloadResult =
        if (!currentCoroutineContext().job.isActive) {
            VoiceDownloadResult.Cancelled
        } else {
            VoiceDownloadResult.Failure(reason, detail)
        }

    private suspend fun runDownloadWithCancelWatchdog(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        onProgress: (VoiceDownloadProgress) -> Unit,
        allowLocalHttpForTesting: Boolean
    ): VoiceDownloadResult = coroutineScope {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val cancelledFlag = AtomicBoolean(false)
        val completedFlag = AtomicBoolean(false)
        val cancelWatchdog = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completedFlag.get()) {
                    cancelledFlag.set(true)
                    runCatching { activeConn.get()?.disconnect() }
                }
            }
        }
        try {
            downloadBothFiles(entry, destDir, onProgress, activeConn, cancelledFlag, allowLocalHttpForTesting)
        } finally {
            completedFlag.set(true)
            cancelWatchdog.cancel()
            runCatching { activeConn.getAndSet(null)?.disconnect() }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun downloadBothFiles(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        onProgress: (VoiceDownloadProgress) -> Unit,
        activeConn: AtomicReference<HttpURLConnection?>,
        cancelledFlag: AtomicBoolean,
        allowLocalHttpForTesting: Boolean
    ): VoiceDownloadResult {
        if (destDir.exists()) destDir.deleteRecursively()
        if (!destDir.mkdirs()) {
            return VoiceDownloadResult.Failure(
                VoiceDownloadFailureReason.IO_ERROR,
                "Failed to create download staging directory"
            )
        }
        val totalExpected = entry.totalExpectedBytes
        val tokensOut = File(destDir, entry.tokensFile.targetFileName)
        val modelOut = File(destDir, entry.modelFile.targetFileName)

        val tokensErr = downloadSingleFile(
            spec = entry.tokensFile,
            targetFile = tokensOut,
            progressCtx = FileProgressContext(1, 2, 0L, totalExpected, onProgress),
            activeConn = activeConn,
            cancelledFlag = cancelledFlag,
            allowLocalHttpForTesting = allowLocalHttpForTesting
        )
        if (tokensErr != null) return tokensErr

        val tokensSize = tokensOut.length()
        val modelErr = downloadSingleFile(
            spec = entry.modelFile,
            targetFile = modelOut,
            progressCtx = FileProgressContext(2, 2, tokensSize, totalExpected, onProgress),
            activeConn = activeConn,
            cancelledFlag = cancelledFlag,
            allowLocalHttpForTesting = allowLocalHttpForTesting
        )
        if (modelErr != null) return modelErr

        onProgress(VoiceDownloadProgress(2, 2, tokensSize + modelOut.length(), totalExpected))
        return VoiceDownloadResult.Success(modelFile = modelOut, tokensFile = tokensOut)
    }

    @Suppress("LongParameterList")
    private suspend fun downloadSingleFile(
        spec: VoiceDownloadFileSpec,
        targetFile: File,
        progressCtx: FileProgressContext,
        activeConn: AtomicReference<HttpURLConnection?>,
        cancelledFlag: AtomicBoolean,
        allowLocalHttpForTesting: Boolean
    ): VoiceDownloadResult.Failure? {
        val initial = VoiceEndpointPolicy.validateRequestUrl(spec.url, allowLocalHttp = allowLocalHttpForTesting)
        if (initial !is VoiceEndpointValidation.Valid) {
            val detail = (initial as VoiceEndpointValidation.Invalid).reason
            return VoiceDownloadResult.Failure(VoiceDownloadFailureReason.UNSAFE_URL, detail)
        }
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var currentUri = initial.uri
        var hops = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val hop = openAndStreamOrRedirect(
                uri = currentUri,
                spec = spec,
                partFile = partFile,
                progressCtx = progressCtx,
                activeConn = activeConn,
                cancelledFlag = cancelledFlag
            )
            when (hop) {
                is DownloadHop.Success -> {
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    return null
                }
                is DownloadHop.Failed -> return hop.failure
                is DownloadHop.Redirect -> {
                    if (hops >= MAX_REDIRECTS) {
                        return VoiceDownloadResult.Failure(
                            VoiceDownloadFailureReason.NETWORK_ERROR,
                            "Too many HTTPS redirects"
                        )
                    }
                    val next = VoiceEndpointPolicy.resolveRedirectTarget(
                        currentUri = currentUri,
                        locationHeader = hop.location,
                        allowLocalHttp = allowLocalHttpForTesting
                    )
                    if (next !is VoiceEndpointValidation.Valid) {
                        val detail = (next as VoiceEndpointValidation.Invalid).reason
                        return VoiceDownloadResult.Failure(VoiceDownloadFailureReason.UNSAFE_URL, detail)
                    }
                    currentUri = next.uri
                    hops++
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun openAndStreamOrRedirect(
        uri: URI,
        spec: VoiceDownloadFileSpec,
        partFile: File,
        progressCtx: FileProgressContext,
        activeConn: AtomicReference<HttpURLConnection?>,
        cancelledFlag: AtomicBoolean
    ): DownloadHop {
        val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("User-Agent", "DuoIME-ModelDownloader")
        }
        activeConn.set(conn)
        if (cancelledFlag.get()) {
            runCatching { conn.disconnect() }
            activeConn.compareAndSet(conn, null)
            throw CancellationException("Model download cancelled before I/O")
        }
        return try {
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            if (code in REDIRECT_CODES && !location.isNullOrBlank()) {
                runCatching { (conn.errorStream ?: conn.inputStream)?.close() }
                DownloadHop.Redirect(location)
            } else if (code !in 200..299) {
                runCatching { conn.errorStream?.close() }
                DownloadHop.Failed(
                    VoiceDownloadResult.Failure(VoiceDownloadFailureReason.HTTP_ERROR, "HTTP $code")
                )
            } else {
                streamAndVerifyFile(conn, spec, partFile, progressCtx)
            }
        } finally {
            runCatching { conn.disconnect() }
            activeConn.compareAndSet(conn, null)
        }
    }

    private suspend fun streamAndVerifyFile(
        conn: HttpURLConnection,
        spec: VoiceDownloadFileSpec,
        partFile: File,
        progressCtx: FileProgressContext
    ): DownloadHop {
        val contentLength = conn.contentLengthLong
        if (contentLength > spec.maxBytes) {
            return DownloadHop.Failed(
                VoiceDownloadResult.Failure(
                    VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
                    "${spec.targetFileName} exceeds ${spec.maxBytes} byte cap"
                )
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val streamErr = conn.inputStream.use { input ->
            partFile.outputStream().use { output ->
                copyAndHashStream(input, output, spec, digest, progressCtx)
            }
        }
        if (streamErr != null) {
            partFile.delete()
            return DownloadHop.Failed(streamErr)
        }
        val actualSha = digest.digest().toLowerHex()
        if (!actualSha.equals(spec.sha256Hex.trim(), ignoreCase = true)) {
            partFile.delete()
            return DownloadHop.Failed(
                VoiceDownloadResult.Failure(
                    VoiceDownloadFailureReason.SHA256_MISMATCH,
                    "SHA-256 mismatch for ${spec.targetFileName}"
                )
            )
        }
        return DownloadHop.Success
    }

    private suspend fun copyAndHashStream(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        spec: VoiceDownloadFileSpec,
        digest: MessageDigest,
        progressCtx: FileProgressContext
    ): VoiceDownloadResult.Failure? {
        val buffer = ByteArray(BUFFER_BYTES)
        var written = 0L
        var lastReported = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            written += read
            if (written > spec.maxBytes) {
                return VoiceDownloadResult.Failure(
                    VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
                    "${spec.targetFileName} exceeded ${spec.maxBytes} byte cap while streaming"
                )
            }
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
            if (written - lastReported >= PROGRESS_EMIT_INTERVAL_BYTES) {
                lastReported = written
                progressCtx.emit(written)
            }
        }
        progressCtx.emit(written)
        return null
    }

    private class FileProgressContext(
        val fileIndex: Int,
        val totalFiles: Int,
        val priorBytes: Long,
        val totalExpectedBytes: Long,
        val onProgress: (VoiceDownloadProgress) -> Unit
    ) {
        fun emit(currentFileBytes: Long) {
            onProgress(
                VoiceDownloadProgress(
                    fileIndex = fileIndex,
                    totalFiles = totalFiles,
                    bytesDownloaded = priorBytes + currentFileBytes,
                    totalBytes = totalExpectedBytes
                )
            )
        }
    }

    private sealed interface DownloadHop {
        data object Success : DownloadHop

        data class Redirect(val location: String) : DownloadHop

        data class Failed(val failure: VoiceDownloadResult.Failure) : DownloadHop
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
