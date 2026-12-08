// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.voice

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.R
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.surfaceBackground

@Immutable
private data class InlineWaveformDisplay(
    val levels: List<Float> = emptyList(),
    val elapsedMs: Long = 0L
)

/**
 * Pure Compose Foundation (zero Material 3, zero animations/ripples on E-Ink) compact single-row
 * inline voice strip rendered in the header slot (`ToolbarMode.FULL`) or as a floating top-edge
 * overlay (`ToolbarMode.CANDIDATE_ONLY` / `NONE`) so `KeyGrid` stays mounted with zero height shift.
 */
@Suppress("LongParameterList")
@Composable
internal fun DuoInlineVoiceStrip(
    state: VoicePanelState,
    isPushToTalkCancelling: Boolean,
    onVoiceAction: (VoiceUiAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    isFloatingOverlay: Boolean = false
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val showCancelBanner = state.phase == VoicePhase.RECORDING && state.isPushToTalkActive && isPushToTalkCancelling
    val stripBg = if (showCancelBanner) colors.warningBackground else colors.barBackground
    val overlayBorder = if (isFloatingOverlay) {
        Modifier.border(width = 1.dp, color = colors.divider)
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(dimensions.toolbarHeight)
            .surfaceBackground(stripBg)
            .then(overlayBorder)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        when {
            showCancelBanner -> InlineCancelWarningContent(colors = colors)
            state.phase == VoicePhase.RECORDING -> InlineRecordingContent(
                state = state,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
            state.phase == VoicePhase.TRANSCRIBING -> InlineTranscribingContent(
                state = state,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
            state.phase == VoicePhase.POLISHING -> InlinePolishingContent(
                state = state,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
            state.phase == VoicePhase.ERROR -> InlineErrorContent(
                state = state,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
            !state.lastAutoInsertedText.isNullOrBlank() -> InlineUndoContent(
                insertedText = state.lastAutoInsertedText.orEmpty(),
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
            state.permissionGrantedNotice -> InlineReadyNoticeContent(
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Composable
private fun RowScope.InlineCancelWarningContent(colors: DuoColorTokens) {
    BasicText(
        text = stringResource(R.string.duo_voice_ptt_release_cancel),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.warningText,
            fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        ),
        modifier = Modifier.weight(1f)
    )
}

@Composable
private fun RowScope.InlineRecordingContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    var lastEinkRenderMs by remember { mutableLongStateOf(-1L) }
    var display by remember { mutableStateOf(InlineWaveformDisplay()) }

    LaunchedEffect(state.waveformLevels, state.elapsedMs, isEink) {
        if (!isEink) {
            display = InlineWaveformDisplay(state.waveformLevels, state.elapsedMs)
        } else {
            val nowMs = SystemClock.uptimeMillis()
            if (shouldEmitEinkWaveformFrame(lastEinkRenderMs, nowMs)) {
                lastEinkRenderMs = nowMs
                display = InlineWaveformDisplay(
                    levels = state.waveformLevels.map(::quantizeEinkBarLevel),
                    elapsedMs = state.elapsedMs
                )
            }
        }
    }

    if (!state.isPushToTalkActive) {
        InlineDismissChip(
            contentDesc = stringResource(R.string.duo_voice_cancel),
            colors = colors,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), "✕", FeedbackZone.TOOLBAR))
                onVoiceAction(VoiceUiAction.Cancel)
            }
        )
    }

    InlineWaveformCanvas(
        display = display,
        isEink = isEink,
        isNearLimit = state.isNearLimit,
        colors = colors,
        modifier = Modifier
            .width(46.dp)
            .fillMaxHeight()
            .padding(vertical = 4.dp)
    )

    BasicText(
        text = formatClockMmSs(display.elapsedMs),
        maxLines = 1,
        style = TextStyle(
            color = if (state.isNearLimit) colors.warningText else colors.keySecondaryText,
            fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f).sp,
            fontWeight = if (state.isNearLimit) FontWeight.SemiBold else FontWeight.Medium
        )
    )

    val centerText = when {
        state.interimText.isNotBlank() -> state.interimText
        state.isNearLimit -> stringResource(R.string.duo_voice_recording_near_limit)
        state.isPushToTalkActive -> stringResource(R.string.duo_voice_ptt_slide_cancel)
        else -> stringResource(R.string.duo_voice_recording_hint)
    }
    InlineTailScrollText(
        text = centerText,
        color = if (state.interimText.isNotBlank()) colors.keyText else colors.keySecondaryText,
        modifier = Modifier.weight(1f)
    )

    if (!state.isPushToTalkActive) {
        val stopLabel = stringResource(R.string.duo_voice_stop)
        InlineStopButton(
            contentDesc = stopLabel,
            colors = colors,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_stop"), stopLabel, FeedbackZone.ACTION))
                onVoiceAction(VoiceUiAction.StopRecording)
            }
        )
    }
}

@Composable
private fun RowScope.InlineTranscribingContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val label = stringResource(R.string.duo_voice_transcribing)
    val displayText = if (state.interimText.isNotBlank()) "$label ${state.interimText}" else label
    InlineTailScrollText(
        text = displayText,
        color = colors.keyText,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .weight(1f)
            .padding(start = 4.dp)
    )
    InlineDismissChip(
        contentDesc = stringResource(R.string.duo_voice_cancel),
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), "✕", FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.Cancel)
        }
    )
}

