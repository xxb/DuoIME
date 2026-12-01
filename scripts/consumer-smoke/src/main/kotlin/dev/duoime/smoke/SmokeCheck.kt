// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.smoke

import dev.duoime.core.DuoImeCoreInfo
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.core.protocol.ExtensionConfigParser
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.engine.lite.LiteBundledResources
import dev.duoime.engine.lite.LiteEngineMetadata
import dev.duoime.engine.lite.LiteKeyResult
import dev.duoime.engine.lite.LiteSchemaMode
import dev.duoime.engine.lite.LocalChineseInputEngine
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import dev.duoime.engine.voice.online.VoiceEndpointPolicy
import dev.duoime.engine.voice.online.VoiceEndpointValidation
import dev.duoime.engine.voice.online.VoiceModelHttpsDownloader
import dev.duoime.model.download.ModelDownloadPolicy
import dev.duoime.model.download.ModelDownloadUrlValidation
import java.nio.file.Files

public fun main() {
    check(DuoImeCoreInfo.EXTENSION_SCHEMA_KEY == "dev.duoime.ext.v1")
    check(LiteEngineMetadata.ENGINE_ID == "lite")
    check(GamepadKeymap.NONE.isEmpty)
    check(GamepadKeymap.DEFAULT.resolve(21) == CandidateNavAction.MoveLeft)
    check(HostModifiers(ctrl = true).anyActive)
    check(SketchExportTarget.PNG_BYTES in SketchExportTarget.entries)
    val parsedFallback = ExtensionConfigParser.parseWithFallback(
        rawExtrasJson = null,
        privateImeOptions = "dev.duoime.ext.v1={\"version\":1,\"gamepadPassthrough\":true}"
    )
    check(parsedFallback?.gamepadPassthrough == true)

    check(ModelCatalog.entries.size == 3) { "Expected 3 pinned entries in ModelCatalog" }
    check(ModelCatalog.findById(ModelCatalog.PPOCRV5_HANDWRITING.modelId) != null)
    check(ModelCatalog.findById(ModelCatalog.SENSE_VOICE_SMALL.modelId) != null)
    check(ModelCatalog.findById(ModelCatalog.PARAFORMER_ZH.modelId) != null)

    val tempWorkspace = Files.createTempDirectory("duoime_smoke_models").toFile()
    try {
        check(VersionedModelStore.resolveActive(tempWorkspace, ModelCapability.HANDWRITING) is VersionedActiveModel.None)
    } finally {
        tempWorkspace.deleteRecursively()
    }

    check(ModelDownloadPolicy.validateUrl("https://huggingface.co/test") is ModelDownloadUrlValidation.Valid)
    check(ModelDownloadPolicy.validateUrl("http://example.com/test") is ModelDownloadUrlValidation.Invalid)

    val svEntry = VoiceModelHttpsDownloader.catalogEntry(VoiceDownloadableModelId.SENSE_VOICE_SMALL)
    check(svEntry.requiresFunAsrLicenseConsent)
    check(VoiceEndpointPolicy.validateRequestUrl("https://api.openai.com/v1/audio/transcriptions") is VoiceEndpointValidation.Valid)

    val bundle = LiteBundledResources.defaultBundle()
    val engine = LocalChineseInputEngine(
        dictionary = bundle.pinyinDictionary,
        converter = bundle.chineseConverter,
        englishLexicon = bundle.englishLexicon,
        initialMode = LiteSchemaMode.QUANPIN,
        initialVariant = ChineseVariant.SIMPLIFIED
    )

    engine.onCharacter('n')
    engine.onCharacter('i')
    val snapshot = engine.snapshot
    check(snapshot.candidates.isNotEmpty()) {
        "Expected Pinyin candidates for 'ni' from bundled Lite resources"
    }

    val result = engine.onCharacter('1')
    val committed = (result as? LiteKeyResult.CommitText)?.text.orEmpty()
    check(committed.isNotEmpty()) {
        "Expected non-empty Chinese commit text, got $result"
    }
    println(
        "DuoIME 11-module consumer smoke check passed: 'ni' -> '$committed' " +
            "(${snapshot.candidates.size} candidates, ${ModelCatalog.entries.size} catalog models)"
    )
}
