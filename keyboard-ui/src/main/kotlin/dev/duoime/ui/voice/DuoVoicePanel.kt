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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.R
import dev.duoime.ui.icon.MicIcon
import dev.duoime.ui.icon.MicOffIcon
import dev.duoime.ui.icon.SettingsIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure-JVM action metadata for [DuoVoicePanel] verified by zero-duplication invariant tests.
 */
object DuoVoicePanelMeta {
    fun visibleActions(): List<KeyAction> = listOf(KeyAction.ClosePanel, KeyAction.Newline, KeyAction.Enter)
}

@Immutable
private data class VoiceWaveformDisplay(
    val levels: List<Float> = emptyList()
)

/**
 * Pure Compose Foundation (zero Material 3, zero animations/ripples on E-Ink) dual-screen adaptive
 * voice input panel rendered inside `DuoKeyboardSurface`:
 * - Top strip: `[Offline / Online]` chip, `[Auto / 中 / EN]` language chip, optional `[✨ Polish]`
 *   chip (`online` flavor), elapsed timer (`00:08 / 01:00`), Settings icon button, and Close button.
 * - Center card: stepped/live waveform meter (`>= 200ms` throttle on E-Ink), idle/inserted banner
 *   with inline `[↺ Undo]`, two-phase preview (Stage-1 raw + `"Polishing…"` + `[Insert raw]` ->
 *   `[Polished | Raw]`), or inline actionable cards for `NO_PERMISSION` / `NO_MODEL` /
 *   `NOT_CONFIGURED` / `LOCKED_OUT` / `ERROR`.
 * - Bottom bar: `[Cancel / Back]` | `[Mic / Stop]` (tap-to-toggle + `> 300ms` push-to-talk) |
 *   `[Newline]` | `[Send / Search / ⏎]` (always active across capture, transcribing, polishing,
 *   and preview), alongside `[Redo]` and `[✓ Insert]` / `[Insert raw]` when available.
 */
@Suppress("LongParameterList")
@Composable
fun DuoVoicePanel(
    state: VoicePanelState,
    onVoiceAction: (VoiceUiAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onKeyAction: (KeyAction) -> Unit = {},
    canInsertNewline: Boolean = true,
    enterBehavior: EnterBehavior = EnterBehavior.Newline
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.keyboardBackground)
    ) {
        val availableHeightDp = if (constraints.hasBoundedHeight) maxHeight.value else VOICE_COMPACT_PANEL_THRESHOLD_DP
        val metrics = resolveVoicePanelLayoutMetrics(
            availableHeightDp = availableHeightDp,
            defaultVerticalPaddingDp = dimensions.gridVerticalPadding.value
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = dimensions.gridHorizontalPadding,
                    vertical = metrics.verticalPaddingDp.dp
                ),
            verticalArrangement = Arrangement.spacedBy(metrics.rowSpacingDp.dp)
        ) {
            VoiceTopStrip(
                state = state,
                metrics = metrics,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )

            VoiceCenterCard(
                state = state,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            VoiceBottomBar(
                state = state,
                metrics = metrics,
                colors = colors,
                canInsertNewline = canInsertNewline,
                enterBehavior = enterBehavior,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown,
                onKeyAction = onKeyAction
            )
        }
    }
}

