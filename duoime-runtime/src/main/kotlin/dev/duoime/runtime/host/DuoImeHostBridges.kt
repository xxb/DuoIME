// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.host

import java.io.File

/**
 * Logical picker requests delegated from DuoIME runtime/settings workflows to a host-owned
 * Activity or `ActivityResultLauncher`.
 */
public enum class DuoImeSafPickKind {
    RIME_ZIP,
    RIME_FOLDER,
    RIME_USER_DICT_TEXT,
    HANDWRITING_MODEL,
    VOICE_MODEL,
    BACKUP_EXPORT,
    BACKUP_IMPORT,
    SKETCH_BACKGROUND_PHOTO
}

/**
 * Host-supplied delegation contract for launching SAF document/tree pickers and photo pickers.
 *
 * `:duoime-runtime` declares zero Activities or storage permissions; hosts that support SAF or
 * photo picking implement this interface (for example backed by an `ActivityResultLauncher` or a
 * host-owned jump Activity).
 */
public interface DuoImeSafPickerHost {
    /**
     * Requests the host to launch a document, folder, or photo picker for [kind].
     * Returns `true` when the host accepted and initiated the picker flow.
     */
    public fun requestPick(kind: DuoImeSafPickKind): Boolean
}

/**
 * Host-supplied delegation contract for `FileProvider` URI resolution, URI permission revocation,
 * and system file sharing.
 *
 * `:duoime-runtime` declares zero `<provider>` manifest entries; hosts own their own `FileProvider`
 * authority and sharing UX.
 */
public interface DuoImeFileShareHost {
    /**
     * Converts a local app-private [file] into a shareable content URI string (for example via the
     * host app's `FileProvider`), or `null` if file sharing is unavailable.
     */
    public fun contentUriForFile(file: File): String?

    /**
     * Revokes previously granted read URI permissions for [contentUri] (for example before a
     * cached export file is deleted).
     */
    public fun revokeReadUriPermission(contentUri: String): Unit = Unit

    /**
     * Launches a host or system share flow for [contentUri] with [mimeType] (such as an
     * `ACTION_SEND` chooser). Returns `true` when a share flow was launched.
     */
    public fun shareContentUri(contentUri: String, mimeType: String, label: String = "DuoIME"): Boolean = false
}

/**
 * Host-supplied delegation contract for requesting runtime `RECORD_AUDIO` permission and opening
 * OS application permission settings.
 *
 * `:duoime-runtime` declares zero Activities or manifest permissions; hosts own any translucent
 * permission trampoline Activity (such as `:app`'s `VoicePermissionActivity`) and deliver the
 * outcome back into [dev.duoime.runtime.DuoImeRuntime.voicePermissionChannel].
 */
public interface DuoImeVoicePermissionHost {
    /**
     * Requests the host to prompt the user for runtime `RECORD_AUDIO` permission.
     * Returns `true` when the prompt flow was initiated.
     */
    public fun requestRecordAudioPermission(hadPriorPrompt: Boolean = false): Boolean

    /**
     * Opens the system application details / permission settings screen for the host app.
     * Returns `true` when settings were launched.
     */
    public fun openAppPermissionSettings(): Boolean = false
}

/**
 * Optional host-owned platform delegates supplied to [dev.duoime.runtime.DuoImeRuntime] so
 * `:duoime-runtime` stays completely free of manifest Activities, Services, and `FileProvider`s.
 */
public data class DuoImeHostBridges(
    public val safPickerHost: DuoImeSafPickerHost? = null,
    public val fileShareHost: DuoImeFileShareHost? = null,
    public val openSettings: (() -> Unit)? = null,
    public val voicePermissionHost: DuoImeVoicePermissionHost? = null
)
