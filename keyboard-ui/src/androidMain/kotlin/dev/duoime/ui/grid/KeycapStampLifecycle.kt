// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

internal fun bindKeycapStampLifecycle(lifecycle: Lifecycle, onHide: () -> Unit): LifecycleEventObserver {
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
            onHide()
        }
    }
    lifecycle.addObserver(observer)
    return observer
}

@Composable
internal actual fun ObserveKeycapStampHideLifecycle(onHide: () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, onHide) {
        val observer = bindKeycapStampLifecycle(lifecycleOwner.lifecycle, onHide)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}
