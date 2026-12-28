// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.CandidateGridGeometry
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.ui.bar.CandidateChipVisualStyle
import dev.duoime.ui.bar.resolveCandidateChipStyle
import dev.duoime.ui.bar.resolveScrollTargetIndex
import dev.duoime.ui.grid.T9LeftRail
import dev.duoime.ui.grid.T9LeftRailState
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import kotlinx.coroutines.flow.distinctUntilChanged

private const val CANDIDATE_GRID_LOAD_MORE_THRESHOLD: Int = 6
private const val CANDIDATE_TILE_HEIGHT_DP: Int = 44
private const val CANDIDATE_BOTTOM_BAR_HEIGHT_DP: Int = 44

/**
 * Pure-JVM column count resolver for [DuoCandidatePanel]:
 * - T9 mounts [T9LeftRail] (`weight(1f)`) beside a 4-column candidate grid (`weight(4f)`).
 * - 26-key uses the full keypad width across 5 columns for comfortable thumb targets.
 */
internal fun resolveCandidateGridColumns(hasT9Rail: Boolean): Int = CandidateGridGeometry.resolveColumns(hasT9Rail)

/**
 * Pure-JVM dynamic grid span resolver for candidate cells measured by Unicode code points so
 * short single/two-character words pack tightly while longer phrases expand smoothly without clipping.
 */
internal fun resolveCandidateGridSpan(text: String, columns: Int): Int =
    CandidateGridGeometry.resolveItemSpan(text, columns)

/**
 * Pure-JVM target scroll index resolver for [DuoCandidatePanel] when hardware shoulder/page keys
 * (`L1`/`R1`/`PageUp`/`PageDown`) step `snapshot.pageIndex` or `snapshot.highlightedIndex`.
 */
internal fun resolveExpandedGridScrollTargetIndex(
    windowItems: List<WindowCandidateItem>,
    fallbackCandidatesCount: Int,
    pageIndex: Int,
    highlightedIndex: Int
): Int {
    if (windowItems.isNotEmpty()) {
        return resolveScrollTargetIndex(windowItems, pageIndex)
    }
    if (fallbackCandidatesCount <= 0) return -1
    return highlightedIndex.coerceIn(0, fallbackCandidatesCount - 1)
}

/**
 * Immutable render state for [DuoCandidatePanel].
 */
@Immutable
internal data class DuoCandidatePanelState(
    val snapshot: EngineSnapshot,
    val windowCandidates: List<WindowCandidateItem>,
    val hasMoreWindowCandidates: Boolean,
    val t9RailState: T9LeftRailState? = null
)

/**
 * Immutable callbacks bundle for [DuoCandidatePanel].
 */
@Immutable
internal data class DuoCandidatePanelCallbacks(
    val onSelectCandidate: (Int) -> Unit,
    val onSelectWindowCandidate: (Int) -> Unit,
    val onLoadMoreCandidates: () -> Unit,
    val onAction: (KeyAction) -> Unit,
    val onSelectSyllable: (Int) -> Unit = {},
    val onUnlockSyllablesFrom: (Int) -> Unit = { onSelectSyllable(-1) },
    val onKeyPressDown: (FeedbackKey) -> Unit = {},
    val onKeyRepeat: (FeedbackKey) -> Unit = {}
)

/**
 * Pure-JVM action metadata for [DuoCandidatePanel] verified by zero-duplication invariant tests.
 */
internal object DuoCandidatePanelMeta {
    val BACKSPACE_KEY_SPEC: KeySpec = KeySpec(
        id = "cand_backspace",
        label = "⌫",
        action = KeyAction.Backspace,
        weight = 1f,
        repeatable = true,
        zone = FeedbackZone.BACKSPACE,
        allowLongPress = false
    )

    fun bottomBarActions(): List<KeyAction> = listOf(
        KeyAction.CollapseCandidates,
        KeyAction.ClearPreedit,
        BACKSPACE_KEY_SPEC.action
    )
}

