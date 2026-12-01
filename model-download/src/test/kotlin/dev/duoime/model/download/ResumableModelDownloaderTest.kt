// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.model.download

import com.sun.net.httpserver.HttpServer
import dev.duoime.core.model.catalog.ModelArtifactSpec
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.ModelCatalogEntry
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumableModelDownloaderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildEntry(
        baseUrl: String,
        modelBytes: ByteArray,
        dictBytes: ByteArray,
        requiresConsent: Boolean = false,
        maxModelBytes: Long = 1024L * 1024L,
        modelShaOverride: String? = null
    ): ModelCatalogEntry = ModelCatalogEntry(
        modelId = "test-model",
        version = "v1",
        capability = ModelCapability.HANDWRITING,
        adapterId = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
        displayName = "Test Model",
        sizeBytes = (modelBytes.size + dictBytes.size).toLong(),
        licenseId = ModelCatalog.LICENSE_APACHE_2_0,
        requiresUpfrontConsent = requiresConsent,
        artifacts = listOf(
            ModelArtifactSpec(
                targetFileName = "model.onnx",
                url = "$baseUrl/model.onnx",
                sha256Hex = modelShaOverride ?: sha256Hex(modelBytes),
                expectedSizeBytes = modelBytes.size.toLong(),
                maxBytes = maxModelBytes
            ),
            ModelArtifactSpec(
                targetFileName = "dict.txt",
                url = "$baseUrl/dict.txt",
                sha256Hex = sha256Hex(dictBytes),
                expectedSizeBytes = dictBytes.size.toLong(),
                maxBytes = 64L * 1024L
            )
        )
    )

    @Test
    fun policyRejectsCleartextHttpAndHttpsToHttpDowngradeRedirects() = runTest {
        assertTrue(
            ModelDownloadPolicy.validateUrl("https://huggingface.co/model.onnx") is ModelDownloadUrlValidation.Valid
        )
        assertTrue(
            ModelDownloadPolicy.validateUrl("http://127.0.0.1:8080/model.onnx") is ModelDownloadUrlValidation.Invalid
        )

        val httpsOrigin = (
            ModelDownloadPolicy.validateUrl(
                "https://example.com/a"
            ) as ModelDownloadUrlValidation.Valid
            ).uri
        assertTrue(
            ModelDownloadPolicy.resolveRedirectInternal(
                currentUri = httpsOrigin,
                locationHeader = "http://127.0.0.1/downgrade",
                allowLocalHttpForTesting = true
            ) is ModelDownloadUrlValidation.Invalid
        )

        val dest = File(tempFolder.root, "unsafe_url")
        val entry = ModelCatalog.PPOCRV5_HANDWRITING.copy(
            artifacts = listOf(
                ModelCatalog.PPOCRV5_HANDWRITING.artifacts.first().copy(url = "http://127.0.0.1:9999/model.onnx")
            )
        )
        val res = ResumableModelDownloader.downloadCatalogEntry(entry, dest)
        assertTrue(res is ModelDownloadResult.Failure)
        assertEquals(ModelDownloadFailureReason.UNSAFE_URL, (res as ModelDownloadResult.Failure).reason)
    }

    @Test
    fun consentGateFailsBeforeNetworkIo() = runTest {
        val dest = File(tempFolder.root, "consent")
        val res = ResumableModelDownloader.downloadCatalogEntry(
            entry = ModelCatalog.SENSE_VOICE_SMALL,
            destDir = dest,
            licenseConsentAccepted = false
        )
        assertTrue(res is ModelDownloadResult.Failure)
        assertEquals(ModelDownloadFailureReason.CONSENT_REQUIRED, (res as ModelDownloadResult.Failure).reason)
        assertFalse(dest.exists())
    }

    @Test
    fun freshDownloadVerifiesSha256AndSkipsReDownloadWhenAlreadyVerified() = runTest {
        val modelBytes = ByteArray(8192) { idx -> (idx * 7 and 0xFF).toByte() }
        val dictBytes = "一\n二\n三\n".toByteArray()
        val requestCount = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.onnx") { ex ->
            requestCount.incrementAndGet()
            ex.responseHeaders.add("ETag", "\"v1-etag\"")
            ex.sendResponseHeaders(200, modelBytes.size.toLong())
            ex.responseBody.use { it.write(modelBytes) }
        }
        server.createContext("/dict.txt") { ex ->
            requestCount.incrementAndGet()
            ex.sendResponseHeaders(200, dictBytes.size.toLong())
            ex.responseBody.use { it.write(dictBytes) }
        }
        server.start()
        try {
            val entry = buildEntry("http://127.0.0.1:${server.address.port}", modelBytes, dictBytes)
            val dest = File(tempFolder.root, "fresh")
            val progress = mutableListOf<ModelDownloadProgress>()

            val first = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest,
                onProgress = { progress += it },
                allowLocalHttpForTesting = true
            )
            assertTrue("Expected success, got $first", first is ModelDownloadResult.Success)
            assertEquals(2, requestCount.get())
            assertTrue(progress.isNotEmpty())
            assertEquals(1.0f, progress.last().fraction, 1e-4f)
            assertArrayEquals(modelBytes, File(dest, "model.onnx").readBytes())

            // Second call verifies already-downloaded files locally with zero HTTP requests
            val second = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest,
                allowLocalHttpForTesting = true
            )
            assertTrue(second is ModelDownloadResult.Success)
            assertEquals(2, requestCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun interruptedTransferResumesWithRangeAndIfRangeReturning206() = runTest {
        val modelBytes = ByteArray(16_384) { idx -> (idx * 13 and 0xFF).toByte() }
        val dictBytes = "字\n詞\n".toByteArray()
        val attempt = AtomicInteger(0)
        val seenRange = AtomicReference<String?>(null)
        val seenIfRange = AtomicReference<String?>(null)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.onnx") { ex ->
            val currentAttempt = attempt.incrementAndGet()
            val reqRange = ex.requestHeaders.getFirst("Range")
            val reqIfRange = ex.requestHeaders.getFirst("If-Range")
            if (currentAttempt == 1) {
                ex.responseHeaders.add("ETag", "\"etag-abc\"")
                ex.sendResponseHeaders(200, modelBytes.size.toLong())
                // Write only first 4096 bytes then drop connection cleanly via chunked/short close
                ex.responseBody.write(modelBytes, 0, 4096)
                ex.responseBody.flush()
                ex.close()
            } else {
                seenRange.set(reqRange)
                seenIfRange.set(reqIfRange)
                val start = reqRange?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                val tail = modelBytes.copyOfRange(start, modelBytes.size)
                ex.responseHeaders.add("ETag", "\"etag-abc\"")
                ex.responseHeaders.add("Content-Range", "bytes $start-${modelBytes.size - 1}/${modelBytes.size}")
                ex.sendResponseHeaders(206, tail.size.toLong())
                ex.responseBody.use { it.write(tail) }
            }
        }
        server.createContext("/dict.txt") { ex ->
            ex.sendResponseHeaders(200, dictBytes.size.toLong())
            ex.responseBody.use { it.write(dictBytes) }
        }
        server.start()
        try {
            val entry = buildEntry("http://127.0.0.1:${server.address.port}", modelBytes, dictBytes)
            val dest = File(tempFolder.root, "resume_206")

            val firstFail = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest,
                preservePartialOnInterrupt = true,
                allowLocalHttpForTesting = true
            )
            assertTrue(
                "First interrupted transfer should fail cleanly, got $firstFail",
                firstFail is ModelDownloadResult.Failure
            )
            assertEquals(ModelDownloadFailureReason.NETWORK_ERROR, (firstFail as ModelDownloadResult.Failure).reason)
            val partFile = File(dest, "model.onnx.part")
            val metaFile = File(dest, "model.onnx.part.meta")
            assertTrue("Partial file must be preserved", partFile.isFile && partFile.length() == 4096L)
            assertEquals("\"etag-abc\"", metaFile.readText().trim())

            val resumed = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest,
                preservePartialOnInterrupt = true,
                allowLocalHttpForTesting = true
            )
            assertTrue("Expected resumed download to succeed, got $resumed", resumed is ModelDownloadResult.Success)
            assertEquals("bytes=4096-", seenRange.get())
            assertEquals("\"etag-abc\"", seenIfRange.get())
            assertArrayEquals(modelBytes, File(dest, "model.onnx").readBytes())
            assertFalse(partFile.exists())
            assertFalse(metaFile.exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun etagChangeAnd416RestartCleanlyFromZero() = runTest {
        val modelBytes = ByteArray(4096) { idx -> (idx * 5 and 0xFF).toByte() }
        val dictBytes = "測\n試\n".toByteArray()
        val mode = AtomicInteger(0) // 0 = return 200 on ETag change; 1 = return 416 then 200

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.onnx") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (mode.get() == 1 && range != null) {
                ex.sendResponseHeaders(416, -1)
                ex.close()
            } else {
                ex.responseHeaders.add("ETag", "\"new-etag\"")
                ex.sendResponseHeaders(200, modelBytes.size.toLong())
                ex.responseBody.use { it.write(modelBytes) }
            }
        }
        server.createContext("/dict.txt") { ex ->
            ex.sendResponseHeaders(200, dictBytes.size.toLong())
            ex.responseBody.use { it.write(dictBytes) }
        }
        server.start()
        try {
            val entry = buildEntry("http://127.0.0.1:${server.address.port}", modelBytes, dictBytes)

            // Case A: Server ignores If-Range mismatch and returns 200 full body -> overwrites cleanly
            val dest200 = File(tempFolder.root, "etag_change_200").apply { mkdirs() }
            File(dest200, "model.onnx.part").writeBytes(ByteArray(1234) { 0x55 })
            File(dest200, "model.onnx.part.meta").writeText("\"old-etag\"")
            val res200 = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest200,
                allowLocalHttpForTesting = true
            )
            assertTrue("Expected 200 restart success, got $res200", res200 is ModelDownloadResult.Success)
            assertArrayEquals(modelBytes, File(dest200, "model.onnx").readBytes())

            // Case B: Server returns 416 -> deletes stale part & retries once from 0
            mode.set(1)
            val dest416 = File(tempFolder.root, "retry_416").apply { mkdirs() }
            File(dest416, "model.onnx.part").writeBytes(ByteArray(9000) { 0x11 })
            val res416 = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = entry,
                destDir = dest416,
                allowLocalHttpForTesting = true
            )
            assertTrue("Expected 416 retry success, got $res416", res416 is ModelDownloadResult.Success)
            assertArrayEquals(modelBytes, File(dest416, "model.onnx").readBytes())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun shaMismatchAndOversizeAlwaysDeleteCorruptPartialEvenWhenPreserving() = runTest {
        val modelBytes = ByteArray(2048) { idx -> (idx and 0x7F).toByte() }
        val dictBytes = "字\n".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.onnx") { ex ->
            ex.responseHeaders.add("ETag", "\"corrupt\"")
            ex.sendResponseHeaders(200, modelBytes.size.toLong())
            ex.responseBody.use { it.write(modelBytes) }
        }
        server.createContext("/dict.txt") { ex ->
            ex.sendResponseHeaders(200, dictBytes.size.toLong())
            ex.responseBody.use { it.write(dictBytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val badShaDest = File(tempFolder.root, "bad_sha")
            val badSha = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = buildEntry(base, modelBytes, dictBytes, modelShaOverride = "0".repeat(64)),
                destDir = badShaDest,
                preservePartialOnInterrupt = true,
                allowLocalHttpForTesting = true
            )
            assertEquals(ModelDownloadFailureReason.SHA256_MISMATCH, (badSha as ModelDownloadResult.Failure).reason)
            assertFalse("Corrupt .part must always be deleted", File(badShaDest, "model.onnx.part").exists())
            assertFalse(File(badShaDest, "model.onnx.part.meta").exists())

            val capDest = File(tempFolder.root, "cap_exceeded")
            val capRes = ResumableModelDownloader.downloadCatalogEntryInternal(
                entry = buildEntry(base, modelBytes, dictBytes, maxModelBytes = 512L),
                destDir = capDest,
                preservePartialOnInterrupt = true,
                allowLocalHttpForTesting = true
            )
            assertEquals(ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED, (capRes as ModelDownloadResult.Failure).reason)
            assertFalse(File(capDest, "model.onnx.part").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cooperativeCancellationDisconnectsPromptlyAndRespectsPreserveFlag() = runBlocking {
        val bytesReceivedLatch = CountDownLatch(1)
        val release = CountDownLatch(1)
        val modelBytes = ByteArray(1024 * 1024) { 1 }
        val dictBytes = "字\n".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.onnx") { ex ->
            ex.responseHeaders.add("ETag", "\"slow-etag\"")
            ex.sendResponseHeaders(200, modelBytes.size.toLong())
            try {
                ex.responseBody.write(ByteArray(140 * 1024) { 2 })
                ex.responseBody.flush()
                release.await(15, TimeUnit.SECONDS)
            } catch (_: Exception) {
                // Expected on socket disconnect
            } finally {
                ex.close()
            }
        }
        server.createContext("/dict.txt") { ex ->
            ex.sendResponseHeaders(200, dictBytes.size.toLong())
            ex.responseBody.use { it.write(dictBytes) }
        }
        server.start()
        try {
            val entry = buildEntry("http://127.0.0.1:${server.address.port}", modelBytes, dictBytes)
            val destPreserve = File(tempFolder.root, "cancel_preserve")
            val job = async(Dispatchers.IO) {
                ResumableModelDownloader.downloadCatalogEntryInternal(
                    entry = entry,
                    destDir = destPreserve,
                    preservePartialOnInterrupt = true,
                    onProgress = { progress ->
                        if (progress.bytesDownloaded >= 4096L) {
                            bytesReceivedLatch.countDown()
                        }
                    },
                    allowLocalHttpForTesting = true
                )
            }
            assertTrue(bytesReceivedLatch.await(5, TimeUnit.SECONDS))
            val startNs = System.nanoTime()
            job.cancel()
            try {
                job.await()
            } catch (_: CancellationException) {
                // Expected
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Cancel took too long: ${elapsedMs}ms", elapsedMs < 2_500L)
            assertTrue("Partial file should remain for resume", File(destPreserve, "model.onnx.part").length() >= 4096L)
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
