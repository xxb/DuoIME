// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.QuickPin
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.grid.CursorDirection
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.icon.DirectionalPadIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.toFeedbackKeyBounds
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val JOYSTICK_CHIP_WIDTH_DP: Float = 44f
internal const val DIRECTIONAL_ARROW_WIDTH_DP: Float = 44f
internal const val JOYSTICK_ACTIVATION_THRESHOLD_DP: Float = 14f
internal const val JOYSTICK_RELEASE_HYSTERESIS_RATIO: Float = 0.55f
internal const val JOYSTICK_REPEAT_INITIAL_DELAY_MS: Long = 350L
internal const val JOYSTICK_REPEAT_INTERVAL_MS: Long = 55L

internal const val TOOLBAR_ITEM_SPACING_DP: Float = 6f
internal const val TOOLBAR_HORIZONTAL_PADDING_DP: Float = 6f
internal const val TOOLBAR_VERTICAL_PADDING_DP: Float = 2f
internal const val DISMISS_CHIP_WIDTH_DP: Float = 36f
internal const val MIN_SPLIT_CANDIDATE_BUDGET_DP: Float = 156f
private const val MIN_VIABLE_SPLIT_CANDIDATE_DP: Float = 72f
internal const val ISSUE_CHIP_ESTIMATED_WIDTH_DP: Float = 96f
internal const val ICON_PIN_WIDTH_DP: Float = 42f
internal const val SCHEME_PIN_WIDTH_DP: Float = 72f
internal const val VARIANT_PIN_WIDTH_DP: Float = 44f
private const val EXT_BUTTON_MIN_WIDTH_DP: Float = 36f
private const val EXT_BUTTON_CHAR_WIDTH_DP: Float = 8f
private const val EXT_BUTTON_HORIZONTAL_PADDING_DP: Float = 18f
private const val EXT_BADGE_CHAR_WIDTH_DP: Float = 6f
private const val EXT_BADGE_GAP_DP: Float = 4f
private const val EXT_BUTTON_MAX_WIDTH_DP: Float = 92f

/**
 * Grouped 4-way directional arrow extension buttons eligible for collapsing into a single
 * stationary 4-way joystick chip when [DuoToolbar] width is tight.
 */
@Immutable
internal data class ToolbarDirectionalCluster(
    val left: ExtensionToolbarButton,
    val up: ExtensionToolbarButton,
    val down: ExtensionToolbarButton,
    val right: ExtensionToolbarButton
) {
    fun buttonFor(direction: CursorDirection): ExtensionToolbarButton? = when (direction) {
        CursorDirection.LEFT -> left
        CursorDirection.UP -> up
        CursorDirection.DOWN -> down
        CursorDirection.RIGHT -> right
        CursorDirection.NONE -> null
    }
}

/**
 * Ordered, non-scrolling item planned for the middle region of [DuoToolbar].
 */
internal sealed interface ToolbarMiddleItem {
    val estimatedWidthDp: Float

    data class EngineIssue(val tag: String) : ToolbarMiddleItem {
        override val estimatedWidthDp: Float = ISSUE_CHIP_ESTIMATED_WIDTH_DP
    }

    data class Extension(
        val button: ExtensionToolbarButton,
        override val estimatedWidthDp: Float = estimateExtensionButtonWidthDp(button)
    ) : ToolbarMiddleItem

    data class DirectionalJoystick(
        val cluster: ToolbarDirectionalCluster,
        override val estimatedWidthDp: Float = JOYSTICK_CHIP_WIDTH_DP
    ) : ToolbarMiddleItem

    data class Pin(
        val pin: QuickPin,
        override val estimatedWidthDp: Float = estimatePinWidthDp(pin)
    ) : ToolbarMiddleItem
}

internal fun isDirectionalToolbarExtension(button: ExtensionToolbarButton): Boolean {
    if (button.actionType != ExtensionActionType.SEND_KEY) return false
    val keyCode = button.value.trim().toIntOrNull() ?: return false
    return keyCode == KeyCodes.KEYCODE_DPAD_LEFT ||
        keyCode == KeyCodes.KEYCODE_DPAD_UP ||
        keyCode == KeyCodes.KEYCODE_DPAD_DOWN ||
        keyCode == KeyCodes.KEYCODE_DPAD_RIGHT
}

internal fun DuoToolbarState.hasDirectionalButtons(): Boolean = extensionButtons.any(::isDirectionalToolbarExtension)

internal fun DuoToolbarState.showsLeadingLangChipInSplit(): Boolean =
    langKeyPlacement == LangKeyPlacement.TOOLBAR && canToggleLanguage

internal fun DuoToolbarState.hasSplitCandidateControls(): Boolean =
    showsLeadingLangChipInSplit() || hasDirectionalButtons()

