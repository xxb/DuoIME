// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.policy

import dev.duoime.core.DuoImeCoreInfo

/**
 * Classification of a connected Android display.
 * [BUILT_IN], wired [EXTERNAL], and [WIRELESS] displays are eligible peer displays for
 * cross-screen IME routing, while [VIRTUAL] and [PRESENTATION_ONLY] sinks stay excluded.
 */
public enum class DisplayKind {
    BUILT_IN,
    EXTERNAL,
    WIRELESS,
    VIRTUAL,
    PRESENTATION_ONLY;

    public val isEligiblePeer: Boolean
        get() = this == BUILT_IN || this == EXTERNAL || this == WIRELESS
}

/**
 * Platform-neutral description of a display inspected by [DisplayPlacementPolicy].
 */
public data class DisplayCandidate(
    val displayId: Int,
    val kind: DisplayKind,
    val isOn: Boolean,
    val widthPx: Int = 0,
    val heightPx: Int = 0
)

/**
 * Immutable input snapshot evaluated by [DisplayPlacementPolicy.resolve].
 * Password fields remain eligible for opposite-display overlays (and fall back cleanly via
 * [PlacementReason.OVERLAY_HIDDEN_BY_HOST], [PlacementReason.PER_APP_INLINE_OVERRIDE], or
 * [PlacementReason.USER_SWAPPED_TO_SAME_SCREEN]), while password privacy lockouts are enforced
 * via `EditorContext`.
 */
public data class DisplayPlacementInput(
    val displays: List<DisplayCandidate>,
    val sourceDisplayId: Int,
    val hasOverlayPermission: Boolean,
    val systemImePin: Boolean? = null,
    val perAppInlineOverride: Boolean = false,
    val swapToSameScreen: Boolean = false,
    val overlayHiddenByHost: Boolean = false,
    val apiLevel: Int = DisplayPlacementPolicy.MIN_OVERLAY_API_LEVEL,
    val heightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    val auxiliarySessionSwapped: Boolean = false
)

/**
 * Auditable reason explaining why a particular placement decision was chosen.
 */
public enum class PlacementReason {
    OPPOSITE_DISPLAY,
    API_BELOW_30,
    NO_OVERLAY_PERMISSION,
    SYSTEM_IME_PIN_ACTIVE,
    PER_APP_INLINE_OVERRIDE,
    USER_SWAPPED_TO_SAME_SCREEN,
    AUXILIARY_DISPLAY_DEFAULT_INLINE,
    OVERLAY_HIDDEN_BY_HOST,
    NO_ELIGIBLE_OPPOSITE_DISPLAY
}

/**
 * Output of [DisplayPlacementPolicy.resolve].
 */
public sealed interface PlacementDecision {
    public val reason: PlacementReason
    public val warnSystemImePin: Boolean

    public data class Inline(
        override val reason: PlacementReason,
        override val warnSystemImePin: Boolean = false
    ) : PlacementDecision

    public data class Overlay(
        val targetDisplayId: Int,
        val heightFraction: Float,
        override val reason: PlacementReason = PlacementReason.OPPOSITE_DISPLAY,
        override val warnSystemImePin: Boolean = false
    ) : PlacementDecision
}

/**
 * Pure dual-screen keyboard placement policy.
 * Never hard-codes display IDs (such as 0 or 2) and degrades safely to [PlacementDecision.Inline]
 * whenever overlay rendering is unsupported, blocked, restricted, or lacks an active built-in peer display.
 */
public object DisplayPlacementPolicy {
    public const val MIN_OVERLAY_API_LEVEL: Int = 30
    public const val MIN_HEIGHT_FRACTION: Float = DuoImeCoreInfo.MIN_OVERLAY_HEIGHT_FRACTION
    public const val MAX_HEIGHT_FRACTION: Float = DuoImeCoreInfo.MAX_OVERLAY_HEIGHT_FRACTION
    public const val DEFAULT_HEIGHT_FRACTION: Float = 0.75f

    public fun clampHeightFraction(fraction: Float): Float {
        if (!fraction.isFinite()) return DEFAULT_HEIGHT_FRACTION
        return fraction.coerceIn(MIN_HEIGHT_FRACTION, MAX_HEIGHT_FRACTION)
    }

    public fun selectOppositePeer(displays: List<DisplayCandidate>, sourceDisplayId: Int): DisplayCandidate? {
        val source = displays.firstOrNull { it.displayId == sourceDisplayId }
        if (source != null && !source.kind.isEligiblePeer) {
            return null
        }
        return if (source == null || source.kind == DisplayKind.BUILT_IN) {
            displays
                .filter { it.displayId != sourceDisplayId && it.isOn && it.kind.isEligiblePeer }
                .minByOrNull { peerKindPriority(it.kind) }
        } else {
            displays.firstOrNull {
                it.displayId != sourceDisplayId && it.isOn && it.kind == DisplayKind.BUILT_IN
            }
        }
    }

