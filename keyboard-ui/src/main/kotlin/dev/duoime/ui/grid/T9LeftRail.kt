// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.ui.R
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset

internal const val T9_IDLE_RAIL_PAGE_COUNT: Int = 2

/**
 * Immutable render state for [T9LeftRail] mounted inside `t9_left_slot` (Col 0, Rows 0–2).
 */
@Immutable
internal data class T9LeftRailState(
    val isComposing: Boolean,
    val syllables: List<String>,
    val selectedSyllableIndex: Int,
    val lockedSyllables: List<String> = emptyList(),
    val fieldKind: FieldKind = FieldKind.TEXT,
    val symbolPage: Int = 0,
    val einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS
)

internal fun normalizeT9IdleSymbolPage(page: Int): Int = if (page == 1) 1 else 0

internal fun resolveT9IdleSymbols(page: Int, fieldKind: FieldKind): List<String> =
    when (normalizeT9IdleSymbolPage(page)) {
        1 -> if (fieldKind == FieldKind.TERMINAL) IDLE_TERMINAL_SYMBOLS else IDLE_SECONDARY_PUNCTUATION
        else -> IDLE_PRIMARY_PUNCTUATION
    }

internal fun formatT9IdlePageToggleLabel(page: Int): String =
    "${normalizeT9IdleSymbolPage(page) + 1}/$T9_IDLE_RAIL_PAGE_COUNT"

internal fun resolveT9RailPageToggleDescRes(page: Int, fieldKind: FieldKind): Int =
    when (normalizeT9IdleSymbolPage(page)) {
        1 -> R.string.duo_t9_rail_page_toggle_to_primary
        else -> if (fieldKind == FieldKind.TERMINAL) {
            R.string.duo_t9_rail_page_toggle_to_cli
        } else {
            R.string.duo_t9_rail_page_toggle_to_more
        }
    }

@Immutable
internal data class T9SyllableRailItem(
    val key: String,
    val syllable: String,
    val label: String,
    val selected: Boolean,
    val isLockedEntry: Boolean,
    val targetIndex: Int
)

/**
 * Pure-JVM two-list projection for [T9LeftRail]:
 * - [T9LeftRailState.lockedSyllables] render first as `"$syl ×"` (`selected = true`, tapping
 *   unlocks from that locked index via `onUnlockSyllablesFrom`).
 * - [T9LeftRailState.syllables] (next unlocked options) render afterwards (`selected = false`
 *   when [T9LeftRailState.lockedSyllables] is non-empty, supporting progressive locking of
 *   reduplicated syllables such as `6262` -> `["ma", "ma"]` -> `"妈妈"`).
 */
internal fun buildT9SyllableRailItems(state: T9LeftRailState): List<T9SyllableRailItem> = buildList {
    state.lockedSyllables.forEachIndexed { idx, syl ->
        add(
            T9SyllableRailItem(
                key = "locked:$idx:$syl",
                syllable = syl,
                label = formatT9SyllableLabel(syl, selected = true),
                selected = true,
                isLockedEntry = true,
                targetIndex = idx
            )
        )
    }
    state.syllables.forEachIndexed { idx, syl ->
        val legacySelected = state.lockedSyllables.isEmpty() && idx == state.selectedSyllableIndex
        add(
            T9SyllableRailItem(
                key = "opt:${state.lockedSyllables.size}:$idx:$syl",
                syllable = syl,
                label = formatT9SyllableLabel(syl, selected = legacySelected),
                selected = legacySelected,
                isLockedEntry = false,
                targetIndex = idx
            )
        )
    }
}

/**
 * Pure-JVM scroll target for scrollable [T9LeftRail] lists (> 3 items):
 * - 0–2 locked syllables snap to index 0 so locked `"$syl ×"` chips and top unlocked options stay
 *   visible together.
 * - 3+ locked syllables with remaining options anchor at the latest locked chip (`lockedCount - 1`)
 *   so the next unlocked options appear immediately below it.
 * - 3+ locked syllables with no remaining options show the trailing 3 locked chips.
 */
internal fun resolveT9RailScrollTargetIndex(lockedCount: Int, optionCount: Int): Int {
    val safeLocked = lockedCount.coerceAtLeast(0)
    val safeOptions = optionCount.coerceAtLeast(0)
    val total = safeLocked + safeOptions
    if (total <= 0) return 0
    val target = when {
        safeLocked <= 2 -> 0
        safeOptions > 0 -> safeLocked - 1
        else -> (safeLocked - 3).coerceAtLeast(0)
    }
    return target.coerceIn(0, total - 1)
}