internal fun resolveDirectionalKeyDirection(button: ExtensionToolbarButton): CursorDirection? {
    if (button.actionType != ExtensionActionType.SEND_KEY || button.hasLongPressAction) return null
    val keyCode = button.value.trim().toIntOrNull() ?: return null
    return when (keyCode) {
        KeyCodes.KEYCODE_DPAD_LEFT -> CursorDirection.LEFT
        KeyCodes.KEYCODE_DPAD_UP -> CursorDirection.UP
        KeyCodes.KEYCODE_DPAD_DOWN -> CursorDirection.DOWN
        KeyCodes.KEYCODE_DPAD_RIGHT -> CursorDirection.RIGHT
        else -> null
    }
}

/**
 * Pure-JVM middle-slot width estimate for a surface of width [surfaceWidthDp], mirroring the
 * stationary outer controls of [DuoToolbar] (`DrawerIcon` + optional `UnifiedLangModeChip` +
 * optional `DismissKeyboardIcon`).
 */
internal fun resolveToolbarMiddleWidthDp(surfaceWidthDp: Float, state: DuoToolbarState): Float {
    if (!surfaceWidthDp.isFinite()) return surfaceWidthDp
    val showUnifiedLang = state.langKeyPlacement == LangKeyPlacement.TOOLBAR
    var fixed = TOOLBAR_HORIZONTAL_PADDING_DP * 2f + ICON_PIN_WIDTH_DP + TOOLBAR_ITEM_SPACING_DP
    if (showUnifiedLang) {
        fixed += UNIFIED_LANG_CHIP_WIDTH_DP + TOOLBAR_ITEM_SPACING_DP
    }
    if (state.showDismiss) {
        fixed += DISMISS_CHIP_WIDTH_DP + TOOLBAR_ITEM_SPACING_DP
    }
    return (surfaceWidthDp - fixed).coerceAtLeast(0f)
}

/**
 * Resolves the exact subset of [QuickPin]s that fit in the non-scrolling [DuoToolbar] when closed
 * at [surfaceWidthDp], so [dev.duoime.ui.panel.DuoQuickDrawer] automatically surfaces any pin that
 * was dropped due to narrow width.
 */
internal fun resolveFittedToolbarPins(surfaceWidthDp: Float, state: DuoToolbarState): List<QuickPin> {
    val closedState = if (state.drawerOpen) state.copy(drawerOpen = false) else state
    val middleWidth = resolveToolbarMiddleWidthDp(surfaceWidthDp, closedState)
    return planNonScrollingToolbarItems(middleWidth, closedState)
        .filterIsInstance<ToolbarMiddleItem.Pin>()
        .map { it.pin }
}

internal fun estimateExtensionButtonWidthDp(button: ExtensionToolbarButton): Float {
    if (isDirectionalToolbarExtension(button)) {
        return DIRECTIONAL_ARROW_WIDTH_DP
    }
    val chars = dev.duoime.ui.util.countUnicodeCodePoints(button.label).coerceAtLeast(1)
    val badgeWidth = button.resolveLongPressBadge()?.let { badge ->
        dev.duoime.ui.util.countUnicodeCodePoints(badge) * EXT_BADGE_CHAR_WIDTH_DP + EXT_BADGE_GAP_DP
    } ?: 0f
    return (EXT_BUTTON_HORIZONTAL_PADDING_DP + chars * EXT_BUTTON_CHAR_WIDTH_DP + badgeWidth)
        .coerceIn(EXT_BUTTON_MIN_WIDTH_DP, EXT_BUTTON_MAX_WIDTH_DP)
}

internal fun estimatePinWidthDp(pin: QuickPin): Float = when (pin) {
    QuickPin.SCHEME_SWITCH -> SCHEME_PIN_WIDTH_DP
    QuickPin.VARIANT -> VARIANT_PIN_WIDTH_DP
    else -> ICON_PIN_WIDTH_DP
}

private data class DetectedCluster(
    val cluster: ToolbarDirectionalCluster,
    val memberIds: Set<String>,
    val anchorIndex: Int
)

private fun detectDirectionalCluster(buttons: List<ExtensionToolbarButton>): DetectedCluster? {
    val byDirection = HashMap<CursorDirection, ExtensionToolbarButton>(4)
    var anchorIndex = -1
    for ((index, button) in buttons.withIndex()) {
        val dir = resolveDirectionalKeyDirection(button) ?: continue
        if (anchorIndex < 0) anchorIndex = index
        if (dir !in byDirection) {
            byDirection[dir] = button
        }
    }
    val left = byDirection[CursorDirection.LEFT] ?: return null
    val up = byDirection[CursorDirection.UP] ?: return null
    val down = byDirection[CursorDirection.DOWN] ?: return null
    val right = byDirection[CursorDirection.RIGHT] ?: return null
    return DetectedCluster(
        cluster = ToolbarDirectionalCluster(left = left, up = up, down = down, right = right),
        memberIds = setOf(left.id, up.id, down.id, right.id),
        anchorIndex = anchorIndex
    )
}

