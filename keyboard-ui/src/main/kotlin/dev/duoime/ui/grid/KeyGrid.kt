// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.i18n.KeyGridLabels
import dev.duoime.ui.i18n.rememberKeyGridLabels
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor

/**
 * Pure-JVM computation of window-space [FeedbackKeyBounds] and normalized grid center coordinates
 * for key [keyIndex] inside [hitMap].
 */
internal fun computeFeedbackKeyBounds(
    hitMap: KeyGridHitMap,
    keyIndex: Int,
    gridSize: IntSize,
    windowOriginX: Float = 0f,
    windowOriginY: Float = 0f
): FeedbackKeyBounds? {
    if (keyIndex !in 0 until hitMap.size) return null
    val localLeft = hitMap.left(keyIndex)
    val localTop = hitMap.top(keyIndex)
    val localRight = hitMap.right(keyIndex)
    val localBottom = hitMap.bottom(keyIndex)
    val gridW = gridSize.width.toFloat()
    val gridH = gridSize.height.toFloat()
    val normX = if (gridW > 0f) ((localLeft + localRight) * 0.5f / gridW).coerceIn(0f, 1f) else 0.5f
    val normY = if (gridH > 0f) ((localTop + localBottom) * 0.5f / gridH).coerceIn(0f, 1f) else 0.5f
    val originX = if (windowOriginX.isFinite()) windowOriginX else 0f
    val originY = if (windowOriginY.isFinite()) windowOriginY else 0f
    return FeedbackKeyBounds(
        leftPx = originX + localLeft,
        topPx = originY + localTop,
        rightPx = originX + localRight,
        bottomPx = originY + localBottom,
        normalizedCenterX = normX,
        normalizedCenterY = normY
    )
}

private class GridGeometrySnapshot {
    var hitMap: KeyGridHitMap = KeyGridHitMap.EMPTY
    var lastSize: IntSize = IntSize.Zero
    var windowOriginX: Float = 0f
    var windowOriginY: Float = 0f
    var spacebarScrubKeyIndex: Int = -1

    fun keyBounds(index: Int): FeedbackKeyBounds? = computeFeedbackKeyBounds(
        hitMap = hitMap,
        keyIndex = index,
        gridSize = lastSize,
        windowOriginX = windowOriginX,
        windowOriginY = windowOriginY
    )
}

@Suppress("LongParameterList")
private class GridRenderState(
    val geometry: GridGeometrySnapshot,
    val holdController: KeyHoldController,
    val spacebarScrubController: SpacebarScrubController,
    val spacebarVoiceController: SpacebarVoiceController,
    val flickSpringAnimator: KeycapFlickSpringAnimator,
    val stampTracker: KeycapStampTracker,
    val flickController: KeyGridFlickController = KeyGridFlickController()
) {
    var hitMap: KeyGridHitMap
        get() = geometry.hitMap
        set(value) {
            geometry.hitMap = value
        }
    var lastSize: IntSize
        get() = geometry.lastSize
        set(value) {
            geometry.lastSize = value
        }
    var lastLayoutId: String = ""
    var lastLabelsCacheKey: String = ""
    var lastColors: DuoColorTokens? = null
    var lastIsEink: Boolean = false
    var lastHGapPx: Float = Float.NaN
    var lastVGapPx: Float = Float.NaN
    var cachedPrimaryLayouts: List<TextLayoutResult> = emptyList()
    var cachedPrimaryHasSpanColors: BooleanArray = BooleanArray(0)
    var cachedSecondaryLayouts: List<TextLayoutResult?> = emptyList()
    var cachedPopupLayouts: List<TextLayoutResult?> = emptyList()
    var cachedTertiaryPopupLayouts: List<TextLayoutResult?> = emptyList()
    val pointerTracker: MultiTouchPointerTracker = MultiTouchPointerTracker()
    val shiftChordTracker: ShiftChordTracker = ShiftChordTracker()
    private var nextHoldToken: Long = 1L
    private val activeBackspaceHolds = HashMap<Long, Long>(2)

    fun startBackspaceHold(pointerId: Long): Pair<Long?, Long> {
        val replaced = activeBackspaceHolds.remove(pointerId)
        val token = nextHoldToken++
        activeBackspaceHolds[pointerId] = token
        return replaced to token
    }

    fun removeBackspaceHold(pointerId: Long): Long? = activeBackspaceHolds.remove(pointerId)

    fun drainAllBackspaceHolds(): List<Long> {
        if (activeBackspaceHolds.isEmpty()) return emptyList()
        val drained = activeBackspaceHolds.values.toList()
        activeBackspaceHolds.clear()
        return drained
    }
}

private data class GridLayoutMetrics(val hGapPx: Float, val vGapPx: Float, val density: Float)

private data class GridVisualTheme(val colors: DuoColorTokens, val isEink: Boolean)

@Suppress("LongParameterList")
private class GridFlickDispatch(
    val reverseFlickState: State<Boolean>,
    val chordModifierActiveState: State<Boolean>,
    val labelsState: State<KeyGridLabels>,
    val densityState: State<Float>,
    val onFlickArmedState: State<(FeedbackKey) -> Unit>,
    val einkStampMsState: State<Long>,
    val isEinkState: State<Boolean>
)

private class GridHoldDispatch(
    val onBeginKeyHoldState: State<(Long) -> Unit>,
    val onEndKeyHoldState: State<(Long) -> Unit>,
    val brakedHoldTokenState: State<Long?>,
    val onBeginShiftHoldState: State<() -> Unit>,
    val onEndShiftHoldState: State<(Boolean, Boolean) -> Unit>
)

private class GridVoiceDispatch(
    val spacebarVoiceEligibleState: State<Boolean>,
    val showSpacebarVoiceHintState: State<Boolean>,
    val onVoiceActionState: State<(VoiceUiAction) -> Unit>,
    val onCancelZoneChangedState: State<(Boolean) -> Unit>
)

private class GridActionSink(
    val onKeyActionState: State<(KeyAction) -> Unit>,
    val orderedDispatcherState: State<OrderedKeyDispatcher?>
) {
    val orderedDispatcher: OrderedKeyDispatcher?
        get() = orderedDispatcherState.value

    fun dispatch(pointerId: Long, action: KeyAction?) {
        val dispatcher = orderedDispatcher
        if (dispatcher != null) {
            dispatcher.onPointerUp(pointerId, action)
        } else if (action != null) {
            onKeyActionState.value(action)
        }
    }
}

private class GridPointerDispatch(
    val enabledState: State<Boolean>,
    val actionSink: GridActionSink,
    val onPressDownState: State<(FeedbackKey) -> Unit>,
    val flickDispatch: GridFlickDispatch,
    val holdDispatch: GridHoldDispatch,
    val voiceDispatch: GridVoiceDispatch
) {
    val onKeyActionState: State<(KeyAction) -> Unit>
        get() = actionSink.onKeyActionState
    val orderedDispatcher: OrderedKeyDispatcher?
        get() = actionSink.orderedDispatcher
    val reverseFlickState: State<Boolean>
        get() = flickDispatch.reverseFlickState
    val labelsState: State<KeyGridLabels>
        get() = flickDispatch.labelsState
    val densityState: State<Float>
        get() = flickDispatch.densityState
    val einkStampMsState: State<Long>
        get() = flickDispatch.einkStampMsState

    fun dispatchAction(pointerId: Long, action: KeyAction?) {
        actionSink.dispatch(pointerId, action)
    }
}

/**
 * High-frame-rate Compose key grid using:
 * - One `pointerInput` per grid with layout-phase `FloatArray` hit-testing
 * - Origin-key-locked multi-touch tracking by `pointerId`, Backspace auto-repeat, long-press
 *   secondary preview, bidirectional vertical flick (`secondary`/`tertiary`), and sideways abort
 * - Press and popup visual invalidation read strictly in the draw phase via [MutableIntState]
 * - Cached [TextMeasurer] layouts rendered via `drawText` (no per-key `Text()` composables)
 */