/**
 * Pure Compose Foundation (zero Material 3) expandable multi-row scrollable candidate panel mounted
 * in-place inside the keypad body:
 * - Preserves [T9LeftRail] (`weight(1f)`) beside the dynamic-span [LazyVerticalGrid] (`weight(4f)`)
 *   when composing in T9 so syllable filtering stays reachable while browsing candidates.
 * - Auto-prefetches trailing pages via `onLoadMoreCandidates` as the user scrolls toward the end.
 * - Fixed `44.dp` bottom bar: `[返回]` ([KeyAction.CollapseCandidates]), `[重输]`
 *   ([KeyAction.ClearPreedit]), and repeatable `[⌫]` ([KeyAction.Backspace]).
 */
@Composable
internal fun DuoCandidatePanel(
    state: DuoCandidatePanelState,
    callbacks: DuoCandidatePanelCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val railState = state.t9RailState
    val columns = resolveCandidateGridColumns(hasT9Rail = railState != null)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.keyboardBackground)
            .padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            ),
        verticalArrangement = Arrangement.spacedBy(dimensions.keyVerticalGap)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap)
        ) {
            if (railState != null) {
                T9LeftRail(
                    state = railState,
                    onKeyAction = callbacks.onAction,
                    onSelectSyllable = callbacks.onSelectSyllable,
                    onKeyPressDown = callbacks.onKeyPressDown,
                    onUnlockSyllablesFrom = callbacks.onUnlockSyllablesFrom,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }
            ExpandedCandidateGrid(
                state = state,
                callbacks = callbacks,
                columns = columns,
                colors = colors,
                modifier = Modifier
                    .weight(if (railState != null) 4f else 1f)
                    .fillMaxHeight()
            )
        }

        CandidatePanelBottomBar(
            callbacks = callbacks,
            colors = colors
        )
    }
}

@Composable
private fun ExpandedCandidateGrid(
    state: DuoCandidatePanelState,
    callbacks: DuoCandidatePanelCallbacks,
    columns: Int,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val gridState = rememberLazyGridState()
    val snap = state.snapshot
    val windowItems = state.windowCandidates

    LaunchedEffect(
        snap.preedit,
        snap.selectedSyllableIndex,
        snap.lockedSyllables,
        snap.variant,
        snap.mode
    ) {
        if (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0) {
            gridState.scrollToItem(0)
        }
    }

    val highlightedWindowIdx = windowItems.indexOfFirst { it.highlighted }

    LaunchedEffect(snap.pageIndex, snap.highlightedIndex, highlightedWindowIdx) {
        val target = resolveExpandedGridScrollTargetIndex(
            windowItems = windowItems,
            fallbackCandidatesCount = snap.candidates.size,
            pageIndex = snap.pageIndex,
            highlightedIndex = snap.highlightedIndex
        )
        val itemCount = if (windowItems.isNotEmpty()) windowItems.size else snap.candidates.size
        if (target in 0 until itemCount) {
            scrollGridItemIntoViewIfNeeded(gridState, target)
        }
    }

    LaunchedEffect(gridState, windowItems.size, state.hasMoreWindowCandidates) {
        if (!state.hasMoreWindowCandidates || windowItems.isEmpty()) return@LaunchedEffect
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (lastVisible >= 0 && lastVisible >= windowItems.lastIndex - CANDIDATE_GRID_LOAD_MORE_THRESHOLD) {
                    callbacks.onLoadMoreCandidates()
                }
            }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalArrangement = Arrangement.spacedBy(dimensions.keyVerticalGap)
    ) {
        if (windowItems.isNotEmpty()) {
            itemsIndexed(
                items = windowItems,
                key = { _, item -> "eg:${item.globalIndex}:${item.pageIndex}:${item.indexOnPage}" },
                span = { _, item -> GridItemSpan(resolveCandidateGridSpan(item.text, columns)) }
            ) { _, item ->
                ExpandedCandidateTile(
                    text = item.text,
                    highlighted = item.highlighted,
                    colors = colors,
                    onClick = {
                        callbacks.onKeyPressDown(
                            FeedbackKey(KeyAction.Text(item.text), item.text, FeedbackZone.CANDIDATE)
                        )
                        callbacks.onSelectWindowCandidate(item.globalIndex)
                    }
                )
            }
        } else {
            itemsIndexed(
                items = snap.candidates,
                key = { _, item -> "eg:${snap.pageIndex}:${item.indexOnPage}" },
                span = { _, item -> GridItemSpan(resolveCandidateGridSpan(item.text, columns)) }
            ) { idx, item ->
                ExpandedCandidateTile(
                    text = item.text,
                    highlighted = idx == snap.highlightedIndex,
                    colors = colors,
                    onClick = {
                        callbacks.onKeyPressDown(
                            FeedbackKey(KeyAction.Text(item.text), item.text, FeedbackZone.CANDIDATE)
                        )
                        callbacks.onSelectCandidate(item.indexOnPage)
                    }
                )
            }
        }
    }
}