private fun buildExpandedExtensionItems(buttons: List<ExtensionToolbarButton>): List<ToolbarMiddleItem> =
    buttons.map { ToolbarMiddleItem.Extension(it) }

private fun buildCollapsedExtensionItems(
    buttons: List<ExtensionToolbarButton>,
    detected: DetectedCluster
): List<ToolbarMiddleItem> = buildList {
    var insertedCluster = false
    for ((index, button) in buttons.withIndex()) {
        if (index == detected.anchorIndex && !insertedCluster) {
            add(ToolbarMiddleItem.DirectionalJoystick(detected.cluster))
            insertedCluster = true
        }
        if (button.id !in detected.memberIds) {
            add(ToolbarMiddleItem.Extension(button))
        }
    }
    if (!insertedCluster) {
        add(ToolbarMiddleItem.DirectionalJoystick(detected.cluster))
    }
}

private fun totalWidthDp(items: List<ToolbarMiddleItem>, spacingDp: Float): Float {
    if (items.isEmpty()) return 0f
    var width = 0f
    for ((index, item) in items.withIndex()) {
        if (index > 0) width += spacingDp
        width += item.estimatedWidthDp
    }
    return width
}

/**
 * Pure-JVM deterministic slot planner for the non-scrolling [DuoToolbar] middle region:
 * - Priority order: `engineIssue` -> host `extensionButtons` (folding a 4-way directional cluster
 *   into a single stationary [ToolbarMiddleItem.DirectionalJoystick] when expanded arrows + pins do
 *   not fit) -> capability-gated `pins`.
 * - Never exceeds [availableWidthDp] (unless [availableWidthDp] is infinite/unbounded), ensuring
 *   zero horizontal scroll conflicts with vertical flick chips and the 4-way joystick.
 */
internal fun planNonScrollingToolbarItems(
    availableWidthDp: Float,
    state: DuoToolbarState,
    spacingDp: Float = TOOLBAR_ITEM_SPACING_DP
): List<ToolbarMiddleItem> {
    val issueItems = state.engineIssueTag
        ?.takeIf { it.isNotBlank() }
        ?.let { listOf(ToolbarMiddleItem.EngineIssue(it)) }
        .orEmpty()
    val pinItems = if (state.drawerOpen) {
        emptyList()
    } else {
        state.visibleToolbarPins().map { ToolbarMiddleItem.Pin(it) }
    }
    val expandedExt = buildExpandedExtensionItems(state.extensionButtons)
    val expandedAll = issueItems + expandedExt + pinItems

    if (!availableWidthDp.isFinite() || availableWidthDp <= 0f) {
        return if (availableWidthDp.isInfinite()) expandedAll else emptyList()
    }
    if (totalWidthDp(expandedAll, spacingDp) <= availableWidthDp) {
        return expandedAll
    }

    val detectedCluster = detectDirectionalCluster(state.extensionButtons)
    val preferredExt = if (detectedCluster != null) {
        buildCollapsedExtensionItems(state.extensionButtons, detectedCluster)
    } else {
        expandedExt
    }
    val orderedCandidates = issueItems + preferredExt + pinItems
    return packFittingItems(orderedCandidates, availableWidthDp, spacingDp)
}

private fun packFittingItems(
    candidates: List<ToolbarMiddleItem>,
    availableWidthDp: Float,
    spacingDp: Float
): List<ToolbarMiddleItem> = buildList {
    var used = 0f
    for (item in candidates) {
        val gap = if (isEmpty()) 0f else spacingDp
        if (used + gap + item.estimatedWidthDp <= availableWidthDp) {
            used += gap + item.estimatedWidthDp
            add(item)
        }
    }
}

/**
 * Resolved full-row width plan for [DuoToolbar]:
 * - Primary icon/directional/short chips expand uniformly toward [targetSquareWidthDp] (matching
 *   the rendered inner chip height) via water-filling whenever horizontal budget allows, without
 *   dropping pins or collapsing expanded directional arrows prematurely.
 * - The trailing dismiss button stays slimmer at [DISMISS_CHIP_WIDTH_DP].
 */
internal data class DuoToolbarLayoutPlan(
    val drawerWidthDp: Float,
    val dismissWidthDp: Float,
    val middleItems: List<ToolbarMiddleItem>,
    val targetSquareWidthDp: Float
)

internal fun resolveToolbarTargetSquareWidthDp(toolbarHeightDp: Float): Float {
    if (!toolbarHeightDp.isFinite()) return ICON_PIN_WIDTH_DP
    return (toolbarHeightDp - TOOLBAR_VERTICAL_PADDING_DP * 2f).coerceAtLeast(ICON_PIN_WIDTH_DP)
}

private fun sumAtWaterLevel(mins: List<Float>, targets: List<Float>, level: Float): Float {
    var sum = 0f
    for (i in mins.indices) {
        sum += level.coerceIn(mins[i], targets[i])
    }
    return sum
}

