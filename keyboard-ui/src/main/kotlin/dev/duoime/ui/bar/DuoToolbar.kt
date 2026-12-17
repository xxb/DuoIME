// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.R
import dev.duoime.ui.icon.DismissKeyboardIcon
import dev.duoime.ui.icon.DrawerIcon
import dev.duoime.ui.icon.HeightIcon
import dev.duoime.ui.icon.MicIcon
import dev.duoime.ui.icon.MicOffIcon
import dev.duoime.ui.icon.NumberRowIcon
import dev.duoime.ui.icon.PenIcon
import dev.duoime.ui.icon.SwapScreenIcon
import dev.duoime.ui.icon.SwitchImeIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.theme.surfaceBackground
import dev.duoime.ui.toFeedbackKeyBounds

/**
 * Internal metadata marker used by [DuoToolbarMeta] and [DuoQuickDrawerMeta] so zero-duplication
 * invariant tests verify at most one voice entry button across toolbar and drawer.
 */
internal val VOICE_ENTRY_META_ACTION: KeyAction = KeyAction.Custom("voice_entry")

/**
 * Default priority pins rendered in [DuoToolbar] after host [ExtensionToolbarButton]s.
 */
internal val DEFAULT_TOOLBAR_PINS: List<QuickPin> = listOf(
    QuickPin.SKETCH,
    QuickPin.SCHEME_SWITCH,
    QuickPin.SWAP_SCREEN
)

/**
 * Semantic keyboard height preset tier (`S`/`M`/`L` in English, `矮`/`中`/`高` in Chinese).
 */
internal enum class HeightPresetTier {
    COMPACT,
    STANDARD,
    TALL
}

internal fun resolveHeightPresetTier(heightFraction: Float): HeightPresetTier = when {
    heightFraction < 0.625f -> HeightPresetTier.COMPACT
    heightFraction <= 0.825f -> HeightPresetTier.STANDARD
    else -> HeightPresetTier.TALL
}

/**
 * Immutable state bundle for the slim priority-slotted [DuoToolbar].
 */
@Immutable
internal data class DuoToolbarState(
    val activeChineseScheme: ChineseScheme = ChineseScheme.PINYIN_26,
    val effectiveLanguage: Language = Language.CHINESE,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val heightFraction: Float = 0.75f,
    val isOverlayMode: Boolean = false,
    val drawerOpen: Boolean = false,
    val canToggleLanguage: Boolean = true,
    val canSwapScreen: Boolean = true,
    val canSwitchIme: Boolean = true,
    val showDismiss: Boolean = true,
    val includeNumberRow: Boolean = false,
    val pins: List<QuickPin> = DEFAULT_TOOLBAR_PINS,
    val extensionButtons: List<ExtensionToolbarButton> = emptyList(),
    val engineIssueTag: String? = null,
    val langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
    val canUseClipboard: Boolean = false,
    val canUseVoice: Boolean = false,
    val isVoiceLockedOut: Boolean = false,
    val isVoiceRecording: Boolean = false,
    val canOpenVoiceSettings: Boolean = false,
    val activePanel: KeyboardPanel = KeyboardPanel.PRIMARY,
    val hostOwnsHeight: Boolean = false,
    val extensionModifiers: ExtensionModifierState = ExtensionModifierState.NONE
)

private fun DuoToolbarState.effectivePins(): List<QuickPin> {
    val distinctPins = pins.distinct()
    val filteredByLang = if (langKeyPlacement == LangKeyPlacement.TOOLBAR) {
        distinctPins.filterNot { it == QuickPin.SCHEME_SWITCH || it == QuickPin.VARIANT }
    } else {
        distinctPins
    }
    return if (hostOwnsHeight) {
        filteredByLang.filterNot { it == QuickPin.HEIGHT }
    } else {
        filteredByLang
    }
}