@Composable
private fun VoiceTopStrip(
    state: VoicePanelState,
    metrics: VoicePanelLayoutMetrics,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val fontSizeSp = minOf(LocalDuoDimensions.current.toolbarFontSp, metrics.topStripHeightDp * 0.46f)
        .coerceAtLeast(9f)
    val canAdjustConfig = state.phase != VoicePhase.RECORDING &&
        state.phase != VoicePhase.TRANSCRIBING &&
        state.phase != VoicePhase.POLISHING &&
        !state.isLockedOut
    val engineLabel = stringResource(
        if (state.engineKind == VoiceEngineKind.ONLINE) R.string.duo_voice_engine_online else R.string.duo_voice_engine_offline
    )
    val langLabel = stringResource(
        when (state.languageHint) {
            VoiceLanguageHint.AUTO -> R.string.duo_voice_lang_auto
            VoiceLanguageHint.CHINESE -> R.string.duo_voice_lang_zh
            VoiceLanguageHint.ENGLISH -> R.string.duo_voice_lang_en
        }
    )
    val closeDesc = stringResource(R.string.duo_voice_close)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.topStripHeightDp.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            VoiceChipButton(
                label = engineLabel,
                selected = state.engineKind == VoiceEngineKind.ONLINE,
                enabled = state.onlineSupported && canAdjustConfig,
                colors = colors,
                fontSizeSp = fontSizeSp,
                onClick = {
                    val target = if (state.engineKind == VoiceEngineKind.ONLINE) {
                        VoiceEngineKind.OFFLINE
                    } else {
                        VoiceEngineKind.ONLINE
                    }
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_engine"), engineLabel, FeedbackZone.TOOLBAR))
                    onVoiceAction(VoiceUiAction.SelectEngine(target))
                }
            )
            VoiceChipButton(
                label = langLabel,
                selected = state.languageHint != VoiceLanguageHint.AUTO,
                enabled = canAdjustConfig,
                colors = colors,
                fontSizeSp = fontSizeSp,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_lang"), langLabel, FeedbackZone.TOOLBAR))
                    onVoiceAction(VoiceUiAction.SelectLanguageHint(nextVoiceLanguageHint(state.languageHint)))
                }
            )
            if (state.onlineSupported) {
                val polishLabel = formatPolishChipLabel(state.polishPreset)
                VoiceChipButton(
                    label = polishLabel,
                    selected = state.polishPreset != VoicePolishPreset.OFF,
                    enabled = canAdjustConfig,
                    colors = colors,
                    fontSizeSp = fontSizeSp,
                    onClick = {
                        onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_polish"), polishLabel, FeedbackZone.TOOLBAR))
                        onVoiceAction(VoiceUiAction.SelectPolishPreset(nextVoicePolishPreset(state.polishPreset)))
                    }
                )
            }
        }

        VoiceTimerBadge(
            elapsedMs = state.elapsedMs,
            maxDurationMs = state.maxDurationMs,
            isNearLimit = state.isNearLimit,
            fontSizeSp = fontSizeSp,
            colors = colors
        )

        if (state.canOpenSettings) {
            val settingsDesc = stringResource(R.string.duo_voice_settings)
            VoiceIconChipButton(
                enabled = canAdjustConfig,
                colors = colors,
                contentDesc = settingsDesc,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_settings"), settingsDesc, FeedbackZone.ACTION))
                    onVoiceAction(VoiceUiAction.OpenVoiceSettings)
                }
            ) { tint ->
                SettingsIcon(tint = tint, iconSize = 15.dp)
            }
        }

        VoiceChipButton(
            label = "✕",
            selected = false,
            enabled = true,
            colors = colors,
            fontSizeSp = fontSizeSp,
            contentDesc = closeDesc,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, closeDesc, FeedbackZone.ACTION))
                onVoiceAction(VoiceUiAction.ClosePanel)
            }
        )
    }
}

@Composable
private fun VoiceTimerBadge(
    elapsedMs: Long,
    maxDurationMs: Long,
    isNearLimit: Boolean,
    fontSizeSp: Float,
    colors: DuoColorTokens
) {
    val bg = if (isNearLimit) colors.warningBackground else colors.barBackground
    val fg = if (isNearLimit) colors.warningText else colors.keySecondaryText
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = formatVoiceDuration(elapsedMs, maxDurationMs),
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = (fontSizeSp - 1f).coerceAtLeast(9f).sp,
                fontWeight = if (isNearLimit) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun VoiceCenterCard(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val corner = RoundedCornerShape(LocalDuoDimensions.current.keyCornerRadius)
    Box(
        modifier = modifier
            .clip(corner)
            .background(colors.barBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        when {
            state.isLockedOut -> VoiceLockedOutCard(state.lockoutReason, colors)
            state.phase == VoicePhase.ERROR -> VoiceErrorCard(state, colors, onVoiceAction, onKeyPressDown)
            state.phase == VoicePhase.POLISHING || state.phase == VoicePhase.PREVIEW ->
                VoicePreviewContent(state, colors, onVoiceAction, onKeyPressDown)
            state.phase == VoicePhase.TRANSCRIBING -> VoiceTranscribingContent(state, colors)
            state.phase == VoicePhase.RECORDING -> VoiceRecordingContent(state, colors)
            else -> VoiceIdleContent(state, colors, onVoiceAction, onKeyPressDown)
        }
    }
}

@Composable
private fun VoiceLockedOutCard(reason: VoiceLockoutReason, colors: DuoColorTokens) {
    val message = stringResource(
        when (reason) {
            VoiceLockoutReason.PASSWORD_FIELD -> R.string.duo_voice_locked_password
            VoiceLockoutReason.INCOGNITO -> R.string.duo_voice_locked_incognito
            VoiceLockoutReason.HOST_DISABLED -> R.string.duo_voice_locked_host
            VoiceLockoutReason.NONE -> R.string.duo_voice_idle_hint
        }
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        MicOffIcon(tint = colors.keySecondaryText, iconSize = 24.dp)
        BasicText(
            text = message,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.keyText,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        )
    }
}

@Composable
private fun VoiceErrorCard(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val code = state.errorCode ?: VoiceErrorCode.RECOGNITION_FAILED
    val message = resolveVoiceErrorMessage(code, state.errorDetail)
    val ctaSpec = resolveVoiceErrorCta(code, state.canOpenSettings)
    val fontSizeSp = LocalDuoDimensions.current.toolbarFontSp

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (code == VoiceErrorCode.NO_PERMISSION ||
            code == VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED ||
            code == VoiceErrorCode.LOCKED_OUT
        ) {
            MicOffIcon(tint = colors.warningText, iconSize = 22.dp)
        }
        BasicText(
            text = message,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.keyText,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        )
        if (ctaSpec != null) {
            val (ctaLabel, ctaAction) = ctaSpec
            VoiceInlineCtaButton(
                label = ctaLabel,
                colors = colors,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cta"), ctaLabel, FeedbackZone.ACTION))
                    onVoiceAction(ctaAction)
                }
            )
        }
    }
}

