// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.SymbolCatalog
import dev.duoime.core.layout.SymbolSection
import dev.duoime.core.layout.SymbolTilePlacement
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import dev.duoime.ui.R
import dev.duoime.ui.i18n.symbolSectionLabelRes
import dev.duoime.ui.i18n.symbolTabLabelRes
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset

private const val SYMBOL_GRID_COLUMNS: Int = 6

/**
 * Immutable render state for [DuoSymbolPanel].
 */
@Immutable
internal data class DuoSymbolPanelState(
    val activeTab: SymbolTabId,
    val fieldKind: FieldKind,
    val language: Language,
    val panelLocked: Boolean,
    val recentEmojis: List<String> = emptyList(),
    val recentKaomoji: List<String> = emptyList()
)

/**
 * Pure-JVM action metadata for [DuoSymbolPanel] verified by zero-duplication invariant tests.
 */
internal object DuoSymbolPanelMeta {
    val BACKSPACE_KEY_SPEC: KeySpec = KeySpec(
        id = "sym_backspace",
        label = "⌫",
        action = KeyAction.Backspace,
        weight = 1.1f,
        repeatable = true,
        zone = FeedbackZone.BACKSPACE,
        allowLongPress = false
    )

    fun bottomBarActions(): List<KeyAction> = listOf(
        KeyAction.ClosePanel,
        KeyAction.OpenPanel(KeyboardPanel.NUMBER),
        KeyAction.TogglePanelLock,
        KeyAction.Space,
        BACKSPACE_KEY_SPEC.action
    )
}

/**
 * Unified in-place Symbol panel rendered inside the keypad area (pure Compose Foundation, zero M3):
 * - Context-aware category tabs (`CLI` first on `TERMINAL`, Chinese first on `CHINESE`, ASCII first on `ENGLISH`)
 * - 6-column scrollable symbol grid: tap emits [KeyAction.CommitPanelSymbol] (`keepOpen = false`),
 *   long-press emits `keepOpen = true` for continuous symbol entry without closing the panel
 * - Bottom bar: `[返回]` `[123]` `[🔒]` `[空格]` `[⌫]` (with press-hold auto-repeat on `⌫`)
 */
@Composable
internal fun DuoSymbolPanel(
    state: DuoSymbolPanelState,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onKeyRepeat: (FeedbackKey) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val tabs = SymbolCatalog.orderedTabsFor(state.fieldKind, state.language)
    val rawSections = remember(
        state.activeTab,
        state.fieldKind,
        state.language,
        state.recentEmojis,
        state.recentKaomoji
    ) {
        SymbolCatalog.sectionsFor(
            tab = state.activeTab,
            fieldKind = state.fieldKind,
            language = state.language,
            recentEmojis = state.recentEmojis,
            recentKaomoji = state.recentKaomoji
        )
    }
    val sections = remember(state.activeTab, rawSections) {
        if (state.activeTab == SymbolTabId.EMOJI) {
            EmojiGlyphFilter.filterSymbolSections(rawSections, EmojiGlyphFilter::isSupported)
        } else {
            rawSections
        }
    }
    val symbols = SymbolCatalog.symbolsFor(state.activeTab, state.fieldKind, state.language)
    val gridState = rememberLazyGridState()
    LaunchedEffect(state.activeTab) {
        gridState.scrollToItem(0)
    }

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
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(items = tabs, key = { it.id.name }) { tab ->
                val tabLabel = stringResource(symbolTabLabelRes(tab.id))
                SymbolTabChip(
                    label = tabLabel,
                    selected = tab.id == state.activeTab,
                    colors = colors,
                    onClick = {
                        val action = KeyAction.SelectSymbolTab(tab.id)
                        onKeyPressDown(FeedbackKey(action, tabLabel, FeedbackZone.TOOLBAR))
                        onAction(action)
                    }
                )
            }
        }

        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(SYMBOL_GRID_COLUMNS),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
            verticalArrangement = Arrangement.spacedBy(dimensions.keyVerticalGap)
        ) {
            symbolPanelGridItems(
                activeTab = state.activeTab,
                sections = sections,
                symbols = symbols,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
            )
        }

        SymbolBottomActionBar(
            panelLocked = state.panelLocked,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onKeyRepeat = onKeyRepeat
        )
    }
}

