// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.smoke

import dev.duoime.core.DuoImeCoreInfo
import dev.duoime.core.model.ChineseVariant
import dev.duoime.engine.lite.LiteBundledResources
import dev.duoime.engine.lite.LiteEngineMetadata
import dev.duoime.engine.lite.LiteKeyResult
import dev.duoime.engine.lite.LiteSchemaMode
import dev.duoime.engine.lite.LocalChineseInputEngine

public fun main() {
    check(DuoImeCoreInfo.EXTENSION_SCHEMA_KEY == "dev.duoime.ext.v1")
    check(LiteEngineMetadata.ENGINE_ID == "lite")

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
    println("DuoIME consumer smoke check passed: 'ni' -> '$committed' (${snapshot.candidates.size} candidates)")
}