@Composable
private fun VoiceRecordingContent(state: VoicePanelState, colors: DuoColorTokens) {
    val themePreset = LocalDuoThemePreset.current
    val isEink = themePreset == DuoThemePreset.EINK
    var lastEinkRenderMs by remember { mutableLongStateOf(-1L) }
    var renderedWaveform by remember { mutableStateOf(VoiceWaveformDisplay()) }

    LaunchedEffect(state.waveformLevels, isEink) {
        if (!isEink) {
            renderedWaveform = VoiceWaveformDisplay(state.waveformLevels)
        } else {
            val nowMs = SystemClock.uptimeMillis()
            if (shouldEmitEinkWaveformFrame(lastEinkRenderMs, nowMs)) {
                lastEinkRenderMs = nowMs
                renderedWaveform = VoiceWaveformDisplay(state.waveformLevels.map(::quantizeEinkBarLevel))
            }
        }
    }

    val statusText = when {
        state.isNearLimit -> stringResource(R.string.duo_voice_recording_near_limit)
        state.isPushToTalkActive -> stringResource(R.string.duo_voice_recording_ptt_hint)
        else -> stringResource(R.string.duo_voice_recording_hint)
    }

    if (state.interimText.isBlank()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly
        ) {
            VoiceWaveformCanvas(
                display = renderedWaveform,
                isEink = isEink,
                colors = colors,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 4.dp)
            )
            VoiceRecordingStatusText(
                statusText = statusText,
                isNearLimit = state.isNearLimit,
                colors = colors,
                textAlign = TextAlign.Center
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            VoiceLiveDraftTextBox(
                text = state.interimText,
                colors = colors,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VoiceWaveformCanvas(
                    display = renderedWaveform,
                    isEink = isEink,
                    colors = colors,
                    modifier = Modifier
                        .width(88.dp)
                        .fillMaxHeight()
                )
                VoiceRecordingStatusText(
                    statusText = statusText,
                    isNearLimit = state.isNearLimit,
                    colors = colors,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun VoiceLiveDraftTextBox(text: String, colors: DuoColorTokens, modifier: Modifier = Modifier) {
    val dimensions = LocalDuoDimensions.current
    val scrollState = rememberScrollState()
    LaunchedEffect(text) {
        scrollState.scrollTo(scrollState.maxValue)
    }
    Box(
        modifier = modifier.verticalScroll(scrollState),
        contentAlignment = Alignment.TopStart
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = colors.keyText,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = FontWeight.Normal,
                lineHeight = (dimensions.barButtonFontSp + 5f).sp
            )
        )
    }
}

@Composable
private fun VoiceRecordingStatusText(
    statusText: String,
    isNearLimit: Boolean,
    colors: DuoColorTokens,
    textAlign: TextAlign,
    modifier: Modifier = Modifier
) {
    BasicText(
        text = statusText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = if (isNearLimit) colors.warningText else colors.keySecondaryText,
            fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f).sp,
            fontWeight = if (isNearLimit) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = textAlign
        ),
        modifier = modifier
    )
}

@Composable
private fun VoiceWaveformCanvas(
    display: VoiceWaveformDisplay,
    isEink: Boolean,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier
) {
    val barColor = if (isEink) colors.keyText else colors.accentKeyBackground
    val idleBarColor = if (isEink) colors.keyText else colors.keyBorder
    Canvas(modifier = modifier) {
        val bars = VOICE_WAVEFORM_BAR_COUNT
        val totalW = size.width
        val totalH = size.height
        if (totalW <= 0f || totalH <= 0f) return@Canvas
        val gap = (totalW / (bars * 2.2f)).coerceIn(2f, 8f)
        val barW = ((totalW - gap * (bars - 1)) / bars).coerceAtLeast(2f)
        val levels = display.levels
        val offset = (bars - levels.size).coerceAtLeast(0)
        for (i in 0 until bars) {
            val sampleIdx = i - offset
            val rawLevel = if (sampleIdx in levels.indices) levels[sampleIdx].coerceIn(0f, 1f) else 0f
            val level = if (isEink) quantizeEinkBarLevel(rawLevel) else rawLevel.coerceAtLeast(0.10f)
            val barH = (totalH * level).coerceIn(4f, totalH)
            val left = i * (barW + gap)
            val top = (totalH - barH) * 0.5f
            val radius = if (isEink) CornerRadius.Zero else CornerRadius(barW * 0.45f, barW * 0.45f)
            drawRoundRect(
                color = if (rawLevel > 0.05f) barColor else idleBarColor,
                topLeft = Offset(left, top),
                size = Size(barW, barH),
                cornerRadius = radius
            )
        }
    }
}