internal fun DuoToolbarState.visibleToolbarPins(): List<QuickPin> = effectivePins().filter { pin ->
    when (pin) {
        QuickPin.SKETCH, QuickPin.NUMBER_ROW -> true
        QuickPin.VOICE -> canUseVoice
        QuickPin.CLIPBOARD -> canUseClipboard
        QuickPin.SWAP_SCREEN -> canSwapScreen
        QuickPin.SCHEME_SWITCH, QuickPin.VARIANT -> canToggleLanguage
        QuickPin.HEIGHT -> !hostOwnsHeight
        QuickPin.SWITCH_IME -> canSwitchIme
    }
}

/**
 * Pure-JVM action metadata for [DuoToolbar] verified by zero-duplication invariant tests.
 */
internal object DuoToolbarMeta {
    fun visibleActions(state: DuoToolbarState): List<KeyAction> = buildList {
        add(KeyAction.ToggleDrawer)
        if (!state.drawerOpen) {
            if (state.langKeyPlacement == LangKeyPlacement.TOOLBAR && state.canToggleLanguage) {
                add(KeyAction.ToggleLanguage)
                add(KeyAction.SelectChineseScheme(nextQuickChineseScheme(state.activeChineseScheme)))
                add(KeyAction.SwitchVariant)
            }
            for (pin in state.effectivePins()) {
                appendPinActions(pin, state)
            }
        }
        if (state.showDismiss) {
            add(KeyAction.Dismiss)
        }
    }

    private fun MutableList<KeyAction>.appendPinActions(pin: QuickPin, state: DuoToolbarState) {
        when (pin) {
            QuickPin.SKETCH -> add(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
            QuickPin.VOICE -> if (state.canUseVoice) add(VOICE_ENTRY_META_ACTION)
            QuickPin.SCHEME_SWITCH -> appendSchemePinActions(state)
            QuickPin.CLIPBOARD -> if (state.canUseClipboard) {
                add(KeyAction.PasteLatestClipboard)
                add(KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD))
            }
            else -> appendUtilityPinAction(pin, state)
        }
    }

    private fun MutableList<KeyAction>.appendSchemePinActions(state: DuoToolbarState) {
        if (!state.canToggleLanguage) return
        val scheme26 = if (state.activeChineseScheme == ChineseScheme.XIAOHE_SHUANGPIN) {
            ChineseScheme.XIAOHE_SHUANGPIN
        } else {
            ChineseScheme.PINYIN_26
        }
        add(KeyAction.SelectChineseScheme(scheme26))
        add(KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9))
    }

    private fun MutableList<KeyAction>.appendUtilityPinAction(pin: QuickPin, state: DuoToolbarState) {
        when (pin) {
            QuickPin.SWAP_SCREEN -> if (state.canSwapScreen) add(KeyAction.SwapScreen)
            QuickPin.VARIANT -> if (state.canToggleLanguage) add(KeyAction.SwitchVariant)
            QuickPin.NUMBER_ROW -> add(KeyAction.ToggleNumberRow)
            QuickPin.HEIGHT -> if (!state.hostOwnsHeight) add(KeyAction.CycleHeight)
            QuickPin.SWITCH_IME -> if (state.canSwitchIme) add(KeyAction.SwitchIme)
            QuickPin.SKETCH, QuickPin.VOICE, QuickPin.SCHEME_SWITCH, QuickPin.CLIPBOARD -> Unit
        }
    }
}

@Immutable
private data class ToolbarIconDescriptions(
    val drawer: String,
    val sketch: String,
    val voice: String,
    val swap: String,
    val swapOverlay: String,
    val dismiss: String,
    val numberRow: String,
    val height: String,
    val switchIme: String,
    val variantSimp: String,
    val variantTrad: String
)

/**
 * Slim non-scrolling priority-slotted top keyboard toolbar (pure Compose Foundation, zero Material 3):
 * `[DrawerIcon]` + optional stationary `88.dp` [UnifiedLangModeChip] (when
 * `langKeyPlacement == TOOLBAR` and drawer closed) + stationary width-planned middle `Row`
 * (`engineIssue` -> `extensionButtons` with adaptive 4-way [DirectionalJoystickChip] when tight ->
 * capability-gated language-neutral `pins`) + optional slimmer `[DismissKeyboardIcon]`.
 *
 * Primary icon/directional chips expand uniformly toward square proportions (`toolbarHeight - 4.dp`)
 * via [planDuoToolbarLayout] whenever horizontal room permits, while the trailing dismiss key stays
 * compact at `36.dp`.
 */