@Composable
private fun RowScope.InlinePolishingContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val badge = stringResource(R.string.duo_voice_polishing_badge)
    val text = if (state.rawText.isNotBlank()) "$badge ${state.rawText}" else badge
    InlineTailScrollText(
        text = text,
        color = colors.preeditText,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .weight(1f)
            .padding(start = 4.dp)
    )
    if (state.rawText.isNotBlank()) {
        val insertRawLabel = stringResource(R.string.duo_voice_insert_raw)
        InlineActionChip(
            label = insertRawLabel,
            highlighted = false,
            colors = colors,
            onClick = {
                onKeyPressDown(
                    FeedbackKey(KeyAction.Custom("voice_insert_raw"), insertRawLabel, FeedbackZone.TOOLBAR)
                )
                onVoiceAction(VoiceUiAction.InsertRaw)
            }
        )
    }
    InlineDismissChip(
        contentDesc = stringResource(R.string.duo_voice_cancel),
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), "✕", FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.Cancel)
        }
    )
}

@Composable
private fun RowScope.InlineErrorContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val code = state.errorCode ?: VoiceErrorCode.RECOGNITION_FAILED
    val message = resolveInlineVoiceErrorMessage(code, state.lockoutReason, state.errorDetail)
    val cta = resolveInlineVoiceErrorCta(code, state.canOpenSettings)
    val isWarning = code == VoiceErrorCode.NO_PERMISSION ||
        code == VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED ||
        code == VoiceErrorCode.LOCKED_OUT

    BasicText(
        text = message,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = if (isWarning) colors.warningText else colors.keyText,
            fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
            fontWeight = FontWeight.Medium
        ),
        modifier = Modifier
            .weight(1f)
            .padding(start = 4.dp)
    )
    if (cta != null) {
        val (ctaLabel, ctaAction) = cta
        InlineActionChip(
            label = ctaLabel,
            highlighted = true,
            colors = colors,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cta"), ctaLabel, FeedbackZone.ACTION))
                onVoiceAction(ctaAction)
            }
        )
    }
    InlineDismissChip(
        contentDesc = stringResource(R.string.duo_voice_cancel),
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_dismiss"), "✕", FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.ClearUndoBanner)
        }
    )
}

@Composable
private fun RowScope.InlineUndoContent(
    insertedText: String,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    BasicText(
        text = stringResource(R.string.duo_voice_inserted_banner, insertedText),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.keyText,
            fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
            fontWeight = FontWeight.Normal
        ),
        modifier = Modifier
            .weight(1f)
            .padding(start = 4.dp)
    )
    val undoLabel = stringResource(R.string.duo_voice_undo)
    InlineActionChip(
        label = undoLabel,
        highlighted = false,
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_undo"), undoLabel, FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.UndoLastInsert)
        }
    )
    InlineDismissChip(
        contentDesc = stringResource(R.string.duo_voice_cancel),
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_dismiss"), "✕", FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.ClearUndoBanner)
        }
    )
}

@Composable
private fun RowScope.InlineReadyNoticeContent(
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    BasicText(
        text = stringResource(R.string.duo_voice_permission_ready),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.keyText,
            fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
            fontWeight = FontWeight.Medium
        ),
        modifier = Modifier
            .weight(1f)
            .padding(start = 4.dp)
    )
    InlineDismissChip(
        contentDesc = stringResource(R.string.duo_voice_cancel),
        colors = colors,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_dismiss"), "✕", FeedbackZone.TOOLBAR))
            onVoiceAction(VoiceUiAction.ClearUndoBanner)
        }
    )
}

@Composable
private fun InlineTailScrollText(
    text: String,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Normal
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(text) {
        scrollState.scrollTo(scrollState.maxValue)
    }
    Box(
        modifier = modifier.horizontalScroll(scrollState),
        contentAlignment = Alignment.CenterStart
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            softWrap = false,
            style = TextStyle(
                color = color,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = fontWeight
            )
        )
    }
}

