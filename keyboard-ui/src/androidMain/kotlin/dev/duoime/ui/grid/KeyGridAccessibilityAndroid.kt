// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberKeyGridAccessibilityEnabled(override: Boolean?): Boolean {
    if (override != null) return override
    val context = LocalContext.current
    val accessibilityManager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    var active by remember(accessibilityManager) {
        mutableStateOf(
            resolveKeyGridAccessibilityActive(
                isAccessibilityEnabled = accessibilityManager?.isEnabled == true,
                isTouchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true
            )
        )
    }
    DisposableEffect(accessibilityManager) {
        if (accessibilityManager == null) {
            onDispose {}
        } else {
            val refresh = {
                active = resolveKeyGridAccessibilityActive(
                    isAccessibilityEnabled = accessibilityManager.isEnabled,
                    isTouchExplorationEnabled = accessibilityManager.isTouchExplorationEnabled
                )
            }
            val stateListener = AccessibilityManager.AccessibilityStateChangeListener { refresh() }
            val touchListener = AccessibilityManager.TouchExplorationStateChangeListener { refresh() }
            accessibilityManager.addAccessibilityStateChangeListener(stateListener)
            accessibilityManager.addTouchExplorationStateChangeListener(touchListener)
            refresh()
            onDispose {
                accessibilityManager.removeAccessibilityStateChangeListener(stateListener)
                accessibilityManager.removeTouchExplorationStateChangeListener(touchListener)
            }
        }
    }
    return active
}
