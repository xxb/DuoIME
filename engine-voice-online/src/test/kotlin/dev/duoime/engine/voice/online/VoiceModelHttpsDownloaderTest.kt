// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceModelHttpsDownloaderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun publicApiAlwaysRejectsCleartextHttpEvenOnLoopback() = runTest {
        val entry = VoiceModelHttpsDownloader.PARAFORMER_ZH.copy(
            tokensFile = VoiceModelHttpsDownloader.PARAFORMER_ZH.tokensFile.copy(
                url = "http://127.0.0.1:9999/tokens.txt"
            )
        )
        val dest = File(tempFolder.root, "http_rejected")
        val res = VoiceModelHttpsDownloader.downloadModelFiles(entry, dest)
        assertTrue(res is VoiceDownloadResult.Failure)
        assertEquals(VoiceDownloadFailureReason.UNSAFE_URL, (res as VoiceDownloadResult.Failure).reason)
        assertFalse(dest.exists())
    }

    @Test
    fun downloaderFollowsRedirectVerifiesSha256AndRejectsMismatchOrOversize() = runTest {
        val tokensBytes = "tok0 0\ntok1 1\n".toByteArray()
        val modelBytes = ByteArray(1024) { idx -> (idx and 0x7F).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect/tokens.txt") { ex ->
            ex.responseHeaders.add("Location", "/files/tokens.txt")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/files/tokens.txt") { ex ->
            ex.sendResponseHeaders(200, tokensBytes.size.toLong())
            ex.responseBody.use { it.write(tokensBytes) }
        }
        server.createContext("/files/model.int8.onnx") { ex ->
            ex.sendResponseHeaders(200, modelBytes.size.toLong())
            ex.responseBody.use { it.write(modelBytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val validEntry = VoiceDownloadCatalogEntry(
                id = VoiceDownloadableModelId.PARAFORMER_ZH,
                displayName = "TestModel",
                pinnedCommit = "test",
                requiresFunAsrLicenseConsent = false,
                modelFile = VoiceDownloadFileSpec(
                    targetFileName = "model.onnx",
                    url = "$base/files/model.int8.onnx",
                    sha256Hex = sha256Hex(modelBytes),
                    expectedSizeBytes = modelBytes.size.toLong(),
                    maxBytes = 4096L
                ),
                tokensFile = VoiceDownloadFileSpec(
                    targetFileName = "tokens.txt",
                    url = "$base/redirect/tokens.txt",
                    sha256Hex = sha256Hex(tokensBytes),
                    expectedSizeBytes = tokensBytes.size.toLong(),
                    maxBytes = 4096L
                )
            )
            val progressList = mutableListOf<VoiceDownloadProgress>()
            val okDir = File(tempFolder.root, "dl_ok")
            val ok = VoiceModelHttpsDownloader.downloadModelFilesInternal(
                entry = validEntry,
                destDir = okDir,
                onProgress = { progressList += it },
                ioDispatcher = Dispatchers.IO,
                allowLocalHttpForTesting = true
            )
            assertTrue("Expected download success, got $ok", ok is VoiceDownloadResult.Success)
            val success = ok as VoiceDownloadResult.Success
            assertEquals(modelBytes.size.toLong(), success.modelFile.length())
            assertEquals(tokensBytes.size.toLong(), success.tokensFile.length())
            assertTrue(progressList.isNotEmpty())
            assertEquals(1.0f, progressList.last().fraction, 1e-4f)

            // SHA-256 mismatch wipes staging dir
            val badShaEntry = validEntry.copy(
                modelFile = validEntry.modelFile.copy(sha256Hex = "0".repeat(64))
            )
            val badShaDir = File(tempFolder.root, "dl_bad_sha")
            val badSha = VoiceModelHttpsDownloader.downloadModelFilesInternal(
                entry = badShaEntry,
                destDir = badShaDir,
                onProgress = {},
                ioDispatcher = Dispatchers.IO,
                allowLocalHttpForTesting = true
            )
            assertTrue(badSha is VoiceDownloadResult.Failure)
            assertEquals(
                VoiceDownloadFailureReason.SHA256_MISMATCH,
                (badSha as VoiceDownloadResult.Failure).reason
            )
            assertFalse("Staging dir must be cleaned on SHA-256 mismatch", badShaDir.exists())

            // Exceeding byte cap fails closed and cleans up staging dir
            val tinyCapEntry = validEntry.copy(
                modelFile = validEntry.modelFile.copy(maxBytes = 256L)
            )
            val capDir = File(tempFolder.root, "dl_cap")
            val capRes = VoiceModelHttpsDownloader.downloadModelFilesInternal(
                entry = tinyCapEntry,
                destDir = capDir,
                onProgress = {},
                ioDispatcher = Dispatchers.IO,
                allowLocalHttpForTesting = true
            )
            assertTrue(capRes is VoiceDownloadResult.Failure)
            assertEquals(
                VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
                (capRes as VoiceDownloadResult.Failure).reason
            )
            assertFalse("Staging dir must be cleaned on size cap breach", capDir.exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun senseVoiceDownloadRequiresExplicitLicenseConsentBeforeNetworkIo() = runTest {
        val dest = File(tempFolder.root, "consent_blocked")
        val res = VoiceModelHttpsDownloader.downloadModelFiles(
            entry = VoiceModelHttpsDownloader.SENSE_VOICE_SMALL,
            destDir = dest,
            licenseConsentAccepted = false
        )
        assertTrue("Expected CONSENT_REQUIRED failure, got $res", res is VoiceDownloadResult.Failure)
        assertEquals(VoiceDownloadFailureReason.CONSENT_REQUIRED, (res as VoiceDownloadResult.Failure).reason)
        assertFalse("Staging dir must not be created when consent is missing", dest.exists())
    }

    @Test
    fun cancellingMidDownloadDeletesStagingDirectoryCleanly() = runBlocking {
        val tokensBytes = "tok0 0\n".toByteArray()
        val startedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/files/tokens.txt") { ex ->
            ex.sendResponseHeaders(200, tokensBytes.size.toLong())
            ex.responseBody.use { it.write(tokensBytes) }
        }
        server.createContext("/files/slow-model.onnx") { ex ->
            ex.sendResponseHeaders(200, 1024L * 1024L)
            try {
                ex.responseBody.write(ByteArray(4096) { 1 })
                ex.responseBody.flush()
                startedLatch.countDown()
                releaseLatch.await(15, TimeUnit.SECONDS)
            } catch (_: Exception) {
                // Expected when client disconnects on cancellation
            } finally {
                ex.close()
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val entry = VoiceDownloadCatalogEntry(
                id = VoiceDownloadableModelId.SENSE_VOICE_SMALL,
                displayName = "SlowModel",
                pinnedCommit = "test",
                requiresFunAsrLicenseConsent = true,
                modelFile = VoiceDownloadFileSpec(
                    targetFileName = "model.onnx",
                    url = "$base/files/slow-model.onnx",
                    sha256Hex = "a".repeat(64),
                    expectedSizeBytes = 1024L * 1024L,
                    maxBytes = 2L * 1024L * 1024L
                ),
                tokensFile = VoiceDownloadFileSpec(
                    targetFileName = "tokens.txt",
                    url = "$base/files/tokens.txt",
                    sha256Hex = sha256Hex(tokensBytes),
                    expectedSizeBytes = tokensBytes.size.toLong(),
                    maxBytes = 4096L
                )
            )
            val stagingDir = File(tempFolder.root, "dl_cancel")
            val job = async(Dispatchers.IO) {
                VoiceModelHttpsDownloader.downloadModelFilesInternal(
                    entry = entry,
                    destDir = stagingDir,
                    licenseConsentAccepted = true,
                    onProgress = {},
                    ioDispatcher = Dispatchers.IO,
                    allowLocalHttpForTesting = true
                )
            }
            assertTrue("Expected slow download to start", startedLatch.await(5, TimeUnit.SECONDS))
            val cancelStartNs = System.nanoTime()
            job.cancel()
            try {
                job.await()
            } catch (_: CancellationException) {
                // Expected
            }
            val elapsedMs = (System.nanoTime() - cancelStartNs) / 1_000_000L
            assertTrue("Cancelled download must disconnect promptly (< 2500ms, got ${elapsedMs}ms)", elapsedMs < 2_500L)
            assertFalse("Staging dir must be deleted on cancellation", stagingDir.exists())
        } finally {
            releaseLatch.countDown()
            server.stop(0)
        }
    }
}