private fun solveWaterLevel(mins: List<Float>, targets: List<Float>, totalBudget: Float): Float {
    val breakpoints = (mins + targets).distinct().sorted()
    var waterLevel = breakpoints.first()
    for (idx in 0 until breakpoints.lastIndex) {
        val low = breakpoints[idx]
        val high = breakpoints[idx + 1]
        if (sumAtWaterLevel(mins, targets, high) < totalBudget) {
            waterLevel = high
            continue
        }
        val activeCount = mins.indices.count { i -> mins[i] <= low && targets[i] >= high }
        val sumLow = sumAtWaterLevel(mins, targets, low)
        return if (activeCount > 0) low + (totalBudget - sumLow) / activeCount else low
    }
    return waterLevel
}

/**
 * Distributes [extraWidthDp] across items with `(mins[i], targets[i])` via water-filling so
 * narrower chips catch up to wider ones first and every flexible chip expands uniformly toward
 * its square target without ever shrinking below `mins[i]` or exceeding `targets[i]`.
 */
internal fun distributeSquareWidths(mins: List<Float>, targets: List<Float>, extraWidthDp: Float): List<Float> {
    if (mins.isEmpty()) return emptyList()
    val normalizedTargets = List(mins.size) { i -> max(mins[i], targets[i]) }
    if (extraWidthDp.isInfinite() && extraWidthDp > 0f) return normalizedTargets
    if (!extraWidthDp.isFinite() || extraWidthDp <= 0f) return mins

    val totalBudget = mins.sum() + extraWidthDp
    if (normalizedTargets.sum() <= totalBudget) return normalizedTargets

    val waterLevel = solveWaterLevel(mins, normalizedTargets, totalBudget)
    return List(mins.size) { i -> waterLevel.coerceIn(mins[i], normalizedTargets[i]) }
}

private fun ToolbarMiddleItem.targetWidthDp(targetSquareDp: Float): Float = when (this) {
    is ToolbarMiddleItem.EngineIssue -> estimatedWidthDp
    is ToolbarMiddleItem.Pin ->
        if (pin == QuickPin.SCHEME_SWITCH) estimatedWidthDp else max(estimatedWidthDp, targetSquareDp)
    is ToolbarMiddleItem.DirectionalJoystick -> max(estimatedWidthDp, targetSquareDp)
    is ToolbarMiddleItem.Extension -> max(estimatedWidthDp, targetSquareDp)
}

private fun ToolbarMiddleItem.withWidthDp(widthDp: Float): ToolbarMiddleItem = when (this) {
    is ToolbarMiddleItem.EngineIssue -> this
    is ToolbarMiddleItem.Pin -> copy(estimatedWidthDp = widthDp)
    is ToolbarMiddleItem.DirectionalJoystick -> copy(estimatedWidthDp = widthDp)
    is ToolbarMiddleItem.Extension -> copy(estimatedWidthDp = widthDp)
}

private fun planClosedToolbarLayout(
    surfaceWidthDp: Float,
    targetSquareDp: Float,
    state: DuoToolbarState,
    spacingDp: Float
): DuoToolbarLayoutPlan {
    val showUnifiedLang = state.langKeyPlacement == LangKeyPlacement.TOOLBAR
    var fixedWithoutDrawer = TOOLBAR_HORIZONTAL_PADDING_DP * 2f + spacingDp
    if (showUnifiedLang) {
        fixedWithoutDrawer += UNIFIED_LANG_CHIP_WIDTH_DP + spacingDp
    }
    if (state.showDismiss) {
        fixedWithoutDrawer += DISMISS_CHIP_WIDTH_DP + spacingDp
    }
    val minMiddleAvailable = when {
        surfaceWidthDp.isInfinite() && surfaceWidthDp > 0f -> Float.POSITIVE_INFINITY
        !surfaceWidthDp.isFinite() || surfaceWidthDp <= 0f -> 0f
        else -> (surfaceWidthDp - fixedWithoutDrawer - ICON_PIN_WIDTH_DP).coerceAtLeast(0f)
    }
    val baseMiddle = planNonScrollingToolbarItems(minMiddleAvailable, state, spacingDp)
    val mins = ArrayList<Float>(1 + baseMiddle.size)
    val targets = ArrayList<Float>(1 + baseMiddle.size)
    mins.add(ICON_PIN_WIDTH_DP)
    targets.add(max(ICON_PIN_WIDTH_DP, targetSquareDp))
    for (item in baseMiddle) {
        mins.add(item.estimatedWidthDp)
        targets.add(item.targetWidthDp(targetSquareDp))
    }
    val extraWidth = when {
        surfaceWidthDp.isInfinite() && surfaceWidthDp > 0f -> Float.POSITIVE_INFINITY
        !surfaceWidthDp.isFinite() || surfaceWidthDp <= 0f -> 0f
        else -> (surfaceWidthDp - fixedWithoutDrawer - ICON_PIN_WIDTH_DP - totalWidthDp(baseMiddle, spacingDp))
            .coerceAtLeast(0f)
    }
    val allocated = distributeSquareWidths(mins = mins, targets = targets, extraWidthDp = extraWidth)
    val expandedMiddle = List(baseMiddle.size) { index ->
        baseMiddle[index].withWidthDp(allocated[index + 1])
    }
    return DuoToolbarLayoutPlan(
        drawerWidthDp = allocated[0],
        dismissWidthDp = DISMISS_CHIP_WIDTH_DP,
        middleItems = expandedMiddle,
        targetSquareWidthDp = targetSquareDp
    )
}