@Composable
private fun VoiceTranscribingContent(state: VoicePanelState, colors: DuoColorTokens) {
    val label = stringResource(R.string.duo_voice_transcribing)
    if (state.interimText.isBlank()) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            BasicText(
                text = label,
                maxLines = 1,
                style = TextStyle(
                    color = colors.keyText,
                    fontSize = LocalDuoDimensions.current.barButtonFontSp.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
            )
            BasicText(
                text = formatClockMmSs(state.elapsedMs),
                maxLines = 1,
                style = TextStyle(
                    color = colors.keySecondaryText,
                    fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                    fontWeight = FontWeight.Medium
                )
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            VoiceLiveDraftTextBox(
                text = state.interimText,
                colors = colors,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
            BasicText(
                text = "$label · ${formatClockMmSs(state.elapsedMs)}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = colors.keySecondaryText,
                    fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f).sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.End
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun rememberLatencySummary(recognitionLatencyMs: Long?, polishLatencyMs: Long?): String? {
    if (recognitionLatencyMs == null) return null
    val asrStr = formatVoiceLatency(recognitionLatencyMs)
    return if (polishLatencyMs != null) {
        stringResource(R.string.duo_voice_latency_asr_polish, asrStr, formatVoiceLatency(polishLatencyMs))
    } else {
        stringResource(R.string.duo_voice_latency_asr, asrStr)
    }
}

@Composable
private fun VoicePreviewContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val hasPolished = !state.polishedText.isNullOrBlank()
    val isPolishing = state.phase == VoicePhase.POLISHING
    val latencySummary = rememberLatencySummary(state.recognitionLatencyMs, state.polishLatencyMs)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isPolishing || hasPolished || state.polishFellBackNotice || latencySummary != null) {
            VoicePreviewHeader(
                isPolishing = isPolishing,
                hasPolished = hasPolished,
                showingRaw = state.showingRaw,
                fellBackNotice = state.polishFellBackNotice,
                latencySummary = latencySummary,
                colors = colors,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopStart
        ) {
            BasicText(
                text = state.activePreviewText,
                style = TextStyle(
                    color = colors.keyText,
                    fontSize = dimensions.barButtonFontSp.sp,
                    fontWeight = FontWeight.Normal,
                    lineHeight = (dimensions.barButtonFontSp + 5f).sp
                )
            )
        }
    }
}

@Composable
private fun VoiceLatencyLabel(
    latencySummary: String,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start
) {
    BasicText(
        text = latencySummary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.keySecondaryText,
            fontSize = fontSizeSp.sp,
            fontWeight = FontWeight.Normal,
            textAlign = textAlign
        ),
        modifier = modifier
    )
}

@Suppress("LongParameterList")
@Composable
private fun VoicePreviewHeader(
    isPolishing: Boolean,
    hasPolished: Boolean,
    showingRaw: Boolean,
    fellBackNotice: Boolean,
    latencySummary: String?,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f)
    val latencyFontSizeSp = (fontSizeSp - 1f).coerceAtLeast(9f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isPolishing) {
            BasicText(
                text = stringResource(R.string.duo_voice_polishing_badge),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = colors.preeditText,
                    fontSize = fontSizeSp.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                modifier = Modifier.weight(1f)
            )
            if (latencySummary != null) {
                VoiceLatencyLabel(latencySummary = latencySummary, colors = colors, fontSizeSp = latencyFontSizeSp)
            }
            val insertRawLabel = stringResource(R.string.duo_voice_insert_raw)
            VoiceChipButton(
                label = insertRawLabel,
                selected = false,
                enabled = true,
                colors = colors,
                fontSizeSp = fontSizeSp,
                onClick = {
                    onKeyPressDown(
                        FeedbackKey(KeyAction.Custom("voice_insert_raw"), insertRawLabel, FeedbackZone.ACTION)
                    )
                    onVoiceAction(VoiceUiAction.InsertRaw)
                }
            )
        } else if (hasPolished) {
            val polishedLabel = stringResource(R.string.duo_voice_tab_polished)
            val rawLabel = stringResource(R.string.duo_voice_tab_raw)
            VoiceChipButton(
                label = polishedLabel,
                selected = !showingRaw,
                enabled = true,
                colors = colors,
                fontSizeSp = fontSizeSp,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_tab"), polishedLabel, FeedbackZone.TOOLBAR))
                    onVoiceAction(VoiceUiAction.SetShowingRaw(false))
                }
            )
            VoiceChipButton(
                label = rawLabel,
                selected = showingRaw,
                enabled = true,
                colors = colors,
                fontSizeSp = fontSizeSp,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_tab"), rawLabel, FeedbackZone.TOOLBAR))
                    onVoiceAction(VoiceUiAction.SetShowingRaw(true))
                }
            )
            if (latencySummary != null) {
                VoiceLatencyLabel(
                    latencySummary = latencySummary,
                    colors = colors,
                    fontSizeSp = latencyFontSizeSp,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f)
                )
            }
        } else if (fellBackNotice) {
            BasicText(
                text = stringResource(R.string.duo_voice_polish_fallback_notice),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = colors.warningText,
                    fontSize = fontSizeSp.sp,
                    fontWeight = FontWeight.Medium
                ),
                modifier = Modifier.weight(1f)
            )
            if (latencySummary != null) {
                VoiceLatencyLabel(latencySummary = latencySummary, colors = colors, fontSizeSp = latencyFontSizeSp)
            }
        } else if (latencySummary != null) {
            VoiceLatencyLabel(
                latencySummary = latencySummary,
                colors = colors,
                fontSizeSp = latencyFontSizeSp,
                textAlign = TextAlign.End,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun VoiceIdleContent(
    state: VoicePanelState,
    colors: DuoColorTokens,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val lastInserted = state.lastAutoInsertedText
    val latencySummary = rememberLatencySummary(state.recognitionLatencyMs, state.polishLatencyMs)
    val latencyFontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1.5f).coerceAtLeast(9.5f)
    if (!lastInserted.isNullOrBlank()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                BasicText(
                    text = stringResource(R.string.duo_voice_inserted_banner, lastInserted),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = colors.keyText,
                        fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Start
                    )
                )
                if (latencySummary != null) {
                    VoiceLatencyLabel(
                        latencySummary = latencySummary,
                        colors = colors,
                        fontSizeSp = latencyFontSizeSp,
                        textAlign = TextAlign.Start
                    )
                }
            }
            if (!state.isLockedOut) {
                val undoLabel = stringResource(R.string.duo_voice_undo)
                VoiceInlineCtaButton(
                    label = undoLabel,
                    colors = colors,
                    onClick = {
                        onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_undo"), undoLabel, FeedbackZone.ACTION))
                        onVoiceAction(VoiceUiAction.UndoLastInsert)
                    }
                )
            }
        }
    } else {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            MicIcon(tint = colors.keySecondaryText, iconSize = 24.dp)
            BasicText(
                text = stringResource(R.string.duo_voice_idle_hint),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = colors.keySecondaryText,
                    fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
            )
            if (latencySummary != null) {
                VoiceLatencyLabel(
                    latencySummary = latencySummary,
                    colors = colors,
                    fontSizeSp = latencyFontSizeSp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun VoiceBottomBar(
    state: VoicePanelState,
    metrics: VoicePanelLayoutMetrics,
    colors: DuoColorTokens,
    canInsertNewline: Boolean,
    enterBehavior: EnterBehavior,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyAction: (KeyAction) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val fontSizeSp = minOf(dimensions.barButtonFontSp, metrics.bottomBarHeightDp * 0.45f).coerceAtLeast(9f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.bottomBarHeightDp.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (state.phase) {
            VoicePhase.PREVIEW -> VoicePreviewBottomControls(
                state = state,
                colors = colors,
                fontSizeSp = fontSizeSp,
                enterBehavior = enterBehavior,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown,
                onKeyAction = onKeyAction
            )
            VoicePhase.POLISHING -> VoicePolishingBottomControls(
                state = state,
                colors = colors,
                fontSizeSp = fontSizeSp,
                enterBehavior = enterBehavior,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown,
                onKeyAction = onKeyAction
            )
            else -> VoiceCaptureBottomControls(
                state = state,
                colors = colors,
                fontSizeSp = fontSizeSp,
                canInsertNewline = canInsertNewline,
                enterBehavior = enterBehavior,
                onVoiceAction = onVoiceAction,
                onKeyPressDown = onKeyPressDown,
                onKeyAction = onKeyAction
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun RowScope.VoicePreviewBottomControls(
    state: VoicePanelState,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    enterBehavior: EnterBehavior,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyAction: (KeyAction) -> Unit
) {
    val cancelLabel = stringResource(R.string.duo_voice_cancel)
    val redoLabel = stringResource(R.string.duo_voice_redo)
    val insertLabel = stringResource(R.string.duo_voice_insert)
    val enterKind = resolveVoiceEnterActionKind(enterBehavior)
    VoiceBottomButton(
        label = cancelLabel,
        enabled = true,
        highlighted = false,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(0.85f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), cancelLabel, FeedbackZone.ACTION))
            onVoiceAction(VoiceUiAction.Cancel)
        }
    )
    VoiceBottomButton(
        label = redoLabel,
        enabled = !state.isLockedOut,
        highlighted = false,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(0.85f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_redo"), redoLabel, FeedbackZone.ACTION))
            onVoiceAction(VoiceUiAction.Redo)
        }
    )
    VoiceBottomButton(
        label = insertLabel,
        enabled = !state.isLockedOut && state.activePreviewText.isNotBlank(),
        highlighted = !enterKind.isHighlightedAction,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(1.05f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_insert"), insertLabel, FeedbackZone.ENTER))
            onVoiceAction(VoiceUiAction.InsertActive)
        }
    )
    VoiceSubmitActionButton(
        enterBehavior = enterBehavior,
        enabled = isVoiceSubmitActionEnabled(state),
        useSubmitAction = true,
        colors = colors,
        fontSizeSp = fontSizeSp,
        weight = 1.05f,
        onVoiceAction = onVoiceAction,
        onKeyPressDown = onKeyPressDown,
        onKeyAction = onKeyAction
    )
}

@Suppress("LongParameterList")
@Composable
private fun RowScope.VoicePolishingBottomControls(
    state: VoicePanelState,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    enterBehavior: EnterBehavior,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyAction: (KeyAction) -> Unit
) {
    val cancelLabel = stringResource(R.string.duo_voice_cancel)
    val insertRawLabel = stringResource(R.string.duo_voice_insert_raw)
    val enterKind = resolveVoiceEnterActionKind(enterBehavior)
    VoiceBottomButton(
        label = cancelLabel,
        enabled = true,
        highlighted = false,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(0.9f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), cancelLabel, FeedbackZone.ACTION))
            onVoiceAction(VoiceUiAction.Cancel)
        }
    )
    VoiceBottomButton(
        label = insertRawLabel,
        enabled = !state.isLockedOut && state.rawText.isNotBlank(),
        highlighted = !enterKind.isHighlightedAction,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(1.3f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_insert_raw"), insertRawLabel, FeedbackZone.ENTER))
            onVoiceAction(VoiceUiAction.InsertRaw)
        }
    )
    VoiceSubmitActionButton(
        enterBehavior = enterBehavior,
        enabled = isVoiceSubmitActionEnabled(state),
        useSubmitAction = true,
        colors = colors,
        fontSizeSp = fontSizeSp,
        weight = 1.1f,
        onVoiceAction = onVoiceAction,
        onKeyPressDown = onKeyPressDown,
        onKeyAction = onKeyAction
    )
}

@Suppress("LongParameterList")
@Composable
private fun RowScope.VoiceCaptureBottomControls(
    state: VoicePanelState,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    canInsertNewline: Boolean,
    enterBehavior: EnterBehavior,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyAction: (KeyAction) -> Unit
) {
    val cancelLabel = stringResource(R.string.duo_voice_cancel)
    val backLabel = stringResource(R.string.duo_key_back)
    val newlineLabel = stringResource(R.string.duo_voice_newline)
    val isBusy = state.phase == VoicePhase.RECORDING || state.phase == VoicePhase.TRANSCRIBING

    VoiceBottomButton(
        label = if (isBusy) cancelLabel else backLabel,
        enabled = true,
        highlighted = false,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(0.95f),
        onClick = {
            if (isBusy) {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_cancel"), cancelLabel, FeedbackZone.ACTION))
                onVoiceAction(VoiceUiAction.Cancel)
            } else {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                onVoiceAction(VoiceUiAction.ClosePanel)
            }
        }
    )

    VoiceMicPad(
        state = state,
        fontSizeSp = fontSizeSp,
        onVoiceAction = onVoiceAction,
        onKeyPressDown = onKeyPressDown,
        modifier = Modifier.weight(1.7f)
    )

    VoiceBottomButton(
        label = newlineLabel,
        enabled = isVoiceNewlineActionEnabled(state, canInsertNewline),
        highlighted = false,
        colors = colors,
        fontSizeSp = fontSizeSp,
        modifier = Modifier.weight(0.95f),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Newline, newlineLabel, FeedbackZone.ACTION))
            if (isBusy) {
                onVoiceAction(VoiceUiAction.SubmitNewline)
            } else {
                onVoiceAction(VoiceUiAction.ClearUndoBanner)
                onKeyAction(KeyAction.Newline)
            }
        }
    )

    VoiceSubmitActionButton(
        enterBehavior = enterBehavior,
        enabled = isVoiceSubmitActionEnabled(state),
        useSubmitAction = isBusy,
        colors = colors,
        fontSizeSp = fontSizeSp,
        weight = 1.05f,
        onVoiceAction = onVoiceAction,
        onKeyPressDown = onKeyPressDown,
        onKeyAction = onKeyAction
    )
}