    public fun isBuiltInDualTopology(displays: List<DisplayCandidate>, sourceDisplayId: Int): Boolean {
        val source = displays.firstOrNull { it.displayId == sourceDisplayId }
        if (source != null && source.kind != DisplayKind.BUILT_IN) {
            return false
        }
        return selectOppositePeer(displays, sourceDisplayId)?.kind == DisplayKind.BUILT_IN
    }

    public fun resolve(input: DisplayPlacementInput): PlacementDecision {
        val source = input.displays.firstOrNull { it.displayId == input.sourceDisplayId }
        if (source != null && !source.kind.isEligiblePeer) {
            return PlacementDecision.Inline(
                reason = PlacementReason.NO_ELIGIBLE_OPPOSITE_DISPLAY,
                warnSystemImePin = false
            )
        }

        val hardInlineFallback = resolveHardInlineFallback(input)
        if (hardInlineFallback != null) return hardInlineFallback

        val target = selectOppositePeer(input.displays, input.sourceDisplayId)
        val isAuxiliary = target != null && (
            source?.kind.isAuxiliaryKind() || target.kind.isAuxiliaryKind()
            )
        return if (isAuxiliary) {
            resolveAuxiliaryDecision(input = input, source = source, target = target)
        } else {
            resolveBuiltInDecision(input = input, target = target)
        }
    }

    private fun resolveHardInlineFallback(input: DisplayPlacementInput): PlacementDecision.Inline? = when {
        input.apiLevel < MIN_OVERLAY_API_LEVEL ->
            PlacementDecision.Inline(reason = PlacementReason.API_BELOW_30)
        !input.hasOverlayPermission ->
            PlacementDecision.Inline(reason = PlacementReason.NO_OVERLAY_PERMISSION)
        input.systemImePin == true ->
            PlacementDecision.Inline(
                reason = PlacementReason.SYSTEM_IME_PIN_ACTIVE,
                warnSystemImePin = true
            )
        input.perAppInlineOverride ->
            PlacementDecision.Inline(reason = PlacementReason.PER_APP_INLINE_OVERRIDE)
        else -> null
    }

    private fun resolveBuiltInDecision(input: DisplayPlacementInput, target: DisplayCandidate?): PlacementDecision =
        when {
            input.swapToSameScreen ->
                PlacementDecision.Inline(reason = PlacementReason.USER_SWAPPED_TO_SAME_SCREEN)
            input.overlayHiddenByHost ->
                PlacementDecision.Inline(reason = PlacementReason.OVERLAY_HIDDEN_BY_HOST)
            target == null ->
                PlacementDecision.Inline(reason = PlacementReason.NO_ELIGIBLE_OPPOSITE_DISPLAY)
            else ->
                PlacementDecision.Overlay(
                    targetDisplayId = target.displayId,
                    heightFraction = clampHeightFraction(input.heightFraction),
                    reason = PlacementReason.OPPOSITE_DISPLAY
                )
        }

    private fun resolveAuxiliaryDecision(
        input: DisplayPlacementInput,
        source: DisplayCandidate?,
        target: DisplayCandidate
    ): PlacementDecision {
        val defaultWantsOverlay = source?.kind == DisplayKind.EXTERNAL && target.kind == DisplayKind.BUILT_IN
        val wantsOverlay = if (input.auxiliarySessionSwapped) !defaultWantsOverlay else defaultWantsOverlay
        if (!wantsOverlay) {
            val reason = if (input.auxiliarySessionSwapped) {
                PlacementReason.USER_SWAPPED_TO_SAME_SCREEN
            } else {
                PlacementReason.AUXILIARY_DISPLAY_DEFAULT_INLINE
            }
            return PlacementDecision.Inline(reason = reason)
        }
        if (input.overlayHiddenByHost) {
            return PlacementDecision.Inline(reason = PlacementReason.OVERLAY_HIDDEN_BY_HOST)
        }
        return PlacementDecision.Overlay(
            targetDisplayId = target.displayId,
            heightFraction = clampHeightFraction(input.heightFraction),
            reason = PlacementReason.OPPOSITE_DISPLAY
        )
    }

    private fun peerKindPriority(kind: DisplayKind): Int = when (kind) {
        DisplayKind.BUILT_IN -> 0
        DisplayKind.EXTERNAL -> 1
        DisplayKind.WIRELESS -> 2
        else -> 3
    }

    private fun DisplayKind?.isAuxiliaryKind(): Boolean = this == DisplayKind.EXTERNAL || this == DisplayKind.WIRELESS
}
