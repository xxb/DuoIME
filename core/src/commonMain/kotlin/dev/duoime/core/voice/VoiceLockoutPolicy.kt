// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.voice

import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext

/**
 * Input-first voice lockout resolver enforced at three choke points (UI/entry, live
 * `EditorChanged`/`PrefsChanged` abort, and pre-commit).
 *
 * Precedence:
 * 1. Explicit user-enabled Incognito (`derived.userIncognito`) ALWAYS locks out (`INCOGNITO`)
 *    regardless of host extension flags.
 * 2. Host-declared `extension.allowVoice == false` locks out (`HOST_DISABLED`).
 * 3. Password, terminal, and editor-side `noLearning` contexts remain voice-capable while
 *    background dictionary learning and clipboard history stay disabled.
 */
public fun resolveVoiceLockoutReason(derived: DerivedKeyboardState, editorContext: EditorContext?): VoiceLockoutReason =
    when {
        derived.userIncognito -> VoiceLockoutReason.INCOGNITO
        editorContext?.extension?.allowVoice == false -> VoiceLockoutReason.HOST_DISABLED
        else -> VoiceLockoutReason.NONE
    }