/**
 * Pure-JVM sizing for vertical T9 syllable buttons inside `t9_left_slot`:
 * - 1–3 syllables match the adjacent 3 rows of T9 digit keys 1:1 vertically.
 * - 4+ syllables show ~3.45 items (`>= minScrollItemHeightDp`) so each target stays thumb-sized
 *   while peeking the 4th chip cleanly as a vertical scroll affordance.
 */
internal fun resolveT9SyllableItemHeightDp(
    railHeightDp: Float,
    itemCount: Int,
    minScrollItemHeightDp: Float,
    gapDp: Float
): Float {
    val safeRail = if (railHeightDp.isFinite()) railHeightDp.coerceAtLeast(1f) else 1f
    val safeGap = if (gapDp.isFinite()) gapDp.coerceAtLeast(0f) else 0f
    val safeMin = if (minScrollItemHeightDp.isFinite()) minScrollItemHeightDp.coerceAtLeast(1f) else 1f
    return if (itemCount <= 3) {
        ((safeRail - safeGap * 2f) / 3f).coerceAtLeast(1f)
    } else {
        ((safeRail - safeGap * 3f) / 3.45f).coerceAtLeast(safeMin)
    }
}

internal fun formatT9SyllableLabel(syllable: String, selected: Boolean): String =
    if (selected) "$syllable ×" else syllable

internal fun resolveT9SyllableClick(
    index: Int,
    syllable: String,
    selected: Boolean,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onSelectSyllable: (Int) -> Unit
) {
    if (selected) {
        onKeyPressDown(clearSyllableFeedbackKey())
        onSelectSyllable(-1)
    } else {
        onKeyPressDown(syllableFeedbackKey(index, syllable))
        onSelectSyllable(index)
    }
}

internal fun dispatchT9RailItemClick(
    item: T9SyllableRailItem,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onSelectSyllable: (Int) -> Unit,
    onUnlockSyllablesFrom: (Int) -> Unit
) {
    if (item.isLockedEntry) {
        onKeyPressDown(unlockSyllablesFeedbackKey(item.targetIndex))
        onUnlockSyllablesFrom(item.targetIndex)
    } else {
        resolveT9SyllableClick(
            index = item.targetIndex,
            syllable = item.syllable,
            selected = item.selected,
            onKeyPressDown = onKeyPressDown,
            onSelectSyllable = onSelectSyllable
        )
    }
}

@Immutable
private data class T9RailDispatch(
    val onSelectSyllable: (Int) -> Unit,
    val onUnlockSyllablesFrom: (Int) -> Unit,
    val onKeyPressDown: (FeedbackKey) -> Unit
)

/**
 * Pure Compose Foundation vertical rail positioned inside T9's `t9_left_slot`:
 * - Idle: 2-page discrete symbol rail (3 punctuation/CLI chips + 1 compact `1/2` / `2/2` toggle
 *   pill per page) with zero vertical scroll and E-Ink minimum-visible stamp feedback.
 * - Composing: full-height thumb-friendly vertical syllable keys matching adjacent T9 row geometry,
 *   rendering locked syllables (`"$syl ×"`) before next candidate options.
 */
@Suppress("LongParameterList")
@Composable
internal fun T9LeftRail(
    state: T9LeftRailState,
    onKeyAction: (KeyAction) -> Unit,
    onSelectSyllable: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onUnlockSyllablesFrom: (Int) -> Unit = { onSelectSyllable(-1) }
) {
    val colors = LocalDuoColors.current

    if (!state.isComposing) {
        IdleT9SymbolRail(
            state = state,
            colors = colors,
            onKeyAction = onKeyAction,
            onKeyPressDown = onKeyPressDown,
            modifier = modifier
        )
    } else {
        val dispatch = remember(onSelectSyllable, onUnlockSyllablesFrom, onKeyPressDown) {
            T9RailDispatch(
                onSelectSyllable = onSelectSyllable,
                onUnlockSyllablesFrom = onUnlockSyllablesFrom,
                onKeyPressDown = onKeyPressDown
            )
        }
        ComposingSyllableRail(
            state = state,
            colors = colors,
            dispatch = dispatch,
            modifier = modifier
        )
    }
}

