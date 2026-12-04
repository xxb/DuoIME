// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.R
import dev.duoime.ui.icon.ChevronDownIcon
import dev.duoime.ui.icon.ChevronUpIcon
import dev.duoime.ui.icon.SwapScreenIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.toFeedbackKeyBounds
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Shared layout metrics for [CandidateBar], enabling deterministic pure-JVM horizontal capacity
 * checks without magic-number duplication.
 */
internal object CandidateBarLayout {
    const val OUTER_HORIZONTAL_PADDING_DP: Float = 4f
    const val OUTER_VERTICAL_PADDING_DP: Float = 2f
    const val ROW_SPACING_DP: Float = 4f
    const val PREEDIT_OVERLINE_FONT_SP: Float = 9.5f
    const val PREEDIT_OVERLINE_LINE_HEIGHT_SP: Float = 11f
    const val PREEDIT_OVERLINE_BOTTOM_GAP_DP: Float = 1f
    const val LAZY_CONTENT_HORIZONTAL_PADDING_DP: Float = 2f
    const val CANDIDATE_MIN_WIDTH_DP: Float = 48f
    const val CANDIDATE_SPACING_DP: Float = 6f
    const val SMALL_BUTTON_MIN_WIDTH_DP: Float = 38f
    const val SWAP_BUTTON_MIN_WIDTH_DP: Float = SMALL_BUTTON_MIN_WIDTH_DP
    const val EXPAND_BUTTON_MIN_WIDTH_DP: Float = 38f
    const val AUTO_LOAD_THRESHOLD_ITEMS: Int = 3

    fun maxVisibleMinWidthCandidates(
        barWidthDp: Float,
        hasPagingButtons: Boolean = true,
        hasExpandButton: Boolean = true,
        trailingExtraButtons: Int = 0
    ): Int {
        val pagingButtons = if (hasPagingButtons) 2 else 0
        val expandButtons = if (hasExpandButton) 1 else 0
        val extraButtons = trailingExtraButtons.coerceAtLeast(0)
        val itemCount = 1 + pagingButtons + expandButtons + extraButtons
        val fixedWidth = OUTER_HORIZONTAL_PADDING_DP * 2f +
            pagingButtons * SMALL_BUTTON_MIN_WIDTH_DP +
            expandButtons * EXPAND_BUTTON_MIN_WIDTH_DP +
            extraButtons * SMALL_BUTTON_MIN_WIDTH_DP +
            (itemCount - 1) * ROW_SPACING_DP +
            LAZY_CONTENT_HORIZONTAL_PADDING_DP * 2f
        val available = barWidthDp - fixedWidth
        if (available < CANDIDATE_MIN_WIDTH_DP) return 0
        return ((available + CANDIDATE_SPACING_DP) / (CANDIDATE_MIN_WIDTH_DP + CANDIDATE_SPACING_DP)).toInt()
    }
}

/**
 * Pure-JVM target scroll index resolver for [CandidateBar] `SCROLL` mode when hardware keys
 * (`L1`/`R1`/`PageUp`/`PageDown`) step `snapshot.pageIndex`.
 */
internal fun resolveScrollTargetIndex(items: List<WindowCandidateItem>, pageIndex: Int): Int {
    if (items.isEmpty()) return -1
    val highlightedIdx = items.indexOfFirst { it.highlighted }
    if (highlightedIdx >= 0) return highlightedIdx
    val pageStartIdx = items.indexOfFirst { it.pageIndex == pageIndex }
    return if (pageStartIdx >= 0) pageStartIdx else 0
}

/**
 * Immutable render state for the distraction-free [CandidateBar].
 */
@Immutable
internal data class CandidateBarState(
    val snapshot: EngineSnapshot,
    val windowCandidates: List<WindowCandidateItem> = emptyList(),
    val hasMoreWindowCandidates: Boolean = false,
    val pagingMode: CandidatePaging = CandidatePaging.SCROLL,
    val candidatesExpanded: Boolean = false,
    val asciiLatchActive: Boolean = false,
    val canSwapScreen: Boolean = false,
    val isOverlayMode: Boolean = false
)

/**
 * Pure-JVM action metadata for [CandidateBar] verified by zero-duplication invariant tests.
 * Keeps the candidate strip distraction-free (no language/mode switches) while exposing a compact
 * mid-word [KeyAction.SwapScreen] action whenever dual-screen swap is available.
 */
internal object CandidateBarMeta {
    fun visibleActions(state: CandidateBarState): List<KeyAction> = buildList {
        if (state.canSwapScreen) {
            add(KeyAction.SwapScreen)
        }
    }
}