@Suppress("LongParameterList")
@Composable
internal fun KeyGrid(
    layout: LayoutSpec,
    enabled: Boolean,
    onKeyAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onKeyRepeat: (FeedbackKey) -> Unit = {},
    reverseFlickDirection: Boolean = false,
    labels: KeyGridLabels = rememberKeyGridLabels(),
    enterBehavior: EnterBehavior = EnterBehavior.Newline,
    chineseVariant: ChineseVariant? = null,
    accessibilityEnabledOverride: Boolean? = null,
    onBeginKeyHold: (Long) -> Unit = {},
    onEndKeyHold: (Long) -> Unit = {},
    brakedHoldToken: Long? = null,
    orderedDispatcher: OrderedKeyDispatcher? = null,
    onBeginShiftHold: () -> Unit = {},
    onEndShiftHold: (chordUsed: Boolean, cancelled: Boolean) -> Unit = { _, _ -> },
    onFlickArmed: (FeedbackKey) -> Unit = {},
    einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
    chordModifierActive: Boolean = false,
    spacebarVoiceEligible: Boolean = false,
    showSpacebarVoiceHint: Boolean = false,
    onVoiceAction: (VoiceUiAction) -> Unit = {},
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val visualTheme = GridVisualTheme(colors = colors, isEink = isEink)
    val effectiveStampMs = resolveEffectiveEinkKeycapStampMs(LocalDuoThemePreset.current, einkKeycapStampMs)
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val coroutineScope = rememberCoroutineScope()

    val safeDensity = density.density.coerceAtLeast(1f)
    val metrics = GridLayoutMetrics(
        hGapPx = with(density) { dimensions.keyHorizontalGap.toPx() },
        vGapPx = with(density) { dimensions.keyVerticalGap.toPx() },
        density = safeDensity
    )
    val cornerRadiusPx = with(density) { dimensions.keyCornerRadius.toPx() }

    val pressDrawTrigger = remember { mutableIntStateOf(0) }
    val currentLayout = rememberUpdatedState(layout)
    val currentLabels = rememberUpdatedState(labels)
    val currentVisualTheme = rememberUpdatedState(visualTheme)
    val currentOnKeyRepeat = rememberUpdatedState(onKeyRepeat)
    val pointerDispatch = rememberPointerDispatch(
        enabled = enabled,
        onKeyAction = onKeyAction,
        onKeyPressDown = onKeyPressDown,
        reverseFlickDirection = reverseFlickDirection,
        chordModifierActive = chordModifierActive,
        labels = labels,
        safeDensity = safeDensity,
        onBeginKeyHold = onBeginKeyHold,
        onEndKeyHold = onEndKeyHold,
        brakedHoldToken = brakedHoldToken,
        orderedDispatcher = orderedDispatcher,
        onBeginShiftHold = onBeginShiftHold,
        onEndShiftHold = onEndShiftHold,
        onFlickArmed = onFlickArmed,
        einkStampMs = effectiveStampMs,
        isEink = isEink,
        spacebarVoiceEligible = spacebarVoiceEligible,
        showSpacebarVoiceHint = showSpacebarVoiceHint,
        onVoiceAction = onVoiceAction,
        onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged
    )
    val renderState = remember(coroutineScope) {
        createGridRenderState(
            coroutineScope = coroutineScope,
            pressDrawTrigger = pressDrawTrigger,
            dispatch = pointerDispatch,
            onKeyRepeatState = currentOnKeyRepeat
        )
    }
    val accessibilityActive = rememberKeyGridAccessibilityEnabled(override = accessibilityEnabledOverride)
    val a11yStrings = if (accessibilityActive) rememberKeyGridAccessibilityStrings() else null
    val liveA11yDispatch = rememberLiveA11yDispatch(renderState, pointerDispatch)

    KeyGridLifecycleEffects(
        enabled = enabled,
        renderState = renderState,
        pressDrawTrigger = pressDrawTrigger,
        pointerDispatch = pointerDispatch
    )

    syncRenderCacheIfNeeded(
        renderState = renderState,
        layout = layout,
        labels = labels,
        metrics = metrics,
        visualTheme = visualTheme,
        textMeasurer = textMeasurer,
        pointerDispatch = pointerDispatch,
        pressDrawTrigger = pressDrawTrigger
    )

    val containerModifier = buildKeyGridContainerModifier(
        modifier = modifier,
        accessibilityActive = accessibilityActive,
        renderState = renderState,
        pressDrawTrigger = pressDrawTrigger,
        pointerDispatch = pointerDispatch,
        currentLayout = currentLayout,
        currentLabels = currentLabels,
        currentVisualTheme = currentVisualTheme,
        metrics = metrics,
        textMeasurer = textMeasurer,
        cornerRadiusPx = cornerRadiusPx,
        enabled = enabled
    )

    Layout(
        modifier = containerModifier,
        content = {
            if (accessibilityActive && a11yStrings != null) {
                KeyGridSemanticsChildren(
                    layout = layout,
                    enabled = enabled,
                    labels = labels,
                    strings = a11yStrings,
                    enterBehavior = enterBehavior,
                    liveDispatch = liveA11yDispatch,
                    chineseVariant = chineseVariant,
                    spacebarVoiceEligible = spacebarVoiceEligible,
                    onSpacebarVoiceTrigger = {
                        pointerDispatch.voiceDispatch.onVoiceActionState.value(VoiceUiAction.StartRecording)
                    }
                )
            }
        }
    ) { measurables, constraints ->
        measureAndPlaceAccessibleKeys(measurables, constraints) { width, height, measurableCount ->
            resolveOrComputeHitMap(renderState, layout, metrics, width, height, measurableCount)
        }
    }
}

@Suppress("LongParameterList")
private fun syncRenderCacheIfNeeded(
    renderState: GridRenderState,
    layout: LayoutSpec,
    labels: KeyGridLabels,
    metrics: GridLayoutMetrics,
    visualTheme: GridVisualTheme,
    textMeasurer: TextMeasurer,
    pointerDispatch: GridPointerDispatch,
    pressDrawTrigger: MutableIntState
) {
    if (renderState.lastSize == IntSize.Zero) return
    val changed = renderState.lastLayoutId != layout.id ||
        renderState.lastLabelsCacheKey != labels.cacheKey ||
        renderState.lastColors != visualTheme.colors ||
        renderState.lastIsEink != visualTheme.isEink
    if (!changed) return
    updateRenderCache(
        state = renderState,
        layout = layout,
        labels = labels,
        size = renderState.lastSize,
        metrics = metrics,
        visualTheme = visualTheme,
        textMeasurer = textMeasurer,
        onEndKeyHold = { pointerDispatch.holdDispatch.onEndKeyHoldState.value(it) },
        onFlushOrderedKeys = { pointerDispatch.orderedDispatcher?.flushBuffered() },
        onEndShiftHold = pointerDispatch.holdDispatch.onEndShiftHoldState.value
    )
    pressDrawTrigger.intValue++
}

@Composable
private fun rememberLiveA11yDispatch(
    renderState: GridRenderState,
    pointerDispatch: GridPointerDispatch
): KeyGridAccessibilityLiveDispatch = remember(renderState, pointerDispatch) {
    KeyGridAccessibilityLiveDispatch(
        resolveContext = {
            KeyAccessibilityDispatchContext(
                gridEnabled = pointerDispatch.enabledState.value,
                labels = pointerDispatch.labelsState.value,
                onKeyPressDown = pointerDispatch.onPressDownState.value,
                onKeyAction = pointerDispatch.onKeyActionState.value
            )
        },
        resolveHitMap = { renderState.hitMap },
        resolveKeyBounds = { idx -> renderState.geometry.keyBounds(idx) }
    )
}

@Suppress("LongParameterList")
private fun buildKeyGridContainerModifier(
    modifier: Modifier,
    accessibilityActive: Boolean,
    renderState: GridRenderState,
    pressDrawTrigger: MutableIntState,
    pointerDispatch: GridPointerDispatch,
    currentLayout: State<LayoutSpec>,
    currentLabels: State<KeyGridLabels>,
    currentVisualTheme: State<GridVisualTheme>,
    metrics: GridLayoutMetrics,
    textMeasurer: TextMeasurer,
    cornerRadiusPx: Float,
    enabled: Boolean
): Modifier = modifier
    .fillMaxSize()
    .let { base ->
        if (accessibilityActive) {
            base.semantics { isTraversalGroup = true }
        } else {
            base
        }
    }
    .onGloballyPositioned { coords ->
        val origin = coords.positionInWindow()
        renderState.geometry.windowOriginX = origin.x
        renderState.geometry.windowOriginY = origin.y
    }
    .onSizeChanged { newSize ->
        val activeLayout = currentLayout.value
        val activeLabels = currentLabels.value
        val activeTheme = currentVisualTheme.value
        if (newSize != renderState.lastSize ||
            renderState.lastLayoutId != activeLayout.id ||
            renderState.lastLabelsCacheKey != activeLabels.cacheKey ||
            renderState.lastColors != activeTheme.colors ||
            renderState.lastIsEink != activeTheme.isEink
        ) {
            updateRenderCache(
                state = renderState,
                layout = activeLayout,
                labels = activeLabels,
                size = newSize,
                metrics = metrics,
                visualTheme = activeTheme,
                textMeasurer = textMeasurer,
                onEndKeyHold = { pointerDispatch.holdDispatch.onEndKeyHoldState.value(it) },
                onFlushOrderedKeys = { pointerDispatch.orderedDispatcher?.flushBuffered() },
                onEndShiftHold = pointerDispatch.holdDispatch.onEndShiftHoldState.value
            )
            pressDrawTrigger.intValue++
        }
    }
    .pointerInput(renderState) {
        handleKeyGridPointers(renderState, pressDrawTrigger, pointerDispatch)
    }
    .drawBehind {
        // Read pressDrawTrigger strictly inside the draw phase -> zero recomposition/relayout on key press.
        @Suppress("UNUSED_VARIABLE")
        val drawTick = pressDrawTrigger.intValue
        val activeTheme = currentVisualTheme.value
        drawKeyGrid(
            renderState = renderState,
            colors = activeTheme.colors,
            cornerRadiusPx = cornerRadiusPx,
            stampBorderWidthPx = computeKeycapStampBorderWidthPx(metrics.hGapPx, metrics.vGapPx, metrics.density),
            enabled = enabled,
            isEink = activeTheme.isEink,
            showSpacebarVoiceHint = pointerDispatch.voiceDispatch.showSpacebarVoiceHintState.value
        )
    }

