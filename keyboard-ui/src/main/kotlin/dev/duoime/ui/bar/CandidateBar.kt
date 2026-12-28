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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.icon.ChevronDownIcon
import dev.duoime.ui.icon.ChevronUpIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.theme.surfaceBackground
import dev.duoime.ui.util.noFontPaddingPlatformTextStyle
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
    val showIndexLabels: Boolean = false
)

/**
 * Pure-JVM action metadata for [CandidateBar] verified by zero-duplication invariant tests.
 * Keeps the candidate strip strictly distraction-free during composition (no mode or screen switches).
 */
internal object CandidateBarMeta {
    @Suppress("UNUSED_PARAMETER")
    fun visibleActions(state: CandidateBarState): List<KeyAction> = emptyList()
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
 *   controls (`‹`/`›` paging in `PAGED` mode and expand chevron).
 * - Expanded: read-only preedit header + trailing collapse chevron (with `[重输]` in
 *   [dev.duoime.ui.panel.DuoCandidatePanel]'s bottom bar).
 */
@Composable
internal fun CandidateBar(
    state: CandidateBarState,
    callbacks: CandidateBarCallbacks,
    modifier: Modifier = Modifier,
    drawBackground: Boolean = true
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val snapshot = state.snapshot
    val hasCandidates = state.windowCandidates.isNotEmpty() || snapshot.candidates.isNotEmpty()
    val overlinePreedit = resolvePreeditOverlineText(snapshot)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(dimensions.candidateBarHeight)
            .then(if (drawBackground) Modifier.background(colors.barBackground) else Modifier)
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

        val isPassiveSuggestions = isPassiveSuggestionSnapshot(snapshot)
        if (hasCandidates && !isPassiveSuggestions) {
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
                    showIndexLabels = state.showIndexLabels,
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
    val clearDesc = duoString(DuoStringKey.DUO_ASCII_LATCH_CLEAR)
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val indication = if (isEink) null else LocalIndication.current
    val style = resolveCandidateChipStyle(
        colors = colors,
        highlighted = true,
        isPassiveLead = false,
        isEink = isEink
    )
    val fg = if (isEink) colors.keyText else colors.preeditText
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .surfaceBackground(style.background)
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
                color = fg,
                fontSize = dimensions.preeditFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        BasicText(
            text = "×",
            maxLines = 1,
            style = TextStyle(
                color = fg.copy(alpha = 0.75f),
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
            platformStyle = noFontPaddingPlatformTextStyle(),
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
private fun CandidateExpandButton(expanded: Boolean, colors: DuoColorTokens, callbacks: CandidateBarCallbacks) {
    val description = duoString(
        if (expanded) DuoStringKey.DUO_CANDIDATE_COLLAPSE else DuoStringKey.DUO_CANDIDATE_EXPAND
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
        val isPassiveSuggestions = isPassiveSuggestionSnapshot(state.snapshot)
        if (items.isNotEmpty()) {
            itemsIndexed(
                items = items,
                key = { _, item -> "w:${item.globalIndex}:${item.pageIndex}:${item.indexOnPage}" }
            ) { idx, item ->
                CandidateChip(
                    text = item.text,
                    emphasis = resolveCandidateChipEmphasis(item.highlighted, isPassiveSuggestions, idx),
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
                    emphasis = resolveCandidateChipEmphasis(idx == snap.highlightedIndex, isPassiveSuggestions, idx),
                    fontSizeSp = dimensions.candidateFontSp,
                    colors = colors,
                    indexLabel = resolveCandidateIndexLabel(state.showIndexLabels, isPassiveSuggestions, idx),
                    onClick = { callbacks.onSelectCandidate(item.indexOnPage) }
                )
            }
        }
    }
}

@Composable
private fun PagedCandidateRow(
    snapshot: EngineSnapshot,
    showIndexLabels: Boolean,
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
        val isPassiveFirstPage = isPassiveSuggestionSnapshot(snapshot) && snapshot.pageIndex == 0
        itemsIndexed(
            items = snapshot.candidates,
            key = { _, item -> "${snapshot.pageIndex}:${item.indexOnPage}" }
        ) { idx, item ->
            CandidateChip(
                text = item.text,
                emphasis = resolveCandidateChipEmphasis(idx == snapshot.highlightedIndex, isPassiveFirstPage, idx),
                fontSizeSp = dimensions.candidateFontSp,
                colors = colors,
                indexLabel = resolveCandidateIndexLabel(showIndexLabels, isPassiveFirstPage, idx),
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

internal enum class CandidateChipEmphasis {
    HIGHLIGHTED,
    PASSIVE_LEAD,
    REGULAR
}

private fun resolveCandidateIndexLabel(showIndexLabels: Boolean, isPassive: Boolean, index: Int): String? =
    if (showIndexLabels && !isPassive && index < 9) "${index + 1}" else null

private fun isPassiveSuggestionSnapshot(snapshot: EngineSnapshot): Boolean =
    !snapshot.isComposing && snapshot.highlightedIndex < 0

private fun resolveCandidateChipEmphasis(
    highlighted: Boolean,
    isPassiveSuggestions: Boolean,
    index: Int
): CandidateChipEmphasis = when {
    highlighted -> CandidateChipEmphasis.HIGHLIGHTED
    isPassiveSuggestions && index == 0 -> CandidateChipEmphasis.PASSIVE_LEAD
    else -> CandidateChipEmphasis.REGULAR
}

@Immutable
internal data class CandidateChipVisualStyle(
    val background: Color,
    val textColor: Color,
    val fontWeight: FontWeight
)

private fun lerpCandidateColor(start: Color, stop: Color, fraction: Float): Color {
    val t = fraction.coerceIn(0f, 1f)
    val inv = 1f - t
    return Color(
        red = start.red * inv + stop.red * t,
        green = start.green * inv + stop.green * t,
        blue = start.blue * inv + stop.blue * t,
        alpha = start.alpha * inv + stop.alpha * t
    )
}

private fun resolveHighlightedCandidateStyle(colors: DuoColorTokens, isEink: Boolean): CandidateChipVisualStyle {
    val isDarkSurface = colors.keyText.luminance() > 0.5f
    val background = when {
        isEink -> {
            val accent = if (colors.chipSelectedBackground != colors.keyText) {
                colors.chipSelectedBackground
            } else {
                colors.keyText
            }
            accent.copy(alpha = if (accent != colors.keyText) 0.16f else 0.11f)
        }
        isDarkSurface -> colors.preeditText.copy(alpha = 0.20f)
        else -> colors.preeditText.copy(alpha = 0.13f)
    }
    return CandidateChipVisualStyle(
        background = background,
        textColor = colors.keyText,
        fontWeight = if (isEink) FontWeight.Bold else FontWeight.SemiBold
    )
}

private fun resolvePassiveLeadChipStyle(colors: DuoColorTokens, isEink: Boolean): CandidateChipVisualStyle {
    val isDarkSurface = colors.keyText.luminance() > 0.5f
    val alpha = when {
        isEink -> 0.055f
        isDarkSurface -> 0.08f
        else -> 0.06f
    }
    return CandidateChipVisualStyle(
        background = colors.keyText.copy(alpha = alpha),
        textColor = colors.keyText,
        fontWeight = FontWeight.SemiBold
    )
}

private fun resolveRegularCandidateChipStyle(colors: DuoColorTokens, isEink: Boolean): CandidateChipVisualStyle =
    CandidateChipVisualStyle(
        background = Color.Transparent,
        textColor = if (isEink) {
            colors.keySecondaryText
        } else {
            lerpCandidateColor(colors.keyText, colors.keySecondaryText, 0.32f)
        },
        fontWeight = FontWeight.Normal
    )

internal fun resolveCandidateChipStyle(
    colors: DuoColorTokens,
    highlighted: Boolean,
    isPassiveLead: Boolean,
    isEink: Boolean
): CandidateChipVisualStyle = when {
    highlighted -> resolveHighlightedCandidateStyle(colors, isEink)
    isPassiveLead -> resolvePassiveLeadChipStyle(colors, isEink)
    else -> resolveRegularCandidateChipStyle(colors, isEink)
}

@Suppress("LongParameterList")
@Composable
private fun CandidateChip(
    text: String,
    emphasis: CandidateChipEmphasis,
    fontSizeSp: Float,
    colors: DuoColorTokens,
    indexLabel: String? = null,
    onClick: () -> Unit
) {
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val style = resolveCandidateChipStyle(
        colors = colors,
        highlighted = emphasis == CandidateChipEmphasis.HIGHLIGHTED,
        isPassiveLead = emphasis == CandidateChipEmphasis.PASSIVE_LEAD,
        isEink = isEink
    )
    val shape = RoundedCornerShape(8.dp)
    val indication = if (isEink) null else LocalIndication.current
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = CandidateBarLayout.CANDIDATE_MIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .clip(shape)
            .surfaceBackground(style.background)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        if (indexLabel != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText(
                    text = indexLabel,
                    maxLines = 1,
                    style = TextStyle(
                        color = style.textColor.copy(alpha = if (isEink) 0.85f else 0.62f),
                        fontSize = (fontSizeSp * 0.68f).sp,
                        fontWeight = FontWeight.Medium
                    )
                )
                BasicText(
                    text = text,
                    maxLines = 1,
                    style = TextStyle(
                        color = style.textColor,
                        fontSize = fontSizeSp.sp,
                        fontWeight = style.fontWeight
                    )
                )
            }
        } else {
            BasicText(
                text = text,
                maxLines = 1,
                style = TextStyle(
                    color = style.textColor,
                    fontSize = fontSizeSp.sp,
                    fontWeight = style.fontWeight
                )
            )
        }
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
