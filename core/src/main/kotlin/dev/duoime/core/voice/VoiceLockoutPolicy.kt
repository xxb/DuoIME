// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.voice

import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind

/**
 * Fail-closed voice input lockout resolver enforced at three choke points (UI/entry, live
 * `EditorChanged`/`PrefsChanged` abort, and pre-commit).
 *
 * Security precedence:
 * 1. Password fields ALWAYS lock out (`PASSWORD_FIELD`) regardless of host extension flags.
 * 2. Effective incognito / no-learning contexts ALWAYS lock out (`INCOGNITO`) regardless of
 *    `extension.allowVoice = true`.
 * 3. Host-declared `extension.allowVoice == false` tightens lockout (`HOST_DISABLED`).
 */
fun resolveVoiceLockoutReason(derived: DerivedKeyboardState, editorContext: EditorContext?): VoiceLockoutReason = when {
    editorContext?.isPassword == true || derived.fieldKind == FieldKind.PASSWORD ->
        VoiceLockoutReason.PASSWORD_FIELD
    derived.effectiveIncognito || editorContext?.incognito == true ->
        VoiceLockoutReason.INCOGNITO
    editorContext?.extension?.allowVoice == false ->
        VoiceLockoutReason.HOST_DISABLED
    else -> VoiceLockoutReason.NONE
}
