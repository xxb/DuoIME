// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import dev.duoime.core.voice.VoiceErrorCode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Outcome of testing connectivity/authentication against an OpenAI-compatible voice endpoint.
 */
public sealed interface VoiceConnectionTestResult {
    public data class Success(public val httpStatus: Int, public val detail: String) : VoiceConnectionTestResult

    public data class Failure(
        public val errorCode: VoiceErrorCode,
        public val detail: String
    ) : VoiceConnectionTestResult
}

internal data class VoiceHttpRequest(
    val uri: URI,
    val method: String,
    val allowLocalHttp: Boolean,
    val apiKey: String = "",
    val contentType: String? = null,
    val body: ByteArray? = null,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
    val maxRedirects: Int = VoiceHttpTransport.DEFAULT_MAX_REDIRECTS,
    val maxResponseBytes: Int = VoiceHttpTransport.MAX_JSON_RESPONSE_BYTES
)

internal sealed interface VoiceHttpOutcome {
    data class Response(
        val statusCode: Int,
        val contentType: String?,
        val bodyText: String
    ) : VoiceHttpOutcome

    data class Failure(
        val errorCode: VoiceErrorCode,
        val detail: String
    ) : VoiceHttpOutcome
}

/**
 * Zero-dependency `HttpURLConnection` transport with manual origin-checked redirects (never
 * forwarding `Authorization` across host/scheme/port changes), `setFixedLengthStreamingMode`,
 * coroutine cancellation via `conn.disconnect()`, bounded body reads, and secret-free error detail.
 */
internal object VoiceHttpTransport {
    const val DEFAULT_MAX_REDIRECTS: Int = 3
    const val MAX_JSON_RESPONSE_BYTES: Int = 1024 * 1024 // 1 MiB
    private const val READ_BUFFER_BYTES: Int = 8 * 1024
    private const val MAX_ERROR_DETAIL_CHARS: Int = 160
    private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    @Suppress("TooGenericExceptionCaught")
    suspend fun execute(
        request: VoiceHttpRequest,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VoiceHttpOutcome = withContext(ioDispatcher) {
        val trimmedKey = request.apiKey.trim()
        if (hasDisallowedHeaderControlChars(trimmedKey)) {
            return@withContext VoiceHttpOutcome.Failure(
                VoiceErrorCode.NOT_CONFIGURED,
                "API key contains invalid control characters"
            )
        }
        val sanitizedRequest = if (trimmedKey == request.apiKey) request else request.copy(apiKey = trimmedKey)
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val cancelledFlag = AtomicBoolean(false)
        val completedFlag = AtomicBoolean(false)
        coroutineScope {
            // Immediate cancellation watchdog: triggers disconnect() on a separate IO worker thread
            // the instant the coroutine is cancelled, unblocking HttpURLConnection I/O immediately.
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
                executeWithRedirects(sanitizedRequest, activeConn, cancelledFlag)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                VoiceHttpOutcome.Failure(VoiceErrorCode.TIMEOUT, "Request timed out")
            } catch (err: IOException) {
                currentCoroutineContext().ensureActive()
                VoiceHttpOutcome.Failure(
                    VoiceErrorCode.NETWORK_ERROR,
                    sanitizeErrorMessage(err.message ?: err::class.simpleName.orEmpty(), trimmedKey)
                )
            } catch (err: Exception) {
                currentCoroutineContext().ensureActive()
                VoiceHttpOutcome.Failure(
                    VoiceErrorCode.NETWORK_ERROR,
                    sanitizeErrorMessage(err.message ?: err::class.simpleName.orEmpty(), trimmedKey)
                )
            } finally {
                completedFlag.set(true)
                cancelWatchdog.cancel()
                runCatching { activeConn.getAndSet(null)?.disconnect() }
            }
        }
    }

    suspend fun testOpenAiModelsEndpoint(
        baseUrl: String,
        apiKey: String,
        allowLocalHttp: Boolean,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VoiceConnectionTestResult {
        val endpoint = VoiceEndpointPolicy.resolveApiEndpoint(baseUrl, "models", allowLocalHttp)
        if (endpoint !is VoiceEndpointValidation.Valid) {
            val detail = (endpoint as VoiceEndpointValidation.Invalid).reason
            return VoiceConnectionTestResult.Failure(VoiceErrorCode.NOT_CONFIGURED, detail)
        }
        val outcome = execute(
            VoiceHttpRequest(
                uri = endpoint.uri,
                method = "GET",
                allowLocalHttp = allowLocalHttp,
                apiKey = apiKey,
                connectTimeoutMs = 8_000,
                readTimeoutMs = 10_000
            ),
            ioDispatcher = ioDispatcher
        )
        return when (outcome) {
            is VoiceHttpOutcome.Failure -> VoiceConnectionTestResult.Failure(outcome.errorCode, outcome.detail)
            is VoiceHttpOutcome.Response -> interpretConnectionTestResponse(outcome)
        }
    }

    private suspend fun executeWithRedirects(
        request: VoiceHttpRequest,
        activeConn: AtomicReference<HttpURLConnection?>,
        cancelledFlag: AtomicBoolean
    ): VoiceHttpOutcome {
        var currentUri = request.uri
        var sendAuth = request.apiKey.isNotBlank()
        var hops = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val step = performSingleHop(request, currentUri, sendAuth, activeConn, cancelledFlag)
            if (step !is HopResult.Redirect) {
                return (step as HopResult.Done).outcome
            }
            if (hops >= request.maxRedirects) {
                return VoiceHttpOutcome.Failure(VoiceErrorCode.NETWORK_ERROR, "Too many HTTP redirects")
            }
            if (request.method == "POST" && step.statusCode !in setOf(307, 308)) {
                return VoiceHttpOutcome.Failure(
                    VoiceErrorCode.NETWORK_ERROR,
                    "Blocked unsafe POST redirect (HTTP ${step.statusCode})"
                )
            }
            val next = VoiceEndpointPolicy.resolveRedirectTarget(currentUri, step.location, request.allowLocalHttp)
            if (next !is VoiceEndpointValidation.Valid) {
                val reason = (next as VoiceEndpointValidation.Invalid).reason
                return VoiceHttpOutcome.Failure(VoiceErrorCode.NETWORK_ERROR, "Redirect blocked: $reason")
            }
            if (!VoiceEndpointPolicy.sameOrigin(currentUri, next.uri)) {
                if (request.method == "POST" || request.body != null) {
                    return VoiceHttpOutcome.Failure(
                        VoiceErrorCode.NETWORK_ERROR,
                        "Blocked cross-origin redirect for POST request"
                    )
                }
                sendAuth = false
            }
            currentUri = next.uri
            hops++
        }
    }

