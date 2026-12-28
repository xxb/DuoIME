// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Immutable
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ClipboardState
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.ui.sketch.SketchBoardState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Lifecycle classification for engine warnings surfaced in [KeyboardUiState.engineIssue].
 */
public enum class EngineIssueKind {
    /** Per-event exception recovery; clears automatically on the next successful input event. */
    TRANSIENT,

    /** Init-time engine fallback (e.g. Lite or PassThroughEngine); stays until explicitly dismissed. */
    PERSISTENT
}

/**
 * Structured engine status issue surfaced to the toolbar warning chip.
 */
@Immutable
public data class EngineIssue(
    public val kind: EngineIssueKind,
    public val tag: String
)

/**
 * Immutable UI state hoisted out of Compose so display swaps can rebuild `ComposeView` cheaply
 * without losing composition, layout mode, or height settings.
 */
@Immutable
public data class KeyboardUiState(
    public val isEngineReady: Boolean = false,
    public val engineIssue: EngineIssue? = null,
    public val isUsingFallbackEngine: Boolean = false,
    public val snapshot: EngineSnapshot = EngineSnapshot.EMPTY,
    public val activeLayout: LayoutSpec = BuiltInLayouts.qwerty(),
    public val shifted: Boolean = false,
    public val includeNumberRow: Boolean = false,
    public val heightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    public val isOverlayMode: Boolean = false,
    public val editorContext: EditorContext = EditorContext(),
    public val prefs: KeyboardPrefs = KeyboardPrefs(),
    public val session: SessionState = SessionState(),
    public val constraints: InputConstraints = InputConstraints(),
    public val derived: DerivedKeyboardState = deriveKeyboardState(prefs, session, constraints),
    public val windowCandidates: List<WindowCandidateItem> = emptyList(),
    public val hasMoreWindowCandidates: Boolean = false,
    public val clipboardState: ClipboardState = ClipboardState(),
    public val handwritingStatus: HandwritingStatus = HandwritingStatus.READY,
    public val isSelectionActive: Boolean = false,
    public val hostModifiers: HostModifiers = HostModifiers.NONE,
    public val extensionModifiers: ExtensionModifierState = ExtensionModifierState.NONE,
    public val brakedHoldToken: Long? = null,
    public val asciiLatchActive: Boolean = false,
    public val activePostureKey: String? = null,
    public val symbolUsageCounts: Map<String, Int> = emptyMap(),
    public val recentEmojis: List<String> = emptyList(),
    public val recentKaomoji: List<String> = emptyList()
)

/**
 * Configuration for [KeyboardController] dispatchers, backend schema mapping, initial user
 * preferences, per-host language memory key, presentation state, and optional isolated external
 * whiteboard board.
 *
 * When [externalWhiteboardBoard] is supplied, [KeyboardController] strictly isolates its internal
 * handwriting scratchpad (`pinnedMode = SketchMode.HANDWRITING`) from [externalWhiteboardBoard]
 * so session resets (`clearAllSilent`), panel closes, and `controller.reset()` never clobber or
 * wipe the host-owned whiteboard.
 *
 * **Threading:** [sinkDispatcher] defaults to [Dispatchers.Main.immediate] because Android
 * `InputConnection` and host sinks expect main-thread invocation. Pure-JVM callers and unit tests
 * must override [sinkDispatcher] explicitly (e.g. with a `TestDispatcher`).
 */
public data class KeyboardControllerConfig(
    public val engineDispatcher: CoroutineDispatcher = Dispatchers.Default,
    public val sinkDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    public val initialHeightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    public val initialOverlayMode: Boolean = false,
    public val modeSchemaIds: Map<InputMode, String> = EngineSchemas.DEFAULT_MODE_MAP,
    public val chineseSchemeSchemaIds: Map<ChineseScheme, String> = DEFAULT_CHINESE_SCHEME_SCHEMA_IDS,
    public val initialPrefs: KeyboardPrefs = KeyboardPrefs(),
    public val languageMemoryKey: String? = null,
    public val handwritingRecognizerFactory: (suspend () -> HandwritingRecognizer)? = null,
    /**
     * Optional controller-layer Simplified-to-Traditional transform for handwriting candidates.
     *
     * Callers MUST leave this `null` when the [HandwritingRecognizer] supplied by
     * [handwritingRecognizerFactory] already applies `request.variant` conversion internally
     * (e.g. `OnnxHandwritingRecognizer` via `HandwritingRuntimeBridge`), otherwise non-idempotent
     * OpenCC `s2t` mappings (such as `"咸阳" -> "咸陽"` or `"干扰" -> "干擾"`) would be double-converted.
     */
    public val handwritingS2tTransform: ((String) -> String)? = null,
    public val handwritingDebounceMs: Long = DEFAULT_HANDWRITING_DEBOUNCE_MS,
    public val gamepadKeymap: GamepadKeymap = GamepadKeymap.DEFAULT,
    public val externalWhiteboardBoard: SketchBoardState? = null,
    public val initialPostureKey: String? = null,
    public val initialPostureScheme: ChineseScheme? = null,
    public val initialSymbolUsageCounts: Map<String, Int> = emptyMap(),
    public val initialRecentEmojis: List<String> = emptyList(),
    public val initialRecentKaomoji: List<String> = emptyList()
) {
    public companion object {
        public const val DEFAULT_HANDWRITING_DEBOUNCE_MS: Long = 500L

        public val DEFAULT_CHINESE_SCHEME_SCHEMA_IDS: Map<ChineseScheme, String> = mapOf(
            ChineseScheme.XIAOHE_SHUANGPIN to EngineSchemas.DOUBLE_PINYIN_FLYPY
        )
    }
}

/**
 * Host-level callbacks invoked by [KeyboardController] for system/window-level actions.
 */
@Immutable
public data class KeyboardHostCallbacks(
    public val onSwapScreenRequested: () -> Unit = {},
    public val onSwitchImeRequested: () -> Unit = {},
    public val onDismissRequested: () -> Unit = {},
    public val onHeightFractionChanged: (Float) -> Unit = {},
    public val onPrefsChanged: (KeyboardPrefs) -> Unit = {},
    public val onFeedbackKey: (FeedbackKey) -> Unit = {},
    public val onRepeatFeedbackKey: (FeedbackKey) -> Unit = {},
    public val onToggleClipboardPin: (String) -> Unit = {},
    public val onDeleteClipboardEntry: (String) -> Unit = {},
    public val onClearClipboard: (Boolean) -> Unit = {},
    public val readDirectPasteText: () -> String? = { null },
    public val onFlickArmed: (FeedbackKey) -> Unit = {},
    public val shouldStartAsciiLatch: (committedText: String) -> Boolean = { false },
    public val onPostureSchemeChanged: (postureKey: String, scheme: ChineseScheme) -> Unit = { _, _ -> },
    public val onSymbolUsed: (symbol: String) -> Unit = {},
    public val onEmojiUsed: (emoji: String) -> Unit = {},
    public val onKaomojiUsed: (kaomoji: String) -> Unit = {}
)