internal fun isVoiceSubmitActionEnabled(state: VoicePanelState): Boolean = !state.isLockedOut

internal fun isVoiceNewlineActionEnabled(state: VoicePanelState, canInsertNewline: Boolean): Boolean =
    !state.isLockedOut && canInsertNewline

@Suppress("LongParameterList")
@Composable
private fun RowScope.VoiceSubmitActionButton(
    enterBehavior: EnterBehavior,
    enabled: Boolean,
    useSubmitAction: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    weight: Float,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyAction: (KeyAction) -> Unit
) {
    val enterKind = resolveVoiceEnterActionKind(enterBehavior)
    val enterLabel = resolveVoiceEnterActionLabel(enterKind)
    val enterDesc = resolveVoiceEnterActionContentDesc(enterKind, enterLabel)
    VoiceBottomButton(
        label = enterLabel,
        enabled = enabled,
        highlighted = enterKind.isHighlightedAction && enabled,
        colors = colors,
        fontSizeSp = fontSizeSp,
        contentDesc = enterDesc,
        modifier = Modifier.weight(weight),
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Enter, enterDesc, FeedbackZone.ENTER))
            if (useSubmitAction) {
                onVoiceAction(VoiceUiAction.SubmitEnter)
            } else {
                onVoiceAction(VoiceUiAction.ClearUndoBanner)
                onKeyAction(KeyAction.Enter)
            }
        }
    )
}

