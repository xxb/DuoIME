// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.util.countCodePoints
import kotlin.math.abs

/**
 * Semantic candidate-selection navigation actions dispatched into `KeyboardController.dispatchNav`.
 *
 * All actions are active ONLY while candidate selection is active (`isSelectionActive == true`).
 * When idle or on a suppressed panel, dispatch passes through without mutating keyboard state.
 */
public sealed interface CandidateNavAction {
    /** Whether holding a hardware key mapped to this action may dispatch key repeats. */
    public val isRepeatable: Boolean
        get() = when (this) {
            MoveLeft,
            MoveRight,
            MoveUp,
            MoveDown,
            PagePrev,
            PageNext,
            is SubPageStep,
            Backspace -> true
            CommitHighlighted,
            Cancel,
            Expand,
            Collapse,
            ToggleExpand -> false
        }

    /** Move highlight one item backward in the candidate window. */
    public data object MoveLeft : CandidateNavAction

    /** Move highlight one item forward (prefetching additional pages as needed). */
    public data object MoveRight : CandidateNavAction

    /** Move highlight one visual row up in the expanded grid, or collapse when already on row 0. */
    public data object MoveUp : CandidateNavAction

    /** Expand the multi-row candidate panel when collapsed, or move one visual row down when expanded. */
    public data object MoveDown : CandidateNavAction

    /** Jump to the previous engine candidate page. */
    public data object PagePrev : CandidateNavAction

    /** Jump to the next engine candidate page. */
    public data object PageNext : CandidateNavAction

    /** Step highlight backward or forward by [step] candidates within the multi-page window. */
    public data class SubPageStep(
        public val forward: Boolean,
        public val step: Int = DEFAULT_SUB_PAGE_STEP
    ) : CandidateNavAction {
        init {
            require(step > 0) { "SubPageStep.step must be positive, got $step" }
        }

        public companion object {
            public const val DEFAULT_SUB_PAGE_STEP: Int = 5
        }
    }

    /** Commit the currently highlighted candidate (or flush raw preedit when no candidates exist). */
    public data object CommitHighlighted : CandidateNavAction

    /** Cancel the active composition or handwriting candidate session without committing. */
    public data object Cancel : CandidateNavAction

    /** Delete the previous composing unit (or undo the last handwriting stroke). */
    public data object Backspace : CandidateNavAction

    /** Expand the multi-row candidate grid panel. */
    public data object Expand : CandidateNavAction

    /** Collapse the multi-row candidate grid panel while keeping active composition. */
    public data object Collapse : CandidateNavAction

    /** Toggle the multi-row candidate grid panel open or closed. */
    public data object ToggleExpand : CandidateNavAction
}

/**
 * Composing-only hardware/gamepad keymap mapping Android `KeyEvent.KEYCODE_*` integers to
 * semantic [CandidateNavAction]s.
 *
 * Use [DEFAULT] for standard handheld/controller bindings, [withOverrides] / [without] to customize
 * individual keys, or [NONE] to disable gamepad interception completely.
 */