/**
 * Pure-JVM full-row width planner for [DuoToolbar].
 *
 * Keeps the `Drawer` button width locked to the closed-toolbar plan when the quick drawer toggles
 * open so tapping the drawer button never shifts horizontally under the user's thumb.
 */
internal fun planDuoToolbarLayout(
    surfaceWidthDp: Float,
    toolbarHeightDp: Float,
    state: DuoToolbarState,
    spacingDp: Float = TOOLBAR_ITEM_SPACING_DP
): DuoToolbarLayoutPlan {
    val targetSquareDp = resolveToolbarTargetSquareWidthDp(toolbarHeightDp)
    if (!state.drawerOpen) {
        return planClosedToolbarLayout(surfaceWidthDp, targetSquareDp, state, spacingDp)
    }
    val closedPlan = planClosedToolbarLayout(
        surfaceWidthDp = surfaceWidthDp,
        targetSquareDp = targetSquareDp,
        state = state.copy(drawerOpen = false),
        spacingDp = spacingDp
    )
    var fixedOpen = TOOLBAR_HORIZONTAL_PADDING_DP * 2f + closedPlan.drawerWidthDp + spacingDp
    if (state.showDismiss) {
        fixedOpen += DISMISS_CHIP_WIDTH_DP + spacingDp
    }
    val openMiddleAvailable = when {
        surfaceWidthDp.isInfinite() && surfaceWidthDp > 0f -> Float.POSITIVE_INFINITY
        !surfaceWidthDp.isFinite() || surfaceWidthDp <= 0f -> 0f
        else -> (surfaceWidthDp - fixedOpen).coerceAtLeast(0f)
    }
    val baseMiddle = planNonScrollingToolbarItems(openMiddleAvailable, state, spacingDp)
    val extraWidth = when {
        openMiddleAvailable.isInfinite() && openMiddleAvailable > 0f -> Float.POSITIVE_INFINITY
        !openMiddleAvailable.isFinite() || openMiddleAvailable <= 0f -> 0f
        else -> (openMiddleAvailable - totalWidthDp(baseMiddle, spacingDp)).coerceAtLeast(0f)
    }
    val allocatedMiddle = distributeSquareWidths(
        mins = baseMiddle.map { it.estimatedWidthDp },
        targets = baseMiddle.map { it.targetWidthDp(targetSquareDp) },
        extraWidthDp = extraWidth
    )
    val expandedMiddle = List(baseMiddle.size) { index ->
        baseMiddle[index].withWidthDp(allocatedMiddle[index])
    }
    return DuoToolbarLayoutPlan(
        drawerWidthDp = closedPlan.drawerWidthDp,
        dismissWidthDp = DISMISS_CHIP_WIDTH_DP,
        middleItems = expandedMiddle,
        targetSquareWidthDp = targetSquareDp
    )
}

/**
 * Pure-JVM split-header plan for English/ASCII candidate headers:
 * - Optionally pins a leading [UnifiedLangModeChip] (`中/EN`) when `langKeyPlacement == TOOLBAR`
 *   and language toggling is enabled so users can switch languages in one tap without inserting a
 *   delimiter space.
 * - Optionally preserves the trailing directional cluster at the exact stationary widths and
 *   right-edge positions resolved by [planDuoToolbarLayout], folding to a 4-way joystick or
 *   dropping trailing arrows first before falling back to `null` (full-width candidates) when
 *   extremely narrow.
 */
@Immutable
internal data class SplitCandidateTrailingPlan(
    val showLeadingLangChip: Boolean = false,
    val directionalItems: List<ToolbarMiddleItem>,
    val showDismiss: Boolean,
    val dismissWidthDp: Float,
    val targetSquareWidthDp: Float
)

private const val SPLIT_DIVIDER_WIDTH_DP: Float = 1f