@Suppress("LongParameterList")
@Composable
internal fun DuoToolbar(
    state: DuoToolbarState,
    onAction: (KeyAction) -> Unit,
    onExtensionButton: (ExtensionToolbarButton) -> Unit,
    modifier: Modifier = Modifier,
    onExtensionButtonLongPress: (ExtensionToolbarButton) -> Unit = {},
    onDismissEngineError: () -> Unit = {},
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onKeyRepeat: (FeedbackKey) -> Unit = {},
    onVoiceAction: (VoiceUiAction) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val descriptions = ToolbarIconDescriptions(
        drawer = stringResource(R.string.duo_toolbar_drawer),
        sketch = stringResource(R.string.duo_toolbar_sketch),
        voice = stringResource(R.string.duo_toolbar_voice),
        swap = stringResource(R.string.duo_toolbar_swap_screen),
        swapOverlay = stringResource(R.string.duo_toolbar_swap_screen_overlay),
        dismiss = stringResource(R.string.duo_toolbar_dismiss),
        numberRow = stringResource(R.string.duo_toolbar_number_row),
        height = stringResource(R.string.duo_toolbar_height),
        switchIme = stringResource(R.string.duo_toolbar_switch_ime),
        variantSimp = stringResource(R.string.duo_toolbar_variant_simp),
        variantTrad = stringResource(R.string.duo_toolbar_variant_trad)
    )
    val extensionCallbacks = remember(onExtensionButton, onExtensionButtonLongPress, onKeyPressDown, onKeyRepeat) {
        DuoHostAccessoryBarCallbacks(
            onButtonClick = onExtensionButton,
            onButtonLongPress = onExtensionButtonLongPress,
            onKeyPressDown = onKeyPressDown,
            onKeyRepeat = onKeyRepeat
        )
    }
    val showUnifiedLangChip = !state.drawerOpen && state.langKeyPlacement == LangKeyPlacement.TOOLBAR

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(dimensions.toolbarHeight)
            .surfaceBackground(colors.barBackground)
    ) {
        val surfaceWidthDp = if (constraints.hasBoundedWidth) maxWidth.value else Float.POSITIVE_INFINITY
        val layoutPlan = planDuoToolbarLayout(
            surfaceWidthDp = surfaceWidthDp,
            toolbarHeightDp = dimensions.toolbarHeight.value,
            state = state,
            spacingDp = TOOLBAR_ITEM_SPACING_DP
        )
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = TOOLBAR_HORIZONTAL_PADDING_DP.dp,
                    vertical = TOOLBAR_VERTICAL_PADDING_DP.dp
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TOOLBAR_ITEM_SPACING_DP.dp)
        ) {
            ToolbarIconChip(
                description = descriptions.drawer,
                selected = state.drawerOpen,
                colors = colors,
                widthDp = layoutPlan.drawerWidthDp.dp,
                onClick = { bounds ->
                    onKeyPressDown(
                        FeedbackKey(KeyAction.ToggleDrawer, descriptions.drawer, FeedbackZone.TOOLBAR, bounds)
                    )
                    onAction(KeyAction.ToggleDrawer)
                }
            ) { tint ->
                DrawerIcon(tint = tint)
            }

            if (showUnifiedLangChip) {
                UnifiedLangModeChip(
                    state = state,
                    colors = colors,
                    onAction = onAction,
                    onKeyPressDown = onKeyPressDown
                )
            }

            ToolbarMiddleRow(
                plannedItems = layoutPlan.middleItems,
                targetSquareWidthDp = layoutPlan.targetSquareWidthDp,
                state = state,
                descriptions = descriptions,
                colors = colors,
                extensionCallbacks = extensionCallbacks,
                onAction = onAction,
                onDismissEngineError = onDismissEngineError,
                onKeyPressDown = onKeyPressDown,
                onVoiceAction = onVoiceAction,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            if (state.showDismiss) {
                ToolbarIconChip(
                    description = descriptions.dismiss,
                    selected = false,
                    colors = colors,
                    widthDp = layoutPlan.dismissWidthDp.dp,
                    onClick = { bounds ->
                        onKeyPressDown(
                            FeedbackKey(KeyAction.Dismiss, descriptions.dismiss, FeedbackZone.TOOLBAR, bounds)
                        )
                        onAction(KeyAction.Dismiss)
                    }
                ) { tint ->
                    DismissKeyboardIcon(tint = tint)
                }
            }
        }
    }
}