@Composable
private fun InlineWaveformCanvas(
    display: InlineWaveformDisplay,
    isEink: Boolean,
    isNearLimit: Boolean,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier
) {
    val activeColor = when {
        isNearLimit -> colors.warningText
        isEink -> colors.keyText
        else -> colors.accentKeyBackground
    }
    val idleColor = if (isEink) colors.keyText else colors.keyBorder
    Canvas(modifier = modifier) {
        val bars = VOICE_INLINE_WAVEFORM_BAR_COUNT
        val totalW = size.width
        val totalH = size.height
        if (totalW <= 0f || totalH <= 0f) return@Canvas
        val gap = (totalW / (bars * 2.4f)).coerceIn(1.5f, 4f)
        val barW = ((totalW - gap * (bars - 1)) / bars).coerceAtLeast(1.5f)
        val levels = display.levels.takeLast(bars)
        val offset = (bars - levels.size).coerceAtLeast(0)
        for (i in 0 until bars) {
            val sampleIdx = i - offset
            val rawLevel = if (sampleIdx in levels.indices) levels[sampleIdx].coerceIn(0f, 1f) else 0f
            val level = if (isEink) quantizeEinkBarLevel(rawLevel) else rawLevel.coerceAtLeast(0.15f)
            val barH = (totalH * level).coerceIn(3f, totalH)
            val left = i * (barW + gap)
            val top = (totalH - barH) * 0.5f
            val radius = if (isEink) CornerRadius.Zero else CornerRadius(barW * 0.45f, barW * 0.45f)
            drawRoundRect(
                color = if (rawLevel > 0.05f) activeColor else idleColor,
                topLeft = Offset(left, top),
                size = Size(barW, barH),
                cornerRadius = radius
            )
        }
    }
}

@Composable
private fun InlineStopButton(contentDesc: String, colors: DuoColorTokens, onClick: () -> Unit) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 42.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(colors.accentKeyBackground)
            .semantics {
                role = Role.Button
                contentDescription = contentDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(11.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(colors.accentKeyText)
        )
    }
}

@Composable
private fun InlineActionChip(label: String, highlighted: Boolean, colors: DuoColorTokens, onClick: () -> Unit) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (highlighted) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (highlighted) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics { role = Role.Button }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f).sp,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun InlineDismissChip(contentDesc: String, colors: DuoColorTokens, onClick: () -> Unit) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 32.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(colors.chipBackground)
            .semantics {
                role = Role.Button
                contentDescription = contentDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = "✕",
            maxLines = 1,
            style = TextStyle(
                color = colors.chipText,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Composable
private fun resolveInlineVoiceErrorMessage(
    code: VoiceErrorCode,
    lockoutReason: VoiceLockoutReason,
    detail: String?
): String = when (code) {
    VoiceErrorCode.NO_PERMISSION -> stringResource(R.string.duo_voice_err_no_permission)
    VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED -> stringResource(R.string.duo_voice_err_permission_denied)
    VoiceErrorCode.NO_MODEL -> stringResource(R.string.duo_voice_err_no_model)
    VoiceErrorCode.NOT_CONFIGURED -> stringResource(R.string.duo_voice_err_not_configured)
    VoiceErrorCode.LOCKED_OUT -> stringResource(
        if (lockoutReason == VoiceLockoutReason.HOST_DISABLED) {
            R.string.duo_voice_locked_host
        } else {
            R.string.duo_voice_locked_incognito
        }
    )
    VoiceErrorCode.AUDIO_UNAVAILABLE -> stringResource(R.string.duo_voice_err_audio_unavailable)
    VoiceErrorCode.TOO_SHORT -> stringResource(R.string.duo_voice_err_too_short)
    VoiceErrorCode.EMPTY_SPEECH -> stringResource(R.string.duo_voice_err_empty_speech)
    VoiceErrorCode.NETWORK_ERROR -> stringResource(R.string.duo_voice_err_network)
    VoiceErrorCode.TIMEOUT -> stringResource(R.string.duo_voice_err_timeout)
    VoiceErrorCode.RECOGNITION_FAILED -> {
        val base = stringResource(R.string.duo_voice_err_recognition_failed)
        if (detail.isNullOrBlank()) base else "$base ($detail)"
    }
}

@Composable
private fun resolveInlineVoiceErrorCta(code: VoiceErrorCode, canOpenSettings: Boolean): Pair<String, VoiceUiAction>? =
    when (code) {
        VoiceErrorCode.NO_PERMISSION ->
            stringResource(R.string.duo_voice_cta_grant_permission) to VoiceUiAction.RequestPermission
        VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED ->
            stringResource(R.string.duo_voice_cta_open_app_settings) to VoiceUiAction.OpenAppSettings
        VoiceErrorCode.NO_MODEL, VoiceErrorCode.NOT_CONFIGURED ->
            if (canOpenSettings) {
                stringResource(R.string.duo_voice_cta_open_settings) to VoiceUiAction.OpenVoiceSettings
            } else {
                null
            }
        VoiceErrorCode.AUDIO_UNAVAILABLE,
        VoiceErrorCode.RECOGNITION_FAILED,
        VoiceErrorCode.NETWORK_ERROR,
        VoiceErrorCode.TIMEOUT -> stringResource(R.string.duo_voice_redo) to VoiceUiAction.StartRecording
        VoiceErrorCode.TOO_SHORT,
        VoiceErrorCode.EMPTY_SPEECH,
        VoiceErrorCode.LOCKED_OUT -> null
    }