@Suppress("LongParameterList")
private fun computeSplitCandidateBudgetDp(
    surfaceWidthDp: Float,
    showLeadingLangChip: Boolean,
    directionalItems: List<ToolbarMiddleItem>,
    showDismiss: Boolean,
    dismissWidthDp: Float,
    spacingDp: Float
): Float {
    if (surfaceWidthDp.isInfinite() && surfaceWidthDp > 0f) return Float.POSITIVE_INFINITY
    if (!surfaceWidthDp.isFinite()) return 0f
    val leadingWidth = if (showLeadingLangChip) {
        TOOLBAR_HORIZONTAL_PADDING_DP + UNIFIED_LANG_CHIP_WIDTH_DP + spacingDp + SPLIT_DIVIDER_WIDTH_DP
    } else {
        0f
    }
    val trailingWidth = if (directionalItems.isNotEmpty()) {
        val dismissWidth = if (showDismiss) spacingDp + dismissWidthDp else 0f
        TOOLBAR_HORIZONTAL_PADDING_DP + totalWidthDp(directionalItems, spacingDp) +
            dismissWidth + spacingDp + SPLIT_DIVIDER_WIDTH_DP
    } else {
        0f
    }
    return surfaceWidthDp - leadingWidth - trailingWidth
}

private fun extractPlannedDirectionalItems(
    closedPlan: DuoToolbarLayoutPlan,
    closedState: DuoToolbarState
): List<ToolbarMiddleItem> {
    val planned = closedPlan.middleItems.filter { item ->
        item is ToolbarMiddleItem.DirectionalJoystick ||
            (item is ToolbarMiddleItem.Extension && isDirectionalToolbarExtension(item.button))
    }
    if (planned.isNotEmpty()) return planned
    val cluster = detectDirectionalCluster(closedState.extensionButtons)?.cluster ?: return emptyList()
    return listOf(ToolbarMiddleItem.DirectionalJoystick(cluster, JOYSTICK_CHIP_WIDTH_DP))
}

@Suppress("LongParameterList")
private fun fitSplitDirectionalItems(
    surfaceWidthDp: Float,
    showLeadingLangChip: Boolean,
    initialItems: List<ToolbarMiddleItem>,
    closedState: DuoToolbarState,
    dismissWidthDp: Float,
    spacingDp: Float
): List<ToolbarMiddleItem> {
    if (initialItems.isEmpty()) return emptyList()
    var items = initialItems
    val initialBudget = computeSplitCandidateBudgetDp(
        surfaceWidthDp = surfaceWidthDp,
        showLeadingLangChip = showLeadingLangChip,
        directionalItems = items,
        showDismiss = closedState.showDismiss,
        dismissWidthDp = dismissWidthDp,
        spacingDp = spacingDp
    )
    if (initialBudget < MIN_SPLIT_CANDIDATE_BUDGET_DP &&
        items.none { it is ToolbarMiddleItem.DirectionalJoystick }
    ) {
        detectDirectionalCluster(closedState.extensionButtons)?.let { detected ->
            items = listOf(ToolbarMiddleItem.DirectionalJoystick(detected.cluster, JOYSTICK_CHIP_WIDTH_DP))
        }
    }
    val foldedBudget = computeSplitCandidateBudgetDp(
        surfaceWidthDp = surfaceWidthDp,
        showLeadingLangChip = showLeadingLangChip,
        directionalItems = items,
        showDismiss = closedState.showDismiss,
        dismissWidthDp = dismissWidthDp,
        spacingDp = spacingDp
    )
    return if (foldedBudget < MIN_VIABLE_SPLIT_CANDIDATE_DP && showLeadingLangChip) {
        emptyList()
    } else {
        items
    }
}

internal fun planSplitCandidateTrailingToolbar(
    surfaceWidthDp: Float,
    toolbarHeightDp: Float,
    state: DuoToolbarState,
    spacingDp: Float = TOOLBAR_ITEM_SPACING_DP
): SplitCandidateTrailingPlan? {
    val closedState = if (state.drawerOpen) state.copy(drawerOpen = false) else state
    val showLeadingLangChip = closedState.showsLeadingLangChipInSplit()
    val hasDirections = closedState.hasDirectionalButtons()
    if (!showLeadingLangChip && !hasDirections) return null
    val closedPlan = planDuoToolbarLayout(
        surfaceWidthDp = surfaceWidthDp,
        toolbarHeightDp = toolbarHeightDp,
        state = closedState,
        spacingDp = spacingDp
    )
    var directionalItems = if (hasDirections) {
        extractPlannedDirectionalItems(closedPlan, closedState)
    } else {
        emptyList()
    }
    if (!showLeadingLangChip && directionalItems.isEmpty()) return null
    if (surfaceWidthDp.isFinite()) {
        directionalItems = fitSplitDirectionalItems(
            surfaceWidthDp = surfaceWidthDp,
            showLeadingLangChip = showLeadingLangChip,
            initialItems = directionalItems,
            closedState = closedState,
            dismissWidthDp = closedPlan.dismissWidthDp,
            spacingDp = spacingDp
        )
        val finalBudget = computeSplitCandidateBudgetDp(
            surfaceWidthDp = surfaceWidthDp,
            showLeadingLangChip = showLeadingLangChip,
            directionalItems = directionalItems,
            showDismiss = directionalItems.isNotEmpty() && closedState.showDismiss,
            dismissWidthDp = closedPlan.dismissWidthDp,
            spacingDp = spacingDp
        )
        if (finalBudget < MIN_VIABLE_SPLIT_CANDIDATE_DP) return null
    }
    return SplitCandidateTrailingPlan(
        showLeadingLangChip = showLeadingLangChip,
        directionalItems = directionalItems,
        showDismiss = directionalItems.isNotEmpty() && closedState.showDismiss,
        dismissWidthDp = closedPlan.dismissWidthDp,
        targetSquareWidthDp = closedPlan.targetSquareWidthDp
    )
}

