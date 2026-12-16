// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import ai.onnxruntime.OnnxJavaType
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognizerStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceDecoderAndRecognizerTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun voiceTokensParsesExplicitIdsSpaceTokenAndSequentialFallback() {
        val explicit = VoiceTokens.fromLines(
            listOf(
                "<blank> 0",
                "<|zh|> 1",
                "  2",
                "▁hello 3",
                " 4",
                " a 5",
                "测试 6  \r\n"
            )
        )
        assertEquals(7, explicit.size)
        assertEquals("<blank>", explicit.tokenAt(0))
        assertEquals(" ", explicit.tokenAt(2))
        assertEquals("▁hello", explicit.tokenAt(3))
        assertEquals(" ", explicit.tokenAt(4))
        assertEquals(" a", explicit.tokenAt(5))
        assertEquals("测试", explicit.tokenAt(6))
        assertEquals(0, explicit.findId("<blank>"))

        val sequential = VoiceTokens.fromLines(listOf("<blank>", "a", "b"))
        assertEquals(3, sequential.size)
        assertEquals("b", sequential.tokenAt(2))

        // Unbounded huge token ID must be rejected cleanly before allocating Array(maxId + 1)
        var rejectedHugeId = false
        try {
            VoiceTokens.fromLines(listOf("a 500000000"))
        } catch (_: IllegalArgumentException) {
            rejectedHugeId = true
        }
        assertTrue("Expected huge token ID 500000000 to be rejected", rejectedHugeId)
    }

    @Test
    fun voiceModelManifestRoundTripsJsonCleanly() {
        val original = VoiceModelManifest(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            displayName = "SenseVoice-Small",
            modelSizeBytes = 239_233_841L,
            vocabSize = 25_055,
            licenseId = VoiceModelLicenseId.FUNASR_MODEL_LICENSE_V1_1,
            installedAtEpochMs = 1_764_400_000_000L
        )
        val parsed = VoiceModelManifest.parseJson(original.toJson())
        assertEquals(original, parsed)
        assertNull(VoiceModelManifest.parseJson("{}"))
    }

    @Test
    fun voiceOnnxMetadataParsesSenseVoiceAndParaformerAndRejectsBadCmvn() {
        val tokens = VoiceTokens.fromLines((0 until 20).map { "t$it $it" })
        val negMeanCsv = (0 until 560).joinToString(",") { "-1.0" }
        val invStdSpace = (0 until 560).joinToString(" ") { "0.5" }

        val svMeta = VoiceOnnxMetadata.parse(
            customMetadata = mapOf(
                "model_type" to "sense_voice_ctc",
                "vocab_size" to "20",
                "lfr_window_size" to "7",
                "lfr_window_shift" to "6",
                "normalize_samples" to "0",
                "neg_mean" to negMeanCsv,
                "inv_stddev" to invStdSpace,
                "lang_auto" to "0",
                "lang_zh" to "3",
                "lang_en" to "4",
                "with_itn" to "14"
            ),
            inputNames = setOf("x", "x_length", "language", "text_norm"),
            tokens = tokens
        )
        assertNotNull(svMeta)
        assertEquals(VoiceModelArchitecture.SENSE_VOICE_CTC, svMeta!!.architecture)
        assertTrue(svMeta.hasCmvn)
        assertFalse(svMeta.normalizeSamples)

        val pfMeta = VoiceOnnxMetadata.parse(
            customMetadata = mapOf(
                "model_type" to "paraformer",
                "neg_mean" to negMeanCsv,
                "inv_stddev" to invStdSpace
            ),
            inputNames = setOf("speech", "speech_lengths"),
            tokens = tokens
        )
        assertNotNull(pfMeta)
        assertEquals(VoiceModelArchitecture.PARAFORMER, pfMeta!!.architecture)
        assertTrue(pfMeta.hasCmvn)

        val missingCmvn = VoiceOnnxMetadata.parse(
            customMetadata = mapOf("model_type" to "paraformer"),
            inputNames = setOf("speech", "speech_lengths"),
            tokens = tokens
        )
        assertNull(missingCmvn)

        val badCmvn = VoiceOnnxMetadata.parse(
            customMetadata = mapOf("model_type" to "paraformer", "neg_mean" to "1.0,2.0", "inv_stddev" to "1.0,2.0"),
            inputNames = setOf("speech", "speech_lengths"),
            tokens = tokens
        )
        assertNull(badCmvn)
    }

    @Test
    fun senseVoiceCtcDecoderSkipsFourControlTokensCollapsesDuplicatesAndSkipsS2t() {
        val tokens = VoiceTokens.fromLines(
            listOf(
                "<blank> 0",
                "<|zh|> 1",
                "<|NEUTRAL|> 2",
                "<|Speech|> 3",
                "<|withitn|> 4",
                "干 5",
                "扰 6",
                "▁hello 7",
                "▁world 8",
                "<|BGM|> 9"
            )
        )
        // Frames: [1, 1, 0, 2, 3, 4, 0, 5, 5, 6, 9, 7, 0, 8] -> collapsed: [1,2,3,4,5,6,9,7,8]
        val frameIds = intArrayOf(1, 1, 0, 2, 3, 4, 0, 5, 5, 6, 9, 7, 0, 8)
        val vocab = tokens.size
        val logits = FloatArray(frameIds.size * vocab) { -5f }
        for ((t, id) in frameIds.withIndex()) {
            logits[t * vocab + id] = 10f
        }

        val decoded = VoiceTokenDecoder.decodeSenseVoiceCtc(
            logits = logits,
            timeSteps = frameIds.size,
            vocabSize = vocab,
            tokens = tokens,
            blankId = 0
        )
        // Must preserve Simplified "干扰" (NO S2T in decoder) and normalize SentencePiece ▁ spaces.
        assertEquals("干扰 hello world", decoded)
    }

    @Test
    fun paraformerNatDecoderMergesBpeSubwordsStopsAtEosAndSkipsS2t() {
        val tokens = VoiceTokens.fromLines(
            listOf(
                "<blank> 0",
                "<s> 1",
                "</s> 2",
                "干 3",
                "扰 4",
                "hel@@ 5",
                "lo 6",
                "world 7",
                "ignored 8"
            )
        )
        val frameIds = intArrayOf(3, 4, 5, 6, 7, 2, 8)
        val vocab = tokens.size
        val logits = FloatArray(frameIds.size * vocab) { -5f }
        for ((u, id) in frameIds.withIndex()) {
            logits[u * vocab + id] = 10f
        }

        val decoded = VoiceTokenDecoder.decodeParaformerNat(
            logits = logits,
            timeSteps = frameIds.size,
            vocabSize = vocab,
            tokenNum = frameIds.size,
            tokens = tokens,
            eosId = 2
        )
        assertEquals("干扰hello world", decoded)
    }

    @Test
    fun contractValidatorVerifiesSenseVoiceAndParaformerContractsAndSmokeOutputs() {
        val svMeta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            vocabSize = 25_055
        )
        val validSvInputs = mapOf(
            "x" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.FLOAT, longArrayOf(1, -1, 560)),
            "x_length" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT32, longArrayOf(1)),
            "language" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT32, longArrayOf(1)),
            "text_norm" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT32, longArrayOf(1))
        )
        val validSvOutputs = mapOf(
            "logits" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.FLOAT, longArrayOf(1, -1, 25_055))
        )
        assertNull(VoiceOnnxContractValidator.validateTensorContract(svMeta, 25_055, validSvInputs, validSvOutputs))
        assertNull(
            VoiceOnnxContractValidator.validateSenseVoiceSmokeOutput(
                OnnxJavaType.FLOAT,
                longArrayOf(1, 14, 25_055),
                25_055
            )
        )
        assertNotNull(
            VoiceOnnxContractValidator.validateSenseVoiceSmokeOutput(
                OnnxJavaType.FLOAT,
                longArrayOf(1, 10, 25_055),
                25_055
            )
        )

        // Reject INT64 length when INT32 is required
        val wrongIntType = validSvInputs + (
            "x_length" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT64, longArrayOf(1))
            )
        assertNotNull(VoiceOnnxContractValidator.validateTensorContract(svMeta, 25_055, wrongIntType, validSvOutputs))

        val pfMeta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.PARAFORMER,
            modelType = "paraformer",
            vocabSize = 8_404
        )
        val validPfInputs = mapOf(
            "speech" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.FLOAT, longArrayOf(-1, -1, 560)),
            "speech_lengths" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT32, longArrayOf(-1))
        )
        val validPfOutputs = mapOf(
            "logits" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.FLOAT, longArrayOf(-1, -1, 8_404)),
            "token_num" to VoiceOnnxContractValidator.TensorSpec(OnnxJavaType.INT32, longArrayOf(-1))
        )
        assertNull(VoiceOnnxContractValidator.validateTensorContract(pfMeta, 8_404, validPfInputs, validPfOutputs))
        assertNull(
            VoiceOnnxContractValidator.validateParaformerSmokeOutput(
                logitsType = OnnxJavaType.FLOAT,
                logitsShape = longArrayOf(1, 5, 8_404),
                tokenNumType = OnnxJavaType.INT32,
                tokenNumShape = longArrayOf(1),
                expectedVocabSize = 8_404
            )
        )
    }

    @Test
    fun recognizerReturnsNoModelWhenUninstalledAndAutoUnloadsAfterIdleTimeout() = runTest {
        val modelDir = File(tempFolder.root, "voice/user")
        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val idleClosedLatch = CountDownLatch(1)
        val fakeTokens = VoiceTokens.fromLines((0 until 12).map { "tok$it $it" })
        val fakeMeta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            vocabSize = fakeTokens.size
        )

        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 80L,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                object : VoiceInferenceSession {
                    override val metadata: VoiceOnnxMetadata = fakeMeta
                    override val tokens: VoiceTokens = fakeTokens
                    override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String = "干扰测试"

                    override fun close() {
                        closeCount.incrementAndGet()
                        idleClosedLatch.countDown()
                    }
                }
            }
        )

        try {
            // 1. Uninstalled -> NO_MODEL and zero session opens
            val missing = recognizer.recognize(
                VoiceRecognitionRequest(ShortArray(1600) { 1000 }, variant = ChineseVariant.TRADITIONAL)
            )
            assertFalse(missing.isSuccess)
            assertEquals(VoiceErrorCode.NO_MODEL, missing.errorCode)
            assertEquals(VoiceRecognizerStatus.MODEL_NOT_INSTALLED, missing.status)
            assertEquals(0, openCount.get())

            // 2. Install files on disk -> reloadModel() refreshes status WITHOUT eagerly loading ORT
            modelDir.mkdirs()
            File(modelDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(ByteArray(128) { 0x08 })
            File(modelDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(
                (0 until 12).joinToString("\n") { "tok$it $it" }
            )
            assertEquals(VoiceRecognizerStatus.READY, recognizer.reloadModel())
            assertEquals(0, openCount.get())

            // 3. First recognize lazily opens session and returns raw text without S2T
            val ok = recognizer.recognize(
                VoiceRecognitionRequest(ShortArray(3200) { 1200 }, variant = ChineseVariant.TRADITIONAL)
            )
            assertTrue(ok.isSuccess)
            assertEquals("干扰测试", ok.rawText)
            assertEquals(1, openCount.get())

            // 4. Idle timer automatically unloads the session after 80ms
            assertTrue("Expected idle auto-unload to close session", idleClosedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, closeCount.get())

            // 5. Next recognize re-opens lazily and awaitSessionUnload() closes deterministically
            val ok2 = recognizer.recognize(VoiceRecognitionRequest(ShortArray(3200) { 1200 }))
            assertTrue(ok2.isSuccess)
            assertEquals(2, openCount.get())
            assertTrue(recognizer.awaitSessionUnload(2_000L))
            assertEquals(2, closeCount.get())
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun recognizerStreamingFloatBufferRejectsOverflowAndShortBuffers() {
        val tokens = VoiceTokens.fromLines((0 until 12).map { "tok$it $it" })
        val smallBuf = java.nio.FloatBuffer.allocate(16)
        assertEquals("", VoiceTokenDecoder.decodeSenseVoiceCtc(smallBuf, Int.MAX_VALUE, 12, tokens))
        assertEquals("", VoiceTokenDecoder.decodeParaformerNat(smallBuf, Int.MAX_VALUE, 12, 5, tokens))

        // Direct off-heap FloatBuffer helper enforces overflow bounds and supports zero-copy SenseVoice decoding
        assertNull(VoiceOnnxContractValidator.allocateDirectFloatBuffer(0L))
        assertNull(VoiceOnnxContractValidator.allocateDirectFloatBuffer(Int.MAX_VALUE.toLong()))
        val directBuf = VoiceOnnxContractValidator.allocateDirectFloatBuffer(6L * 12L)
        assertNotNull(directBuf)
        assertTrue("Expected off-heap direct FloatBuffer", directBuf!!.isDirect)
        val ids = intArrayOf(1, 2, 3, 4, 5, 6)
        for ((t, id) in ids.withIndex()) {
            for (v in 0 until 12) {
                directBuf.put(t * 12 + v, if (v == id) 10f else -5f)
            }
        }
        directBuf.rewind()
        assertEquals("tok5tok6", VoiceTokenDecoder.decodeSenseVoiceCtc(directBuf, 6, 12, tokens))
    }

    @Test
    fun recognizerRejectsMismatchedSampleRateAndPreservesStatusOnReloadTimeout() = runTest {
        val modelDir = File(tempFolder.root, "voice_sr/user").apply { mkdirs() }
        File(modelDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(ByteArray(128) { 0x08 })
        File(modelDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(
            (0 until 12).joinToString("\n") { "tok$it $it" }
        )
        val openCount = AtomicInteger(0)
        val inferenceStarted = CountDownLatch(1)
        val releaseInference = CountDownLatch(1)
        val fakeTokens = VoiceTokens.fromLines((0 until 12).map { "tok$it $it" })
        val fakeMeta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            vocabSize = fakeTokens.size
        )

        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 0L,
            reloadAwaitMs = 200L,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                object : VoiceInferenceSession {
                    override val metadata: VoiceOnnxMetadata = fakeMeta
                    override val tokens: VoiceTokens = fakeTokens
                    override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String {
                        inferenceStarted.countDown()
                        releaseInference.await(2, TimeUnit.SECONDS)
                        return "测试"
                    }

                    override fun close() = Unit
                }
            }
        )

        try {
            // 1. Mismatched sample rate fails closed without opening ORT session
            val badRate = recognizer.recognize(
                VoiceRecognitionRequest(ShortArray(1600) { 500 }, sampleRateHz = 8_000)
            )
            assertFalse(badRate.isSuccess)
            assertEquals(VoiceErrorCode.RECOGNITION_FAILED, badRate.errorCode)
            assertTrue(badRate.errorDetail.orEmpty().contains("16000"))
            assertEquals(0, openCount.get())

            // 2. reloadModel() TimeoutException while worker is busy must NOT clobber status to ERROR
            assertEquals(VoiceRecognizerStatus.READY, recognizer.reloadModel())
            val workerThread = Thread {
                kotlinx.coroutines.runBlocking {
                    recognizer.recognize(VoiceRecognitionRequest(ShortArray(3200) { 1000 }))
                }
            }.apply { start() }
            assertTrue(inferenceStarted.await(2, TimeUnit.SECONDS))

            val statusDuringTimeout = recognizer.reloadModel()
            assertEquals(VoiceRecognizerStatus.READY, statusDuringTimeout)
            assertEquals(VoiceRecognizerStatus.READY, recognizer.status)

            releaseInference.countDown()
            workerThread.join(2_000L)
            assertTrue(recognizer.awaitSessionUnload(2_000L))
            assertEquals(VoiceRecognizerStatus.READY, recognizer.status)
        } finally {
            releaseInference.countDown()
            recognizer.close()
        }
    }

    @Test
    fun threadScalingAndWarmUpSessionAreBoundedIdempotentAndIdleSafe() {
        assertEquals(2, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(1))
        assertEquals(2, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(2))
        assertEquals(2, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(4))
        assertEquals(3, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(6))
        assertEquals(4, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(8))
        assertEquals(4, VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(16))

        val modelDir = File(tempFolder.root, "voice/warmup").apply { mkdirs() }
        File(modelDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(ByteArray(64) { 0x05 })
        File(modelDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText("a 0\nb 1\n")

        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val openedLatch = CountDownLatch(1)
        val idleClosedLatch = CountDownLatch(1)
        val fakeTokens = VoiceTokens.fromLines(listOf("a 0", "b 1"))
        val fakeMeta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            vocabSize = fakeTokens.size
        )
        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 200L,
            warmUpIdleUnloadMs = 60L,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                openedLatch.countDown()
                object : VoiceInferenceSession {
                    override val metadata: VoiceOnnxMetadata = fakeMeta
                    override val tokens: VoiceTokens = fakeTokens
                    override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String = "ok"
                    override fun close() {
                        closeCount.incrementAndGet()
                        idleClosedLatch.countDown()
                    }
                }
            }
        )

        recognizer.warmUpSession()
        assertTrue("warmUpSession must open session on worker", openedLatch.await(2, TimeUnit.SECONDS))
        // Repeated warmUpSession refreshes idle timer cleanly without reopening
        recognizer.warmUpSession()
        assertTrue(
            "warmUpSession should be idempotent and auto-unload when idle",
            idleClosedLatch.await(2, TimeUnit.SECONDS)
        )
        assertEquals(1, openCount.get())
        assertEquals(1, closeCount.get())

        recognizer.close()
        recognizer.warmUpSession()
        assertEquals(1, openCount.get())

        // cancelWarmUp() cancels in-flight warm-up immediately upon session open
        val cancelOpenCount = AtomicInteger(0)
        val cancelCloseLatch = CountDownLatch(1)
        val openerStarted = CountDownLatch(1)
        val releaseOpener = CountDownLatch(1)
        val cancelable = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 5_000L,
            warmUpIdleUnloadMs = 5_000L,
            sessionOpener = { _, _ ->
                cancelOpenCount.incrementAndGet()
                openerStarted.countDown()
                releaseOpener.await(2, TimeUnit.SECONDS)
                object : VoiceInferenceSession {
                    override val metadata: VoiceOnnxMetadata = fakeMeta
                    override val tokens: VoiceTokens = fakeTokens
                    override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String = "ok"
                    override fun close() {
                        cancelCloseLatch.countDown()
                    }
                }
            }
        )
        cancelable.warmUpSession()
        assertTrue(openerStarted.await(2, TimeUnit.SECONDS))
        cancelable.cancelWarmUp()
        releaseOpener.countDown()
        assertTrue(
            "In-flight warmUpSession must close immediately when cancelled before use",
            cancelCloseLatch.await(2, TimeUnit.SECONDS)
        )
        assertEquals(1, cancelOpenCount.get())
        cancelable.close()
    }

    @Test
    fun warmUpRepeatedCallsKeepWarmUpTimeoutUntilRecognized() {
        val modelDir = createTempVoiceModelDir("voice/warmup_repeat")
        val openCount = AtomicInteger(0)
        val openedLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 10_000L,
            warmUpIdleUnloadMs = 80L,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                openedLatch.countDown()
                fakeVoiceSession(closedLatch = closedLatch)
            }
        )
        try {
            recognizer.warmUpSession()
            assertTrue(openedLatch.await(2, TimeUnit.SECONDS))
            // Repeating warmUpSession without recognition must keep warmUpIdleUnloadMs (80ms), not 10s
            recognizer.warmUpSession()
            assertTrue(
                "Repeated warmUpSession without recognize() must stay on short warmUpIdleUnloadMs",
                closedLatch.await(1_500, TimeUnit.MILLISECONDS)
            )
            assertEquals(1, openCount.get())
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun cancelWarmUpClosesCompletedWarmUpOnlySessionPromptly() {
        val modelDir = createTempVoiceModelDir("voice/warmup_cancel_completed")
        val closedLatch = CountDownLatch(1)
        val openedLatch = CountDownLatch(1)
        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 10_000L,
            warmUpIdleUnloadMs = 10_000L,
            sessionOpener = { _, _ ->
                openedLatch.countDown()
                fakeVoiceSession(closedLatch = closedLatch)
            }
        )
        try {
            recognizer.warmUpSession()
            assertTrue(openedLatch.await(2, TimeUnit.SECONDS))
            while (recognizer.status != VoiceRecognizerStatus.READY) {
                Thread.yield()
            }
            Thread.sleep(30)
            recognizer.cancelWarmUp()
            assertTrue(
                "Completed warm-up-only session must close promptly on cancelWarmUp()",
                closedLatch.await(1_500, TimeUnit.MILLISECONDS)
            )
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun cancelWarmUpPreservesSessionAlreadyConsumedByRecognize() {
        val modelDir = createTempVoiceModelDir("voice/warmup_cancel_consumed")
        val openCount = AtomicInteger(0)
        val openedLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val recognizer = OnnxVoiceRecognizer(
            modelDirProvider = { modelDir },
            idleUnloadMs = 10_000L,
            warmUpIdleUnloadMs = 10_000L,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                openedLatch.countDown()
                fakeVoiceSession(closedLatch = closedLatch)
            }
        )
        try {
            recognizer.warmUpSession()
            assertTrue(openedLatch.await(2, TimeUnit.SECONDS))
            val first = kotlinx.coroutines.runBlocking {
                recognizer.recognize(
                    VoiceRecognitionRequest(ShortArray(1600) { 1000 }, 16_000, VoiceLanguageHint.AUTO)
                )
            }
            assertTrue(first.isSuccess)
            recognizer.cancelWarmUp()
            val second = kotlinx.coroutines.runBlocking {
                recognizer.recognize(
                    VoiceRecognitionRequest(ShortArray(1600) { 1000 }, 16_000, VoiceLanguageHint.AUTO)
                )
            }
            assertTrue(second.isSuccess)
            assertEquals(1L, closedLatch.count)
            assertEquals(1, openCount.get())
        } finally {
            recognizer.close()
        }
    }

    private fun createTempVoiceModelDir(relativePath: String): File {
        return File(tempFolder.root, relativePath).apply {
            mkdirs()
            File(this, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(ByteArray(64) { 0x05 })
            File(this, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(
                (0 until 12).joinToString("\n") { "tok$it $it" }
            )
        }
    }

    private fun fakeVoiceSession(closedLatch: CountDownLatch): VoiceInferenceSession {
        val tokens = VoiceTokens.fromLines((0 until 12).map { "tok$it $it" })
        val meta = VoiceOnnxMetadata(
            architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
            modelType = "sense_voice_ctc",
            vocabSize = tokens.size
        )
        return object : VoiceInferenceSession {
            override val metadata: VoiceOnnxMetadata = meta
            override val tokens: VoiceTokens = tokens
            override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String = "ok"
            override fun close() {
                closedLatch.countDown()
            }
        }
    }
}