public data class GamepadKeymap(
    public val bindings: Map<Int, CandidateNavAction>
) {
    public val isEmpty: Boolean
        get() = bindings.isEmpty()

    public fun resolve(keyCode: Int): CandidateNavAction? = bindings[keyCode]

    /**
     * Returns a new [GamepadKeymap] applying [overrides]. Entries mapped to `null` remove the
     * corresponding key binding; non-null entries add or replace the binding.
     */
    public fun withOverrides(overrides: Map<Int, CandidateNavAction?>): GamepadKeymap {
        if (overrides.isEmpty()) return this
        val next = LinkedHashMap(bindings)
        for ((keyCode, action) in overrides) {
            if (action == null) {
                next.remove(keyCode)
            } else {
                next[keyCode] = action
            }
        }
        return GamepadKeymap(next)
    }

    /** Returns a new [GamepadKeymap] with [keyCodes] unbound. */
    public fun without(vararg keyCodes: Int): GamepadKeymap {
        if (keyCodes.isEmpty() || bindings.isEmpty()) return this
        val next = LinkedHashMap(bindings)
        for (keyCode in keyCodes) {
            next.remove(keyCode)
        }
        return GamepadKeymap(next)
    }

    public companion object {
        /** Disables all gamepad candidate-navigation interception. */
        public val NONE: GamepadKeymap = GamepadKeymap(emptyMap())

        /**
         * Standard composing-only handheld/gamepad navigation bindings:
         * - D-pad: 2D candidate highlight & expand/collapse
         * - `BUTTON_A` / `DPAD_CENTER`: commit highlighted candidate
         * - `BUTTON_B`: cancel active composition
         * - `BUTTON_X`: backspace
         * - `BUTTON_Y`: toggle expanded candidate grid
         * - `BUTTON_L1` / `PAGE_UP` & `BUTTON_R1` / `PAGE_DOWN`: page prev/next
         * - `BUTTON_L2` & `BUTTON_R2`: sub-page step backward/forward
         */
        public val DEFAULT: GamepadKeymap = GamepadKeymap(
            mapOf(
                KeyCodes.KEYCODE_DPAD_LEFT to CandidateNavAction.MoveLeft,
                KeyCodes.KEYCODE_DPAD_RIGHT to CandidateNavAction.MoveRight,
                KeyCodes.KEYCODE_DPAD_UP to CandidateNavAction.MoveUp,
                KeyCodes.KEYCODE_DPAD_DOWN to CandidateNavAction.MoveDown,
                KeyCodes.KEYCODE_DPAD_CENTER to CandidateNavAction.CommitHighlighted,
                KeyCodes.KEYCODE_BUTTON_A to CandidateNavAction.CommitHighlighted,
                KeyCodes.KEYCODE_BUTTON_B to CandidateNavAction.Cancel,
                KeyCodes.KEYCODE_BUTTON_X to CandidateNavAction.Backspace,
                KeyCodes.KEYCODE_BUTTON_Y to CandidateNavAction.ToggleExpand,
                KeyCodes.KEYCODE_BUTTON_L1 to CandidateNavAction.PagePrev,
                KeyCodes.KEYCODE_PAGE_UP to CandidateNavAction.PagePrev,
                KeyCodes.KEYCODE_BUTTON_R1 to CandidateNavAction.PageNext,
                KeyCodes.KEYCODE_PAGE_DOWN to CandidateNavAction.PageNext,
                KeyCodes.KEYCODE_BUTTON_L2 to CandidateNavAction.SubPageStep(forward = false),
                KeyCodes.KEYCODE_BUTTON_R2 to CandidateNavAction.SubPageStep(forward = true)
            )
        )
    }
}

/**
 * Host-owned modifier key state (held or sticky-locked by an embedder/terminal chrome).
 *
 * When [anyActive] is `true`, key presses bypass IME composition and emit direct
 * `InputSink.sendKey(keyCode, metaState)` events combining [toAndroidMetaState] with any
 * key-inherent modifier bits.
 */
public data class HostModifiers(
    public val ctrl: Boolean = false,
    public val alt: Boolean = false,
    public val shift: Boolean = false,
    public val meta: Boolean = false
) {
    public val hasChordModifier: Boolean
        get() = ctrl || alt || meta

    public val anyActive: Boolean
        get() = ctrl || alt || shift || meta

    /** Combines two [HostModifiers] states using logical OR per modifier key. */
    public fun merge(other: HostModifiers): HostModifiers = HostModifiers(
        ctrl = ctrl || other.ctrl,
        alt = alt || other.alt,
        shift = shift || other.shift,
        meta = meta || other.meta
    )

    /** Converts active flags into Android `KeyEvent.META_*_ON` bitmask constants. */
    public fun toAndroidMetaState(): Int {
        var state = 0
        if (ctrl) state = state or KeyCodes.META_CTRL_ON
        if (alt) state = state or KeyCodes.META_ALT_ON
        if (shift) state = state or KeyCodes.META_SHIFT_ON
        if (meta) state = state or KeyCodes.META_META_ON
        return state
    }

    public companion object {
        public val NONE: HostModifiers = HostModifiers()
    }
}