@Composable
private fun IdleT9SymbolRail(
    state: T9LeftRailState,
    colors: DuoColorTokens,
    onKeyAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val themePreset = LocalDuoThemePreset.current
    val effectiveStampMs = resolveEffectiveEinkKeycapStampMs(themePreset, state.einkKeycapStampMs)
    val currentStampMs = rememberUpdatedState(effectiveStampMs)
    val coroutineScope = rememberCoroutineScope()
    val stampDrawTick = remember { mutableIntStateOf(0) }
    val stampTracker = remember(coroutineScope) {
        KeycapStampTracker(
            scope = coroutineScope,
            onVisualChanged = { stampDrawTick.intValue++ }
        )
    }

    LaunchedEffect(effectiveStampMs, stampTracker) {
        if (effectiveStampMs <= 0L && stampTracker.clearAll()) {
            stampDrawTick.intValue++
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, stampTracker) {
        val observer = bindKeycapStampLifecycle(lifecycleOwner.lifecycle) {
            if (stampTracker.clearAll()) {
                stampDrawTick.intValue++
            }
        }
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(stampTracker) {
        onDispose { stampTracker.clearAll() }
    }

    @Suppress("UNUSED_VARIABLE")
    val drawVersion = stampDrawTick.intValue
    val page = normalizeT9IdleSymbolPage(state.symbolPage)
    val symbols = resolveT9IdleSymbols(page = page, fieldKind = state.fieldKind)
    val toggleLabel = formatT9IdlePageToggleLabel(page)
    val toggleDesc = stringResource(
        resolveT9RailPageToggleDescRes(page = page, fieldKind = state.fieldKind),
        page + 1,
        T9_IDLE_RAIL_PAGE_COUNT
    )
    val chipGap = (dimensions.keyVerticalGap * 0.75f).coerceAtLeast(2.dp)

    Column(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {},
        verticalArrangement = Arrangement.spacedBy(chipGap)
    ) {
        symbols.forEachIndexed { index, symbol ->
            IdleT9RailButton(
                keyId = "t9_idle_p${page}_$index",
                label = symbol,
                contentDesc = symbol,
                backgroundColor = colors.keyBackground,
                pressedBackgroundColor = colors.keyPressedBackground,
                textColor = colors.keyText,
                fontSizeSp = dimensions.candidateFontSp,
                fontWeight = FontWeight.Medium,
                stampTracker = stampTracker,
                minVisibleMsProvider = { currentStampMs.value },
                onStampVisualChanged = { stampDrawTick.intValue++ },
                modifier = Modifier.weight(1f),
                onClick = {
                    val action = KeyAction.Text(symbol)
                    onKeyPressDown(FeedbackKey(action, symbol, FeedbackZone.SYMBOL))
                    onKeyAction(action)
                }
            )
        }

        IdleT9RailButton(
            keyId = T9_IDLE_PAGE_TOGGLE_KEY_ID,
            label = toggleLabel,
            contentDesc = toggleDesc,
            backgroundColor = colors.actionKeyBackground,
            pressedBackgroundColor = colors.actionKeyPressedBackground,
            textColor = colors.keySecondaryText,
            fontSizeSp = dimensions.toolbarFontSp,
            fontWeight = FontWeight.SemiBold,
            stampTracker = stampTracker,
            minVisibleMsProvider = { currentStampMs.value },
            onStampVisualChanged = { stampDrawTick.intValue++ },
            modifier = Modifier.weight(0.72f),
            onClick = {
                val action = KeyAction.ToggleT9SymbolRailPage
                onKeyPressDown(FeedbackKey(action, toggleLabel, FeedbackZone.ACTION))
                onKeyAction(action)
            }
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun IdleT9RailButton(
    keyId: String,
    label: String,
    contentDesc: String,
    backgroundColor: androidx.compose.ui.graphics.Color,
    pressedBackgroundColor: androidx.compose.ui.graphics.Color,
    textColor: androidx.compose.ui.graphics.Color,
    fontSizeSp: Float,
    fontWeight: FontWeight,
    stampTracker: KeycapStampTracker,
    minVisibleMsProvider: () -> Long,
    onStampVisualChanged: () -> Unit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val stamped = stampTracker.isStamped(keyId)
    val interactionSource = remember { MutableInteractionSource() }

    LaunchedEffect(interactionSource, keyId, stampTracker) {
        collectInteractionSourceStamps(
            interactionSource = interactionSource,
            keyId = keyId,
            tracker = stampTracker,
            minVisibleMsProvider = minVisibleMsProvider,
            onVisualChanged = onStampVisualChanged
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(corner)
            .background(if (stamped) pressedBackgroundColor else backgroundColor)
            .border(
                width = if (stamped) 2.dp else 1.dp,
                color = colors.keyBorder,
                shape = corner
            )
            .clickable(
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Button,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) {
                if (keyId == T9_IDLE_PAGE_TOGGLE_KEY_ID) {
                    applyT9RailPageToggleSemantics(contentDesc)
                } else {
                    applyT9IdleSymbolChipSemantics(contentDesc)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = textColor,
                fontSize = fontSizeSp.sp,
                fontWeight = fontWeight
            )
        )
    }
}

@Composable
private fun ComposingSyllableRail(
    state: T9LeftRailState,
    colors: DuoColorTokens,
    dispatch: T9RailDispatch,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val gapDp = dimensions.keyVerticalGap
    val items = remember(state.lockedSyllables, state.syllables, state.selectedSyllableIndex) {
        buildT9SyllableRailItems(state)
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {}
    ) {
        val itemHeight = resolveT9SyllableItemHeightDp(
            railHeightDp = maxHeight.value,
            itemCount = items.size,
            minScrollItemHeightDp = dimensions.candidateBarHeight.value,
            gapDp = gapDp.value
        ).dp

        if (items.size <= 3) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(gapDp)
            ) {
                items.forEach { item ->
                    VerticalSyllableChip(
                        item = item,
                        height = itemHeight,
                        colors = colors,
                        onClick = {
                            dispatchT9RailItemClick(
                                item = item,
                                onKeyPressDown = dispatch.onKeyPressDown,
                                onSelectSyllable = dispatch.onSelectSyllable,
                                onUnlockSyllablesFrom = dispatch.onUnlockSyllablesFrom
                            )
                        }
                    )
                }
            }
        } else {
            val listState = rememberLazyListState()
            LaunchedEffect(state.lockedSyllables, state.syllables) {
                listState.scrollToItem(
                    resolveT9RailScrollTargetIndex(
                        lockedCount = state.lockedSyllables.size,
                        optionCount = state.syllables.size
                    )
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(gapDp)
            ) {
                items(
                    items = items,
                    key = { it.key }
                ) { item ->
                    VerticalSyllableChip(
                        item = item,
                        height = itemHeight,
                        colors = colors,
                        onClick = {
                            dispatchT9RailItemClick(
                                item = item,
                                onKeyPressDown = dispatch.onKeyPressDown,
                                onSelectSyllable = dispatch.onSelectSyllable,
                                onUnlockSyllablesFrom = dispatch.onUnlockSyllablesFrom
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun VerticalSyllableChip(item: T9SyllableRailItem, height: Dp, colors: DuoColorTokens, onClick: () -> Unit) {
    val dimensions = LocalDuoDimensions.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val bg = if (item.selected) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (item.selected) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(corner)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                role = Role.Button,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) {
                applyT9SyllableChipSemantics(syllable = item.syllable, selected = item.selected)
            }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = item.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = dimensions.candidateFontSp.sp,
                fontWeight = if (item.selected) FontWeight.Bold else FontWeight.SemiBold
            )
        )
    }
}

private const val T9_IDLE_PAGE_TOGGLE_KEY_ID: String = "t9_idle_page_toggle"
private val IDLE_PRIMARY_PUNCTUATION: List<String> = listOf("，", "。", "？")
private val IDLE_SECONDARY_PUNCTUATION: List<String> = listOf("：", "；", "…")
private val IDLE_TERMINAL_SYMBOLS: List<String> = listOf("/", "-", "_")

internal fun clearSyllableFeedbackKey(): FeedbackKey =
    FeedbackKey(KeyAction.SelectSyllable(-1), "×", FeedbackZone.CANDIDATE)

internal fun unlockSyllablesFeedbackKey(fromIndex: Int): FeedbackKey =
    FeedbackKey(KeyAction.UnlockSyllablesFrom(fromIndex), "×", FeedbackZone.CANDIDATE)

internal fun syllableFeedbackKey(index: Int, syllable: String): FeedbackKey =
    FeedbackKey(KeyAction.SelectSyllable(index), syllable, FeedbackZone.CANDIDATE)

internal fun SemanticsPropertyReceiver.applyT9SyllableChipSemantics(syllable: String, selected: Boolean) {
    contentDescription = syllable
    this.selected = selected
}

internal fun SemanticsPropertyReceiver.applyT9IdleSymbolChipSemantics(symbol: String) {
    contentDescription = symbol
}

internal fun SemanticsPropertyReceiver.applyT9RailPageToggleSemantics(description: String) {
    contentDescription = description
}
