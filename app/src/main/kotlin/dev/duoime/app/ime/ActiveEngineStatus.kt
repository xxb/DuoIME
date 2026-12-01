// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.EngineBackend
import dev.duoime.core.model.InputMode

internal typealias ActiveEngineRuntime = dev.duoime.runtime.engine.ActiveEngineRuntime
internal typealias ActiveEngineStatus = dev.duoime.runtime.engine.ActiveEngineStatus
internal typealias EngineBootstrapPlan = dev.duoime.runtime.engine.EngineBootstrapPlan
internal typealias DuoImeEngineSessionFactory = dev.duoime.runtime.engine.DuoImeEngineSessionFactory

internal const val TAG_FALLBACK_LITE: String = dev.duoime.runtime.engine.TAG_FALLBACK_LITE
internal const val TAG_FALLBACK_PASSTHROUGH_PREFIX: String =
    dev.duoime.runtime.engine.TAG_FALLBACK_PASSTHROUGH_PREFIX

internal fun resolveModeSchemaIds(settings: DuoImeSettings): Map<InputMode, String> =
    dev.duoime.runtime.engine.resolveModeSchemaIds(settings)

internal fun resolveSelectedRimeSchemaId(settings: DuoImeSettings): String =
    dev.duoime.runtime.engine.resolveSelectedRimeSchemaId(settings)

internal fun resolveInitialSchemaId(settings: DuoImeSettings): String =
    dev.duoime.runtime.engine.resolveInitialSchemaId(settings)

internal fun resolveStatusFromUiState(
    current: ActiveEngineStatus,
    requestedBackend: EngineBackend,
    isEngineReady: Boolean,
    isUsingFallback: Boolean,
    issueTag: String?
): ActiveEngineStatus = dev.duoime.runtime.engine.resolveStatusFromUiState(
    current = current,
    requestedBackend = requestedBackend,
    isEngineReady = isEngineReady,
    isUsingFallback = isUsingFallback,
    issueTag = issueTag
)