@Composable
private fun KeyGridLifecycleEffects(
    enabled: Boolean,
    renderState: GridRenderState,
    pressDrawTrigger: MutableIntState,
    pointerDispatch: GridPointerDispatch
) {
    LaunchedEffect(enabled, renderState) {
        if (!enabled) {
            for (token in renderState.drainAllBackspaceHolds()) {
                pointerDispatch.holdDispatch.onEndKeyHoldState.value(token)
            }
            cancelShiftHoldIfActive(renderState, pointerDispatch.holdDispatch.onEndShiftHoldState.value)
            pointerDispatch.orderedDispatcher?.flushBuffered()
            renderState.pointerTracker.cancelAll()
            renderState.flickController.cancelAll()
            renderState.flickSpringAnimator.cancelAll()
            renderState.holdController.cancelAll()
            renderState.spacebarScrubController.cancelAll()
            renderState.spacebarVoiceController.cancelAll()
            renderState.stampTracker.clearAll()
            pressDrawTrigger.intValue++
        }
    }

    val effectiveStampMs = pointerDispatch.einkStampMsState.value
    LaunchedEffect(effectiveStampMs, renderState) {
        if (effectiveStampMs <= 0L && renderState.stampTracker.clearAll()) {
            pressDrawTrigger.intValue++
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, renderState) {
        val observer = bindKeycapStampLifecycle(lifecycleOwner.lifecycle) {
            if (renderState.stampTracker.clearAll()) {
                pressDrawTrigger.intValue++
            }
        }
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(renderState) {
        onDispose {
            for (token in renderState.drainAllBackspaceHolds()) {
                pointerDispatch.holdDispatch.onEndKeyHoldState.value(token)
            }
            cancelShiftHoldIfActive(renderState, pointerDispatch.holdDispatch.onEndShiftHoldState.value)
            pointerDispatch.orderedDispatcher?.flushBuffered()
            renderState.holdController.cancelAll()
            renderState.flickController.cancelAll()
            renderState.flickSpringAnimator.cancelAll()
            renderState.spacebarScrubController.cancelAll()
            renderState.spacebarVoiceController.cancelAll()
            renderState.stampTracker.clearAll()
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun rememberPointerDispatch(
    enabled: Boolean,
    onKeyAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    reverseFlickDirection: Boolean,
    chordModifierActive: Boolean,
    labels: KeyGridLabels,
    safeDensity: Float,
    onBeginKeyHold: (Long) -> Unit,
    onEndKeyHold: (Long) -> Unit,
    brakedHoldToken: Long?,
    orderedDispatcher: OrderedKeyDispatcher?,
    onBeginShiftHold: () -> Unit,
    onEndShiftHold: (Boolean, Boolean) -> Unit,
    onFlickArmed: (FeedbackKey) -> Unit,
    einkStampMs: Long,
    isEink: Boolean,
    spacebarVoiceEligible: Boolean,
    showSpacebarVoiceHint: Boolean,
    onVoiceAction: (VoiceUiAction) -> Unit,
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit
): GridPointerDispatch {
    val currentEnabled = rememberUpdatedState(enabled)
    val currentOnKeyAction = rememberUpdatedState(onKeyAction)
    val currentOrderedDispatcher = rememberUpdatedState(orderedDispatcher)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val currentReverseFlick = rememberUpdatedState(reverseFlickDirection)
    val currentChordModifierActive = rememberUpdatedState(chordModifierActive)
    val currentLabels = rememberUpdatedState(labels)
    val currentDensity = rememberUpdatedState(safeDensity)
    val currentOnFlickArmed = rememberUpdatedState(onFlickArmed)
    val currentEinkStampMs = rememberUpdatedState(einkStampMs)
    val currentIsEink = rememberUpdatedState(isEink)
    val currentOnBeginKeyHold = rememberUpdatedState(onBeginKeyHold)
    val currentOnEndKeyHold = rememberUpdatedState(onEndKeyHold)
    val currentBrakedHoldToken = rememberUpdatedState(brakedHoldToken)
    val currentOnBeginShiftHold = rememberUpdatedState(onBeginShiftHold)
    val currentOnEndShiftHold = rememberUpdatedState(onEndShiftHold)
    val currentSpacebarVoiceEligible = rememberUpdatedState(spacebarVoiceEligible)
    val currentShowSpacebarVoiceHint = rememberUpdatedState(showSpacebarVoiceHint)
    val currentOnVoiceAction = rememberUpdatedState(onVoiceAction)
    val currentOnCancelZoneChanged = rememberUpdatedState(onSpacebarVoiceCancelZoneChanged)
    return remember {
        GridPointerDispatch(
            enabledState = currentEnabled,
            actionSink = GridActionSink(currentOnKeyAction, currentOrderedDispatcher),
            onPressDownState = currentOnKeyPressDown,
            flickDispatch = GridFlickDispatch(
                reverseFlickState = currentReverseFlick,
                chordModifierActiveState = currentChordModifierActive,
                labelsState = currentLabels,
                densityState = currentDensity,
                onFlickArmedState = currentOnFlickArmed,
                einkStampMsState = currentEinkStampMs,
                isEinkState = currentIsEink
            ),
            holdDispatch = GridHoldDispatch(
                onBeginKeyHoldState = currentOnBeginKeyHold,
                onEndKeyHoldState = currentOnEndKeyHold,
                brakedHoldTokenState = currentBrakedHoldToken,
                onBeginShiftHoldState = currentOnBeginShiftHold,
                onEndShiftHoldState = currentOnEndShiftHold
            ),
            voiceDispatch = GridVoiceDispatch(
                spacebarVoiceEligibleState = currentSpacebarVoiceEligible,
                showSpacebarVoiceHintState = currentShowSpacebarVoiceHint,
                onVoiceActionState = currentOnVoiceAction,
                onCancelZoneChangedState = currentOnCancelZoneChanged
            )
        )
    }
}

@Suppress("LongParameterList")
private fun resolveOrComputeHitMap(
    renderState: GridRenderState,
    layout: LayoutSpec,
    metrics: GridLayoutMetrics,
    width: Int,
    height: Int,
    measurableCount: Int
): KeyGridHitMap {
    val cacheMatches = renderState.lastLayoutId == layout.id &&
        renderState.lastSize.width == width &&
        renderState.lastSize.height == height &&
        renderState.lastHGapPx == metrics.hGapPx &&
        renderState.lastVGapPx == metrics.vGapPx &&
        renderState.hitMap.size == measurableCount
    return if (cacheMatches) {
        renderState.hitMap
    } else {
        KeyGridGeometry.computeHitMap(
            layout = layout,
            widthPx = width.toFloat(),
            heightPx = height.toFloat(),
            horizontalGapPx = metrics.hGapPx,
            verticalGapPx = metrics.vGapPx
        )
    }
}

private fun createGridRenderState(
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    pressDrawTrigger: MutableIntState,
    dispatch: GridPointerDispatch,
    onKeyRepeatState: State<(FeedbackKey) -> Unit>
): GridRenderState {
    val geometry = GridGeometrySnapshot()
    val flickController = KeyGridFlickController()
    val holdController = KeyHoldController(
        scope = coroutineScope,
        onRepeatAction = { action ->
            dispatch.orderedDispatcher?.flushBuffered()
            dispatch.onKeyActionState.value(action)
        },
        onVisualChanged = { pressDrawTrigger.intValue++ },
        onRepeatFeedback = { key -> onKeyRepeatState.value(key) },
        isHoldBraked = { token -> dispatch.holdDispatch.brakedHoldTokenState.value == token },
        onLongPressed = { pointerId -> dispatch.orderedDispatcher?.markPointerLongPressed(pointerId) }
    )
    val spacebarScrubController = SpacebarScrubController { direction ->
        val action = KeyAction.Code(direction.keyCode)
        val bounds = geometry.keyBounds(geometry.spacebarScrubKeyIndex)
        onKeyRepeatState.value(FeedbackKey(action, direction.symbol, FeedbackZone.SPACE, bounds))
        dispatch.orderedDispatcher?.flushBuffered()
        dispatch.onKeyActionState.value(action)
    }
    val flickSpringAnimator = KeycapFlickSpringAnimator(
        scope = coroutineScope,
        onVisualChanged = { pressDrawTrigger.intValue++ }
    )
    val stampTracker = KeycapStampTracker(
        scope = coroutineScope,
        onVisualChanged = { pressDrawTrigger.intValue++ }
    )
    val spacebarVoiceController = SpacebarVoiceController(
        scope = coroutineScope,
        isStillEligible = {
            dispatch.enabledState.value && dispatch.voiceDispatch.spacebarVoiceEligibleState.value
        },
        onActivated = { pointerId, _ ->
            holdController.cancelPointer(pointerId)
            flickController.onPointerCancel(pointerId)
            stampTracker.onPointerCancel(pointerId)
            spacebarScrubController.onPointerCancel(pointerId)
            dispatch.orderedDispatcher?.onPointerCancelled(pointerId)
            dispatch.voiceDispatch.onVoiceActionState.value(VoiceUiAction.StartPushToTalk)
            pressDrawTrigger.intValue++
        },
        onCancelZoneChanged = { cancelling ->
            dispatch.voiceDispatch.onCancelZoneChangedState.value(cancelling)
            if (cancelling) {
                dispatch.flickDispatch.onFlickArmedState.value(
                    FeedbackKey(KeyAction.Custom("voice_cancel_zone"), "", FeedbackZone.SPACE, null)
                )
            }
            pressDrawTrigger.intValue++
        },
        onAborted = {
            dispatch.voiceDispatch.onVoiceActionState.value(VoiceUiAction.Cancel)
            pressDrawTrigger.intValue++
        }
    )
    return GridRenderState(
        geometry = geometry,
        holdController = holdController,
        spacebarScrubController = spacebarScrubController,
        spacebarVoiceController = spacebarVoiceController,
        flickSpringAnimator = flickSpringAnimator,
        stampTracker = stampTracker,
        flickController = flickController
    )
}

private suspend fun PointerInputScope.handleKeyGridPointers(
    renderState: GridRenderState,
    pressDrawTrigger: MutableIntState,
    dispatch: GridPointerDispatch
) {
    val tracker = renderState.pointerTracker
    val flicks = renderState.flickController
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (!dispatch.enabledState.value) {
                resetDisabledGridState(renderState, dispatch, pressDrawTrigger)
                continue
            }
            var visualChanged = false
            for (change in event.changes) {
                if (processPointerChange(change, renderState, dispatch)) {
                    visualChanged = true
                }
            }
            if (visualChanged) {
                pressDrawTrigger.intValue++
            }
        }
    }
}

private fun resetDisabledGridState(
    renderState: GridRenderState,
    dispatch: GridPointerDispatch,
    pressDrawTrigger: MutableIntState
) {
    val endedHolds = renderState.drainAllBackspaceHolds()
    for (token in endedHolds) {
        dispatch.holdDispatch.onEndKeyHoldState.value(token)
    }
    val shiftCancelled = cancelShiftHoldIfActive(renderState, dispatch.holdDispatch.onEndShiftHoldState.value)
    dispatch.orderedDispatcher?.flushBuffered()
    val stampsCleared = renderState.stampTracker.clearAll()
    val scrubCleared = renderState.spacebarScrubController.cancelAll()
    val voiceCleared = renderState.spacebarVoiceController.cancelAll()
    val springCleared = renderState.flickSpringAnimator.cancelAll()
    val hasActiveTracking = renderState.pointerTracker.activePointerCount > 0 ||
        renderState.flickController.activePointerCount > 0
    if (endedHolds.isNotEmpty() || shiftCancelled || stampsCleared || scrubCleared ||
        voiceCleared || springCleared || hasActiveTracking
    ) {
        renderState.pointerTracker.cancelAll()
        renderState.flickController.cancelAll()
        renderState.holdController.cancelAll()
        pressDrawTrigger.intValue++
    }
}

private fun processPointerChange(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean = when {
    change.isConsumed -> handlePointerCancel(change.id.value, renderState, dispatch)
    change.pressed && !change.previousPressed -> handlePointerDown(change, renderState, dispatch)
    !change.pressed && change.previousPressed -> handlePointerUp(change, renderState, dispatch)
    change.pressed -> handlePointerMove(change, renderState, dispatch)
    else -> false
}

private fun handlePointerCancel(pid: Long, renderState: GridRenderState, dispatch: GridPointerDispatch): Boolean {
    renderState.removeBackspaceHold(pid)?.let { dispatch.holdDispatch.onEndKeyHoldState.value(it) }
    if (renderState.shiftChordTracker.onShiftPointerCancel(pid)) {
        dispatch.holdDispatch.onEndShiftHoldState.value(false, true)
    }
    renderState.holdController.cancelPointer(pid)
    dispatch.orderedDispatcher?.onPointerCancelled(pid)
    val stampCleared = renderState.stampTracker.onPointerCancel(pid)
    val scrubCleared = renderState.spacebarScrubController.onPointerCancel(pid)
    val voiceCleared = renderState.spacebarVoiceController.onPointerCancel(pid)
    val flickCleared = renderState.flickController.onPointerCancel(pid)
    val pressCleared = renderState.pointerTracker.onPointerCancel(pid)
    return stampCleared || scrubCleared || voiceCleared || flickCleared || pressCleared
}

private fun handlePointerDown(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val hitMap = renderState.hitMap
    val pid = change.id.value
    if (renderState.spacebarVoiceController.isActive) {
        change.consume()
        return false
    }
    val idx = renderState.pointerTracker.onPointerDown(pid, change.position.x, change.position.y, hitMap)
    change.consume()
    if (idx < 0) return false
    renderState.flickSpringAnimator.cancelKey(idx)
    val key = hitMap.keys[idx]
    if (!key.enabled) {
        renderState.pointerTracker.onPointerCancel(pid)
        return false
    }
    val keyBounds = renderState.geometry.keyBounds(idx)
    if (key.action == KeyAction.Shift) {
        return handleShiftPointerDown(pid, key, keyBounds, renderState, dispatch)
    }
    renderState.shiftChordTracker.onOtherKeyPointerDown()
    val effectiveKey = renderState.shiftChordTracker.resolveKeyForTouchDown(key)
    if (effectiveKey !== key) {
        renderState.pointerTracker.overrideCapturedKey(pid, effectiveKey)
    }
    val chordActive = dispatch.flickDispatch.chordModifierActiveState.value
    var armedSpacebarVoice = false
    if (!chordActive && isHorizontalSpacebarKey(effectiveKey)) {
        renderState.geometry.spacebarScrubKeyIndex = idx
        renderState.spacebarScrubController.onPointerDown(pid, idx, change.position.x, change.position.y)
        armedSpacebarVoice = renderState.spacebarVoiceController.onPointerDown(
            pointerId = pid,
            keyIndex = idx,
            x = change.position.x,
            y = change.position.y,
            eligible = dispatch.voiceDispatch.spacebarVoiceEligibleState.value
        )
    }
    renderState.stampTracker.onPointerDown(pid, effectiveKey.id, dispatch.einkStampMsState.value)
    val labels = dispatch.labelsState.value
    val holdToken = registerDownHoldAndRollover(
        pid = pid,
        effectiveKey = effectiveKey,
        chordActive = chordActive,
        renderState = renderState,
        dispatch = dispatch
    )
    renderState.flickController.onPointerDown(pid, idx, change.position.x, change.position.y, originKey = effectiveKey)
    if (!armedSpacebarVoice) {
        renderState.holdController.onKeyDown(
            pointerId = pid,
            keyIndex = idx,
            key = effectiveKey,
            popupLabel = labels.resolveSecondary(effectiveKey),
            feedbackBounds = keyBounds,
            holdToken = holdToken
        )
    }
    val feedbackLabel = labels.resolvePrimary(effectiveKey)
    dispatch.onPressDownState.value(FeedbackKey(effectiveKey.action, feedbackLabel, effectiveKey.zone, keyBounds))
    return true
}

private fun registerDownHoldAndRollover(
    pid: Long,
    effectiveKey: KeySpec,
    chordActive: Boolean,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Long {
    if (effectiveKey.action == KeyAction.Backspace && effectiveKey.repeatable) {
        // Barrier flush precedes Backspace beginKeyHold so buffered letters update engine.isComposing first.
        dispatch.orderedDispatcher?.onBarrierDown()
        val (replacedToken, newToken) = renderState.startBackspaceHold(pid)
        if (replacedToken != null) {
            dispatch.holdDispatch.onEndKeyHoldState.value(replacedToken)
        }
        dispatch.holdDispatch.onBeginKeyHoldState.value(newToken)
        return newToken
    }
    if (!chordActive && OrderedKeyDispatcher.isTypingKey(effectiveKey)) {
        dispatch.orderedDispatcher?.onPointerDown(pid)
    } else {
        dispatch.orderedDispatcher?.onBarrierDown()
    }
    return 0L
}

private fun handleShiftPointerDown(
    pid: Long,
    key: KeySpec,
    keyBounds: FeedbackKeyBounds?,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    dispatch.orderedDispatcher?.onBarrierDown()
    renderState.stampTracker.onPointerDown(pid, key.id, dispatch.einkStampMsState.value)
    renderState.shiftChordTracker.onShiftPointerDown(pid)
    dispatch.holdDispatch.onBeginShiftHoldState.value()
    val feedbackLabel = dispatch.labelsState.value.resolvePrimary(key)
    dispatch.onPressDownState.value(FeedbackKey(key.action, feedbackLabel, key.zone, keyBounds))
    return true
}

private fun cancelShiftHoldIfActive(renderState: GridRenderState, onEndShiftHold: (Boolean, Boolean) -> Unit): Boolean {
    if (!renderState.shiftChordTracker.cancelAll()) return false
    onEndShiftHold(false, true)
    return true
}

private fun buildFlickContext(renderState: GridRenderState, dispatch: GridPointerDispatch): KeyFlickContext =
    KeyFlickContext(
        hitMap = renderState.hitMap,
        density = dispatch.densityState.value,
        reverseFlickDirection = dispatch.reverseFlickState.value
    )

private fun resolveLocalizedFlickPopupLabel(labels: KeyGridLabels, key: KeySpec, variant: KeyPopupVariant): String? =
    when (variant) {
        KeyPopupVariant.SECONDARY -> labels.resolveSecondary(key)
        KeyPopupVariant.TERTIARY -> key.tertiaryLabel
    }

private fun emitFlickArmedFeedback(
    moveResult: KeyFlickMoveResult,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
) {
    val armed = moveResult.armedFeedback ?: return
    val bounds = renderState.geometry.keyBounds(armed.originIdx)
    dispatch.flickDispatch.onFlickArmedState.value(
        FeedbackKey(
            action = armed.action,
            label = armed.label,
            zone = armed.zone,
            bounds = bounds
        )
    )
}

private fun handlePointerMove(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val pid = change.id.value
    change.consume()
    if (renderState.spacebarVoiceController.onPointerMove(
            pid,
            change.position.x,
            change.position.y,
            dispatch.densityState.value
        )
    ) {
        return true
    }
    if (renderState.spacebarVoiceController.isActive) {
        return false
    }
    if (tryHandleSpacebarScrubMove(change, pid, renderState, dispatch)) {
        return renderState.spacebarScrubController.isScrubbing(pid)
    }
    val labels = dispatch.labelsState.value
    val moveResult = renderState.flickController.onPointerMove(
        pointerId = pid,
        x = change.position.x,
        y = change.position.y,
        ctx = buildFlickContext(renderState, dispatch),
        resolvePopupLabel = { key, variant -> resolveLocalizedFlickPopupLabel(labels, key, variant) }
    )
    emitFlickArmedFeedback(moveResult, renderState, dispatch)
    if (moveResult.cancelHold) {
        renderState.holdController.cancelPointer(pid)
    }
    if (moveResult.newlyAborted) {
        renderState.stampTracker.onPointerCancel(pid)
        renderState.pointerTracker.onPointerCancel(pid)
        dispatch.orderedDispatcher?.onPointerCancelled(pid)
    } else {
        dispatch.orderedDispatcher?.setPointerFlickArmed(
            pid,
            renderState.flickController.armedDirectionFor(pid) != KeyFlickDirection.NONE
        )
    }
    return moveResult.visualChanged || moveResult.newlyAborted
}

private fun tryHandleSpacebarScrubMove(
    change: PointerInputChange,
    pid: Long,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    if (!renderState.spacebarScrubController.isTracking(pid)) return false
    val allowActivation = !dispatch.flickDispatch.chordModifierActiveState.value &&
        !renderState.spacebarVoiceController.isActive &&
        renderState.flickController.armedDirectionFor(pid) == KeyFlickDirection.NONE
    val scrubResult = renderState.spacebarScrubController.onPointerMove(
        pointerId = pid,
        x = change.position.x,
        y = change.position.y,
        density = dispatch.densityState.value,
        allowActivation = allowActivation
    )
    if (!scrubResult.scrubbing) return false
    if (scrubResult.newlyActivated) {
        renderState.spacebarVoiceController.onPointerCancel(pid)
        renderState.holdController.cancelPointer(pid)
        renderState.flickController.onPointerCancel(pid)
        renderState.stampTracker.onPointerCancel(pid)
        dispatch.orderedDispatcher?.onPointerCancelled(pid)
    }
    return true
}

private fun tryConsumeSpacebarScrubUp(
    change: PointerInputChange,
    pid: Long,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    if (!renderState.spacebarScrubController.isTracking(pid)) return false
    val allowActivation = !dispatch.flickDispatch.chordModifierActiveState.value &&
        renderState.flickController.armedDirectionFor(pid) == KeyFlickDirection.NONE
    val didScrub = renderState.spacebarScrubController.onPointerUp(
        pointerId = pid,
        x = change.position.x,
        y = change.position.y,
        density = dispatch.densityState.value,
        allowActivation = allowActivation
    )
    if (!didScrub) return false
    renderState.holdController.cancelPointer(pid)
    renderState.flickController.onPointerCancel(pid)
    renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
    renderState.pointerTracker.onPointerUp(pid)
    renderState.removeBackspaceHold(pid)?.let { dispatch.holdDispatch.onEndKeyHoldState.value(it) }
    dispatch.orderedDispatcher?.onPointerCancelled(pid)
    change.consume()
    return true
}

private fun tryConsumeSpacebarVoiceUp(
    change: PointerInputChange,
    pid: Long,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val outcome = renderState.spacebarVoiceController.onPointerUp(pid)
    if (outcome != SpacebarVoiceUpOutcome.COMMITTED && outcome != SpacebarVoiceUpOutcome.CANCELLED) {
        return false
    }
    renderState.holdController.cancelPointer(pid)
    renderState.flickController.onPointerCancel(pid)
    renderState.spacebarScrubController.onPointerCancel(pid)
    renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
    renderState.pointerTracker.onPointerUp(pid)
    renderState.removeBackspaceHold(pid)?.let { dispatch.holdDispatch.onEndKeyHoldState.value(it) }
    dispatch.orderedDispatcher?.onPointerCancelled(pid)
    val voiceAction = if (outcome == SpacebarVoiceUpOutcome.COMMITTED) {
        VoiceUiAction.StopRecording
    } else {
        VoiceUiAction.Cancel
    }
    dispatch.voiceDispatch.onVoiceActionState.value(voiceAction)
    change.consume()
    return true
}

private fun handlePointerUp(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val pid = change.id.value
    if (tryConsumeSpacebarVoiceUp(change, pid, renderState, dispatch)) {
        return true
    }
    if (renderState.spacebarVoiceController.isActive) {
        change.consume()
        handlePointerCancel(pid, renderState, dispatch)
        return false
    }
    renderState.shiftChordTracker.onShiftPointerUp(pid)?.let { chordUsed ->
        change.consume()
        renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
        renderState.pointerTracker.onPointerUp(pid)
        dispatch.holdDispatch.onEndShiftHoldState.value(chordUsed, false)
        return true
    }
    if (tryConsumeSpacebarScrubUp(change, pid, renderState, dispatch)) {
        return true
    }
    val labels = dispatch.labelsState.value
    val (moveResult, flickOutcome) = renderState.flickController.onPointerUp(
        pointerId = pid,
        x = change.position.x,
        y = change.position.y,
        ctx = buildFlickContext(renderState, dispatch),
        resolvePopupLabel = { key, variant -> resolveLocalizedFlickPopupLabel(labels, key, variant) }
    )
    emitFlickArmedFeedback(moveResult, renderState, dispatch)
    if (!dispatch.flickDispatch.isEinkState.value) {
        moveResult.motionSample?.let { sample ->
            renderState.flickSpringAnimator.startReturn(sample.keyIndex, sample.variant, sample.signedProgress)
        }
    }
    if (moveResult.cancelHold) {
        renderState.holdController.cancelPointer(pid)
    }
    if (moveResult.newlyAborted) {
        renderState.pointerTracker.onPointerCancel(pid)
    }
    val capturedKey = renderState.pointerTracker.capturedKeyForPointer(pid)
    val releasedIdx = renderState.pointerTracker.onPointerUp(pid)
    val endedHoldToken = renderState.removeBackspaceHold(pid)
    change.consume()
    return when (flickOutcome) {
        is KeyFlickUpOutcome.Armed -> {
            renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
            endPointerHold(pid, endedHoldToken, renderState, dispatch)
            dispatch.dispatchAction(pid, flickOutcome.action)
            true
        }
        KeyFlickUpOutcome.Aborted -> {
            renderState.stampTracker.onPointerCancel(pid)
            endPointerHold(pid, endedHoldToken, renderState, dispatch)
            dispatch.orderedDispatcher?.onPointerCancelled(pid)
            true
        }
        is KeyFlickUpOutcome.PrimaryOrHold -> {
            renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
            completePrimaryOrHoldPointerUp(
                pid,
                releasedIdx,
                flickOutcome.originIdx,
                capturedKey,
                endedHoldToken,
                renderState,
                dispatch
            )
        }
        KeyFlickUpOutcome.NotTracked -> {
            renderState.stampTracker.onPointerCancel(pid)
            endPointerHold(pid, endedHoldToken, renderState, dispatch)
            dispatch.orderedDispatcher?.onPointerCancelled(pid)
            releasedIdx >= 0
        }
    }
}

private fun endPointerHold(
    pid: Long,
    endedHoldToken: Long?,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
) {
    renderState.holdController.cancelPointer(pid)
    if (endedHoldToken != null) {
        dispatch.holdDispatch.onEndKeyHoldState.value(endedHoldToken)
    }
}

@Suppress("LongParameterList")
private fun completePrimaryOrHoldPointerUp(
    pid: Long,
    releasedIdx: Int,
    originIdx: Int,
    capturedKey: KeySpec?,
    endedHoldToken: Long?,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val idx = if (releasedIdx >= 0) releasedIdx else originIdx
    val releasedKey = capturedKey ?: renderState.hitMap.keys.getOrNull(idx)
    if (releasedKey == null) {
        endPointerHold(pid, endedHoldToken, renderState, dispatch)
        dispatch.orderedDispatcher?.onPointerCancelled(pid)
        return false
    }
    val action = if (releasedKey.enabled) {
        renderState.holdController.onKeyUp(pid, releasedKey)
    } else {
        null
    }
    if (endedHoldToken != null) {
        dispatch.holdDispatch.onEndKeyHoldState.value(endedHoldToken)
    }
    dispatch.dispatchAction(pid, action)
    return true
}

private const val MIN_PRIMARY_FONT_SP: Float = 9f
private const val PRIMARY_FONT_STEP_SP: Float = 1f

/**
 * Pure-JVM helper computing the largest single-line font size (`<= baseFontSp`, down to
 * [minFontSp]) whose measured width stays within [maxWidthPx].
 */
internal fun fitPrimaryFontSp(
    baseFontSp: Float,
    maxWidthPx: Float,
    measureWidthPx: (Float) -> Float,
    minFontSp: Float = MIN_PRIMARY_FONT_SP,
    stepSp: Float = PRIMARY_FONT_STEP_SP
): Float {
    val safeMin = minFontSp.coerceAtLeast(1f)
    val safeStep = stepSp.coerceAtLeast(0.5f)
    var candidate = baseFontSp.coerceAtLeast(safeMin)
    if (maxWidthPx <= 0f) return candidate
    while (candidate > safeMin && measureWidthPx(candidate) > maxWidthPx) {
        candidate = (candidate - safeStep).coerceAtLeast(safeMin)
    }
    return candidate
}

private fun measurePrimaryLabelFittingWidth(
    textMeasurer: TextMeasurer,
    text: AnnotatedString,
    baseFontSp: Float,
    maxWidthPx: Float
): TextLayoutResult {
    var fontSp = baseFontSp.coerceAtLeast(MIN_PRIMARY_FONT_SP)
    var measured = textMeasurer.measure(
        text = text,
        style = TextStyle(fontSize = fontSp.sp, fontWeight = FontWeight.Medium),
        softWrap = false,
        maxLines = 1
    )
    if (maxWidthPx <= 0f) return measured
    while (measured.size.width > maxWidthPx && fontSp > MIN_PRIMARY_FONT_SP) {
        fontSp = (fontSp - PRIMARY_FONT_STEP_SP).coerceAtLeast(MIN_PRIMARY_FONT_SP)
        measured = textMeasurer.measure(
            text = text,
            style = TextStyle(fontSize = fontSp.sp, fontWeight = FontWeight.Medium),
            softWrap = false,
            maxLines = 1
        )
    }
    return measured
}

/**
 * Builds a calm bilingual language toggle key label (e.g. `"中/英"` or `"CN/EN"`) using gentle
 * typography & ink contrast between active vs inactive sides rather than a heavy solid accent fill.
 */
internal fun buildLangToggleStyledLabel(
    label: String,
    chineseActive: Boolean,
    enabled: Boolean,
    colors: DuoColorTokens,
    isEink: Boolean
): AnnotatedString {
    val slashIdx = label.indexOf('/')
    if (slashIdx <= 0 || slashIdx >= label.lastIndex) {
        return AnnotatedString(label)
    }
    val zhPart = label.substring(0, slashIdx)
    val enPart = label.substring(slashIdx + 1)
    if (!enabled) {
        val disabledStyle = SpanStyle(color = colors.disabledTextColor(), fontWeight = FontWeight.Medium)
        return buildAnnotatedString {
            withStyle(disabledStyle) { append(label) }
        }
    }
    val activeStyle = SpanStyle(
        color = if (isEink) colors.keyText else colors.preeditText,
        fontWeight = if (isEink) FontWeight.Bold else FontWeight.SemiBold
    )
    val inactiveStyle = SpanStyle(
        color = if (isEink) colors.keySecondaryText else colors.keySecondaryText.copy(alpha = 0.65f),
        fontWeight = FontWeight.Normal,
        fontSize = 0.84.em
    )
    return buildAnnotatedString {
        withStyle(if (chineseActive) activeStyle else inactiveStyle) { append(zhPart) }
        withStyle(inactiveStyle) { append('/') }
        withStyle(if (chineseActive) inactiveStyle else activeStyle) { append(enPart) }
    }
}

@Suppress("LongParameterList")
private fun updateRenderCache(
    state: GridRenderState,
    layout: LayoutSpec,
    labels: KeyGridLabels,
    size: IntSize,
    metrics: GridLayoutMetrics,
    visualTheme: GridVisualTheme,
    textMeasurer: TextMeasurer,
    onEndKeyHold: (Long) -> Unit = {},
    onFlushOrderedKeys: () -> Unit = {},
    onEndShiftHold: (Boolean, Boolean) -> Unit = { _, _ -> }
) {
    val previousSize = state.lastSize
    val previousHitMap = state.hitMap
    val layoutIdChanged = state.lastLayoutId.isNotEmpty() && state.lastLayoutId != layout.id
    state.lastSize = size
    state.lastLayoutId = layout.id
    state.lastLabelsCacheKey = labels.cacheKey
    state.lastColors = visualTheme.colors
    state.lastIsEink = visualTheme.isEink
    state.lastHGapPx = metrics.hGapPx
    state.lastVGapPx = metrics.vGapPx
    val hitMap = KeyGridGeometry.computeHitMap(
        layout = layout,
        widthPx = size.width.toFloat(),
        heightPx = size.height.toFloat(),
        horizontalGapPx = metrics.hGapPx,
        verticalGapPx = metrics.vGapPx
    )
    state.hitMap = hitMap
    val preservePointers = previousSize == size && KeyGridGeometry.canPreserveActivePointers(
        previous = previousHitMap,
        next = hitMap,
        activeKeyIndices = state.pointerTracker.activeKeyIndices()
    )
    if (layoutIdChanged || !preservePointers) {
        state.stampTracker.clearAll()
    }
    if (!preservePointers) {
        for (token in state.drainAllBackspaceHolds()) {
            onEndKeyHold(token)
        }
        cancelShiftHoldIfActive(state, onEndShiftHold)
        onFlushOrderedKeys()
        state.pointerTracker.reset(hitMap.size)
        state.flickController.cancelAll()
        state.flickSpringAnimator.cancelAll()
        state.holdController.cancelAll()
        state.spacebarScrubController.cancelAll()
        state.spacebarVoiceController.cancelAll()
    }

    val rowCount = layout.rows.size.coerceAtLeast(1)
    val approxRowHeightDp = (size.height.toFloat() / rowCount) / metrics.density
    val basePrimaryFontSp = (approxRowHeightDp * 0.32f).coerceIn(14f, 26f)
    val secondaryFontSp = (approxRowHeightDp * 0.19f).coerceIn(9.5f, 13f).sp
    val popupFontSp = (approxRowHeightDp * 0.40f).coerceIn(15f, 24f).sp
    val horizontalPadPx = (4f * metrics.density).coerceAtLeast(4f)

    val secondaryStyle = TextStyle(fontSize = secondaryFontSp, fontWeight = FontWeight.Medium)
    val cornerSecondaryStyle = TextStyle(fontSize = secondaryFontSp, fontWeight = FontWeight.SemiBold)
    val popupStyle = TextStyle(fontSize = popupFontSp, fontWeight = FontWeight.Bold)

    val hasSpanColors = BooleanArray(hitMap.size)
    state.cachedPrimaryLayouts = hitMap.keys.mapIndexed { idx, key ->
        val keyWidthPx = (hitMap.right(idx) - hitMap.left(idx)).coerceAtLeast(0f)
        val maxTextWidthPx = (keyWidthPx - horizontalPadPx * 2f).coerceAtLeast(1f)
        val rawPrimary = labels.resolveKeycapPrimary(key)
        val annotatedPrimary = if (key.action == KeyAction.ToggleLanguage && '/' in rawPrimary) {
            hasSpanColors[idx] = true
            buildLangToggleStyledLabel(
                label = rawPrimary,
                chineseActive = key.highlighted,
                enabled = key.enabled,
                colors = visualTheme.colors,
                isEink = visualTheme.isEink
            )
        } else {
            AnnotatedString(rawPrimary)
        }
        measurePrimaryLabelFittingWidth(
            textMeasurer = textMeasurer,
            text = annotatedPrimary,
            baseFontSp = basePrimaryFontSp,
            maxWidthPx = maxTextWidthPx
        )
    }
    state.cachedPrimaryHasSpanColors = hasSpanColors
    state.cachedSecondaryLayouts = hitMap.keys.map { key ->
        labels.resolveSecondary(key)?.let { sec ->
            val style = if (KeyGridGeometry.isTopRightSecondaryHint(key)) cornerSecondaryStyle else secondaryStyle
            textMeasurer.measure(text = sec, style = style, softWrap = false, maxLines = 1)
        }
    }
    state.cachedPopupLayouts = hitMap.keys.map { key ->
        labels.resolveSecondary(key)?.let { sec ->
            textMeasurer.measure(text = sec, style = popupStyle, softWrap = false, maxLines = 1)
        }
    }
    state.cachedTertiaryPopupLayouts = hitMap.keys.map { key ->
        key.tertiaryLabel?.let { tert ->
            textMeasurer.measure(text = tert, style = popupStyle, softWrap = false, maxLines = 1)
        }
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawKeyGrid(
    renderState: GridRenderState,
    colors: DuoColorTokens,
    cornerRadiusPx: Float,
    stampBorderWidthPx: Float,
    enabled: Boolean,
    isEink: Boolean,
    showSpacebarVoiceHint: Boolean
) {
    val hitMap = renderState.hitMap
    val radius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val stroke = Stroke(width = 1f)

    for (i in 0 until hitMap.size) {
        drawKeyGridCell(renderState, i, colors, radius, stroke, enabled, isEink, showSpacebarVoiceHint)
    }
    if (enabled) {
        if (renderState.stampTracker.hasActiveStamps) {
            drawKeycapStampPass(
                hitMap = hitMap,
                stampTracker = renderState.stampTracker,
                borderColor = colors.keyBorder,
                borderWidthPx = stampBorderWidthPx,
                cornerRadiusPx = cornerRadiusPx
            )
        }
        drawActiveKeyGridPopup(renderState, colors, radius, isEink)
    } else {
        drawRect(color = colors.disabledScrim)
    }
}

private fun isKeyCellPressed(renderState: GridRenderState, key: KeySpec, index: Int, enabled: Boolean): Boolean =
    enabled && key.enabled &&
        (renderState.pointerTracker.isKeyPressed(index) || renderState.stampTracker.isStamped(key.id))

private fun shouldAccentKeyCellBorder(
    renderState: GridRenderState,
    key: KeySpec,
    index: Int,
    cellMotion: KeyFlickMotionSample?,
    enabled: Boolean
): Boolean {
    if (!enabled || !key.enabled) return false
    val scrubbing = renderState.spacebarScrubController.isScrubbingKey(index)
    val voiceActive = renderState.spacebarVoiceController.isActiveKey(index)
    val flickLocked = (cellMotion?.absProgress ?: 0f) >= 0.99f
    return scrubbing || voiceActive || flickLocked
}

private fun resolveCellFlickMotion(renderState: GridRenderState, index: Int, isEink: Boolean): KeyFlickMotionSample? {
    val live = renderState.flickController.motionForKey(index)
    if (live != null) {
        return if (isEink && live.absProgress < 0.99f) null else live
    }
    return if (isEink) null else renderState.flickSpringAnimator.motionFor(index)
}

private data class ResolvedKeyCellPalette(
    val bg: Color,
    val text: Color,
    val secondary: Color,
    val border: Color
)

@Suppress("LongParameterList")
private fun resolveKeyCellPalette(
    key: KeySpec,
    pressed: Boolean,
    voiceActive: Boolean,
    voiceCancelling: Boolean,
    accentBorder: Boolean,
    colors: DuoColorTokens
): ResolvedKeyCellPalette = when {
    voiceCancelling -> ResolvedKeyCellPalette(
        bg = colors.warningBackground,
        text = colors.warningText,
        secondary = colors.warningText.copy(alpha = 0.85f),
        border = colors.warningText
    )
    voiceActive -> ResolvedKeyCellPalette(
        bg = colors.accentKeyBackground,
        text = colors.accentKeyText,
        secondary = colors.accentKeyText.copy(alpha = 0.85f),
        border = colors.chipSelectedBackground
    )
    else -> ResolvedKeyCellPalette(
        bg = resolveKeyFillColor(key, pressed, colors),
        text = resolveKeyTextColor(key, colors),
        secondary = resolveKeySecondaryTextColor(key, colors),
        border = if (accentBorder) colors.chipSelectedBackground else colors.keyBorder
    )
}

@Suppress("LongParameterList")
private fun DrawScope.drawKeyGridCell(
    renderState: GridRenderState,
    index: Int,
    colors: DuoColorTokens,
    radius: CornerRadius,
    stroke: Stroke,
    enabled: Boolean,
    isEink: Boolean,
    showSpacebarVoiceHint: Boolean
) {
    val hitMap = renderState.hitMap
    val key = hitMap.keys[index]
    val left = hitMap.left(index)
    val top = hitMap.top(index)
    val width = hitMap.right(index) - left
    val height = hitMap.bottom(index) - top
    val pressed = isKeyCellPressed(renderState, key, index, enabled)
    val voiceActive = enabled && renderState.spacebarVoiceController.isActiveKey(index)
    val voiceCancelling = voiceActive && renderState.spacebarVoiceController.isCancelling
    val cellMotion = if (enabled && key.enabled) resolveCellFlickMotion(renderState, index, isEink) else null
    val accentBorder = shouldAccentKeyCellBorder(renderState, key, index, cellMotion, enabled)
    val palette = resolveKeyCellPalette(key, pressed, voiceActive, voiceCancelling, accentBorder, colors)
    val borderStroke = if (accentBorder) Stroke(width = 1.75f * density) else stroke

    drawRoundRect(color = palette.bg, topLeft = Offset(left, top), size = Size(width, height), cornerRadius = radius)
    drawRoundRect(
        color = palette.border,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = radius,
        style = borderStroke
    )
    if (key.action == KeyAction.Newline) {
        drawNewlineGlyph(left = left, top = top, width = width, height = height, tint = palette.text)
    } else {
        drawKeyLabels(
            renderState,
            index,
            cellMotion,
            palette.text,
            palette.secondary,
            colors,
            isEink,
            showSpacebarVoiceHint
        )
    }
}

private fun DrawScope.drawActiveKeyGridPopup(
    renderState: GridRenderState,
    colors: DuoColorTokens,
    radius: CornerRadius,
    isEink: Boolean
) {
    val hitMap = renderState.hitMap
    val preview = if (isEink) {
        renderState.flickController.activePopup?.let { armed ->
            KeyFlickPreviewSample(armed.keyIndex, armed.variant, armed.label, absProgress = 1f)
        }
    } else {
        renderState.flickController.activePreviewPopup()
    }
    val holdPopupIndex = renderState.holdController.activePopupKeyIndex
    when {
        preview != null && preview.keyIndex in 0 until hitMap.size -> {
            val scale = if (isEink) {
                1f
            } else {
                0.80f + 0.20f * (
                    (preview.absProgress - FLICK_POPUP_MIN_PROGRESS) /
                        (1f - FLICK_POPUP_MIN_PROGRESS)
                    ).coerceIn(0f, 1f)
            }
            val alpha = if (isEink) {
                1f
            } else {
                (
                    (preview.absProgress - FLICK_POPUP_MIN_PROGRESS) /
                        (1f - FLICK_POPUP_MIN_PROGRESS)
                    ).coerceIn(0f, 1f)
            }
            drawKeyPreviewPopup(renderState, preview.keyIndex, preview.variant, colors, radius, scale, alpha)
        }
        holdPopupIndex in 0 until hitMap.size ->
            drawKeyPreviewPopup(renderState, holdPopupIndex, KeyPopupVariant.SECONDARY, colors, radius, 1f, 1f)
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawKeyPreviewPopup(
    renderState: GridRenderState,
    index: Int,
    variant: KeyPopupVariant,
    colors: DuoColorTokens,
    radius: CornerRadius,
    scale: Float,
    alpha: Float
) {
    val popupLayout = when (variant) {
        KeyPopupVariant.SECONDARY -> renderState.cachedPopupLayouts.getOrNull(index)
        KeyPopupVariant.TERTIARY -> renderState.cachedTertiaryPopupLayouts.getOrNull(index)
    } ?: return
    drawPopupPill(renderState.hitMap, index, popupLayout, colors, radius, scale, alpha)
}

@Suppress("LongParameterList")
private fun DrawScope.drawPopupPill(
    hitMap: KeyGridHitMap,
    index: Int,
    popupLayout: TextLayoutResult,
    colors: DuoColorTokens,
    radius: CornerRadius,
    scale: Float,
    alpha: Float
) {
    if (alpha <= 0.02f) return
    val keyLeft = hitMap.left(index)
    val keyTop = hitMap.top(index)
    val keyWidth = hitMap.right(index) - keyLeft
    val keyHeight = hitMap.bottom(index) - keyTop

    val pillWidth = maxOf(keyWidth * 1.1f, popupLayout.size.width + 24f) * scale
    val pillHeight = maxOf(keyHeight * 0.9f, popupLayout.size.height + 16f) * scale
    val pillLeft = (keyLeft + (keyWidth - pillWidth) * 0.5f).coerceIn(0f, (size.width - pillWidth).coerceAtLeast(0f))
    val pillTop = (keyTop - pillHeight - 6f).coerceAtLeast(0f)

    drawRoundRect(
        color = colors.chipSelectedBackground.copy(alpha = colors.chipSelectedBackground.alpha * alpha),
        topLeft = Offset(pillLeft, pillTop),
        size = Size(pillWidth, pillHeight),
        cornerRadius = radius
    )
    drawRoundRect(
        color = colors.keyBorder.copy(alpha = colors.keyBorder.alpha * alpha),
        topLeft = Offset(pillLeft, pillTop),
        size = Size(pillWidth, pillHeight),
        cornerRadius = radius,
        style = Stroke(width = 1.5f)
    )
    val pivot = Offset(pillLeft + pillWidth * 0.5f, pillTop + pillHeight * 0.5f)
    val textX = pillLeft + (pillWidth - popupLayout.size.width) * 0.5f
    val textY = pillTop + (pillHeight - popupLayout.size.height) * 0.5f
    withTransform({
        scale(scaleX = scale, scaleY = scale, pivot = pivot)
    }) {
        drawText(
            textLayoutResult = popupLayout,
            color = colors.chipSelectedText.copy(alpha = colors.chipSelectedText.alpha * alpha),
            topLeft = Offset(textX, textY)
        )
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawKeyLabels(
    renderState: GridRenderState,
    index: Int,
    cellMotion: KeyFlickMotionSample?,
    textColor: Color,
    secondaryColor: Color,
    colors: DuoColorTokens,
    isEink: Boolean,
    showSpacebarVoiceHint: Boolean
) {
    val primary = renderState.cachedPrimaryLayouts.getOrNull(index) ?: return
    val secondary = renderState.cachedSecondaryLayouts.getOrNull(index)
    val hitMap = renderState.hitMap
    val key = hitMap.keys[index]
    val left = hitMap.left(index)
    val top = hitMap.top(index)
    val width = hitMap.right(index) - left
    val height = hitMap.bottom(index) - top
    val cornerHintPos = if (secondary != null && KeyGridGeometry.isTopRightSecondaryHint(key)) {
        KeyGridGeometry.computeTopRightHintPlacement(
            keyLeft = left,
            keyTop = top,
            keyWidth = width,
            keyHeight = height,
            hintWidth = secondary.size.width.toFloat(),
            hintHeight = secondary.size.height.toFloat(),
            density = density
        )
    } else {
        null
    }

    val placement = if (cornerHintPos != null) {
        KeyLabelVerticalPlacement(
            primaryTop = top + (height - primary.size.height) * 0.5f,
            secondaryTop = cornerHintPos.y
        )
    } else {
        KeyGridGeometry.computeLabelVerticalPlacement(
            keyTop = top,
            keyHeight = height,
            primaryHeight = primary.size.height.toFloat(),
            secondaryHeight = secondary?.size?.height?.toFloat(),
            density = density
        )
    }

    if (isHorizontalSpacebarKey(key) && width >= 64f * density) {
        val chevronAlpha = if (renderState.spacebarScrubController.isScrubbingKey(index)) 0.95f else 0.55f
        drawSpacebarScrubChevrons(
            left,
            top,
            width,
            height,
            secondaryColor.copy(alpha = secondaryColor.alpha * chevronAlpha)
        )
        if (showSpacebarVoiceHint) {
            val micAlpha = if (renderState.spacebarVoiceController.isActiveKey(index)) 0.95f else 0.55f
            drawSpacebarVoiceMicHint(
                left = left,
                top = top,
                color = secondaryColor.copy(alpha = secondaryColor.alpha * micAlpha)
            )
        }
    }

    if (cellMotion != null && cellMotion.absProgress > 0.005f) {
        drawFlickTransformedLabels(
            renderState = renderState,
            index = index,
            cellMotion = cellMotion,
            placement = placement,
            cornerHintPos = cornerHintPos,
            primary = primary,
            secondary = secondary,
            textColor = textColor,
            secondaryColor = secondaryColor,
            accentColor = colors.accentKeyBackground,
            isEink = isEink
        )
        return
    }

    drawRestingKeyLabels(
        renderState = renderState,
        index = index,
        left = left,
        width = width,
        placement = placement,
        cornerHintPos = cornerHintPos,
        primary = primary,
        secondary = secondary,
        textColor = textColor,
        secondaryColor = secondaryColor
    )
}

@Suppress("LongParameterList")
private fun DrawScope.drawRestingKeyLabels(
    renderState: GridRenderState,
    index: Int,
    left: Float,
    width: Float,
    placement: KeyLabelVerticalPlacement,
    cornerHintPos: KeySecondaryHintPlacement?,
    primary: TextLayoutResult,
    secondary: TextLayoutResult?,
    textColor: Color,
    secondaryColor: Color
) {
    if (secondary != null) {
        if (cornerHintPos != null) {
            drawText(
                textLayoutResult = secondary,
                color = secondaryColor,
                topLeft = Offset(cornerHintPos.x, cornerHintPos.y)
            )
        } else if (placement.secondaryTop != null) {
            val secX = left + (width - secondary.size.width) * 0.5f
            drawText(
                textLayoutResult = secondary,
                color = secondaryColor,
                topLeft = Offset(secX, placement.secondaryTop)
            )
        }
    }
    val priX = left + (width - primary.size.width) * 0.5f
    if (renderState.cachedPrimaryHasSpanColors.getOrElse(index) { false }) {
        drawText(
            textLayoutResult = primary,
            topLeft = Offset(priX, placement.primaryTop)
        )
    } else {
        drawText(
            textLayoutResult = primary,
            color = textColor,
            topLeft = Offset(priX, placement.primaryTop)
        )
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawFlickTransformedLabels(
    renderState: GridRenderState,
    index: Int,
    cellMotion: KeyFlickMotionSample,
    placement: KeyLabelVerticalPlacement,
    cornerHintPos: KeySecondaryHintPlacement?,
    primary: TextLayoutResult,
    secondary: TextLayoutResult?,
    textColor: Color,
    secondaryColor: Color,
    accentColor: Color,
    isEink: Boolean
) {
    val hitMap = renderState.hitMap
    val left = hitMap.left(index)
    val top = hitMap.top(index)
    val width = hitMap.right(index) - left
    val height = hitMap.bottom(index) - top
    val absProgress = cellMotion.absProgress
    val motion = computeFlickLabelMotion(
        variant = cellMotion.variant,
        absProgress = absProgress,
        keyTop = top,
        keyHeight = height,
        primaryTop = placement.primaryTop,
        primaryHeight = primary.size.height.toFloat(),
        secondaryTop = placement.secondaryTop,
        secondaryHeight = secondary?.size?.height?.toFloat(),
        density = density
    )

    if (!(isEink && absProgress >= 0.99f)) {
        val priX = left + (width - primary.size.width) * 0.5f
        val priPivot = Offset(left + width * 0.5f, placement.primaryTop + primary.size.height * 0.5f)
        withTransform({
            translate(top = motion.primaryOffsetY)
            scale(scaleX = motion.primaryScale, scaleY = motion.primaryScale, pivot = priPivot)
        }) {
            drawText(
                textLayoutResult = primary,
                color = textColor.copy(alpha = textColor.alpha * motion.primaryAlpha),
                topLeft = Offset(priX, placement.primaryTop)
            )
        }
        if (secondary != null && motion.secondaryFadeAlpha > 0.02f) {
            if (cornerHintPos != null) {
                drawText(
                    textLayoutResult = secondary,
                    color = secondaryColor.copy(alpha = secondaryColor.alpha * motion.secondaryFadeAlpha),
                    topLeft = Offset(cornerHintPos.x, cornerHintPos.y)
                )
            } else if (placement.secondaryTop != null) {
                val secX = left + (width - secondary.size.width) * 0.5f
                drawText(
                    textLayoutResult = secondary,
                    color = secondaryColor.copy(alpha = secondaryColor.alpha * motion.secondaryFadeAlpha),
                    topLeft = Offset(secX, placement.secondaryTop)
                )
            }
        }
    }

    val incoming = when (cellMotion.variant) {
        KeyPopupVariant.SECONDARY -> renderState.cachedPopupLayouts.getOrNull(index)
        KeyPopupVariant.TERTIARY -> renderState.cachedTertiaryPopupLayouts.getOrNull(index)
    } ?: return
    val inX = left + (width - incoming.size.width) * 0.5f
    val inY = motion.incomingCenterY - incoming.size.height * 0.5f
    val inPivot = Offset(left + width * 0.5f, motion.incomingCenterY)
    val inColor = if (absProgress >= 0.99f && !isEink) accentColor else textColor
    withTransform({
        scale(scaleX = motion.incomingScale, scaleY = motion.incomingScale, pivot = inPivot)
    }) {
        drawText(
            textLayoutResult = incoming,
            color = inColor.copy(alpha = inColor.alpha * motion.incomingAlpha),
            topLeft = Offset(inX, inY)
        )
    }
}

/**
 * Draws a crisp language-neutral soft-return / line-break vector icon (short top text-line bar +
 * bent down-then-left return arrow) visually distinct from primary [KeyAction.Enter] (`⏎`).
 */
private fun DrawScope.drawNewlineGlyph(left: Float, top: Float, width: Float, height: Float, tint: Color) {
    val span = (minOf(width, height) * 0.44f).coerceIn(13f * density, 20f * density)
    val half = span * 0.5f
    val cx = left + width * 0.5f
    val cy = top + height * 0.5f
    val strokeW = (1.65f * density).coerceIn(1.5f, 3.5f)
    val style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val topY = cy - half * 0.58f
    val midY = cy + half * 0.24f
    val leftX = cx - half * 0.72f
    val rightX = cx + half * 0.72f

    // Short top text line cue distinguishing soft line-break from primary Enter
    drawLine(
        color = tint,
        start = Offset(leftX, topY),
        end = Offset(cx + half * 0.14f, topY),
        strokeWidth = strokeW,
        cap = StrokeCap.Round
    )
    // Down-then-left soft-return arrow
    val arrowHead = half * 0.40f
    val path = Path().apply {
        moveTo(rightX, topY)
        lineTo(rightX, midY)
        lineTo(leftX, midY)
        moveTo(leftX + arrowHead, midY - arrowHead)
        lineTo(leftX, midY)
        lineTo(leftX + arrowHead, midY + arrowHead)
    }
    drawPath(path = path, color = tint, style = style)
}

private fun DrawScope.drawSpacebarScrubChevrons(left: Float, top: Float, width: Float, height: Float, color: Color) {
    val midY = top + height * 0.5f
    val halfArmH = 3.2f * density
    val armW = 3.2f * density
    val inset = (width * 0.14f).coerceIn(8f * density, 16f * density)
    val strokeW = 1.25f * density
    val leftTipX = left + inset
    drawLine(color, Offset(leftTipX + armW, midY - halfArmH), Offset(leftTipX, midY), strokeW)
    drawLine(color, Offset(leftTipX, midY), Offset(leftTipX + armW, midY + halfArmH), strokeW)
    val rightTipX = left + width - inset
    drawLine(color, Offset(rightTipX - armW, midY - halfArmH), Offset(rightTipX, midY), strokeW)
    drawLine(color, Offset(rightTipX, midY), Offset(rightTipX - armW, midY + halfArmH), strokeW)
}

/**
 * Draws a subtle top-left corner microphone glyph on horizontal spacebars when voice input is
 * available, keeping clear of T9's top-right `"0"` hint and the centered scrub chevrons.
 */
private fun DrawScope.drawSpacebarVoiceMicHint(left: Float, top: Float, color: Color) {
    val cx = left + 8.5f * density
    val topY = top + 4.5f * density
    val strokeW = (1.1f * density).coerceIn(1f, 2.2f)
    val capW = 3.2f * density
    val capH = 5.2f * density
    drawRoundRect(
        color = color,
        topLeft = Offset(cx - capW * 0.5f, topY),
        size = Size(capW, capH),
        cornerRadius = CornerRadius(capW * 0.5f, capW * 0.5f)
    )
    val cupTop = topY + capH * 0.55f
    val cupBottom = topY + capH + 1.8f * density
    val cupHalfW = capW * 0.85f
    val cupPath = Path().apply {
        moveTo(cx - cupHalfW, cupTop)
        lineTo(cx - cupHalfW, cupBottom - 1.2f * density)
        quadraticTo(cx - cupHalfW, cupBottom, cx, cupBottom)
        quadraticTo(cx + cupHalfW, cupBottom, cx + cupHalfW, cupBottom - 1.2f * density)
        lineTo(cx + cupHalfW, cupTop)
    }
    drawPath(cupPath, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
    val stemEnd = cupBottom + 1.8f * density
    drawLine(color, Offset(cx, cupBottom), Offset(cx, stemEnd), strokeW, cap = StrokeCap.Round)
    drawLine(
        color,
        Offset(cx - 1.6f * density, stemEnd),
        Offset(cx + 1.6f * density, stemEnd),
        strokeW,
        cap = StrokeCap.Round
    )
}

internal fun resolveKeyFillColor(key: KeySpec, pressed: Boolean, colors: DuoColorTokens): Color {
    val usesSolidHighlight = key.highlighted && key.action != KeyAction.ToggleLanguage
    return when {
        !key.enabled -> if (key.zone == FeedbackZone.ACTION) colors.actionKeyBackground else colors.keyBackground
        usesSolidHighlight -> if (pressed) colors.accentKeyPressedBackground else colors.chipSelectedBackground
        key.zone == FeedbackZone.ENTER ->
            if (pressed) colors.accentKeyPressedBackground else colors.accentKeyBackground
        key.zone == FeedbackZone.ACTION || key.zone == FeedbackZone.BACKSPACE || key.zone == FeedbackZone.TOOLBAR ->
            if (pressed) colors.actionKeyPressedBackground else colors.actionKeyBackground
        else -> if (pressed) colors.keyPressedBackground else colors.keyBackground
    }
}

internal fun resolveKeyTextColor(key: KeySpec, colors: DuoColorTokens): Color {
    val usesSolidHighlight = key.highlighted && key.action != KeyAction.ToggleLanguage
    return when {
        !key.enabled -> colors.disabledTextColor()
        usesSolidHighlight -> colors.chipSelectedText
        key.zone == FeedbackZone.ENTER -> colors.accentKeyText
        else -> colors.keyText
    }
}

internal fun resolveKeySecondaryTextColor(key: KeySpec, colors: DuoColorTokens): Color {
    val usesSolidHighlight = key.highlighted && key.action != KeyAction.ToggleLanguage
    return when {
        !key.enabled -> colors.disabledTextColor()
        usesSolidHighlight -> colors.chipSelectedText.copy(alpha = 0.85f)
        else -> colors.keySecondaryText
    }
}
