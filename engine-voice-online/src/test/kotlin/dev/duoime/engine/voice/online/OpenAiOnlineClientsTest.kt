// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import com.sun.net.httpserver.HttpServer
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoicePolishRequest
import dev.duoime.core.voice.VoiceRecognitionRequest
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiOnlineClientsTest {

    private fun startLoopbackServer(configure: (HttpServer) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        configure(server)
        server.start()
        return server
    }

    @Test
    fun sttUploadsMultipartWavStripsSenseVoiceTagsOmitsAutoLanguageAndRedactsKey() = runTest {
        val capturedAuth = AtomicReference<String?>(null)
        val capturedBody = AtomicReference<String>("")
        val server = startLoopbackServer { s ->
            s.createContext("/v1/audio/transcriptions") { ex ->
                capturedAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val body = ex.requestBody.readBytes().toString(Charsets.ISO_8859_1)
                capturedBody.set(body)
                val resp = """{"text":"<|zh|><|NEUTRAL|><|withitn|>干扰测试 hello"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            s.createContext("/v1/models") { ex ->
                val resp = """{"data":[]}""".toByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            val lanConfig = OnlineSttConfig(
                baseUrl = baseUrl,
                apiKey = "",
                model = "FunAudioLLM/SenseVoiceSmall",
                allowLocalHttp = true
            )
            val recognizer = OpenAiCompatibleVoiceRecognizer(lanConfig)
            val result = recognizer.recognize(
                VoiceRecognitionRequest(
                    pcm16Samples = ShortArray(800) { 1000 },
                    languageHint = VoiceLanguageHint.AUTO,
                    variant = ChineseVariant.TRADITIONAL
                )
            )
            assertTrue("Expected STT success, got $result", result.isSuccess)
            // Must strip <|...|> tags and preserve Simplified "干扰测试" (NO S2T in recognizer!)
            assertEquals("干扰测试 hello", result.rawText)
            assertNull("Blank API key must omit Authorization header", capturedAuth.get())
            assertTrue(capturedBody.get().contains("filename=\"speech.wav\""))
            assertTrue(capturedBody.get().contains("name=\"response_format\"\r\n\r\njson"))
            assertFalse("AUTO hint must omit language field", capturedBody.get().contains("name=\"language\""))

            // Explicit CHINESE hint sends language=zh and Bearer token
            val authConfig = lanConfig.copy(apiKey = "sk-test-secret-123")
            val authResult = OpenAiCompatibleVoiceRecognizer(authConfig).recognize(
                VoiceRecognitionRequest(
                    pcm16Samples = ShortArray(800) { 1000 },
                    languageHint = VoiceLanguageHint.CHINESE
                )
            )
            assertTrue(authResult.isSuccess)
            assertEquals("Bearer sk-test-secret-123", capturedAuth.get())
            assertTrue(capturedBody.get().contains("name=\"language\"\r\n\r\nzh"))

            val connTest = OpenAiCompatibleVoiceRecognizer.testConnection(authConfig)
            assertTrue(connTest is VoiceConnectionTestResult.Success)

            // Logical hostname ("localhost") pins to verified loopback IP without a second DNS lookup
            val localhostConfig = authConfig.copy(baseUrl = "http://localhost:${server.address.port}/v1")
            val localhostConn = OpenAiCompatibleVoiceRecognizer.testConnection(localhostConfig)
            assertTrue(
                "Expected localhost pinned connection success, got $localhostConn",
                localhostConn is VoiceConnectionTestResult.Success
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun crossOriginPostRedirectIsBlockedAndCrossOriginGetRedirectStripsAuth() = runTest {
        val postTargetHits = AtomicInteger(0)
        val getTargetAuth = AtomicReference<String?>("UNSET")
        val targetServer = startLoopbackServer { s ->
            s.createContext("/v1/audio/transcriptions") { ex ->
                postTargetHits.incrementAndGet()
                val resp = "should never arrive".toByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            s.createContext("/v1/models") { ex ->
                getTargetAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val resp = """{"data":[]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
        }
        val redirectServer = startLoopbackServer { s ->
            s.createContext("/v1/audio/transcriptions") { ex ->
                ex.requestBody.readBytes()
                val dest = "http://127.0.0.1:${targetServer.address.port}/v1/audio/transcriptions"
                ex.responseHeaders.add("Location", dest)
                ex.sendResponseHeaders(307, -1)
                ex.close()
            }
            s.createContext("/v1/models") { ex ->
                val dest = "http://127.0.0.1:${targetServer.address.port}/v1/models"
                ex.responseHeaders.add("Location", dest)
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
        }
        try {
            val cfg = OnlineSttConfig(
                baseUrl = "http://127.0.0.1:${redirectServer.address.port}/v1",
                apiKey = "sk-super-secret",
                model = "whisper-1",
                allowLocalHttp = true
            )
            // Cross-origin POST redirect MUST fail closed so audio is never leaked to another origin
            val res = OpenAiCompatibleVoiceRecognizer(cfg).recognize(VoiceRecognitionRequest(ShortArray(400) { 500 }))
            assertFalse("Cross-origin POST redirect must be blocked", res.isSuccess)
            assertEquals(VoiceErrorCode.NETWORK_ERROR, res.errorCode)
            assertEquals(0, postTargetHits.get())

            // Cross-origin GET redirect succeeds while stripping Authorization header
            val connRes = OpenAiCompatibleVoiceRecognizer.testConnection(cfg)
            assertTrue(
                "Expected cross-origin GET testConnection success, got $connRes",
                connRes is VoiceConnectionTestResult.Success
            )
            assertNull("Cross-origin GET redirect MUST strip Authorization header", getTargetAuth.get())
        } finally {
            redirectServer.stop(0)
            targetServer.stop(0)
        }
    }

    @Test
    fun polisherTargetsChineseVariantEnforcesSanityGuardAndFallsBackCleanlyOnFailure() = runTest {
        val lastRequestBody = AtomicReference<String>("")
        val nextResponse = AtomicReference<Pair<Int, String>>(
            200 to """{"choices":[{"message":{"content":"干擾測試，你好。"}}]}"""
        )
        val server = startLoopbackServer { s ->
            s.createContext("/v1/chat/completions") { ex ->
                lastRequestBody.set(ex.requestBody.readBytes().toString(Charsets.UTF_8))
                val (code, body) = nextResponse.get()
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        try {
            val polisher = OpenAiCompatibleTextPolisher(
                OnlinePolishConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    apiKey = "sk-polish-key",
                    model = "deepseek-chat",
                    allowLocalHttp = true
                )
            )
            val ok = polisher.polish(
                VoicePolishRequest(
                    rawText = "那个干扰测试你好",
                    preset = VoicePolishPreset.CLEAN,
                    targetVariant = ChineseVariant.TRADITIONAL
                )
            )
            assertFalse(ok.fellBackToRaw)
            assertTrue(ok.targetVariantApplied)
            assertEquals("干擾測試，你好", ok.polishedText)
            assertTrue(lastRequestBody.get().contains("Traditional Chinese"))
            assertTrue(lastRequestBody.get().contains("Do not add a trailing period"))

            // Sanity guard: > 3x expansion in CLEAN mode must fall back cleanly to raw
            val bloated = "A".repeat(200)
            nextResponse.set(200 to """{"choices":[{"message":{"content":"$bloated"}}]}""")
            val guarded = polisher.polish(
                VoicePolishRequest(
                    rawText = "hello world",
                    preset = VoicePolishPreset.CLEAN,
                    targetVariant = ChineseVariant.SIMPLIFIED
                )
            )
            assertTrue(guarded.fellBackToRaw)
            assertNull(guarded.polishedText)

            // Truncated completion (finish_reason = "length") must fall back cleanly to raw
            nextResponse.set(200 to """{"choices":[{"finish_reason":"length","message":{"content":"partial out"}}]}""")
            val truncated = polisher.polish(
                VoicePolishRequest(
                    rawText = "hello world full sentence",
                    preset = VoicePolishPreset.CLEAN,
                    targetVariant = ChineseVariant.SIMPLIFIED
                )
            )
            assertTrue("finish_reason=length must fall back to raw", truncated.fellBackToRaw)
            assertNull(truncated.polishedText)

            // Server 500 error -> falls back cleanly with secret redacted
            nextResponse.set(500 to """{"error":{"message":"upstream failure for sk-polish-key"}}""")
            val failed = polisher.polish(
                VoicePolishRequest(
                    rawText = "hello",
                    preset = VoicePolishPreset.CONCISE,
                    targetVariant = ChineseVariant.SIMPLIFIED
                )
            )
            assertTrue(failed.fellBackToRaw)
            assertEquals(VoiceErrorCode.NETWORK_ERROR, failed.errorCode)
            assertFalse(failed.errorDetail.orEmpty().contains("sk-polish-key"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cancellingInFlightHttpRequestDisconnectsPromptlyBeforeReadTimeout() = runBlocking {
        val arrivedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val server = startLoopbackServer { s ->
            s.createContext("/v1/audio/transcriptions") { ex ->
                try {
                    ex.requestBody.readBytes()
                    arrivedLatch.countDown()
                    releaseLatch.await(15, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    // Expected when client disconnects
                } finally {
                    ex.close()
                }
            }
        }
        try {
            val recognizer = OpenAiCompatibleVoiceRecognizer(
                OnlineSttConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    model = "whisper-1",
                    allowLocalHttp = true,
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 10_000
                ),
                ioDispatcher = Dispatchers.IO
            )
            val job = async(Dispatchers.IO) {
                recognizer.recognize(VoiceRecognitionRequest(ShortArray(400) { 123 }))
            }
            assertTrue("Expected request to reach server", arrivedLatch.await(5, TimeUnit.SECONDS))
            val cancelStartNs = System.nanoTime()
            job.cancel()
            try {
                job.await()
            } catch (_: CancellationException) {
                // Expected
            }
            val elapsedMs = (System.nanoTime() - cancelStartNs) / 1_000_000L
            assertTrue(
                "Cancelled HTTP request should unblock promptly (< 2500ms, got ${elapsedMs}ms)",
                elapsedMs < 2_500L
            )
        } finally {
            releaseLatch.countDown()
            server.stop(0)
        }
    }

    @Test
    fun apiKeyWithControlCharactersIsRejectedFailClosedBeforeNetworkIo() = runTest {
        val recognizer = OpenAiCompatibleVoiceRecognizer(
            OnlineSttConfig(
                baseUrl = "http://127.0.0.1:1/v1",
                apiKey = "bad-key\r\nX-Injected: true",
                model = "whisper-1",
                allowLocalHttp = true
            )
        )
        val res = recognizer.recognize(
            VoiceRecognitionRequest(
                pcm16Samples = shortArrayOf(10, 20),
                sampleRateHz = 16_000,
                languageHint = VoiceLanguageHint.AUTO,
                variant = ChineseVariant.SIMPLIFIED
            )
        )
        assertFalse(res.isSuccess)
        assertEquals(VoiceErrorCode.NOT_CONFIGURED, res.errorCode)
    }
}