@Composable
private fun VoiceMicPad(
    state: VoicePanelState,
    fontSizeSp: Float,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val enabled = isVoiceMicPadEnabled(state)
    val isRecording = state.phase == VoicePhase.RECORDING
    val label = stringResource(if (isRecording) R.string.duo_voice_stop else R.string.duo_voice_speak)
    val currentPhase = rememberUpdatedState(state.phase)
    val currentEnabled = rememberUpdatedState(enabled)
    val currentLabel = rememberUpdatedState(label)
    val currentOnVoiceAction = rememberUpdatedState(onVoiceAction)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val gestureMachine = remember { VoiceMicGestureMachine() }
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val pointerController = remember(gestureMachine, scope) {
        VoiceMicPointerController(
            gestureMachine = gestureMachine,
            scope = scope,
            phaseProvider = { currentPhase.value },
            enabledProvider = { currentEnabled.value },
            labelProvider = { currentLabel.value },
            onPressedChanged = { pressed = it },
            onVoiceAction = { currentOnVoiceAction.value(it) },
            onKeyPressDown = { currentOnKeyPressDown.value(it) }
        )
    }

    LaunchedEffect(enabled) {
        if (!enabled) pointerController.cancel()
    }
    DisposableEffect(pointerController) {
        onDispose { pointerController.cancel() }
    }

    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = when {
        !enabled -> colors.actionKeyBackground
        isRecording || pressed -> colors.accentKeyPressedBackground
        else -> colors.accentKeyBackground
    }
    val fg = if (enabled) colors.accentKeyText else colors.disabledTextColor()

    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(corner)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .semantics {
                role = Role.Button
                contentDescription = label
                if (enabled) {
                    onClick(label = label, action = pointerController::performAccessibilityClick)
                } else {
                    disabled()
                }
            }
            .pointerInput(pointerController) {
                try {
                    awaitPointerEventScope {
                        runVoiceMicPointerLoop(pointerController)
                    }
                } finally {
                    pointerController.cancel()
                }
            }
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isRecording) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(fg)
            )
        } else if (state.isLockedOut) {
            MicOffIcon(tint = fg, iconSize = 18.dp)
        } else {
            MicIcon(tint = fg, iconSize = 18.dp)
        }
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Suppress("LongParameterList")
private class VoiceMicPointerController(
    val gestureMachine: VoiceMicGestureMachine,
    val scope: CoroutineScope,
    val phaseProvider: () -> VoicePhase,
    val enabledProvider: () -> Boolean,
    val labelProvider: () -> String,
    val onPressedChanged: (Boolean) -> Unit,
    val onVoiceAction: (VoiceUiAction) -> Unit,
    val onKeyPressDown: (FeedbackKey) -> Unit
) {
    var activePointerId: Long? = null
    var pttJob: Job? = null

    fun handleDown(pointerId: Long) {
        activePointerId = pointerId
        onPressedChanged(true)
        val action = gestureMachine.onPressDown(phaseProvider(), SystemClock.uptimeMillis())
        if (action != null) {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_mic"), labelProvider(), FeedbackZone.ACTION))
            onVoiceAction(action)
        }
        pttJob?.cancel()
        pttJob = scope.launch {
            delay(VOICE_PTT_HOLD_THRESHOLD_MS)
            val holdAction = gestureMachine.onHoldThresholdElapsed(
                phase = phaseProvider(),
                nowMs = SystemClock.uptimeMillis()
            )
            if (holdAction != null) onVoiceAction(holdAction)
        }
    }

    fun handleUp(cancelled: Boolean) {
        activePointerId = null
        onPressedChanged(false)
        pttJob?.cancel()
        pttJob = null
        val releaseAction = gestureMachine.onRelease(
            phase = phaseProvider(),
            nowMs = SystemClock.uptimeMillis(),
            cancelled = cancelled
        )
        if (releaseAction != null) {
            if (!cancelled) {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("voice_stop"), labelProvider(), FeedbackZone.ACTION))
            }
            onVoiceAction(releaseAction)
        }
    }

    fun cancel() {
        handleUp(cancelled = true)
    }

    fun performAccessibilityClick(): Boolean {
        val action = resolveVoiceMicAccessibilityAction(phaseProvider(), enabledProvider()) ?: return false
        val keyName = if (action == VoiceUiAction.StopRecording) "voice_stop" else "voice_mic"
        onKeyPressDown(FeedbackKey(KeyAction.Custom(keyName), labelProvider(), FeedbackZone.ACTION))
        onVoiceAction(action)
        return true
    }
}