private fun LazyGridScope.symbolPanelGridItems(
    activeTab: SymbolTabId,
    sections: List<SymbolSection>,
    symbols: List<String>,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    if (sections.isNotEmpty()) {
        sections.forEachIndexed { sectionIdx, section ->
            item(
                key = "sec:${activeTab.name}:${section.kind.name}",
                span = { GridItemSpan(maxLineSpan) }
            ) {
                SymbolSectionHeader(
                    label = stringResource(symbolSectionLabelRes(section.kind)),
                    colors = LocalDuoColors.current,
                    topPadding = if (sectionIdx == 0) 0.dp else 4.dp
                )
            }
            itemsIndexed(
                items = section.symbols,
                key = { idx, sym -> "${activeTab.name}:${section.kind.name}:$idx:$sym" },
                span = { _, sym ->
                    GridItemSpan(
                        ExpressiveCatalog.resolveSymbolTileSpan(activeTab, sym, SYMBOL_GRID_COLUMNS)
                    )
                }
            ) { _, sym ->
                SymbolTile(
                    symbol = sym,
                    tab = activeTab,
                    placement = section.placement,
                    onTap = {
                        val action = KeyAction.CommitPanelSymbol(sym, keepOpen = false)
                        onKeyPressDown(FeedbackKey(action, sym, FeedbackZone.SYMBOL))
                        onAction(action)
                    },
                    onLongPress = {
                        val action = KeyAction.CommitPanelSymbol(sym, keepOpen = true)
                        onKeyPressDown(FeedbackKey(action, sym, FeedbackZone.SYMBOL))
                        onAction(action)
                    }
                )
            }
        }
    } else {
        itemsIndexed(
            items = symbols,
            key = { idx, sym -> "${activeTab.name}:$idx:$sym" }
        ) { _, sym ->
            SymbolTile(
                symbol = sym,
                tab = activeTab,
                onTap = {
                    val action = KeyAction.CommitPanelSymbol(sym, keepOpen = false)
                    onKeyPressDown(FeedbackKey(action, sym, FeedbackZone.SYMBOL))
                    onAction(action)
                },
                onLongPress = {
                    val action = KeyAction.CommitPanelSymbol(sym, keepOpen = true)
                    onKeyPressDown(FeedbackKey(action, sym, FeedbackZone.SYMBOL))
                    onAction(action)
                }
            )
        }
    }
}

