// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.dualscreen

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.provider.Settings

/**
 * Snapshot of OEM "Pin IME" settings (`ime_fixed` and `ime_show_on_second`).
 */
data class SystemImePinStatus(
    val imeFixed: Boolean? = null,
    val imeShowOnSecond: Boolean? = null
) {
    /**
     * Authoritative detected pin state for DuoIME's dual-screen placement policy.
     *
     * When `ime_fixed == 0` and `ime_show_on_second == 1` (Retroid residual hazard state),
     * this intentionally resolves to `false` (not `true`) so DuoIME keeps opposite-screen
     * overlay enabled for normal apps while the settings UI guides the user to clear the flag.
     */
    val systemImePin: Boolean?
        get() = imeFixed ?: imeShowOnSecond

    /**
     * True when Retroid's master "Pin IME" toggle is off (`ime_fixed == 0`) while a stale
     * `ime_show_on_second == 1` flag remains set. On Retroid Pocket Duo ROMs whose
     * InputMethodManagerService checks `isImeFixed() || isImeShowOnSecondDisplay()`, this
     * residual flag prevents multi-window / two-pane apps (e.g., WeChat landscape split view)
     * from summoning any IME.
     */
    val hasResidualShowOnSecondHazard: Boolean
        get() = imeFixed == false && imeShowOnSecond == true
}

/**
 * Non-crashing reader and optional observer for OEM system "Pin IME to second screen" preferences
 * (such as `Settings.System` `"ime_fixed"` / `"ime_show_on_second"`). Never requests `WRITE_SETTINGS`.
 */
object SystemImePinDetector {
    const val KEY_IME_FIXED: String = "ime_fixed"
    const val KEY_IME_SHOW_ON_SECOND: String = "ime_show_on_second"
    const val ADB_CLEAR_SHOW_ON_SECOND_COMMAND: String =
        "adb shell settings put system ime_show_on_second 0"

    fun parsePinValue(rawInt: Int?): Boolean? = when (rawInt) {
        1 -> true
        0 -> false
        else -> null
    }

    fun parseStatus(imeFixedRaw: Int?, imeShowOnSecondRaw: Int?): SystemImePinStatus = SystemImePinStatus(
        imeFixed = parsePinValue(imeFixedRaw),
        imeShowOnSecond = parsePinValue(imeShowOnSecondRaw)
    )

    fun resolveEffectivePin(detectedPin: Boolean?, manualOverride: Boolean): Boolean? =
        detectedPin ?: if (manualOverride) true else null

    fun readSystemImePinStatus(contentResolver: ContentResolver): SystemImePinStatus =
        readSystemImePinStatus { key -> readSystemIntOrNull(contentResolver, key) }

    internal fun readSystemImePinStatus(readSystemInt: (String) -> Int?): SystemImePinStatus = parseStatus(
        imeFixedRaw = runCatching { readSystemInt(KEY_IME_FIXED) }.getOrNull(),
        imeShowOnSecondRaw = runCatching { readSystemInt(KEY_IME_SHOW_ON_SECOND) }.getOrNull()
    )

    fun readSystemImePin(contentResolver: ContentResolver): Boolean? =
        readSystemImePinStatus(contentResolver).systemImePin

    fun observe(contentResolver: ContentResolver, handler: Handler, onChanged: () -> Unit): AutoCloseable {
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                onChanged()
            }
        }
        val registered = runCatching {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(KEY_IME_FIXED),
                false,
                observer
            )
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(KEY_IME_SHOW_ON_SECOND),
                false,
                observer
            )
            true
        }.getOrDefault(false)

        return AutoCloseable {
            if (registered) {
                runCatching { contentResolver.unregisterContentObserver(observer) }
            }
        }
    }

    private fun readSystemIntOrNull(contentResolver: ContentResolver, key: String): Int? =
        runCatching { Settings.System.getInt(contentResolver, key) }.getOrNull()
}
