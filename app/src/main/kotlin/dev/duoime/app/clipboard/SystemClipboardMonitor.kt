// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager

internal typealias ClipCandidate = dev.duoime.runtime.clipboard.ClipCandidate
internal typealias ClipboardRecordingPolicy = dev.duoime.runtime.clipboard.ClipboardRecordingPolicy
internal typealias ClipSignatureStore = dev.duoime.runtime.clipboard.ClipSignatureStore
internal typealias InMemoryClipSignatureStore = dev.duoime.runtime.clipboard.InMemoryClipSignatureStore
internal typealias SharedPreferencesClipSignatureStore =
    dev.duoime.runtime.clipboard.SharedPreferencesClipSignatureStore
internal typealias ClipboardListenerRegistrar = dev.duoime.runtime.clipboard.ClipboardListenerRegistrar
internal typealias ClipboardSyncEngine = dev.duoime.runtime.clipboard.ClipboardSyncEngine
internal typealias SystemClipboardMonitor = dev.duoime.runtime.clipboard.SystemClipboardMonitor

internal const val EXTRA_IS_SENSITIVE_COMPAT: String = dev.duoime.runtime.clipboard.EXTRA_IS_SENSITIVE_COMPAT

internal fun shouldRecordSystemClip(
    candidate: ClipCandidate,
    recordingEnabled: Boolean,
    isIncognito: Boolean,
    isPasswordField: Boolean
): Boolean = dev.duoime.runtime.clipboard.shouldRecordSystemClip(
    candidate = candidate,
    recordingEnabled = recordingEnabled,
    isIncognito = isIncognito,
    isPasswordField = isPasswordField
)

internal fun extractClipSignature(text: String?, timestampMillis: Long = 0L): String? =
    dev.duoime.runtime.clipboard.extractClipSignature(text, timestampMillis)

internal fun markCandidateSeen(candidate: ClipCandidate?, signatureStore: ClipSignatureStore) =
    dev.duoime.runtime.clipboard.markCandidateSeen(candidate, signatureStore)

internal fun isClipDescriptionSensitive(description: ClipDescription?): Boolean =
    dev.duoime.runtime.clipboard.isClipDescriptionSensitive(description)

internal fun readPrimaryClipCandidate(clipboardManager: ClipboardManager?): ClipCandidate? =
    dev.duoime.runtime.clipboard.readPrimaryClipCandidate(clipboardManager)

internal fun isImageOnlyClipDescription(mimeTypes: List<String>): Boolean =
    dev.duoime.runtime.clipboard.isImageOnlyClipDescription(mimeTypes)

internal fun extractCandidateFromClipParts(
    mimeTypes: List<String>,
    itemText: CharSequence?,
    isSensitive: Boolean,
    timestampMillis: Long
): ClipCandidate? = dev.duoime.runtime.clipboard.extractCandidateFromClipParts(
    mimeTypes = mimeTypes,
    itemText = itemText,
    isSensitive = isSensitive,
    timestampMillis = timestampMillis
)

internal fun extractCandidateFromClipData(clip: ClipData?): ClipCandidate? =
    dev.duoime.runtime.clipboard.extractCandidateFromClipData(clip)
