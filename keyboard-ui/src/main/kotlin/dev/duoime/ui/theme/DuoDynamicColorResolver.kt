// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.theme

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color

/**
 * Pure Android-SDK Material You (API 31+) dynamic tonal color resolver for [DuoThemeCatalog.SKIN_DYNAMIC].
 * Uses platform `android.R.color.system_*` resources directly with zero Material 3 dependency so
 * `:keyboard-ui` preserves its lightweight Foundation-only footprint.
 */
public object DuoDynamicColorResolver {

    public fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    public fun resolveColors(context: Context, darkTheme: Boolean): DuoColorTokens? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            if (darkTheme) buildDarkDynamicColors(context) else buildLightDynamicColors(context)
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun buildDarkDynamicColors(context: Context): DuoColorTokens {
        val bg = Color(context.getColor(android.R.color.system_neutral1_900))
        val bar = Color(context.getColor(android.R.color.system_neutral2_900))
        val key = Color(context.getColor(android.R.color.system_neutral2_800))
        val keyPressed = Color(context.getColor(android.R.color.system_accent1_700))
        val action = Color(context.getColor(android.R.color.system_neutral1_800))
        val actionPressed = Color(context.getColor(android.R.color.system_neutral2_700))
        val accent = Color(context.getColor(android.R.color.system_accent1_600))
        val accentPressed = Color(context.getColor(android.R.color.system_accent1_500))
        val text = Color(context.getColor(android.R.color.system_neutral1_50))
        val subText = Color(context.getColor(android.R.color.system_neutral2_200))
        val border = Color(context.getColor(android.R.color.system_neutral2_700))
        val preedit = Color(context.getColor(android.R.color.system_accent1_200))
        return DuoDarkColors.copy(
            keyboardBackground = bg,
            barBackground = bar,
            keyBackground = key,
            keyPressedBackground = keyPressed,
            actionKeyBackground = action,
            actionKeyPressedBackground = actionPressed,
            accentKeyBackground = accent,
            accentKeyPressedBackground = accentPressed,
            keyText = text,
            keySecondaryText = subText,
            accentKeyText = Color(0xFFFFFFFF),
            keyBorder = border,
            chipBackground = action,
            chipSelectedBackground = accent,
            chipText = text,
            chipSelectedText = Color(0xFFFFFFFF),
            preeditText = preedit,
            divider = border
        )
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun buildLightDynamicColors(context: Context): DuoColorTokens {
        val bg = Color(context.getColor(android.R.color.system_neutral2_100))
        val bar = Color(context.getColor(android.R.color.system_neutral1_50))
        val key = Color(context.getColor(android.R.color.system_neutral1_0))
        val keyPressed = Color(context.getColor(android.R.color.system_accent1_100))
        val action = Color(context.getColor(android.R.color.system_neutral2_200))
        val actionPressed = Color(context.getColor(android.R.color.system_neutral2_300))
        val accent = Color(context.getColor(android.R.color.system_accent1_600))
        val accentPressed = Color(context.getColor(android.R.color.system_accent1_700))
        val text = Color(context.getColor(android.R.color.system_neutral1_900))
        val subText = Color(context.getColor(android.R.color.system_neutral2_700))
        val border = Color(context.getColor(android.R.color.system_neutral2_300))
        val preedit = Color(context.getColor(android.R.color.system_accent1_700))
        return DuoLightColors.copy(
            keyboardBackground = bg,
            barBackground = bar,
            keyBackground = key,
            keyPressedBackground = keyPressed,
            actionKeyBackground = action,
            actionKeyPressedBackground = actionPressed,
            accentKeyBackground = accent,
            accentKeyPressedBackground = accentPressed,
            keyText = text,
            keySecondaryText = subText,
            accentKeyText = Color(0xFFFFFFFF),
            keyBorder = border,
            chipBackground = action,
            chipSelectedBackground = accent,
            chipText = text,
            chipSelectedText = Color(0xFFFFFFFF),
            preeditText = preedit,
            divider = border
        )
    }
}