/**
 * Resolves a cardinal direction from pointer displacement `(dxPx, dyPx)` past [thresholdPx].
 */
internal fun resolveJoystickDirection(dxPx: Float, dyPx: Float, thresholdPx: Float): CursorDirection {
    if (!dxPx.isFinite() || !dyPx.isFinite() || !thresholdPx.isFinite() || thresholdPx <= 0f) {
        return CursorDirection.NONE
    }
    val absDx = abs(dxPx)
    val absDy = abs(dyPx)
    if (max(absDx, absDy) < thresholdPx) return CursorDirection.NONE
    return if (absDx >= absDy) {
        if (dxPx < 0f) CursorDirection.LEFT else CursorDirection.RIGHT
    } else {
        if (dyPx < 0f) CursorDirection.UP else CursorDirection.DOWN
    }
}

internal data class DirectionalJoystickDispatch(
    val clusterRef: State<ToolbarDirectionalCluster>,
    val callbacksRef: State<DuoHostAccessoryBarCallbacks>,
    val boundsProvider: () -> FeedbackKeyBounds?
)

internal data class DirectionalJoystickTiming(
    val initialDelayMs: Long = JOYSTICK_REPEAT_INITIAL_DELAY_MS,
    val repeatIntervalMs: Long = JOYSTICK_REPEAT_INTERVAL_MS
)

/**
 * Pure-JVM pointer & hold-to-repeat state machine for [DirectionalJoystickChip]:
 * - Press & push in any cardinal direction past `thresholdPx` emits 1 immediate step and starts
 *   hold-to-repeat (`350ms` initial delay, `55ms` interval).
 * - Steering into another cardinal direction while holding immediately switches direction and
 *   emits a step; returning inside `thresholdPx * 0.55f` pauses repeat until pushed again.
 */
internal class DirectionalJoystickController(
    private val scope: CoroutineScope,
    private val dispatch: DirectionalJoystickDispatch,
    val pressedState: MutableState<Boolean>,
    val activeDirectionState: MutableState<CursorDirection>,
    private val timing: DirectionalJoystickTiming = DirectionalJoystickTiming()
) {
    var activePointerId: Long? = null
        private set

    private var downPosition: Offset = Offset.Zero
    private var repeatJob: Job? = null

    fun processPointerChange(change: PointerInputChange, thresholdPx: Float) {
        val pid = change.id.value
        if (change.isConsumed) {
            if (activePointerId == pid) cancel()
            return
        }
        if (change.pressed && !change.previousPressed) {
            if (activePointerId != null) return
            activePointerId = pid
            downPosition = change.position
            pressedState.value = true
            activeDirectionState.value = CursorDirection.NONE
            change.consume()
            return
        }
        if (activePointerId != pid) return
        change.consume()
        if (!change.pressed) {
            cancel()
            return
        }
        handleMove(change.position, thresholdPx)
    }

    fun emitSingleStep(direction: CursorDirection) {
        val button = dispatch.clusterRef.value.buttonFor(direction) ?: return
        val key = FeedbackKey(
            KeyAction.Custom(button.id),
            button.label,
            FeedbackZone.TOOLBAR,
            dispatch.boundsProvider()
        )
        val callbacks = dispatch.callbacksRef.value
        callbacks.onKeyPressDown(key)
        callbacks.onButtonClick(button)
    }

    fun cancel() {
        repeatJob?.cancel()
        repeatJob = null
        activePointerId = null
        pressedState.value = false
        activeDirectionState.value = CursorDirection.NONE
    }

    private fun handleMove(position: Offset, thresholdPx: Float) {
        if (!thresholdPx.isFinite() || thresholdPx <= 0f) return
        val dx = position.x - downPosition.x
        val dy = position.y - downPosition.y
        val current = activeDirectionState.value
        if (current != CursorDirection.NONE && max(abs(dx), abs(dy)) < thresholdPx * JOYSTICK_RELEASE_HYSTERESIS_RATIO) {
            repeatJob?.cancel()
            repeatJob = null
            activeDirectionState.value = CursorDirection.NONE
            return
        }
        val resolved = resolveJoystickDirection(dx, dy, thresholdPx)
        if (resolved != CursorDirection.NONE && resolved != current) {
            engageDirection(resolved)
        }
    }

    private fun engageDirection(direction: CursorDirection) {
        repeatJob?.cancel()
        activeDirectionState.value = direction
        emitSingleStep(direction)
        val initialButton = dispatch.clusterRef.value.buttonFor(direction) ?: return
        if (!initialButton.repeatable) return
        val pid = activePointerId ?: return
        repeatJob = scope.launch {
            delay(timing.initialDelayMs)
            while (isActive && activePointerId == pid && activeDirectionState.value == direction) {
                val button = dispatch.clusterRef.value.buttonFor(direction) ?: break
                if (!button.repeatable) break
                val key = FeedbackKey(
                    KeyAction.Custom(button.id),
                    button.label,
                    FeedbackZone.TOOLBAR,
                    dispatch.boundsProvider()
                )
                val callbacks = dispatch.callbacksRef.value
                callbacks.onKeyRepeat(key)
                callbacks.onButtonClick(button)
                delay(timing.repeatIntervalMs)
            }
        }
    }
}

