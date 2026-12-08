// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.embed.KeyboardController
import dev.duoime.runtime.download.ModelDownloadFailureKind
import dev.duoime.runtime.download.ModelDownloadFeedback
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SETTINGS_BYTES_PER_MIB: Double = 1024.0 * 1024.0
private const val INLINE_MIN_HEIGHT_PCT: Int = 26
private const val INLINE_MAX_HEIGHT_PCT: Int = 54

/**
 * Reusable Material 3 collapsible settings card showing a concise 1-line [summary] under [title]
 * when collapsed and revealing [content] on tap. When [collapsible] is `false`, renders always
 * expanded without a toggle chevron.
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeCollapsibleCard(
    title: String,
    summary: String? = null,
    modifier: Modifier = Modifier,
    collapsible: Boolean = true,
    initiallyExpanded: Boolean = !collapsible,
    summaryIsWarning: Boolean = false,
    contentSpacing: Dp = 10.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    if (!collapsible) {
        Card(modifier = modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(contentSpacing)
            ) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                content()
            }
        }
        return
    }
    var expanded by rememberSaveable(title) { mutableStateOf(initiallyExpanded) }
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val cleanSummary = summary?.trim().orEmpty()
                    if (cleanSummary.isNotEmpty()) {
                        Text(
                            text = cleanSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (summaryIsWarning) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Text(
                    text = if (expanded) "▴" else "▾",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(contentSpacing),
                        content = content
                    )
                }
            }
        }
    }
}

/**
 * Reusable Material 3 settings row pairing a label with a trailing [Switch].
 */
@Composable
public fun DuoImeSettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * Keyboard height slider & preset chip group (`S`/`M`/`L` percentages).
 *
 * Set [showDualScreenRanges] to `true` in dual-screen IME hosts to show same-screen vs
 * opposite-screen range guidance.
 */
@Composable
public fun DuoImeHeightControlSection(
    heightFraction: Float,
    onHeightChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
    showDualScreenRanges: Boolean = false
) {
    val clamped = DisplayPlacementPolicy.clampHeightFraction(heightFraction)
    val pct = (clamped * 100f).roundToInt()
    val overlayMinPct = (DisplayPlacementPolicy.MIN_HEIGHT_FRACTION * 100f).roundToInt()
    val overlayMaxPct = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION * 100f).roundToInt()

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.duoime_pref_height_label, pct),
            style = MaterialTheme.typography.bodyMedium
        )
        if (showDualScreenRanges) {
            Text(
                text = stringResource(
                    R.string.duoime_pref_height_range_subtitle,
                    INLINE_MIN_HEIGHT_PCT,
                    INLINE_MAX_HEIGHT_PCT,
                    overlayMinPct,
                    overlayMaxPct
                ),
                style = MaterialTheme.typography.bodySmall
            )
        }
        Slider(
            value = clamped,
            onValueChange = onHeightChanged,
            valueRange = DisplayPlacementPolicy.MIN_HEIGHT_FRACTION..DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyboardController.HEIGHT_PRESETS.forEach { preset ->
                val presetPct = (preset * 100f).roundToInt()
                FilterChip(
                    selected = abs(heightFraction - preset) < 0.02f,
                    onClick = { onHeightChanged(preset) },
                    label = { Text("$presetPct%") }
                )
            }
        }
    }
}

internal fun formatSettingsMiB(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L).toDouble() / SETTINGS_BYTES_PER_MIB)

@Composable
internal fun formatModelDownloadFeedback(feedback: ModelDownloadFeedback): String = when (feedback) {
    is ModelDownloadFeedback.Installed -> stringResource(
        R.string.duoime_voice_online_dl_feedback_installed,
        feedback.displayName
    )
    ModelDownloadFeedback.Cancelled -> stringResource(R.string.duoime_voice_online_dl_feedback_cancelled)
    is ModelDownloadFeedback.Failed -> if (feedback.kind == ModelDownloadFailureKind.INSTALL_FAILED) {
        stringResource(R.string.duoime_voice_online_dl_feedback_install_failed, feedback.detail)
    } else {
        stringResource(
            R.string.duoime_voice_online_dl_feedback_failed,
            formatModelDownloadFailureKind(feedback.kind)
        )
    }
}

@Composable
internal fun formatModelDownloadFailureKind(kind: ModelDownloadFailureKind): String = when (kind) {
    ModelDownloadFailureKind.CONSENT_REQUIRED -> stringResource(R.string.duoime_voice_online_dl_err_consent_required)
    ModelDownloadFailureKind.UNSAFE_URL -> stringResource(R.string.duoime_voice_online_dl_err_unsafe_url)
    ModelDownloadFailureKind.HTTP_ERROR -> stringResource(R.string.duoime_voice_online_dl_err_http)
    ModelDownloadFailureKind.NETWORK_ERROR -> stringResource(R.string.duoime_voice_online_dl_err_network)
    ModelDownloadFailureKind.TIMEOUT -> stringResource(R.string.duoime_voice_online_dl_err_timeout)
    ModelDownloadFailureKind.SHA256_MISMATCH -> stringResource(R.string.duoime_voice_online_dl_err_sha256)
    ModelDownloadFailureKind.SIZE_LIMIT_EXCEEDED -> stringResource(R.string.duoime_voice_online_dl_err_size)
    ModelDownloadFailureKind.IO_ERROR -> stringResource(R.string.duoime_voice_online_dl_err_io)
    ModelDownloadFailureKind.INSTALL_FAILED -> stringResource(R.string.duoime_voice_online_dl_err_io)
}
