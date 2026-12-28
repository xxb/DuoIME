// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

internal actual fun defaultPlatformGraphemeBreakProvider(): GraphemeBreakProvider = PureKotlinGraphemeBreakProvider