/**
 * Resolves the compact read-only overline Pinyin text rendered above collapsed candidates in
 * [CandidateBar], or `null` when no preedit text is active.
 */
internal fun resolvePreeditOverlineText(snapshot: EngineSnapshot): String? = snapshot.preedit.takeIf { it.isNotEmpty() }

/**
 * Immutable callbacks for [CandidateBar].
 */
@Immutable
internal data class CandidateBarCallbacks(
    val onSelectCandidate: (Int) -> Unit,
    val onSelectWindowCandidate: (Int) -> Unit,
    val onLoadMoreCandidates: () -> Unit,
    val onPage: (Boolean) -> Unit,
    val onAction: (KeyAction) -> Unit = {},
    val onKeyPressDown: (FeedbackKey) -> Unit = {}
)

/**
 * Distraction-free candidate strip (pure Compose Foundation, zero Material 3):
 * - Swaps cleanly in-place with [DuoToolbar] at identical `candidateBarHeight` so `KeyGrid` never
 *   shifts vertically mid-word.
 * - Collapsed: left `Column` with compact read-only overline Pinyin (zero horizontal space stolen)
 *   directly above the full-width candidate row (`SCROLL` or `PAGED`) + full-height trailing
 *   controls (`‹`/`›` paging in `PAGED` mode, optional mid-word Swap Screen button, and expand chevron).
 * - Expanded: read-only preedit header + optional mid-word Swap Screen button + trailing collapse
 *   chevron (with `[重输]` in [dev.duoime.ui.panel.DuoCandidatePanel]'s bottom bar).
 */