@Immutable
internal data class DirectionalJoystickAccessibilitySpec(
    val description: String,
    val leftLabel: String,
    val upLabel: String,
    val downLabel: String,
    val rightLabel: String
)

internal fun SemanticsPropertyReceiver.applyDirectionalJoystickSemantics(
    spec: DirectionalJoystickAccessibilitySpec,
    onStep: (CursorDirection) -> Unit
) {
    role = Role.Button
    contentDescription = spec.description
    onClick(label = spec.rightLabel) {
        onStep(CursorDirection.RIGHT)
        true
    }
    customActions = listOf(
        CustomAccessibilityAction(label = spec.leftLabel) {
            onStep(CursorDirection.LEFT)
            true
        },
        CustomAccessibilityAction(label = spec.upLabel) {
            onStep(CursorDirection.UP)
            true
        },
        CustomAccessibilityAction(label = spec.downLabel) {
            onStep(CursorDirection.DOWN)
            true
        },
        CustomAccessibilityAction(label = spec.rightLabel) {
            onStep(CursorDirection.RIGHT)
            true
        }
    )
}

@Composable
internal fun DirectionalJoystickChip(
    cluster: ToolbarDirectionalCluster,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier,
    widthDp: Dp = JOYSTICK_CHIP_WIDTH_DP.dp
) {
    val density = LocalDensity.current
    val dimensions = LocalDuoDimensions.current
    val thresholdPx = with(density) { JOYSTICK_ACTIVATION_THRESHOLD_DP.dp.toPx() }
    val scope = rememberCoroutineScope()
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val currentCluster = rememberUpdatedState(cluster)
    val currentCallbacks = rememberUpdatedState(callbacks)
    val pressedState = remember { mutableStateOf(false) }
    val activeDirectionState = remember { mutableStateOf(CursorDirection.NONE) }

    val controller = remember(scope) {
        DirectionalJoystickController(
            scope = scope,
            dispatch = DirectionalJoystickDispatch(
                clusterRef = currentCluster,
                callbacksRef = currentCallbacks,
                boundsProvider = { boundsHolder.bounds }
            ),
            pressedState = pressedState,
            activeDirectionState = activeDirectionState
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.cancel() }
    }

    val a11ySpec = DirectionalJoystickAccessibilitySpec(
        description = duoString(DuoStringKey.DUO_TOOLBAR_DIRECTION_PAD),
        leftLabel = duoString(DuoStringKey.DUO_TOOLBAR_DIRECTION_LEFT),
        upLabel = duoString(DuoStringKey.DUO_TOOLBAR_DIRECTION_UP),
        downLabel = duoString(DuoStringKey.DUO_TOOLBAR_DIRECTION_DOWN),
        rightLabel = duoString(DuoStringKey.DUO_TOOLBAR_DIRECTION_RIGHT)
    )
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val activeDir = activeDirectionState.value
    val isEngaged = activeDir != CursorDirection.NONE
    val shape = RoundedCornerShape(8.dp)
    val bg = when {
        isEngaged -> colors.chipSelectedBackground
        pressedState.value -> colors.actionKeyPressedBackground
        else -> colors.chipBackground
    }
    val fg = if (isEngaged) colors.chipSelectedText else colors.chipText
    Box(
        modifier = modifier
            .width(widthDp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(bg)
            .einkBorder(isEink, colors.keyBorder, shape)
            .focusable()
            .semantics(mergeDescendants = true) {
                applyDirectionalJoystickSemantics(a11ySpec, controller::emitSingleStep)
            }
            .pointerInput(controller, thresholdPx) {
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                controller.processPointerChange(change, thresholdPx)
                            }
                        }
                    }
                } finally {
                    controller.cancel()
                }
            }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isEngaged) {
            BasicText(
                text = activeDir.symbol,
                maxLines = 1,
                style = TextStyle(
                    color = fg,
                    fontSize = (dimensions.toolbarFontSp + 2f).sp,
                    fontWeight = FontWeight.Bold
                )
            )
        } else {
            DirectionalPadIcon(tint = fg)
        }
    }
}
