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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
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
import dev.duoime.ui.R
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
    var cursorPadKeyIndex: Int = -1

    fun keyBounds(index: Int): FeedbackKeyBounds? = computeFeedbackKeyBounds(
        hitMap = hitMap,
        keyIndex = index,
        gridSize = lastSize,
        windowOriginX = windowOriginX,
        windowOriginY = windowOriginY
    )
}

private class GridRenderState(
    val geometry: GridGeometrySnapshot,
    val holdController: KeyHoldController,
    val cursorPadController: CursorPadGestureController,
    val stampTracker: KeycapStampTracker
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
    var lastHGapPx: Float = Float.NaN
    var lastVGapPx: Float = Float.NaN
    var cachedPrimaryLayouts: List<TextLayoutResult> = emptyList()
    var cachedSecondaryLayouts: List<TextLayoutResult?> = emptyList()
    var cachedPopupLayouts: List<TextLayoutResult?> = emptyList()
    var cachedTertiaryPopupLayouts: List<TextLayoutResult?> = emptyList()
    val pointerTracker: MultiTouchPointerTracker = MultiTouchPointerTracker()
    val flickController: KeyGridFlickController = KeyGridFlickController()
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

private class GridFlickDispatch(
    val reverseFlickState: State<Boolean>,
    val labelsState: State<KeyGridLabels>,
    val densityState: State<Float>,
    val onFlickArmedState: State<(FeedbackKey) -> Unit>,
    val einkStampMsState: State<Long>
)

private class GridCursorDispatch(
    val callbacksState: State<KeyGridCursorCallbacks>,
    val descState: State<String>
)

private class GridHoldDispatch(
    val onBeginKeyHoldState: State<(Long) -> Unit>,
    val onEndKeyHoldState: State<(Long) -> Unit>,
    val brakedHoldTokenState: State<Long?>,
    val onBeginShiftHoldState: State<() -> Unit>,
    val onEndShiftHoldState: State<(Boolean, Boolean) -> Unit>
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
    val cursorDispatch: GridCursorDispatch,
    val holdDispatch: GridHoldDispatch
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
    val cursorCallbacksState: State<KeyGridCursorCallbacks>
        get() = cursorDispatch.callbacksState
    val cursorPadDescState: State<String>
        get() = cursorDispatch.descState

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
    cursorCallbacks: KeyGridCursorCallbacks = KeyGridCursorCallbacks(),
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
    einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val effectiveStampMs = resolveEffectiveEinkKeycapStampMs(LocalDuoThemePreset.current, einkKeycapStampMs)
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val coroutineScope = rememberCoroutineScope()
    val cursorPadDesc = stringResource(R.string.duo_cursor_pad)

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
    val currentOnKeyRepeat = rememberUpdatedState(onKeyRepeat)
    val pointerDispatch = rememberPointerDispatch(
        enabled = enabled,
        onKeyAction = onKeyAction,
        onKeyPressDown = onKeyPressDown,
        reverseFlickDirection = reverseFlickDirection,
        labels = labels,
        safeDensity = safeDensity,
        cursorCallbacks = cursorCallbacks,
        cursorPadDesc = cursorPadDesc,
        onBeginKeyHold = onBeginKeyHold,
        onEndKeyHold = onEndKeyHold,
        brakedHoldToken = brakedHoldToken,
        orderedDispatcher = orderedDispatcher,
        onBeginShiftHold = onBeginShiftHold,
        onEndShiftHold = onEndShiftHold,
        onFlickArmed = onFlickArmed,
        einkStampMs = effectiveStampMs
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

    if ((renderState.lastLayoutId != layout.id || renderState.lastLabelsCacheKey != labels.cacheKey) &&
        renderState.lastSize != IntSize.Zero
    ) {
        updateRenderCache(
            state = renderState,
            layout = layout,
            labels = labels,
            size = renderState.lastSize,
            metrics = metrics,
            textMeasurer = textMeasurer,
            onEndKeyHold = { pointerDispatch.holdDispatch.onEndKeyHoldState.value(it) },
            onFlushOrderedKeys = { pointerDispatch.orderedDispatcher?.flushBuffered() },
            onEndShiftHold = pointerDispatch.holdDispatch.onEndShiftHoldState.value
        )
        pressDrawTrigger.intValue++
    }

    val containerModifier = buildKeyGridContainerModifier(
        modifier = modifier,
        accessibilityActive = accessibilityActive,
        renderState = renderState,
        pressDrawTrigger = pressDrawTrigger,
        pointerDispatch = pointerDispatch,
        currentLayout = currentLayout,
        currentLabels = currentLabels,
        metrics = metrics,
        textMeasurer = textMeasurer,
        colors = colors,
        cornerRadiusPx = cornerRadiusPx,
        enabled = enabled,
        cursorPadExpanded = cursorCallbacks.expanded,
        isEink = isEink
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
                    cursorPadExpanded = cursorCallbacks.expanded,
                    liveDispatch = liveA11yDispatch,
                    chineseVariant = chineseVariant
                )
            }
        }
    ) { measurables, constraints ->
        measureAndPlaceAccessibleKeys(measurables, constraints) { width, height, measurableCount ->
            resolveOrComputeHitMap(renderState, layout, metrics, width, height, measurableCount)
        }
    }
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
                cursorCallbacks = pointerDispatch.cursorCallbacksState.value,
                cursorPadDesc = pointerDispatch.cursorPadDescState.value,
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
    metrics: GridLayoutMetrics,
    textMeasurer: TextMeasurer,
    colors: DuoColorTokens,
    cornerRadiusPx: Float,
    enabled: Boolean,
    cursorPadExpanded: Boolean,
    isEink: Boolean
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
        if (newSize != renderState.lastSize ||
            renderState.lastLayoutId != activeLayout.id ||
            renderState.lastLabelsCacheKey != activeLabels.cacheKey
        ) {
            updateRenderCache(
                state = renderState,
                layout = activeLayout,
                labels = activeLabels,
                size = newSize,
                metrics = metrics,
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
        drawKeyGrid(
            renderState = renderState,
            colors = colors,
            cornerRadiusPx = cornerRadiusPx,
            stampBorderWidthPx = computeKeycapStampBorderWidthPx(metrics.hGapPx, metrics.vGapPx, metrics.density),
            enabled = enabled,
            cursorPadExpanded = cursorPadExpanded,
            isEink = isEink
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
            renderState.holdController.cancelAll()
            renderState.cursorPadController.cancelAll()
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
            renderState.cursorPadController.cancelAll()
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
    labels: KeyGridLabels,
    safeDensity: Float,
    cursorCallbacks: KeyGridCursorCallbacks,
    cursorPadDesc: String,
    onBeginKeyHold: (Long) -> Unit,
    onEndKeyHold: (Long) -> Unit,
    brakedHoldToken: Long?,
    orderedDispatcher: OrderedKeyDispatcher?,
    onBeginShiftHold: () -> Unit,
    onEndShiftHold: (Boolean, Boolean) -> Unit,
    onFlickArmed: (FeedbackKey) -> Unit,
    einkStampMs: Long
): GridPointerDispatch {
    val currentEnabled = rememberUpdatedState(enabled)
    val currentOnKeyAction = rememberUpdatedState(onKeyAction)
    val currentOrderedDispatcher = rememberUpdatedState(orderedDispatcher)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val currentReverseFlick = rememberUpdatedState(reverseFlickDirection)
    val currentLabels = rememberUpdatedState(labels)
    val currentDensity = rememberUpdatedState(safeDensity)
    val currentOnFlickArmed = rememberUpdatedState(onFlickArmed)
    val currentEinkStampMs = rememberUpdatedState(einkStampMs)
    val currentCursorCallbacks = rememberUpdatedState(cursorCallbacks)
    val currentCursorPadDesc = rememberUpdatedState(cursorPadDesc)
    val currentOnBeginKeyHold = rememberUpdatedState(onBeginKeyHold)
    val currentOnEndKeyHold = rememberUpdatedState(onEndKeyHold)
    val currentBrakedHoldToken = rememberUpdatedState(brakedHoldToken)
    val currentOnBeginShiftHold = rememberUpdatedState(onBeginShiftHold)
    val currentOnEndShiftHold = rememberUpdatedState(onEndShiftHold)
    return remember {
        GridPointerDispatch(
            enabledState = currentEnabled,
            actionSink = GridActionSink(currentOnKeyAction, currentOrderedDispatcher),
            onPressDownState = currentOnKeyPressDown,
            flickDispatch = GridFlickDispatch(
                reverseFlickState = currentReverseFlick,
                labelsState = currentLabels,
                densityState = currentDensity,
                onFlickArmedState = currentOnFlickArmed,
                einkStampMsState = currentEinkStampMs
            ),
            cursorDispatch = GridCursorDispatch(
                callbacksState = currentCursorCallbacks,
                descState = currentCursorPadDesc
            ),
            holdDispatch = GridHoldDispatch(
                onBeginKeyHoldState = currentOnBeginKeyHold,
                onEndKeyHoldState = currentOnEndKeyHold,
                brakedHoldTokenState = currentBrakedHoldToken,
                onBeginShiftHoldState = currentOnBeginShiftHold,
                onEndShiftHoldState = currentOnEndShiftHold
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
    return GridRenderState(
        geometry = geometry,
        holdController = KeyHoldController(
            scope = coroutineScope,
            onRepeatAction = { action ->
                dispatch.orderedDispatcher?.flushBuffered()
                dispatch.onKeyActionState.value(action)
            },
            onVisualChanged = { pressDrawTrigger.intValue++ },
            onRepeatFeedback = { key -> onKeyRepeatState.value(key) },
            isHoldBraked = { token -> dispatch.holdDispatch.brakedHoldTokenState.value == token },
            onLongPressed = { pointerId -> dispatch.orderedDispatcher?.markPointerLongPressed(pointerId) }
        ),
        cursorPadController = CursorPadGestureController(
            scope = coroutineScope,
            callbacks = CursorPadCallbacks(
                onEmitStep = { direction ->
                    val action = KeyAction.Code(direction.keyCode)
                    val bounds = geometry.keyBounds(geometry.cursorPadKeyIndex)
                    onKeyRepeatState.value(FeedbackKey(action, direction.symbol, FeedbackZone.ACTION, bounds))
                    dispatch.orderedDispatcher?.flushBuffered()
                    dispatch.onKeyActionState.value(action)
                },
                onShortTap = {
                    if (dispatch.cursorCallbacksState.value.expanded) {
                        dispatch.cursorCallbacksState.value.onDismissPad()
                    }
                },
                onExpandPad = {
                    val bounds = geometry.keyBounds(geometry.cursorPadKeyIndex)
                    onKeyRepeatState.value(
                        FeedbackKey(
                            KeyAction.ToggleCursorPad,
                            dispatch.cursorPadDescState.value,
                            FeedbackZone.ACTION,
                            bounds
                        )
                    )
                    dispatch.cursorCallbacksState.value.onExpandPad()
                },
                onDismissPad = { dispatch.cursorCallbacksState.value.onDismissPad() },
                onVisualChanged = { pressDrawTrigger.intValue++ }
            )
        ),
        stampTracker = KeycapStampTracker(
            scope = coroutineScope,
            onVisualChanged = { pressDrawTrigger.intValue++ }
        )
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
                val endedHolds = renderState.drainAllBackspaceHolds()
                for (token in endedHolds) {
                    dispatch.holdDispatch.onEndKeyHoldState.value(token)
                }
                val shiftCancelled =
                    cancelShiftHoldIfActive(renderState, dispatch.holdDispatch.onEndShiftHoldState.value)
                dispatch.orderedDispatcher?.flushBuffered()
                val stampsCleared = renderState.stampTracker.clearAll()
                if (endedHolds.isNotEmpty() ||
                    shiftCancelled ||
                    stampsCleared ||
                    tracker.activePointerCount > 0 ||
                    flicks.activePointerCount > 0 ||
                    renderState.cursorPadController.activePointerId != null
                ) {
                    tracker.cancelAll()
                    flicks.cancelAll()
                    renderState.holdController.cancelAll()
                    renderState.cursorPadController.cancelAll()
                    pressDrawTrigger.intValue++
                }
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
    val cursorCleared = renderState.cursorPadController.onPointerCancel(pid)
    val flickCleared = renderState.flickController.onPointerCancel(pid)
    val pressCleared = renderState.pointerTracker.onPointerCancel(pid)
    return stampCleared || cursorCleared || flickCleared || pressCleared
}

private fun handlePointerDown(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val hitMap = renderState.hitMap
    val pid = change.id.value
    val idx = renderState.pointerTracker.onPointerDown(pid, change.position.x, change.position.y, hitMap)
    change.consume()
    if (idx < 0) return false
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
    if (effectiveKey.action == KeyAction.ToggleCursorPad) {
        dispatch.orderedDispatcher?.onBarrierDown()
        renderState.geometry.cursorPadKeyIndex = idx
        renderState.stampTracker.onPointerDown(pid, effectiveKey.id, dispatch.einkStampMsState.value)
        renderState.cursorPadController.onPointerDown(pid, idx, change.position.x, change.position.y)
        dispatch.onPressDownState.value(
            FeedbackKey(effectiveKey.action, dispatch.cursorPadDescState.value, effectiveKey.zone, keyBounds)
        )
        return true
    }
    if (dispatch.cursorCallbacksState.value.expanded) {
        dispatch.cursorCallbacksState.value.onDismissPad()
    }
    renderState.stampTracker.onPointerDown(pid, effectiveKey.id, dispatch.einkStampMsState.value)
    val labels = dispatch.labelsState.value
    val holdToken = if (effectiveKey.action == KeyAction.Backspace && effectiveKey.repeatable) {
        // Barrier flush precedes Backspace beginKeyHold so buffered letters update engine.isComposing first.
        dispatch.orderedDispatcher?.onBarrierDown()
        val (replacedToken, newToken) = renderState.startBackspaceHold(pid)
        if (replacedToken != null) {
            dispatch.holdDispatch.onEndKeyHoldState.value(replacedToken)
        }
        dispatch.holdDispatch.onBeginKeyHoldState.value(newToken)
        newToken
    } else {
        if (OrderedKeyDispatcher.isTypingKey(effectiveKey)) {
            dispatch.orderedDispatcher?.onPointerDown(pid)
        } else {
            dispatch.orderedDispatcher?.onBarrierDown()
        }
        0L
    }
    renderState.flickController.onPointerDown(pid, idx, change.position.x, change.position.y, originKey = effectiveKey)
    renderState.holdController.onKeyDown(
        pointerId = pid,
        keyIndex = idx,
        key = effectiveKey,
        popupLabel = labels.resolveSecondary(effectiveKey),
        feedbackBounds = keyBounds,
        holdToken = holdToken
    )
    val feedbackLabel = labels.resolvePrimary(effectiveKey)
    dispatch.onPressDownState.value(FeedbackKey(effectiveKey.action, feedbackLabel, effectiveKey.zone, keyBounds))
    return true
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
    if (renderState.cursorPadController.isTracking(pid)) {
        return renderState.cursorPadController.onPointerMove(
            pointerId = pid,
            x = change.position.x,
            y = change.position.y,
            density = dispatch.densityState.value
        )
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

private fun handlePointerUp(
    change: PointerInputChange,
    renderState: GridRenderState,
    dispatch: GridPointerDispatch
): Boolean {
    val hitMap = renderState.hitMap
    val pid = change.id.value
    renderState.shiftChordTracker.onShiftPointerUp(pid)?.let { chordUsed ->
        change.consume()
        renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
        renderState.pointerTracker.onPointerUp(pid)
        dispatch.holdDispatch.onEndShiftHoldState.value(chordUsed, false)
        return true
    }
    if (renderState.cursorPadController.isTracking(pid)) {
        change.consume()
        renderState.stampTracker.onPointerUp(pid, dispatch.einkStampMsState.value)
        val releasedIdx = renderState.pointerTracker.onPointerUp(pid)
        val handled = renderState.cursorPadController.onPointerUp(
            pointerId = pid,
            x = change.position.x,
            y = change.position.y,
            density = dispatch.densityState.value
        )
        return handled || releasedIdx >= 0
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
    text: String,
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

@Suppress("LongParameterList")
private fun updateRenderCache(
    state: GridRenderState,
    layout: LayoutSpec,
    labels: KeyGridLabels,
    size: IntSize,
    metrics: GridLayoutMetrics,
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
        state.holdController.cancelAll()
        state.cursorPadController.cancelAll()
    }

    val rowCount = layout.rows.size.coerceAtLeast(1)
    val approxRowHeightDp = (size.height.toFloat() / rowCount) / metrics.density
    val basePrimaryFontSp = (approxRowHeightDp * 0.32f).coerceIn(14f, 26f)
    val secondaryFontSp = (approxRowHeightDp * 0.19f).coerceIn(9.5f, 13f).sp
    val popupFontSp = (approxRowHeightDp * 0.40f).coerceIn(15f, 24f).sp
    val horizontalPadPx = (4f * metrics.density).coerceAtLeast(4f)

    val secondaryStyle = TextStyle(fontSize = secondaryFontSp, fontWeight = FontWeight.Medium)
    val popupStyle = TextStyle(fontSize = popupFontSp, fontWeight = FontWeight.Bold)

    state.cachedPrimaryLayouts = hitMap.keys.mapIndexed { idx, key ->
        val keyWidthPx = (hitMap.right(idx) - hitMap.left(idx)).coerceAtLeast(0f)
        val maxTextWidthPx = (keyWidthPx - horizontalPadPx * 2f).coerceAtLeast(1f)
        measurePrimaryLabelFittingWidth(
            textMeasurer = textMeasurer,
            text = labels.resolvePrimary(key),
            baseFontSp = basePrimaryFontSp,
            maxWidthPx = maxTextWidthPx
        )
    }
    state.cachedSecondaryLayouts = hitMap.keys.map { key ->
        labels.resolveSecondary(key)?.let { sec ->
            textMeasurer.measure(text = sec, style = secondaryStyle, softWrap = false, maxLines = 1)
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
    cursorPadExpanded: Boolean,
    isEink: Boolean
) {
    val hitMap = renderState.hitMap
    val radius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val stroke = Stroke(width = 1f)

    for (i in 0 until hitMap.size) {
        drawKeyGridCell(renderState, i, colors, radius, stroke, enabled, cursorPadExpanded, isEink)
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
        drawActiveKeyGridPopup(renderState, colors, radius)
    } else {
        drawRect(color = colors.disabledScrim)
    }
}

@Suppress("LongParameterList")
private fun DrawScope.drawKeyGridCell(
    renderState: GridRenderState,
    index: Int,
    colors: DuoColorTokens,
    radius: CornerRadius,
    stroke: Stroke,
    enabled: Boolean,
    cursorPadExpanded: Boolean,
    isEink: Boolean
) {
    val hitMap = renderState.hitMap
    val key = hitMap.keys[index]
    val left = hitMap.left(index)
    val top = hitMap.top(index)
    val width = hitMap.right(index) - left
    val height = hitMap.bottom(index) - top
    val pressed = enabled && key.enabled &&
        (renderState.pointerTracker.isKeyPressed(index) || renderState.stampTracker.isStamped(key.id))
    val highlighted = key.highlighted || (key.action == KeyAction.ToggleCursorPad && cursorPadExpanded)

    val bg = keyFillColor(key, pressed, colors, highlighted)
    val textColor = keyTextColor(key, colors, highlighted)
    val secondaryColor = keySecondaryTextColor(key, colors, highlighted)

    drawRoundRect(color = bg, topLeft = Offset(left, top), size = Size(width, height), cornerRadius = radius)
    drawRoundRect(
        color = colors.keyBorder,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = radius,
        style = stroke
    )
    if (key.action == KeyAction.ToggleCursorPad) {
        val activeDir = if (enabled) renderState.cursorPadController.activeDirection else CursorDirection.NONE
        val activeTint = if (highlighted) colors.chipSelectedText else colors.accentKeyBackground
        drawCursorPadCrossGlyph(
            left = left,
            top = top,
            width = width,
            height = height,
            tint = textColor,
            activeTint = activeTint,
            activeDirection = activeDir
        )
    } else {
        drawKeyLabels(renderState, index, textColor, secondaryColor, isEink)
    }
}

private fun DrawScope.drawActiveKeyGridPopup(
    renderState: GridRenderState,
    colors: DuoColorTokens,
    radius: CornerRadius
) {
    val hitMap = renderState.hitMap
    val flickPopup = renderState.flickController.activePopup
    val holdPopupIndex = renderState.holdController.activePopupKeyIndex
    when {
        flickPopup != null && flickPopup.keyIndex in 0 until hitMap.size ->
            drawKeyPreviewPopup(renderState, flickPopup.keyIndex, flickPopup.variant, colors, radius)
        holdPopupIndex in 0 until hitMap.size ->
            drawKeyPreviewPopup(renderState, holdPopupIndex, KeyPopupVariant.SECONDARY, colors, radius)
    }
}

private fun DrawScope.drawKeyPreviewPopup(
    renderState: GridRenderState,
    index: Int,
    variant: KeyPopupVariant,
    colors: DuoColorTokens,
    radius: CornerRadius
) {
    val popupLayout = when (variant) {
        KeyPopupVariant.SECONDARY -> renderState.cachedPopupLayouts.getOrNull(index)
        KeyPopupVariant.TERTIARY -> renderState.cachedTertiaryPopupLayouts.getOrNull(index)
    } ?: return
    drawPopupPill(renderState.hitMap, index, popupLayout, colors, radius)
}

private fun DrawScope.drawPopupPill(
    hitMap: KeyGridHitMap,
    index: Int,
    popupLayout: TextLayoutResult,
    colors: DuoColorTokens,
    radius: CornerRadius
) {
    val keyLeft = hitMap.left(index)
    val keyTop = hitMap.top(index)
    val keyWidth = hitMap.right(index) - keyLeft
    val keyHeight = hitMap.bottom(index) - keyTop

    val pillWidth = maxOf(keyWidth * 1.1f, popupLayout.size.width + 24f)
    val pillHeight = maxOf(keyHeight * 0.9f, popupLayout.size.height + 16f)
    val pillLeft = (keyLeft + (keyWidth - pillWidth) * 0.5f).coerceIn(0f, (size.width - pillWidth).coerceAtLeast(0f))
    val pillTop = (keyTop - pillHeight - 6f).coerceAtLeast(0f)

    drawRoundRect(
        color = colors.chipSelectedBackground,
        topLeft = Offset(pillLeft, pillTop),
        size = Size(pillWidth, pillHeight),
        cornerRadius = radius
    )
    drawRoundRect(
        color = colors.keyBorder,
        topLeft = Offset(pillLeft, pillTop),
        size = Size(pillWidth, pillHeight),
        cornerRadius = radius,
        style = Stroke(width = 1.5f)
    )
    val textX = pillLeft + (pillWidth - popupLayout.size.width) * 0.5f
    val textY = pillTop + (pillHeight - popupLayout.size.height) * 0.5f
    drawText(
        textLayoutResult = popupLayout,
        color = colors.chipSelectedText,
        topLeft = Offset(textX, textY)
    )
}

private fun DrawScope.drawKeyLabels(
    renderState: GridRenderState,
    index: Int,
    textColor: Color,
    secondaryColor: Color,
    isEink: Boolean
) {
    val primary = renderState.cachedPrimaryLayouts.getOrNull(index) ?: return
    val secondary = renderState.cachedSecondaryLayouts.getOrNull(index)
    val hitMap = renderState.hitMap
    val key = hitMap.keys[index]
    val left = hitMap.left(index)
    val top = hitMap.top(index)
    val width = hitMap.right(index) - left
    val height = hitMap.bottom(index) - top

    val placement = KeyGridGeometry.computeLabelVerticalPlacement(
        keyTop = top,
        keyHeight = height,
        primaryHeight = primary.size.height.toFloat(),
        secondaryHeight = secondary?.size?.height?.toFloat(),
        density = density
    )
    if (secondary != null && placement.secondaryTop != null) {
        val secX = left + (width - secondary.size.width) * 0.5f
        drawText(
            textLayoutResult = secondary,
            color = secondaryColor,
            topLeft = Offset(secX, placement.secondaryTop)
        )
    }
    val priX = left + (width - primary.size.width) * 0.5f
    drawText(
        textLayoutResult = primary,
        color = textColor,
        topLeft = Offset(priX, placement.primaryTop)
    )
    if (key.enabled) {
        computeHomingBarRect(
            keyId = key.id,
            panel = hitMap.panel,
            keyLeft = left,
            keyTop = top,
            keyWidth = width,
            keyHeight = height,
            primaryLabelBottom = placement.primaryTop + primary.size.height.toFloat(),
            density = density
        )?.let { rect ->
            val corner = CornerRadius(rect.height * 0.5f, rect.height * 0.5f)
            drawRoundRect(
                color = resolveHomingBarColor(secondaryColor, isEink),
                topLeft = Offset(rect.left, rect.top),
                size = Size(rect.width, rect.height),
                cornerRadius = corner
            )
        }
    }
}

private fun keyFillColor(key: KeySpec, pressed: Boolean, colors: DuoColorTokens, highlighted: Boolean): Color = when {
    !key.enabled -> if (key.zone == FeedbackZone.ACTION) colors.actionKeyBackground else colors.keyBackground
    highlighted -> if (pressed) colors.accentKeyPressedBackground else colors.chipSelectedBackground
    key.zone == FeedbackZone.ENTER -> if (pressed) colors.accentKeyPressedBackground else colors.accentKeyBackground
    key.zone == FeedbackZone.ACTION || key.zone == FeedbackZone.BACKSPACE || key.zone == FeedbackZone.TOOLBAR ->
        if (pressed) colors.actionKeyPressedBackground else colors.actionKeyBackground
    else -> if (pressed) colors.keyPressedBackground else colors.keyBackground
}

private fun keyTextColor(key: KeySpec, colors: DuoColorTokens, highlighted: Boolean): Color = when {
    !key.enabled -> colors.disabledTextColor()
    highlighted -> colors.chipSelectedText
    key.zone == FeedbackZone.ENTER -> colors.accentKeyText
    else -> colors.keyText
}

private fun keySecondaryTextColor(key: KeySpec, colors: DuoColorTokens, highlighted: Boolean): Color = when {
    !key.enabled -> colors.disabledTextColor()
    highlighted -> colors.chipSelectedText.copy(alpha = 0.85f)
    else -> colors.keySecondaryText
}