private fun isVoiceMicPadEnabled(state: VoicePanelState): Boolean {
    val isPermissionError = state.phase == VoicePhase.ERROR && (
        state.errorCode == VoiceErrorCode.NO_PERMISSION ||
            state.errorCode == VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED
        )
    return !state.isLockedOut && state.phase != VoicePhase.TRANSCRIBING && !isPermissionError
}

private suspend fun AwaitPointerEventScope.runVoiceMicPointerLoop(controller: VoiceMicPointerController) {
    while (true) {
        val event = awaitPointerEvent()
        for (change in event.changes) {
            val pid = change.id.value
            val isFreshPress = !change.isConsumed && change.pressed && !change.previousPressed &&
                controller.activePointerId == null && controller.enabledProvider()
            when {
                change.isConsumed && controller.activePointerId == pid ->
                    controller.handleUp(cancelled = true)
                isFreshPress -> {
                    change.consume()
                    controller.handleDown(pid)
                }
                controller.activePointerId == pid && !change.pressed -> {
                    change.consume()
                    controller.handleUp(cancelled = false)
                }
            }
        }
        val activeId = controller.activePointerId
        if (activeId != null && event.changes.none { it.id.value == activeId }) {
            controller.handleUp(cancelled = true)
        }
    }
}

@Composable
private fun formatPolishChipLabel(preset: VoicePolishPreset): String {
    val name = stringResource(
        when (preset) {
            VoicePolishPreset.OFF -> R.string.duo_voice_polish_off
            VoicePolishPreset.CLEAN -> R.string.duo_voice_polish_clean
            VoicePolishPreset.CONCISE -> R.string.duo_voice_polish_concise
            VoicePolishPreset.TRANSLATE_EN_ZH -> R.string.duo_voice_polish_translate
            VoicePolishPreset.CUSTOM -> R.string.duo_voice_polish_custom
        }
    )
    return if (preset == VoicePolishPreset.OFF) name else "✨ $name"
}

