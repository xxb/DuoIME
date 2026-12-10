// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime

import dev.duoime.core.model.ChineseScheme
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.normalizePostureSchemeKey

/**
 * Canonical posture keys shared by standalone `DuoImeService` and embedded Compose hosts so each
 * physical form factor remembers its own 9/26-key [ChineseScheme] without mutating global
 * preferences.
 */
public object DuoImePostureKeys {
    public const val DUAL_SCREEN: String = "dual_screen"
    public const val OVERLAY: String = "overlay"
    public const val HARDWARE_KEYBOARD: String = "hardware_keyboard"
    public const val PORTRAIT: String = "portrait"
    public const val LANDSCAPE: String = "landscape"

    /**
     * Resolves a canonical posture key from host presentation flags:
     * - [DUAL_SCREEN] when running inside a dedicated dual-screen embedded pane.
     * - [OVERLAY] when rendered as a floating or opposite-display overlay window.
     * - [HARDWARE_KEYBOARD] when an external physical QWERTY keyboard is active inline.
     * - [PORTRAIT] when docked/inline in portrait orientation.
     * - [LANDSCAPE] otherwise.
     */
    public fun resolve(
        isOverlay: Boolean,
        isPortrait: Boolean,
        isDualScreen: Boolean = false,
        isHardwareKeyboard: Boolean = false
    ): String = when {
        isDualScreen -> DUAL_SCREEN
        isOverlay -> OVERLAY
        isHardwareKeyboard -> HARDWARE_KEYBOARD
        isPortrait -> PORTRAIT
        else -> LANDSCAPE
    }
}

internal fun resolveEffectivePostureScheme(
    normalizedKey: String?,
    postureSchemes: Map<String, ChineseScheme>,
    globalScheme: ChineseScheme
): ChineseScheme? {
    if (normalizedKey == null) return null
    postureSchemes[normalizedKey]?.let { return it }
    return if (normalizedKey == DuoImePostureKeys.HARDWARE_KEYBOARD && globalScheme == ChineseScheme.PINYIN_T9) {
        ChineseScheme.PINYIN_26
    } else {
        null
    }
}

/**
 * Pure-JVM coordinator deduplicating host posture transitions and persisting per-posture 9/26-key
 * [ChineseScheme] choices into [DuoImeSettingsStore.updatePostureScheme] without feedback loops.
 */
public class PostureSchemeCoordinator(
    private val settingsStore: DuoImeSettingsStore,
    private val onApplyPosture: (postureKey: String?, rememberedScheme: ChineseScheme?) -> Unit,
    initialPostureKey: String? = null,
    private val onPosturePersisted: ((DuoImeSettings) -> Unit)? = null
) {
    private val lock = Any()
    private var currentPostureKey: String? = normalizePostureSchemeKey(initialPostureKey)

    /** Currently active normalized posture key, or `null` when posture memory is inactive. */
    public val activePostureKey: String?
        get() = synchronized(lock) { currentPostureKey }

    /**
     * Reports a host posture change. Deduplicates repeated identical keys (after trimming and
     * key sanitization), looks up the remembered [ChineseScheme] in [postureSchemes] (defaulting
     * to the freshest snapshot from [settingsStore]), and invokes [onApplyPosture] when changed.
     *
     * Returns `true` if the active posture key changed and [onApplyPosture] was invoked.
     */
    public fun onPostureChanged(
        rawKey: String?,
        postureSchemes: Map<String, ChineseScheme> = settingsStore.load().postureSchemes
    ): Boolean {
        val normalizedKey = normalizePostureSchemeKey(rawKey)
        val changed = synchronized(lock) {
            if (normalizedKey == currentPostureKey) {
                false
            } else {
                currentPostureKey = normalizedKey
                true
            }
        }
        if (!changed) return false
        val remembered = resolveEffectivePostureScheme(
            normalizedKey = normalizedKey,
            postureSchemes = postureSchemes,
            globalScheme = settingsStore.load().chineseScheme
        )
        onApplyPosture(normalizedKey, remembered)
        return true
    }

    /**
     * Persists an explicit user [scheme] choice for [postureKey] into [settingsStore] without
     * calling [onApplyPosture] back (preventing controller feedback loops). Returns the saved
     * [DuoImeSettings], or `null` if [postureKey] is blank or invalid.
     */
    public fun onPostureSchemeChanged(postureKey: String, scheme: ChineseScheme): DuoImeSettings? {
        val normalizedKey = normalizePostureSchemeKey(postureKey) ?: return null
        val saved = settingsStore.updatePostureScheme(normalizedKey, scheme)
        onPosturePersisted?.invoke(saved)
        return saved
    }
}