internal object SplitCandidateHeaderMeta {
    fun visibleActions(state: DuoToolbarState): List<KeyAction> = buildList {
        if (state.showsLeadingLangChipInSplit()) {
            add(KeyAction.ToggleLanguage)
            add(KeyAction.SelectChineseScheme(nextQuickChineseScheme(state.activeChineseScheme)))
            add(KeyAction.SwitchVariant)
        }
        if (state.hasDirectionalButtons() && state.showDismiss) {
            add(KeyAction.Dismiss)
        }
    }
}

@Suppress("LongParameterList")
@Composable
internal fun SplitCandidateToolbarRow(
    candidateState: CandidateBarState,
    candidateCallbacks: CandidateBarCallbacks,
    toolbarState: DuoToolbarState,
    splitPlan: SplitCandidateTrailingPlan,
    onAction: (KeyAction) -> Unit,
    onExtensionButton: (ExtensionToolbarButton) -> Unit,
    modifier: Modifier = Modifier,
    onExtensionButtonLongPress: (ExtensionToolbarButton) -> Unit = {},
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onKeyRepeat: (FeedbackKey) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dismissDesc = stringResource(R.string.duo_toolbar_dismiss)
    val extensionCallbacks = remember(onExtensionButton, onExtensionButtonLongPress, onKeyPressDown, onKeyRepeat) {
        DuoHostAccessoryBarCallbacks(
            onButtonClick = onExtensionButton,
            onButtonLongPress = onExtensionButtonLongPress,
            onKeyPressDown = onKeyPressDown,
            onKeyRepeat = onKeyRepeat
        )
    }
    val hasTrailing = splitPlan.directionalItems.isNotEmpty()
    val gapAfterCandidatesDp = (TOOLBAR_ITEM_SPACING_DP - CandidateBarLayout.OUTER_HORIZONTAL_PADDING_DP)
        .coerceAtLeast(0f)
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val dividerColor = if (isEink) colors.divider else colors.divider.copy(alpha = colors.divider.alpha * 0.6f)
    Row(
        modifier = modifier
            .fillMaxSize()
            .surfaceBackground(colors.barBackground)
            .padding(
                start = if (splitPlan.showLeadingLangChip) TOOLBAR_HORIZONTAL_PADDING_DP.dp else 0.dp,
                end = if (hasTrailing) TOOLBAR_HORIZONTAL_PADDING_DP.dp else 0.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gapAfterCandidatesDp.dp)
    ) {
        if (splitPlan.showLeadingLangChip) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(vertical = TOOLBAR_VERTICAL_PADDING_DP.dp),
                contentAlignment = Alignment.Center
            ) {
                UnifiedLangModeChip(
                    state = toolbarState,
                    colors = colors,
                    onAction = onAction,
                    onKeyPressDown = onKeyPressDown
                )
            }
            SplitHeaderDivider(dividerColor = dividerColor)
        }
        CandidateBar(
            state = candidateState,
            callbacks = candidateCallbacks,
            drawBackground = false,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        )
        if (hasTrailing) {
            SplitHeaderDivider(dividerColor = dividerColor)
            SplitCandidateTrailingCluster(
                splitPlan = splitPlan,
                toolbarState = toolbarState,
                colors = colors,
                dismissDesc = dismissDesc,
                extensionCallbacks = extensionCallbacks,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Composable
private fun SplitHeaderDivider(dividerColor: Color) {
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight(0.5f)
            .background(dividerColor)
    )
}

@Suppress("LongParameterList")
@Composable
private fun SplitCandidateTrailingCluster(
    splitPlan: SplitCandidateTrailingPlan,
    toolbarState: DuoToolbarState,
    colors: DuoColorTokens,
    dismissDesc: String,
    extensionCallbacks: DuoHostAccessoryBarCallbacks,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxHeight()
            .padding(vertical = TOOLBAR_VERTICAL_PADDING_DP.dp),
        horizontalArrangement = Arrangement.spacedBy(TOOLBAR_ITEM_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (item in splitPlan.directionalItems) {
            SplitDirectionalToolbarItem(
                item = item,
                targetSquareWidthDp = splitPlan.targetSquareWidthDp,
                state = toolbarState,
                colors = colors,
                extensionCallbacks = extensionCallbacks
            )
        }
        if (splitPlan.showDismiss) {
            ToolbarIconChip(
                description = dismissDesc,
                selected = false,
                colors = colors,
                widthDp = splitPlan.dismissWidthDp.dp,
                onClick = { bounds ->
                    onKeyPressDown(
                        FeedbackKey(KeyAction.Dismiss, dismissDesc, FeedbackZone.TOOLBAR, bounds)
                    )
                    onAction(KeyAction.Dismiss)
                }
            ) { tint ->
                DismissKeyboardIcon(tint = tint)
            }
        }
    }
}

@Composable
private fun SplitDirectionalToolbarItem(
    item: ToolbarMiddleItem,
    targetSquareWidthDp: Float,
    state: DuoToolbarState,
    colors: DuoColorTokens,
    extensionCallbacks: DuoHostAccessoryBarCallbacks
) {
    when (item) {
        is ToolbarMiddleItem.Extension -> {
            val widthModifier = if (isDirectionalToolbarExtension(item.button)) {
                Modifier.width(item.estimatedWidthDp.dp)
            } else {
                val minWidthDp = item.estimatedWidthDp.coerceAtMost(targetSquareWidthDp)
                Modifier.widthIn(min = minWidthDp.dp, max = item.estimatedWidthDp.dp)
            }
            AccessoryButtonChip(
                button = item.button,
                modifierLatch = if (item.button.actionType == ExtensionActionType.MODIFIER) {
                    state.extensionModifiers.latchOf(item.button.value)
                } else {
                    ExtensionModifierLatch.OFF
                },
                colors = colors,
                callbacks = extensionCallbacks,
                modifier = widthModifier,
                constrainLabelToBounds = true,
                inToolbar = true
            )
        }
        is ToolbarMiddleItem.DirectionalJoystick -> DirectionalJoystickChip(
            cluster = item.cluster,
            colors = colors,
            callbacks = extensionCallbacks,
            widthDp = item.estimatedWidthDp.dp
        )
        is ToolbarMiddleItem.EngineIssue, is ToolbarMiddleItem.Pin -> Unit
    }
}

internal data class ToolbarMiddleSplit(
    val leftItems: List<ToolbarMiddleItem>,
    val rightItems: List<ToolbarMiddleItem>
)

internal fun splitToolbarMiddleSides(plannedItems: List<ToolbarMiddleItem>): ToolbarMiddleSplit {
    val left = ArrayList<ToolbarMiddleItem>(plannedItems.size)
    val right = ArrayList<ToolbarMiddleItem>(plannedItems.size)
    for (item in plannedItems) {
        when (item) {
            is ToolbarMiddleItem.EngineIssue,
            is ToolbarMiddleItem.Pin -> left.add(item)
            is ToolbarMiddleItem.Extension,
            is ToolbarMiddleItem.DirectionalJoystick -> right.add(item)
        }
    }
    return ToolbarMiddleSplit(leftItems = left, rightItems = right)
}

@Suppress("LongParameterList")
@Composable
private fun ToolbarMiddleRow(
    plannedItems: List<ToolbarMiddleItem>,
    targetSquareWidthDp: Float,
    state: DuoToolbarState,
    descriptions: ToolbarIconDescriptions,
    colors: DuoColorTokens,
    extensionCallbacks: DuoHostAccessoryBarCallbacks,
    onAction: (KeyAction) -> Unit,
    onDismissEngineError: () -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val split = splitToolbarMiddleSides(plannedItems)
    Row(
        modifier = modifier,
        horizontalArrangement = if (split.leftItems.isEmpty() && split.rightItems.isNotEmpty()) {
            Arrangement.End
        } else {
            Arrangement.SpaceBetween
        },
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (split.leftItems.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(TOOLBAR_ITEM_SPACING_DP.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (item in split.leftItems) {
                    ToolbarMiddleItemView(
                        item = item,
                        targetSquareWidthDp = targetSquareWidthDp,
                        state = state,
                        descriptions = descriptions,
                        colors = colors,
                        extensionCallbacks = extensionCallbacks,
                        onAction = onAction,
                        onDismissEngineError = onDismissEngineError,
                        onKeyPressDown = onKeyPressDown,
                        onVoiceAction = onVoiceAction
                    )
                }
            }
        }
        if (split.rightItems.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(TOOLBAR_ITEM_SPACING_DP.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (item in split.rightItems) {
                    ToolbarMiddleItemView(
                        item = item,
                        targetSquareWidthDp = targetSquareWidthDp,
                        state = state,
                        descriptions = descriptions,
                        colors = colors,
                        extensionCallbacks = extensionCallbacks,
                        onAction = onAction,
                        onDismissEngineError = onDismissEngineError,
                        onKeyPressDown = onKeyPressDown,
                        onVoiceAction = onVoiceAction
                    )
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun ToolbarMiddleItemView(
    item: ToolbarMiddleItem,
    targetSquareWidthDp: Float,
    state: DuoToolbarState,
    descriptions: ToolbarIconDescriptions,
    colors: DuoColorTokens,
    extensionCallbacks: DuoHostAccessoryBarCallbacks,
    onAction: (KeyAction) -> Unit,
    onDismissEngineError: () -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit
) {
    when (item) {
        is ToolbarMiddleItem.EngineIssue -> EngineIssueChip(
            tag = item.tag,
            colors = colors,
            onDismiss = onDismissEngineError
        )
        is ToolbarMiddleItem.Extension -> {
            val isDirectional = isDirectionalToolbarExtension(item.button)
            val widthModifier = if (isDirectional) {
                Modifier.width(item.estimatedWidthDp.dp)
            } else {
                val minWidthDp = item.estimatedWidthDp.coerceAtMost(targetSquareWidthDp)
                Modifier.widthIn(min = minWidthDp.dp, max = item.estimatedWidthDp.dp)
            }
            AccessoryButtonChip(
                button = item.button,
                modifierLatch = if (item.button.actionType == ExtensionActionType.MODIFIER) {
                    state.extensionModifiers.latchOf(item.button.value)
                } else {
                    ExtensionModifierLatch.OFF
                },
                colors = colors,
                callbacks = extensionCallbacks,
                modifier = widthModifier,
                constrainLabelToBounds = true,
                inToolbar = true
            )
        }
        is ToolbarMiddleItem.DirectionalJoystick -> DirectionalJoystickChip(
            cluster = item.cluster,
            colors = colors,
            callbacks = extensionCallbacks,
            widthDp = item.estimatedWidthDp.dp
        )
        is ToolbarMiddleItem.Pin -> ToolbarPinItem(
            pin = item.pin,
            widthDp = item.estimatedWidthDp.dp,
            state = state,
            descriptions = descriptions,
            colors = colors,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onVoiceAction = onVoiceAction
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun ToolbarPinItem(
    pin: QuickPin,
    widthDp: Dp,
    state: DuoToolbarState,
    descriptions: ToolbarIconDescriptions,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit
) {
    when (pin) {
        QuickPin.SKETCH -> {
            val action = KeyAction.OpenPanel(KeyboardPanel.SKETCH)
            ToolbarIconChip(
                description = descriptions.sketch,
                selected = state.activePanel == KeyboardPanel.SKETCH,
                colors = colors,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(FeedbackKey(action, descriptions.sketch, FeedbackZone.TOOLBAR, bounds))
                    onAction(action)
                }
            ) { tint ->
                PenIcon(tint = tint)
            }
        }
        QuickPin.VOICE -> if (state.canUseVoice) {
            ToolbarIconChip(
                description = descriptions.voice,
                selected = state.isVoiceRecording,
                colors = colors,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(
                        FeedbackKey(VOICE_ENTRY_META_ACTION, descriptions.voice, FeedbackZone.TOOLBAR, bounds)
                    )
                    val voiceAction = if (state.isVoiceRecording) {
                        VoiceUiAction.StopRecording
                    } else {
                        VoiceUiAction.StartRecording
                    }
                    onVoiceAction(voiceAction)
                },
                onLongClick = if (state.canOpenVoiceSettings) {
                    { bounds ->
                        onKeyPressDown(
                            FeedbackKey(
                                KeyAction.Custom("voice_settings"),
                                descriptions.voice,
                                FeedbackZone.TOOLBAR,
                                bounds
                            )
                        )
                        onVoiceAction(VoiceUiAction.OpenVoiceSettings)
                    }
                } else {
                    null
                }
            ) { tint ->
                if (state.isVoiceLockedOut) {
                    MicOffIcon(tint = colors.disabledTextColor())
                } else {
                    MicIcon(tint = tint)
                }
            }
        }
        QuickPin.SCHEME_SWITCH -> SchemePillChip(
            activeScheme = state.activeChineseScheme,
            enabled = state.canToggleLanguage,
            colors = colors,
            onAction = onAction
        )
        QuickPin.CLIPBOARD -> if (state.canUseClipboard) {
            ClipboardToolbarChip(
                state = state,
                colors = colors,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                widthDp = widthDp
            )
        }
        else -> ToolbarUtilityPinItem(pin, widthDp, state, descriptions, colors, onAction, onKeyPressDown)
    }
}

@Suppress("LongParameterList")
@Composable
private fun ToolbarUtilityPinItem(
    pin: QuickPin,
    widthDp: Dp,
    state: DuoToolbarState,
    descriptions: ToolbarIconDescriptions,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    when (pin) {
        QuickPin.SWAP_SCREEN -> if (state.canSwapScreen) {
            val desc = if (state.isOverlayMode) descriptions.swapOverlay else descriptions.swap
            ToolbarIconChip(
                description = desc,
                selected = false,
                colors = colors,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(FeedbackKey(KeyAction.SwapScreen, desc, FeedbackZone.TOOLBAR, bounds))
                    onAction(KeyAction.SwapScreen)
                }
            ) { tint ->
                SwapScreenIcon(tint = tint, showActiveDot = false)
            }
        }
        QuickPin.VARIANT -> {
            val label = if (state.variant == ChineseVariant.TRADITIONAL) {
                descriptions.variantTrad
            } else {
                descriptions.variantSimp
            }
            ToolbarChip(
                label = label,
                selected = state.variant == ChineseVariant.TRADITIONAL,
                colors = colors,
                enabled = state.canToggleLanguage,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(FeedbackKey(KeyAction.SwitchVariant, label, FeedbackZone.TOOLBAR, bounds))
                    onAction(KeyAction.SwitchVariant)
                }
            )
        }
        QuickPin.NUMBER_ROW -> ToolbarIconChip(
            description = descriptions.numberRow,
            selected = state.includeNumberRow,
            colors = colors,
            widthDp = widthDp,
            onClick = { bounds ->
                onKeyPressDown(
                    FeedbackKey(KeyAction.ToggleNumberRow, descriptions.numberRow, FeedbackZone.TOOLBAR, bounds)
                )
                onAction(KeyAction.ToggleNumberRow)
            }
        ) { tint ->
            NumberRowIcon(tint = tint)
        }
        QuickPin.HEIGHT -> if (!state.hostOwnsHeight) {
            ToolbarIconChip(
                description = descriptions.height,
                selected = false,
                colors = colors,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(
                        FeedbackKey(KeyAction.CycleHeight, descriptions.height, FeedbackZone.TOOLBAR, bounds)
                    )
                    onAction(KeyAction.CycleHeight)
                }
            ) { tint ->
                HeightIcon(tint = tint)
            }
        }
        QuickPin.SWITCH_IME -> if (state.canSwitchIme) {
            ToolbarIconChip(
                description = descriptions.switchIme,
                selected = false,
                colors = colors,
                widthDp = widthDp,
                onClick = { bounds ->
                    onKeyPressDown(
                        FeedbackKey(KeyAction.SwitchIme, descriptions.switchIme, FeedbackZone.TOOLBAR, bounds)
                    )
                    onAction(KeyAction.SwitchIme)
                }
            ) { tint ->
                SwitchImeIcon(tint = tint)
            }
        }
        QuickPin.SKETCH, QuickPin.VOICE, QuickPin.SCHEME_SWITCH, QuickPin.CLIPBOARD -> Unit
    }
}

internal fun Modifier.einkBorder(isEink: Boolean, color: Color, shape: Shape): Modifier =
    if (isEink) border(width = 1.dp, color = color, shape = shape) else this

@Composable
private fun SchemePillChip(
    activeScheme: ChineseScheme,
    enabled: Boolean,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit
) {
    val isT9 = activeScheme == ChineseScheme.PINYIN_T9
    val target26 = if (activeScheme == ChineseScheme.XIAOHE_SHUANGPIN) {
        ChineseScheme.XIAOHE_SHUANGPIN
    } else {
        ChineseScheme.PINYIN_26
    }
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .width(SCHEME_PIN_WIDTH_DP.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(colors.chipBackground)
            .einkBorder(isEink, colors.keyBorder, shape)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SchemePillHalf(
            label = "26",
            selected = !isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = { onAction(KeyAction.SelectChineseScheme(target26)) }
        )
        SchemePillHalf(
            label = "9",
            selected = isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = { onAction(KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)) }
        )
    }
}

@Composable
private fun SchemePillHalf(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalDuoColors.current
    val fontSizeSp = LocalDuoDimensions.current.toolbarFontSp
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun EngineIssueChip(tag: String, colors: DuoColorTokens, onDismiss: () -> Unit) {
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(12f)
    val warningStyle = TextStyle(
        color = colors.warningText,
        fontSize = fontSizeSp.sp,
        fontWeight = FontWeight.SemiBold
    )
    val dismissDesc = stringResource(R.string.duo_toolbar_dismiss_engine_warning, tag)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    Row(
        modifier = Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.warningBackground)
            .widthIn(max = ISSUE_CHIP_ESTIMATED_WIDTH_DP.dp)
            .semantics {
                role = Role.Button
                contentDescription = dismissDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onDismiss
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        BasicText(
            text = "⚠ $tag",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = warningStyle,
            modifier = Modifier.weight(1f, fill = false)
        )
        BasicText(
            text = "✕",
            maxLines = 1,
            style = warningStyle
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongParameterList")
@Composable
private fun ToolbarIconChip(
    description: String,
    selected: Boolean,
    colors: DuoColorTokens,
    onClick: (FeedbackKeyBounds?) -> Unit,
    widthDp: Dp = ICON_PIN_WIDTH_DP.dp,
    onLongClick: ((FeedbackKeyBounds?) -> Unit)? = null,
    icon: @Composable (Color) -> Unit
) {
    val bg = if (selected) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (selected) colors.chipSelectedText else colors.chipText
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = indication,
            onClick = { onClick(boundsHolder.bounds) },
            onLongClick = { onLongClick(boundsHolder.bounds) }
        )
    } else {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = indication,
            onClick = { onClick(boundsHolder.bounds) }
        )
    }
    Box(
        modifier = Modifier
            .width(widthDp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .semantics {
                role = Role.Button
                contentDescription = description
            }
            .then(clickModifier)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        icon(fg)
    }
}

@Suppress("LongParameterList")
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolbarChip(
    label: String,
    selected: Boolean,
    colors: DuoColorTokens,
    onClick: (FeedbackKeyBounds?) -> Unit,
    enabled: Boolean = true,
    widthDp: Dp = VARIANT_PIN_WIDTH_DP.dp,
    onLongClick: ((FeedbackKeyBounds?) -> Unit)? = null
) {
    val fontSizeSp = LocalDuoDimensions.current.toolbarFontSp
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    Box(
        modifier = Modifier
            .width(widthDp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = { onClick(boundsHolder.bounds) },
                onLongClick = onLongClick?.let { cb -> { cb(boundsHolder.bounds) } }
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}
