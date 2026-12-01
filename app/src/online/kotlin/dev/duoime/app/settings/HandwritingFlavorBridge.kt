// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.app.R
import dev.duoime.model.download.ModelDownloadFailureReason
import java.util.Locale

private const val HW_DL_BYTES_PER_MIB: Double = 1024.0 * 1024.0

/**
 * `online`-flavor handwriting settings extension: provides one-tap resumable HTTPS download of
 * `PP-OCRv5 Mobile` (~16 MiB, Apache-2.0) since the `online` flavor ships zero bundled weights.
 */
internal object HandwritingFlavorBridge {
    @Composable
    fun OnlineHandwritingDownloadSection(isWorkspaceBusy: Boolean) {
        val context = LocalContext.current
        val runtime = remember(context) { DuoImeAppRuntime.get(context) }
        val dlState by HandwritingOnlineDownloadCoordinator.uiState.collectAsState()
        val workspaceState by runtime.handwritingWorkspace.uiState.collectAsState()

        HorizontalDivider()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.hw_online_dl_title),
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = stringResource(R.string.hw_online_dl_desc),
                style = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = { HandwritingOnlineDownloadCoordinator.startDownload(context) },
                enabled = !isWorkspaceBusy && !dlState.isBusy,
                modifier = Modifier.fillMaxWidth()
            ) {
                val label = if (workspaceState.hasCustomModel) {
                    stringResource(R.string.hw_online_dl_btn_redownload)
                } else {
                    stringResource(R.string.hw_online_dl_btn_download)
                }
                Text(text = label)
            }
            if (dlState.phase == HandwritingDownloadPhase.DOWNLOADING) {
                LinearProgressIndicator(
                    progress = { dlState.fraction },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = stringResource(
                        R.string.voice_online_dl_progress,
                        formatHwMiB(dlState.bytesDownloaded),
                        formatHwMiB(dlState.totalBytes)
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    onClick = { HandwritingOnlineDownloadCoordinator.cancelDownload() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = stringResource(R.string.btn_cancel))
                }
            } else if (dlState.phase == HandwritingDownloadPhase.INSTALLING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.voice_online_dl_installing),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            dlState.feedback?.let { feedback ->
                val isError = feedback is HandwritingDownloadUiFeedback.DownloadFailed ||
                    feedback is HandwritingDownloadUiFeedback.InstallFailed
                Text(
                    text = formatFeedback(feedback),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            }
        }
    }

    @Composable
    private fun formatFeedback(feedback: HandwritingDownloadUiFeedback): String = when (feedback) {
        is HandwritingDownloadUiFeedback.Installed ->
            stringResource(R.string.voice_online_dl_feedback_installed, feedback.displayName)
        HandwritingDownloadUiFeedback.Cancelled ->
            stringResource(R.string.voice_online_dl_feedback_cancelled)
        is HandwritingDownloadUiFeedback.DownloadFailed ->
            stringResource(R.string.voice_online_dl_feedback_failed, formatDownloadError(feedback.reason))
        is HandwritingDownloadUiFeedback.InstallFailed ->
            stringResource(R.string.voice_online_dl_feedback_install_failed, feedback.reason.name)
    }

    @Composable
    private fun formatDownloadError(reason: ModelDownloadFailureReason): String = when (reason) {
        ModelDownloadFailureReason.CONSENT_REQUIRED -> stringResource(R.string.voice_online_dl_err_consent_required)
        ModelDownloadFailureReason.UNSAFE_URL -> stringResource(R.string.voice_online_dl_err_unsafe_url)
        ModelDownloadFailureReason.HTTP_ERROR -> stringResource(R.string.voice_online_dl_err_http)
        ModelDownloadFailureReason.NETWORK_ERROR -> stringResource(R.string.voice_online_dl_err_network)
        ModelDownloadFailureReason.TIMEOUT -> stringResource(R.string.voice_online_dl_err_timeout)
        ModelDownloadFailureReason.SHA256_MISMATCH -> stringResource(R.string.voice_online_dl_err_sha256)
        ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED -> stringResource(R.string.voice_online_dl_err_size)
        ModelDownloadFailureReason.IO_ERROR -> stringResource(R.string.voice_online_dl_err_io)
    }

    private fun formatHwMiB(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L).toDouble() / HW_DL_BYTES_PER_MIB)
}
