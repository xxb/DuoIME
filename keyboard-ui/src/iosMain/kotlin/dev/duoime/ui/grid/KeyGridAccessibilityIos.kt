// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIAccessibilityIsSwitchControlRunning
import platform.UIKit.UIAccessibilityIsVoiceOverRunning
import platform.UIKit.UIAccessibilitySwitchControlStatusDidChangeNotification
import platform.UIKit.UIAccessibilityVoiceOverStatusDidChangeNotification

@Composable
internal actual fun rememberKeyGridAccessibilityEnabled(override: Boolean?): Boolean {
    if (override != null) return override
    var active by remember {
        mutableStateOf(UIAccessibilityIsVoiceOverRunning() || UIAccessibilityIsSwitchControlRunning())
    }
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val refresh = {
            active = UIAccessibilityIsVoiceOverRunning() || UIAccessibilityIsSwitchControlRunning()
        }
        val voiceOverToken = center.addObserverForName(
            name = UIAccessibilityVoiceOverStatusDidChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue
        ) { refresh() }
        val switchControlToken = center.addObserverForName(
            name = UIAccessibilitySwitchControlStatusDidChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue
        ) { refresh() }
        refresh()
        onDispose {
            center.removeObserver(voiceOverToken)
            center.removeObserver(switchControlToken)
        }
    }
    return active
}