@Composable
private fun resolveVoiceErrorMessage(code: VoiceErrorCode, detail: String?): String = when (code) {
    VoiceErrorCode.NO_PERMISSION -> stringResource(R.string.duo_voice_err_no_permission)
    VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED -> stringResource(R.string.duo_voice_err_permission_denied)
    VoiceErrorCode.NO_MODEL -> stringResource(R.string.duo_voice_err_no_model)
    VoiceErrorCode.NOT_CONFIGURED -> stringResource(R.string.duo_voice_err_not_configured)
    VoiceErrorCode.LOCKED_OUT -> stringResource(R.string.duo_voice_locked_incognito)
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
private fun resolveVoiceErrorCta(code: VoiceErrorCode, canOpenSettings: Boolean): Pair<String, VoiceUiAction>? =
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
        VoiceErrorCode.TOO_SHORT,
        VoiceErrorCode.EMPTY_SPEECH,
        VoiceErrorCode.RECOGNITION_FAILED,
        VoiceErrorCode.NETWORK_ERROR,
        VoiceErrorCode.TIMEOUT -> stringResource(R.string.duo_voice_redo) to VoiceUiAction.Redo
        VoiceErrorCode.LOCKED_OUT -> null
    }

@Suppress("LongParameterList")
@Composable
private fun VoiceChipButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    contentDesc: String? = null,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    val semanticsModifier = if (contentDesc != null) {
        Modifier.semantics {
            role = Role.Button
            contentDescription = contentDesc
        }
    } else {
        Modifier
    }
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 34.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .then(semanticsModifier)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun VoiceInlineCtaButton(label: String, colors: DuoColorTokens, onClick: () -> Unit) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(colors.chipSelectedBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics { role = Role.Button }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = colors.chipSelectedText,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Composable
private fun resolveVoiceEnterActionLabel(kind: VoiceEnterActionKind): String = when (kind) {
    VoiceEnterActionKind.SEND -> stringResource(R.string.duo_voice_action_send)
    VoiceEnterActionKind.SEARCH -> stringResource(R.string.duo_voice_action_search)
    VoiceEnterActionKind.GO -> stringResource(R.string.duo_voice_action_go)
    VoiceEnterActionKind.DONE -> stringResource(R.string.duo_voice_action_done)
    VoiceEnterActionKind.NEXT -> stringResource(R.string.duo_voice_action_next)
    VoiceEnterActionKind.PREVIOUS -> stringResource(R.string.duo_voice_action_previous)
    VoiceEnterActionKind.CUSTOM_ACTION -> "➔"
    VoiceEnterActionKind.NEWLINE -> "⏎"
}

@Composable
private fun resolveVoiceEnterActionContentDesc(kind: VoiceEnterActionKind, resolvedLabel: String): String =
    when (kind) {
        VoiceEnterActionKind.NEWLINE -> stringResource(R.string.duo_voice_action_enter)
        VoiceEnterActionKind.CUSTOM_ACTION -> stringResource(R.string.duo_voice_action_confirm)
        else -> resolvedLabel
    }

@Suppress("LongParameterList")
@Composable
private fun VoiceIconChipButton(
    enabled: Boolean,
    colors: DuoColorTokens,
    contentDesc: String,
    onClick: () -> Unit,
    iconContent: @Composable (tint: androidx.compose.ui.graphics.Color) -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val fg = if (enabled) colors.chipText else colors.disabledTextColor()
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 32.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(colors.chipBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics {
                role = Role.Button
                contentDescription = contentDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        iconContent(fg)
    }
}

@Suppress("LongParameterList")
@Composable
private fun VoiceBottomButton(
    label: String,
    enabled: Boolean,
    highlighted: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
    onClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = when {
        highlighted && enabled -> colors.accentKeyBackground
        else -> colors.actionKeyBackground
    }
    val fg = when {
        !enabled -> colors.disabledTextColor()
        highlighted -> colors.accentKeyText
        else -> colors.keyText
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(corner)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .semantics {
                role = Role.Button
                if (contentDesc != null) contentDescription = contentDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (highlighted && enabled) FontWeight.SemiBold else FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        )
    }
}