/**
 * Sticky state for a single software modifier key exposed in a host accessory bar.
 */
public enum class ExtensionModifierLatch {
    OFF,
    ONE_SHOT,
    LOCKED;

    public val isActive: Boolean
        get() = this != OFF
}

/**
 * Pure-JVM sticky modifier latch state shared across controller logic and accessory bar UI.
 */
public data class ExtensionModifierState(
    public val ctrl: ExtensionModifierLatch = ExtensionModifierLatch.OFF,
    public val alt: ExtensionModifierLatch = ExtensionModifierLatch.OFF,
    public val shift: ExtensionModifierLatch = ExtensionModifierLatch.OFF,
    public val meta: ExtensionModifierLatch = ExtensionModifierLatch.OFF
) {
    public val anyActive: Boolean
        get() = ctrl.isActive || alt.isActive || shift.isActive || meta.isActive

    /** Returns the [ExtensionModifierLatch] for `"ctrl"`, `"alt"`, `"shift"`, or `"meta"`. */
    public fun latchOf(modifier: String): ExtensionModifierLatch = when (modifier.trim().lowercase()) {
        "ctrl" -> ctrl
        "alt" -> alt
        "shift" -> shift
        "meta" -> meta
        else -> ExtensionModifierLatch.OFF
    }

    /** Projects active one-shot and locked flags onto [HostModifiers]. */
    public fun toHostModifiers(): HostModifiers = HostModifiers(
        ctrl = ctrl.isActive,
        alt = alt.isActive,
        shift = shift.isActive,
        meta = meta.isActive
    )

    /** Applies a tap transition (`OFF -> ONE_SHOT`, `ONE_SHOT -> LOCKED` on double-tap or `OFF`). */
    public fun tap(modifier: String, withinDoubleTapWindow: Boolean = false): ExtensionModifierState =
        withModifier(modifier) { current ->
            when (current) {
                ExtensionModifierLatch.OFF -> ExtensionModifierLatch.ONE_SHOT
                ExtensionModifierLatch.ONE_SHOT ->
                    if (withinDoubleTapWindow) ExtensionModifierLatch.LOCKED else ExtensionModifierLatch.OFF
                ExtensionModifierLatch.LOCKED -> ExtensionModifierLatch.OFF
            }
        }

    /** Toggles sticky lock on long press (`LOCKED -> OFF`, otherwise `LOCKED`). */
    public fun longPress(modifier: String): ExtensionModifierState = withModifier(modifier) { current ->
        if (current == ExtensionModifierLatch.LOCKED) {
            ExtensionModifierLatch.OFF
        } else {
            ExtensionModifierLatch.LOCKED
        }
    }

    /** Clears all [ExtensionModifierLatch.ONE_SHOT] flags while keeping [ExtensionModifierLatch.LOCKED]. */
    public fun clearOneShots(): ExtensionModifierState = ExtensionModifierState(
        ctrl = clearOneShotLatch(ctrl),
        alt = clearOneShotLatch(alt),
        shift = clearOneShotLatch(shift),
        meta = clearOneShotLatch(meta)
    )

    private fun clearOneShotLatch(latch: ExtensionModifierLatch): ExtensionModifierLatch =
        if (latch == ExtensionModifierLatch.ONE_SHOT) ExtensionModifierLatch.OFF else latch

    private fun withModifier(
        modifier: String,
        transform: (ExtensionModifierLatch) -> ExtensionModifierLatch
    ): ExtensionModifierState = when (modifier.trim().lowercase()) {
        "ctrl" -> copy(ctrl = transform(ctrl))
        "alt" -> copy(alt = transform(alt))
        "shift" -> copy(shift = transform(shift))
        "meta" -> copy(meta = transform(meta))
        else -> this
    }

    public companion object {
        public val NONE: ExtensionModifierState = ExtensionModifierState()
    }
}

