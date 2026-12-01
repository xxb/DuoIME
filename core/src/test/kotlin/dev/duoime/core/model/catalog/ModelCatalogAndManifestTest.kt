// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogAndManifestTest {

    @Test
    fun catalogEntriesAreUniqueAndCarryPinnedHttpsSha256Specs() {
        assertEquals(3, ModelCatalog.entries.size)
        val keys = ModelCatalog.entries.map { it.modelId to it.version }.toSet()
        assertEquals(ModelCatalog.entries.size, keys.size)
        val hexRe = Regex("^[0-9a-f]{64}$")
        for (entry in ModelCatalog.entries) {
            assertTrue(entry.adapterId in ModelCatalog.SUPPORTED_ADAPTER_IDS)
            assertTrue(entry.sizeBytes > 0L)
            assertTrue(entry.artifacts.isNotEmpty())
            assertEquals(entry.artifacts.sumOf { it.expectedSizeBytes }, entry.sizeBytes)
            for (artifact in entry.artifacts) {
                assertTrue(artifact.url.startsWith("https://"))
                assertTrue(hexRe.matches(artifact.sha256Hex))
                assertTrue(artifact.expectedSizeBytes in 1L..artifact.maxBytes)
            }
        }
    }

    @Test
    fun manifestValidatorRoundTripsHandwritingAndVoiceAndRejectsInvalidContracts() {
        val hwManifest = InstalledModelManifest(
            modelId = ModelCatalog.PPOCRV5_HANDWRITING.modelId,
            version = ModelCatalog.PPOCRV5_HANDWRITING.version,
            capability = ModelCapability.HANDWRITING,
            adapterId = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
            displayName = ModelCatalog.PPOCRV5_HANDWRITING.displayName,
            licenseId = ModelCatalog.PPOCRV5_HANDWRITING.licenseId,
            sha256 = "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
            modelSizeBytes = 16_534_782L,
            installedAtEpochMs = 1_764_500_000_000L,
            handwritingParams = HandwritingAdapterParams(
                inputHeight = 48,
                blankIndex = 0,
                postSoftmax = true,
                dictLineCount = 18_383
            )
        )
        val hwParsed = InstalledModelManifestValidator.parseAndValidate(
            InstalledModelManifestValidator.encodeJson(hwManifest),
            expectedCapability = ModelCapability.HANDWRITING
        )
        assertEquals(ModelManifestValidationResult.Valid(hwManifest), hwParsed)

        val missingHwParams = hwManifest.copy(handwritingParams = null)
        assertTrue(
            InstalledModelManifestValidator.validate(missingHwParams) is ModelManifestValidationResult.Invalid
        )

        val voiceMissingCmvn = InstalledModelManifest(
            modelId = ModelCatalog.SENSE_VOICE_SMALL.modelId,
            version = ModelCatalog.SENSE_VOICE_SMALL.version,
            capability = ModelCapability.VOICE_OFFLINE,
            adapterId = ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC,
            displayName = "SenseVoice-Small",
            licenseId = ModelCatalog.LICENSE_FUNASR_V1_1,
            sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            modelSizeBytes = 239_233_841L,
            installedAtEpochMs = 1_764_500_000_000L,
            voiceParams = VoiceAdapterParams(
                melBins = 80,
                lfrWindowSize = 7,
                lfrWindowShift = 6,
                vocabSize = 25_055,
                hasCmvn = false
            )
        )
        assertTrue(
            InstalledModelManifestValidator.validate(voiceMissingCmvn) is ModelManifestValidationResult.Invalid
        )

        val unknownAdapter = hwManifest.copy(adapterId = "future-transformer-v9")
        val incompat = InstalledModelManifestValidator.parseAndValidate(
            InstalledModelManifestValidator.encodeJson(unknownAdapter)
        )
        assertTrue(incompat is ModelManifestValidationResult.IncompatibleAdapter)

        val badSha = hwManifest.copy(sha256 = "not-a-sha256")
        assertTrue(InstalledModelManifestValidator.validate(badSha) is ModelManifestValidationResult.Invalid)
    }
}