private suspend fun scrollGridItemIntoViewIfNeeded(gridState: LazyGridState, targetIndex: Int) {
    val layoutInfo = gridState.layoutInfo
    val visible = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }
    val fullyVisible = visible != null &&
        visible.offset.y >= layoutInfo.viewportStartOffset &&
        visible.offset.y + visible.size.height <= layoutInfo.viewportEndOffset
    if (!fullyVisible &&
        (gridState.firstVisibleItemIndex != targetIndex || gridState.firstVisibleItemScrollOffset > 0)
    ) {
        gridState.scrollToItem(targetIndex)
    }
}

internal fun resolveExpandedCandidateTileStyle(
    colors: DuoColorTokens,
    highlighted: Boolean,
    isEink: Boolean
): CandidateChipVisualStyle {
    if (highlighted) {
        return resolveCandidateChipStyle(colors, highlighted = true, isPassiveLead = false, isEink = isEink)
    }
    val isDarkSurface = colors.keyText.luminance() > 0.5f
    val cellAlpha = when {
        isEink -> 0.05f
        isDarkSurface -> 0.06f
        else -> 0.045f
    }
    val regular = resolveCandidateChipStyle(colors, highlighted = false, isPassiveLead = false, isEink = isEink)
    return CandidateChipVisualStyle(
        background = colors.keyText.copy(alpha = cellAlpha),
        textColor = regular.textColor,
        fontWeight = regular.fontWeight
    )
}

@Composable
private fun ExpandedCandidateTile(text: String, highlighted: Boolean, colors: DuoColorTokens, onClick: () -> Unit) {
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val indication = if (isEink) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val style = resolveExpandedCandidateTileStyle(colors = colors, highlighted = highlighted, isEink = isEink)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(CANDIDATE_TILE_HEIGHT_DP.dp)
            .clip(corner)
            .background(style.background)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = style.textColor,
                fontSize = dimensions.candidateFontSp.sp,
                fontWeight = style.fontWeight
            )
        )
    }
}

@Composable
private fun CandidatePanelBottomBar(callbacks: DuoCandidatePanelCallbacks, colors: DuoColorTokens) {
    val dimensions = LocalDuoDimensions.current
    val backLabel = duoString(DuoStringKey.DUO_CANDIDATE_COLLAPSE_LABEL)
    val clearLabel = duoString(DuoStringKey.DUO_KEY_T9_CLEAR)
    val backspaceDesc = duoString(DuoStringKey.DUO_CANDIDATE_BACKSPACE)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(CANDIDATE_BOTTOM_BAR_HEIGHT_DP.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CandidateBarActionButton(
            label = backLabel,
            colors = colors,
            modifier = Modifier.weight(1f),
            onClick = {
                callbacks.onKeyPressDown(FeedbackKey(KeyAction.CollapseCandidates, backLabel, FeedbackZone.ACTION))
                callbacks.onAction(KeyAction.CollapseCandidates)
            }
        )
        CandidateBarActionButton(
            label = clearLabel,
            colors = colors,
            modifier = Modifier.weight(1f),
            onClick = {
                callbacks.onKeyPressDown(FeedbackKey(KeyAction.ClearPreedit, clearLabel, FeedbackZone.ACTION))
                callbacks.onAction(KeyAction.ClearPreedit)
            }
        )
        RepeatablePanelActionButton(
            keySpec = DuoCandidatePanelMeta.BACKSPACE_KEY_SPEC,
            onAction = callbacks.onAction,
            onKeyPressDown = callbacks.onKeyPressDown,
            onKeyRepeat = callbacks.onKeyRepeat,
            contentDesc = backspaceDesc,
            modifier = Modifier.weight(DuoCandidatePanelMeta.BACKSPACE_KEY_SPEC.weight)
        )
    }
}

@Composable
private fun CandidateBarActionButton(
    label: String,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(corner)
            .background(colors.actionKeyBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = colors.keyText,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}
