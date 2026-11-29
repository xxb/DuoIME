// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.Collections

/**
 * Pure-JVM + ORT contract verifier and `[1, 10, 560]` smoke-probe runner for SenseVoice-Small
 * (`sense_voice_ctc`) and Paraformer-zh (`paraformer`) offline ONNX models.
 */
internal object VoiceOnnxContractValidator {
    private const val RANK_3: Int = 3
    private const val RANK_1: Int = 1
    private const val MAX_DIRECT_FLOAT_ELEMENTS: Long = (Int.MAX_VALUE.toLong() - 32L) / Float.SIZE_BYTES

    internal fun allocateDirectFloatBuffer(elementCount: Long): FloatBuffer? {
        if (elementCount <= 0L || elementCount > MAX_DIRECT_FLOAT_ELEMENTS) return null
        val byteCount = (elementCount * Float.SIZE_BYTES).toInt()
        return ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    internal fun resolveLogitsOutputName(outputNames: Set<String>): String =
        if ("logits" in outputNames) "logits" else outputNames.firstOrNull() ?: "logits"

    internal data class TensorSpec(
        val type: OnnxJavaType?,
        val shape: LongArray?
    )

    internal fun inspectSessionContract(
        session: OrtSession,
        metadata: VoiceOnnxMetadata,
        tokens: VoiceTokens
    ): String? {
        val inputs = session.inputInfo.mapValues { (_, node) ->
            val info = node.info as? TensorInfo
            TensorSpec(info?.type, info?.shape)
        }
        val outputs = session.outputInfo.mapValues { (_, node) ->
            val info = node.info as? TensorInfo
            TensorSpec(info?.type, info?.shape)
        }
        return validateTensorContract(metadata, tokens.size, inputs, outputs)
    }

    internal fun validateTensorContract(
        metadata: VoiceOnnxMetadata,
        vocabSize: Int,
        inputs: Map<String, TensorSpec>,
        outputs: Map<String, TensorSpec>
    ): String? {
        if (vocabSize < VoiceTokens.MIN_TOKEN_COUNT) {
            return "Invalid vocabulary size: $vocabSize"
        }
        if (metadata.vocabSize != vocabSize) {
            return "ONNX metadata vocab_size ${metadata.vocabSize} does not match tokens.txt ($vocabSize)"
        }
        return when (metadata.architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC ->
                validateSenseVoiceContract(metadata, vocabSize, inputs, outputs)
            VoiceModelArchitecture.PARAFORMER ->
                validateParaformerContract(metadata, vocabSize, inputs, outputs)
        }
    }

    internal fun validateSenseVoiceSmokeOutput(
        outputType: OnnxJavaType?,
        outputShape: LongArray?,
        expectedVocabSize: Int,
        probeFrames: Int = VoiceOfflineEngineMetadata.SMOKE_PROBE_FRAMES
    ): String? {
        val expectedSteps = (probeFrames + VoiceOfflineEngineMetadata.SENSE_VOICE_PREFIX_FRAMES).toLong()
        return when {
            outputType != OnnxJavaType.FLOAT ->
                "SenseVoice probe logits type must be FLOAT, got $outputType"
            outputShape == null || outputShape.size != RANK_3 ->
                "SenseVoice probe logits rank must be 3, got ${outputShape?.size ?: 0}"
            outputShape[0] != 1L ->
                "SenseVoice probe logits batch must be 1, got ${outputShape[0]}"
            outputShape[1] != expectedSteps ->
                "SenseVoice probe logits time dim must be $expectedSteps, got ${outputShape[1]}"
            outputShape[2] != expectedVocabSize.toLong() ->
                "SenseVoice probe logits vocab ${outputShape[2]} does not match tokens.txt ($expectedVocabSize)"
            else -> null
        }
    }

    internal fun validateParaformerSmokeOutput(
        logitsType: OnnxJavaType?,
        logitsShape: LongArray?,
        tokenNumType: OnnxJavaType?,
        tokenNumShape: LongArray?,
        expectedVocabSize: Int
    ): String? = when {
        logitsType != OnnxJavaType.FLOAT ->
            "Paraformer probe logits type must be FLOAT, got $logitsType"
        logitsShape == null || logitsShape.size != RANK_3 ->
            "Paraformer probe logits rank must be 3, got ${logitsShape?.size ?: 0}"
        logitsShape[0] != 1L ->
            "Paraformer probe logits batch must be 1, got ${logitsShape[0]}"
        logitsShape[2] != expectedVocabSize.toLong() ->
            "Paraformer probe logits vocab ${logitsShape[2]} does not match tokens.txt ($expectedVocabSize)"
        tokenNumType != OnnxJavaType.INT32 && tokenNumType != OnnxJavaType.INT64 ->
            "Paraformer probe token_num type must be INT32/INT64, got $tokenNumType"
        tokenNumShape == null || tokenNumShape.size != RANK_1 || tokenNumShape[0] != 1L ->
            "Paraformer probe token_num shape must be [1], got ${tokenNumShape?.contentToString()}"
        else -> null
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun validateModelFiles(modelFile: File, tokensFile: File): VoiceModelValidationResult {
        if (!VoiceModelWorkspaceManager.isPlausibleOnnxFile(modelFile)) {
            return VoiceModelValidationResult.Invalid("Invalid ONNX model file")
        }
        return try {
            val tokens = VoiceTokens.fromFile(tokensFile)
            if (tokens.size < VoiceTokens.MIN_TOKEN_COUNT) {
                return VoiceModelValidationResult.Invalid("tokens.txt contains too few entries (${tokens.size})")
            }
            verifyOnnxSession(modelFile, tokens)
        } catch (err: Throwable) {
            VoiceModelValidationResult.Invalid(err.message ?: err::class.simpleName.orEmpty())
        }
    }

    private fun verifyOnnxSession(modelFile: File, tokens: VoiceTokens): VoiceModelValidationResult {
        val env = OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(1)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            env.createSession(modelFile.absolutePath, opts).use { session ->
                val customMeta = session.metadata.customMetadata
                val metadata = VoiceOnnxMetadata.parse(customMeta, session.inputNames, tokens)
                    ?: return VoiceModelValidationResult.Invalid(
                        "Unsupported or malformed ONNX voice model metadata"
                    )
                val contractError = inspectSessionContract(session, metadata, tokens)
                if (contractError != null) {
                    return VoiceModelValidationResult.Invalid(contractError)
                }
                val probeError = runSmokeProbe(env, session, metadata, tokens.size)
                if (probeError != null) {
                    return VoiceModelValidationResult.Invalid(probeError)
                }
                val manifest = VoiceModelManifest(
                    architecture = metadata.architecture,
                    modelType = metadata.modelType,
                    displayName = VoiceModelManifest.defaultDisplayName(metadata.architecture),
                    modelSizeBytes = modelFile.length(),
                    vocabSize = tokens.size,
                    licenseId = VoiceModelLicenseId.defaultFor(metadata.architecture),
                    installedAtEpochMs = System.currentTimeMillis()
                )
                VoiceModelValidationResult.Valid(manifest)
            }
        }
    }

    private fun runSmokeProbe(
        env: OrtEnvironment,
        session: OrtSession,
        metadata: VoiceOnnxMetadata,
        vocabSize: Int
    ): String? = when (metadata.architecture) {
        VoiceModelArchitecture.SENSE_VOICE_CTC -> runSenseVoiceSmokeProbe(env, session, metadata, vocabSize)
        VoiceModelArchitecture.PARAFORMER -> runParaformerSmokeProbe(env, session, metadata, vocabSize)
    }

    private fun runSenseVoiceSmokeProbe(
        env: OrtEnvironment,
        session: OrtSession,
        metadata: VoiceOnnxMetadata,
        vocabSize: Int
    ): String? {
        val frames = VoiceOfflineEngineMetadata.SMOKE_PROBE_FRAMES
        val outSteps = frames + VoiceOfflineEngineMetadata.SENSE_VOICE_PREFIX_FRAMES
        val zeros = FloatArray(frames * metadata.featureDim)
        val xShape = longArrayOf(1L, frames.toLong(), metadata.featureDim.toLong())
        val scalarShape = longArrayOf(1L)
        val outShape = longArrayOf(1L, outSteps.toLong(), vocabSize.toLong())
        val directOut = allocateDirectFloatBuffer(outSteps.toLong() * vocabSize.toLong())
            ?: return "SenseVoice probe output shape [$outSteps, $vocabSize] exceeds direct buffer bounds"
        val logitsName = resolveLogitsOutputName(session.outputNames)
        val tensors = ArrayList<OnnxTensor>(5)
        return try {
            val xTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(zeros), xShape).also(tensors::add)
            val lenTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(frames)), scalarShape)
                .also(tensors::add)
            val langTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(metadata.langAutoId)), scalarShape)
                .also(tensors::add)
            val itnTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(metadata.withItnId)), scalarShape)
                .also(tensors::add)
            val pinnedLogits = OnnxTensor.createTensor(env, directOut, outShape).also(tensors::add)
            val inputs = linkedMapOf(
                "x" to xTensor,
                "x_length" to lenTensor,
                "language" to langTensor,
                "text_norm" to itnTensor
            )
            session.run(inputs, Collections.singletonMap(logitsName, pinnedLogits)).use { result ->
                val outTensor = (result.get(logitsName).orElse(result.get(0))) as? OnnxTensor
                    ?: return "SenseVoice probe did not return a logits tensor"
                validateSenseVoiceSmokeOutput(
                    outputType = outTensor.info.type,
                    outputShape = outTensor.info.shape,
                    expectedVocabSize = vocabSize,
                    probeFrames = frames
                )
            }
        } finally {
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
    }

    private fun runParaformerSmokeProbe(
        env: OrtEnvironment,
        session: OrtSession,
        metadata: VoiceOnnxMetadata,
        vocabSize: Int
    ): String? {
        val frames = VoiceOfflineEngineMetadata.SMOKE_PROBE_FRAMES
        val zeros = FloatArray(frames * metadata.featureDim)
        return try {
            executeParaformerProbe(env, session, zeros, frames, metadata.featureDim, vocabSize)
        } catch (_: OrtException) {
            // Paraformer CIF can throw OrtException when all-zero features predict 0 tokens;
            // retry once with a deterministic non-zero feature ramp to validate tensor outputs.
            val ramp = FloatArray(frames * metadata.featureDim) { idx ->
                ((idx % 31) - 15) * 0.05f
            }
            executeParaformerProbe(env, session, ramp, frames, metadata.featureDim, vocabSize)
        }
    }

    @Suppress("LongParameterList")
    private fun executeParaformerProbe(
        env: OrtEnvironment,
        session: OrtSession,
        features: FloatArray,
        frames: Int,
        featureDim: Int,
        vocabSize: Int
    ): String? {
        val shape = longArrayOf(1L, frames.toLong(), featureDim.toLong())
        val scalarShape = longArrayOf(1L)
        val tensors = ArrayList<OnnxTensor>(2)
        return try {
            val speechTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).also(tensors::add)
            val lenTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(frames)), scalarShape)
                .also(tensors::add)
            val inputs = linkedMapOf(
                "speech" to speechTensor,
                "speech_lengths" to lenTensor
            )
            session.run(inputs).use { result ->
                val logitsTensor = (result.get("logits").orElse(result.get(0))) as? OnnxTensor
                    ?: return "Paraformer probe did not return logits tensor"
                val tokenNumOpt = result.get("token_num")
                val tokenNumTensor = (if (tokenNumOpt.isPresent) tokenNumOpt.get() else result.get(1))
                    as? OnnxTensor
                    ?: return "Paraformer probe did not return token_num tensor"
                validateParaformerSmokeOutput(
                    logitsType = logitsTensor.info.type,
                    logitsShape = logitsTensor.info.shape,
                    tokenNumType = tokenNumTensor.info.type,
                    tokenNumShape = tokenNumTensor.info.shape,
                    expectedVocabSize = vocabSize
                )
            }
        } finally {
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
    }

    private fun validateSenseVoiceContract(
        metadata: VoiceOnnxMetadata,
        vocabSize: Int,
        inputs: Map<String, TensorSpec>,
        outputs: Map<String, TensorSpec>
    ): String? {
        val xErr = validateFeatureInput("x", inputs["x"], metadata.featureDim)
        if (xErr != null) return xErr
        for (intInput in listOf("x_length", "language", "text_norm")) {
            val err = validateInt32ScalarInput(intInput, inputs[intInput])
            if (err != null) return err
        }
        val logits = outputs["logits"] ?: outputs.values.firstOrNull()
        return validateLogitsOutput("logits", logits, vocabSize)
    }

    private fun validateParaformerContract(
        metadata: VoiceOnnxMetadata,
        vocabSize: Int,
        inputs: Map<String, TensorSpec>,
        outputs: Map<String, TensorSpec>
    ): String? {
        val speechErr = validateFeatureInput("speech", inputs["speech"], metadata.featureDim)
        if (speechErr != null) return speechErr
        val lenErr = validateInt32ScalarInput("speech_lengths", inputs["speech_lengths"])
        if (lenErr != null) return lenErr
        val logitsErr = validateLogitsOutput("logits", outputs["logits"], vocabSize)
        if (logitsErr != null) return logitsErr
        val tokenNum = outputs["token_num"]
            ?: return "Paraformer model is missing required output 'token_num'"
        val typeOk = tokenNum.type == OnnxJavaType.INT32 || tokenNum.type == OnnxJavaType.INT64
        val shape = tokenNum.shape
        return when {
            !typeOk -> "Paraformer output 'token_num' must be INT32/INT64, got ${tokenNum.type}"
            shape == null || shape.size != RANK_1 ->
                "Paraformer output 'token_num' rank must be 1, got ${shape?.size ?: 0}"
            shape[0] >= 0L && shape[0] != 1L ->
                "Paraformer output 'token_num' batch dim must be 1 or dynamic, got ${shape[0]}"
            else -> null
        }
    }

    private fun validateFeatureInput(name: String, spec: TensorSpec?, featureDim: Int): String? {
        if (spec == null) return "ONNX voice model is missing required input '$name'"
        val shape = spec.shape
        return when {
            spec.type != OnnxJavaType.FLOAT ->
                "ONNX input '$name' must be FLOAT, got ${spec.type}"
            shape == null || shape.size != RANK_3 ->
                "ONNX input '$name' rank must be 3, got ${shape?.size ?: 0}"
            shape[0] >= 0L && shape[0] != 1L ->
                "ONNX input '$name' batch dim must be 1 or dynamic, got ${shape[0]}"
            shape[1] == 0L ->
                "ONNX input '$name' time dim cannot be 0"
            shape[2] >= 0L && shape[2] != featureDim.toLong() ->
                "ONNX input '$name' feature dim must be $featureDim or dynamic, got ${shape[2]}"
            else -> null
        }
    }

    private fun validateInt32ScalarInput(name: String, spec: TensorSpec?): String? {
        if (spec == null) return "ONNX voice model is missing required input '$name'"
        val shape = spec.shape
        return when {
            spec.type != OnnxJavaType.INT32 ->
                "ONNX input '$name' must be INT32, got ${spec.type}"
            shape == null || shape.size != RANK_1 ->
                "ONNX input '$name' rank must be 1, got ${shape?.size ?: 0}"
            shape[0] >= 0L && shape[0] != 1L ->
                "ONNX input '$name' dim must be 1 or dynamic, got ${shape[0]}"
            else -> null
        }
    }

    private fun validateLogitsOutput(name: String, spec: TensorSpec?, vocabSize: Int): String? {
        if (spec == null) return "ONNX voice model is missing required output '$name'"
        val shape = spec.shape
        return when {
            spec.type != OnnxJavaType.FLOAT ->
                "ONNX output '$name' must be FLOAT, got ${spec.type}"
            shape == null || shape.size != RANK_3 ->
                "ONNX output '$name' rank must be 3, got ${shape?.size ?: 0}"
            shape[0] >= 0L && shape[0] != 1L ->
                "ONNX output '$name' batch dim must be 1 or dynamic, got ${shape[0]}"
            shape[1] == 0L ->
                "ONNX output '$name' time dim cannot be 0"
            shape[2] >= 0L && shape[2] != vocabSize.toLong() ->
                "ONNX output '$name' vocab dim ${shape[2]} does not match tokens.txt ($vocabSize)"
            else -> null
        }
    }
}