/**
 * Resolved 2D cell placement for a single candidate item inside the expanded multi-row grid.
 */
public data class CandidateGridCell(
    public val index: Int,
    public val row: Int,
    public val startColumn: Int,
    public val span: Int
)

/**
 * Pure-JVM 2D candidate grid geometry shared between `:keyboard-ui`'s `DuoCandidatePanel` and
 * `:duoime-embed`'s 2D vertical candidate navigation (`MoveUp` / `MoveDown`).
 */
public object CandidateGridGeometry {
    private const val T9_GRID_COLUMNS: Int = 4
    private const val FULL_WIDTH_GRID_COLUMNS: Int = 5
    private const val SHORT_CODEPOINTS_MAX: Int = 2
    private const val MEDIUM_CODEPOINTS_MAX: Int = 5
    private const val LONG_CODEPOINTS_MAX: Int = 7

    /** Returns `4` when T9 left rail is visible beside the grid, or `5` for full-width layouts. */
    public fun resolveColumns(hasT9Rail: Boolean): Int = if (hasT9Rail) T9_GRID_COLUMNS else FULL_WIDTH_GRID_COLUMNS

    /**
     * Resolves the column span for [text] measured by Unicode code points so short words pack
     * tightly while longer phrases expand smoothly without clipping.
     */
    public fun resolveItemSpan(text: String, columns: Int): Int {
        val safeColumns = columns.coerceAtLeast(1)
        val codePoints = countCodePoints(text)
        val desired = when {
            codePoints <= SHORT_CODEPOINTS_MAX -> 1
            codePoints <= MEDIUM_CODEPOINTS_MAX -> 2
            codePoints <= LONG_CODEPOINTS_MAX -> 3
            else -> safeColumns
        }
        return desired.coerceIn(1, safeColumns)
    }

    /** Packs [texts] into visual grid rows matching `LazyVerticalGrid` dynamic-span placement. */
    public fun layoutCells(texts: List<String>, columns: Int): List<CandidateGridCell> {
        if (texts.isEmpty()) return emptyList()
        val safeColumns = columns.coerceAtLeast(1)
        val cells = ArrayList<CandidateGridCell>(texts.size)
        var row = 0
        var col = 0
        for (index in texts.indices) {
            val span = resolveItemSpan(texts[index], safeColumns)
            if (col > 0 && col + span > safeColumns) {
                row++
                col = 0
            }
            cells.add(CandidateGridCell(index = index, row = row, startColumn = col, span = span))
            col += span
            if (col >= safeColumns) {
                row++
                col = 0
            }
        }
        return cells
    }

    /**
     * Resolves the target candidate index when moving vertically by [deltaRows] (`-1` up, `+1`
     * down) from [currentIndex] inside a [columns]-wide dynamic-span grid. Returns `null` when
     * moving past the top or bottom row boundary.
     */
    public fun resolveVerticalTarget(texts: List<String>, currentIndex: Int, deltaRows: Int, columns: Int): Int? {
        if (texts.isEmpty() || deltaRows == 0 || currentIndex !in texts.indices) return null
        val cells = layoutCells(texts, columns)
        val current = cells[currentIndex]
        val targetRow = current.row + deltaRows
        if (targetRow < 0) return null
        val currentCenterX2 = current.startColumn * 2 + current.span
        var bestIndex: Int? = null
        var bestDistance = Int.MAX_VALUE
        for (cell in cells) {
            if (cell.row < targetRow) continue
            if (cell.row > targetRow) break
            val distance = abs((cell.startColumn * 2 + cell.span) - currentCenterX2)
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = cell.index
            }
        }
        return bestIndex
    }
}
