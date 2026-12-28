// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.util

/**
 * Multiplatform-compatible bridge for `@JvmOverloads` so JVM/Android bytecode preserves Java
 * overload constructors while `commonMain` and Apple/Native targets compile cleanly.
 */
@OptIn(ExperimentalMultiplatform::class)
@OptionalExpectation
@Target(AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
internal expect annotation class PlatformJvmOverloads()