@Composable
internal fun CandidateBar(state: CandidateBarState, callbacks: CandidateBarCallbacks, modifier: Modifier = Modifier) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val snapshot = state.snapshot
    val hasCandidates = state.windowCandidates.isNotEmpty() || snapshot.candidates.isNotEmpty()
    val overlinePreedit = resolvePreeditOverlineText(snapshot)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(dimensions.candidateBarHeight)
            .background(colors.barBackground)
            .padding(
                horizontal = CandidateBarLayout.OUTER_HORIZONTAL_PADDING_DP.dp,
                vertical = CandidateBarLayout.OUTER_VERTICAL_PADDING_DP.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CandidateBarLayout.ROW_SPACING_DP.dp)
    ) {
        if (state.candidatesExpanded) {
            if (overlinePreedit != null) {
                ExpandedCandidatePreeditHeader(
                    preedit = overlinePreedit,
                    colors = colors,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
            if (state.canSwapScreen) {
                CandidateSwapScreenButton(
                    isOverlayMode = state.isOverlayMode,
                    colors = colors,
                    callbacks = callbacks
                )
            }
            CandidateExpandButton(
                expanded = true,
                colors = colors,
                callbacks = callbacks
            )
            return@Row
        }

        CandidateBarMainColumn(
            state = state,
            overlinePreedit = overlinePreedit,
            colors = colors,
            callbacks = callbacks,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        )

        if (state.pagingMode != CandidatePaging.SCROLL && (snapshot.hasPrevPage || snapshot.hasNextPage)) {
            SmallBarButton(
                label = "‹",
                enabled = snapshot.hasPrevPage,
                fontSizeSp = dimensions.barButtonFontSp,
                colors = colors,
                onClick = { callbacks.onPage(false) }
            )
            SmallBarButton(
                label = "›",
                enabled = snapshot.hasNextPage,
                fontSizeSp = dimensions.barButtonFontSp,
                colors = colors,
                onClick = { callbacks.onPage(true) }
            )
        }

        if (state.canSwapScreen) {
            CandidateSwapScreenButton(
                isOverlayMode = state.isOverlayMode,
                colors = colors,
                callbacks = callbacks
            )
        }

        if (hasCandidates) {
            CandidateExpandButton(
                expanded = false,
                colors = colors,
                callbacks = callbacks
            )
        }
    }
}

@Composable
private fun CandidateBarMainColumn(
    state: CandidateBarState,
    overlinePreedit: String?,
    colors: DuoColorTokens,
    callbacks: CandidateBarCallbacks,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(CandidateBarLayout.PREEDIT_OVERLINE_BOTTOM_GAP_DP.dp)
    ) {
        if (overlinePreedit != null) {
            CandidatePreeditOverline(
                preedit = overlinePreedit,
                colors = colors,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CandidateBarLayout.ROW_SPACING_DP.dp)
        ) {
            if (state.asciiLatchActive) {
                AsciiLatchChip(
                    colors = colors,
                    callbacks = callbacks,
                    modifier = Modifier.fillMaxHeight()
                )
            }
            if (state.pagingMode == CandidatePaging.SCROLL) {
                ScrollableCandidateRow(
                    state = state,
                    callbacks = callbacks,
                    colors = colors,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            } else {
                PagedCandidateRow(
                    snapshot = state.snapshot,
                    onSelectCandidate = callbacks.onSelectCandidate,
                    colors = colors,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }
        }
    }
}

@Composable
private fun AsciiLatchChip(colors: DuoColorTokens, callbacks: CandidateBarCallbacks, modifier: Modifier = Modifier) {
    val dimensions = LocalDuoDimensions.current
    val clearDesc = stringResource(R.string.duo_ascii_latch_clear)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.chipSelectedBackground)
            .semantics {
                role = Role.Button
                contentDescription = clearDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = {
                    callbacks.onKeyPressDown(FeedbackKey(KeyAction.ClearPreedit, "ASCII", FeedbackZone.TOOLBAR))
                    callbacks.onAction(KeyAction.ClearPreedit)
                }
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        BasicText(
            text = "ASCII",
            maxLines = 1,
            style = TextStyle(
                color = colors.chipSelectedText,
                fontSize = dimensions.preeditFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        BasicText(
            text = "×",
            maxLines = 1,
            style = TextStyle(
                color = colors.chipSelectedText.copy(alpha = 0.8f),
                fontSize = dimensions.preeditFontSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Composable
private fun CandidatePreeditOverline(preedit: String, colors: DuoColorTokens, modifier: Modifier = Modifier) {
    BasicText(
        text = preedit,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.preeditText,
            fontSize = CandidateBarLayout.PREEDIT_OVERLINE_FONT_SP.sp,
            lineHeight = CandidateBarLayout.PREEDIT_OVERLINE_LINE_HEIGHT_SP.sp,
            fontWeight = FontWeight.Medium,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.Both
            )
        ),
        modifier = modifier.padding(horizontal = 4.dp)
    )
}

@Composable
private fun ExpandedCandidatePreeditHeader(preedit: String, colors: DuoColorTokens, modifier: Modifier = Modifier) {
    val dimensions = LocalDuoDimensions.current
    Box(
        modifier = modifier.padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        BasicText(
            text = preedit,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.preeditText,
                fontSize = dimensions.preeditFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Composable
private fun CandidateSwapScreenButton(
    isOverlayMode: Boolean,
    colors: DuoColorTokens,
    callbacks: CandidateBarCallbacks
) {
    val description = stringResource(
        if (isOverlayMode) R.string.duo_toolbar_swap_screen_overlay else R.string.duo_toolbar_swap_screen
    )
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = CandidateBarLayout.SWAP_BUTTON_MIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(RoundedCornerShape(8.dp))
            .background(colors.chipBackground)
            .semantics {
                role = Role.Button
                contentDescription = description
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = {
                    callbacks.onKeyPressDown(
                        FeedbackKey(KeyAction.SwapScreen, description, FeedbackZone.TOOLBAR, boundsHolder.bounds)
                    )
                    callbacks.onAction(KeyAction.SwapScreen)
                }
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        SwapScreenIcon(tint = colors.chipText, showActiveDot = false)
    }
}

@Composable
private fun CandidateExpandButton(expanded: Boolean, colors: DuoColorTokens, callbacks: CandidateBarCallbacks) {
    val description = stringResource(
        if (expanded) R.string.duo_candidate_collapse else R.string.duo_candidate_expand
    )
    val action = if (expanded) KeyAction.CollapseCandidates else KeyAction.ToggleCandidateExpand
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val bg = if (expanded) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (expanded) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = CandidateBarLayout.EXPAND_BUTTON_MIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .semantics {
                role = Role.Button
                contentDescription = description
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = {
                    callbacks.onKeyPressDown(FeedbackKey(action, description, FeedbackZone.TOOLBAR))
                    callbacks.onAction(action)
                }
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        if (expanded) {
            ChevronUpIcon(tint = fg)
        } else {
            ChevronDownIcon(tint = fg)
        }
    }
}

@Composable
private fun ScrollableCandidateRow(
    state: CandidateBarState,
    callbacks: CandidateBarCallbacks,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val listState = rememberLazyListState()
    val items = state.windowCandidates

    LaunchedEffect(
        state.snapshot.preedit,
        state.snapshot.selectedSyllableIndex,
        state.snapshot.lockedSyllables,
        state.snapshot.variant,
        state.snapshot.mode
    ) {
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            listState.scrollToItem(0)
        }
    }

    val highlightedWindowIdx = items.indexOfFirst { it.highlighted }

    LaunchedEffect(state.snapshot.pageIndex, state.snapshot.highlightedIndex, highlightedWindowIdx) {
        val target = resolveScrollTargetIndex(items, state.snapshot.pageIndex)
        if (target in items.indices) {
            scrollItemIntoViewIfNeeded(listState, target)
        } else if (items.isEmpty() && state.snapshot.highlightedIndex in state.snapshot.candidates.indices) {
            scrollItemIntoViewIfNeeded(listState, state.snapshot.highlightedIndex)
        }
    }

    LaunchedEffect(listState, items.size, state.hasMoreWindowCandidates) {
        if (!state.hasMoreWindowCandidates || items.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (lastVisible >= 0 && lastVisible >= items.lastIndex - CandidateBarLayout.AUTO_LOAD_THRESHOLD_ITEMS) {
                    callbacks.onLoadMoreCandidates()
                }
            }
    }

    LazyRow(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = CandidateBarLayout.LAZY_CONTENT_HORIZONTAL_PADDING_DP.dp),
        horizontalArrangement = Arrangement.spacedBy(CandidateBarLayout.CANDIDATE_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (items.isNotEmpty()) {
            itemsIndexed(
                items = items,
                key = { _, item -> "w:${item.globalIndex}:${item.pageIndex}:${item.indexOnPage}" }
            ) { _, item ->
                CandidateChip(
                    text = item.text,
                    highlighted = item.highlighted,
                    fontSizeSp = dimensions.candidateFontSp,
                    colors = colors,
                    onClick = { callbacks.onSelectWindowCandidate(item.globalIndex) }
                )
            }
        } else {
            val snap = state.snapshot
            itemsIndexed(
                items = snap.candidates,
                key = { _, item -> "${snap.pageIndex}:${item.indexOnPage}" }
            ) { idx, item ->
                CandidateChip(
                    text = item.text,
                    highlighted = idx == snap.highlightedIndex,
                    fontSizeSp = dimensions.candidateFontSp,
                    colors = colors,
                    onClick = { callbacks.onSelectCandidate(item.indexOnPage) }
                )
            }
        }
    }
}

@Composable
private fun PagedCandidateRow(
    snapshot: EngineSnapshot,
    onSelectCandidate: (Int) -> Unit,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val listState = rememberLazyListState()

    LaunchedEffect(snapshot.pageIndex, snapshot.highlightedIndex) {
        val target = snapshot.highlightedIndex
        if (target in snapshot.candidates.indices) {
            scrollItemIntoViewIfNeeded(listState, target)
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = CandidateBarLayout.LAZY_CONTENT_HORIZONTAL_PADDING_DP.dp),
        horizontalArrangement = Arrangement.spacedBy(CandidateBarLayout.CANDIDATE_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(
            items = snapshot.candidates,
            key = { _, item -> "${snapshot.pageIndex}:${item.indexOnPage}" }
        ) { idx, item ->
            CandidateChip(
                text = item.text,
                highlighted = idx == snapshot.highlightedIndex,
                fontSizeSp = dimensions.candidateFontSp,
                colors = colors,
                onClick = { onSelectCandidate(item.indexOnPage) }
            )
        }
    }
}

private suspend fun scrollItemIntoViewIfNeeded(listState: LazyListState, targetIndex: Int) {
    val layoutInfo = listState.layoutInfo
    val visible = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }
    val fullyVisible = visible != null &&
        visible.offset >= layoutInfo.viewportStartOffset &&
        visible.offset + visible.size <= layoutInfo.viewportEndOffset
    if (!fullyVisible &&
        (listState.firstVisibleItemIndex != targetIndex || listState.firstVisibleItemScrollOffset > 0)
    ) {
        listState.scrollToItem(targetIndex)
    }
}

@Composable
private fun CandidateChip(
    text: String,
    highlighted: Boolean,
    fontSizeSp: Float,
    colors: DuoColorTokens,
    onClick: () -> Unit
) {
    val bg = if (highlighted) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (highlighted) colors.chipSelectedText else colors.chipText
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = CandidateBarLayout.CANDIDATE_MIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal
            )
        )
    }
}

@Composable
private fun SmallBarButton(
    label: String,
    enabled: Boolean,
    fontSizeSp: Float,
    colors: DuoColorTokens,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = CandidateBarLayout.SMALL_BUTTON_MIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.chipBackground)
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
            style = TextStyle(
                color = if (enabled) colors.chipText else colors.disabledTextColor(),
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}