    private fun performSingleHop(
        request: VoiceHttpRequest,
        uri: URI,
        sendAuth: Boolean,
        activeConn: AtomicReference<HttpURLConnection?>,
        cancelledFlag: AtomicBoolean
    ): HopResult {
        val (connectUri, hostHeader) = when (val pinned = VoiceEndpointPolicy.resolveAndPinLocalHttpUri(uri)) {
            is LocalHttpResolution.Blocked ->
                return HopResult.Done(VoiceHttpOutcome.Failure(VoiceErrorCode.NETWORK_ERROR, pinned.reason))
            is LocalHttpResolution.Verified -> pinned.pinnedUri to pinned.hostHeader
        }
        val conn = openConfiguredConnection(request, connectUri, hostHeader, sendAuth)
        activeConn.set(conn)
        if (cancelledFlag.get()) {
            runCatching { conn.disconnect() }
            activeConn.compareAndSet(conn, null)
            throw CancellationException("HTTP request cancelled before I/O")
        }
        return try {
            writeRequestBodyIfPresent(conn, request.body)
            readHopResponse(conn, request.maxResponseBytes)
        } finally {
            runCatching { conn.disconnect() }
            activeConn.compareAndSet(conn, null)
        }
    }

    private fun openConfiguredConnection(
        request: VoiceHttpRequest,
        uri: URI,
        hostHeader: String?,
        sendAuth: Boolean
    ): HttpURLConnection = (uri.toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        requestMethod = request.method
        connectTimeout = request.connectTimeoutMs
        readTimeout = request.readTimeoutMs
        useCaches = false
        setRequestProperty("Accept", "application/json, text/plain")
        if (hostHeader != null) {
            setRequestProperty("Host", hostHeader)
        }
        if (sendAuth && request.apiKey.isNotBlank()) {
            setRequestProperty("Authorization", "Bearer ${request.apiKey}")
        }
        request.contentType?.let { setRequestProperty("Content-Type", it) }
    }

    private fun writeRequestBodyIfPresent(conn: HttpURLConnection, body: ByteArray?) {
        if (body == null) return
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(body.size)
        conn.outputStream.use { out ->
            out.write(body)
            out.flush()
        }
    }

    private fun readHopResponse(conn: HttpURLConnection, maxResponseBytes: Int): HopResult {
        val code = conn.responseCode
        val location = conn.getHeaderField("Location")
        return if (code in REDIRECT_CODES && !location.isNullOrBlank()) {
            drainQuietly(conn.errorStream ?: runCatching { conn.inputStream }.getOrNull())
            HopResult.Redirect(code, location)
        } else {
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readBoundedUtf8(it, maxResponseBytes) }.orEmpty()
            HopResult.Done(VoiceHttpOutcome.Response(code, conn.contentType, text))
        }
    }

    private fun interpretConnectionTestResponse(resp: VoiceHttpOutcome.Response): VoiceConnectionTestResult =
        when (resp.statusCode) {
            in 200..299 -> VoiceConnectionTestResult.Success(resp.statusCode, "HTTP ${resp.statusCode} OK")
            401, 403 -> VoiceConnectionTestResult.Failure(
                VoiceErrorCode.RECOGNITION_FAILED,
                "Authentication failed (HTTP ${resp.statusCode})"
            )
            // Some minimal self-hosted whisper servers omit /v1/models while serving /audio/transcriptions.
            404, 405 -> VoiceConnectionTestResult.Success(
                resp.statusCode,
                "Endpoint reachable (HTTP ${resp.statusCode}; /models unavailable)"
            )
            else -> VoiceConnectionTestResult.Failure(
                VoiceErrorCode.NETWORK_ERROR,
                "Server returned HTTP ${resp.statusCode}"
            )
        }

    internal fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read < 0) break
            if (total + read > maxBytes) {
                throw IOException("Response body exceeds $maxBytes byte limit")
            }
            baos.write(buf, 0, read)
            total += read
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    internal fun hasDisallowedHeaderControlChars(value: String): Boolean =
        value.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

    internal fun sanitizeErrorMessage(raw: String, apiKey: String): String {
        var sanitized = raw.replace('\r', ' ').replace('\n', ' ').trim()
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isNotEmpty()) {
            sanitized = sanitized.replace(trimmedKey, "[REDACTED]")
        }
        return sanitized.take(MAX_ERROR_DETAIL_CHARS).ifEmpty { "Network request failed" }
    }

    private fun drainQuietly(stream: InputStream?) {
        runCatching { stream?.close() }
    }

    private sealed interface HopResult {
        data class Redirect(val statusCode: Int, val location: String) : HopResult

        data class Done(val outcome: VoiceHttpOutcome) : HopResult
    }
}