@Composable
private fun SymbolTabChip(label: String, selected: Boolean, colors: DuoColorTokens, onClick: () -> Unit) {
    val bg = if (selected) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (selected) colors.chipSelectedText else colors.chipText
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                role = Role.Tab,
                onClick = onClick
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun SymbolSectionHeader(label: String, colors: DuoColorTokens, topPadding: Dp) {
    val dimensions = LocalDuoDimensions.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 2.dp, top = topPadding, bottom = 1.dp)
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = colors.keySecondaryText,
                fontSize = (dimensions.toolbarFontSp * 0.88f).sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SymbolTile(
    symbol: String,
    tab: SymbolTabId,
    placement: SymbolTilePlacement = SymbolTilePlacement.CENTER,
    onTap: () -> Unit,
    onLongPress: () -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val contentAlignment = when (placement) {
        SymbolTilePlacement.CENTER -> Alignment.Center
        SymbolTilePlacement.TOP_END -> Alignment.TopEnd
        SymbolTilePlacement.BOTTOM_END -> Alignment.BottomEnd
    }
    val innerPadding = resolveSymbolTilePadding(tab, placement)
    val textStyle = resolveSymbolTileTextStyle(tab, placement, colors, dimensions.candidateFontSp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(corner)
            .background(colors.keyBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                role = Role.Button,
                onClick = onTap,
                onLongClick = onLongPress
            )
            .padding(innerPadding),
        contentAlignment = contentAlignment
    ) {
        BasicText(
            text = symbol,
            maxLines = 1,
            softWrap = false,
            overflow = if (tab == SymbolTabId.KAOMOJI) TextOverflow.Ellipsis else TextOverflow.Clip,
            style = textStyle
        )
    }
}

private fun resolveSymbolTilePadding(tab: SymbolTabId, placement: SymbolTilePlacement): PaddingValues = when {
    tab == SymbolTabId.KAOMOJI -> PaddingValues(horizontal = 4.dp)
    placement == SymbolTilePlacement.TOP_END -> PaddingValues(top = 3.dp, end = 7.dp)
    placement == SymbolTilePlacement.BOTTOM_END -> PaddingValues(bottom = 3.dp, end = 7.dp)
    else -> PaddingValues(0.dp)
}

private fun resolveSymbolTileTextStyle(
    tab: SymbolTabId,
    placement: SymbolTilePlacement,
    colors: DuoColorTokens,
    baseFontSp: Float
): TextStyle = when {
    tab == SymbolTabId.EMOJI -> TextStyle(
        color = colors.keyText,
        fontSize = (baseFontSp * 1.3f).sp,
        fontWeight = FontWeight.Normal,
        platformStyle = PlatformTextStyle(includeFontPadding = false)
    )
    tab == SymbolTabId.KAOMOJI -> TextStyle(
        color = colors.keyText,
        fontSize = (baseFontSp * 0.85f).sp,
        fontWeight = FontWeight.Medium
    )
    placement == SymbolTilePlacement.TOP_END || placement == SymbolTilePlacement.BOTTOM_END -> TextStyle(
        color = colors.keyText,
        fontSize = (baseFontSp * 1.15f).sp,
        fontWeight = FontWeight.Medium,
        platformStyle = PlatformTextStyle(includeFontPadding = false)
    )
    else -> TextStyle(
        color = colors.keyText,
        fontSize = baseFontSp.sp,
        fontWeight = FontWeight.Medium
    )
}

@Composable
private fun SymbolBottomActionBar(
    panelLocked: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyRepeat: (FeedbackKey) -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val backLabel = stringResource(R.string.duo_symbol_back)
    val spaceLabel = stringResource(R.string.duo_symbol_space)
    val numbersDesc = stringResource(R.string.duo_key_a11y_numbers)
    val lockDesc = stringResource(R.string.duo_symbol_lock)
    val lockStateDesc = stringResource(
        if (panelLocked) R.string.duo_symbol_lock_on else R.string.duo_symbol_lock_off
    )
    val backspaceDesc = stringResource(R.string.duo_candidate_backspace)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SymbolActionButton(
            label = backLabel,
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1.2f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                onAction(KeyAction.ClosePanel)
            }
        )
        SymbolActionButton(
            label = "123",
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1.1f),
            contentDesc = numbersDesc,
            onClick = {
                val action = KeyAction.OpenPanel(KeyboardPanel.NUMBER)
                onKeyPressDown(FeedbackKey(action, "123", FeedbackZone.ACTION))
                onAction(action)
            }
        )
        SymbolActionButton(
            label = "🔒",
            highlighted = panelLocked,
            colors = colors,
            modifier = Modifier.weight(0.9f),
            contentDesc = lockDesc,
            stateDesc = lockStateDesc,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.TogglePanelLock, "🔒", FeedbackZone.ACTION))
                onAction(KeyAction.TogglePanelLock)
            }
        )
        SymbolActionButton(
            label = spaceLabel,
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1.8f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Space, spaceLabel, FeedbackZone.SPACE))
                onAction(KeyAction.Space)
            }
        )
        RepeatablePanelActionButton(
            keySpec = DuoSymbolPanelMeta.BACKSPACE_KEY_SPEC,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onKeyRepeat = onKeyRepeat,
            modifier = Modifier.weight(DuoSymbolPanelMeta.BACKSPACE_KEY_SPEC.weight),
            contentDesc = backspaceDesc
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun SymbolActionButton(
    label: String,
    highlighted: Boolean,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
    stateDesc: String? = null,
    onClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = if (highlighted) colors.chipSelectedBackground else colors.actionKeyBackground
    val fg = if (highlighted) colors.chipSelectedText else colors.keyText
    val baseModifier = modifier
        .fillMaxHeight()
        .clip(corner)
        .background(bg)
        .border(width = 1.dp, color = colors.keyBorder, shape = corner)
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = indication,
            role = Role.Button,
            onClick = onClick
        )
    val finalModifier = if (contentDesc != null || stateDesc != null) {
        baseModifier.semantics(mergeDescendants = true) {
            contentDesc?.let { contentDescription = it }
            stateDesc?.let { stateDescription = it }
        }
    } else {
        baseModifier
    }
    Box(
        modifier = finalModifier,
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}
