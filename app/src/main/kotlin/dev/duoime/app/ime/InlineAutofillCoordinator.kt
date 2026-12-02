// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.inline.InlineContentView
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.duoime.app.R
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.ui.theme.DuoThemePreset
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pixel dimensions and capacity requested from Android's inline autofill renderer.
 */
data class InlineAutofillMetrics(
    val minWidthPx: Int,
    val minHeightPx: Int,
    val maxWidthPx: Int,
    val maxHeightPx: Int,
    val chipHorizontalPaddingPx: Int,
    val maxSuggestionCount: Int
)

/**
 * Pure-JVM sizing and strip-visibility policy for Android 11+ inline autofill suggestions.
 */
object InlineAutofillPolicy {
    const val MIN_WIDTH_DP: Float = 48f
    const val MAX_WIDTH_DP: Float = 240f
    const val MIN_HEIGHT_DP: Float = 32f
    const val MAX_HEIGHT_DP: Float = 40f
    const val CHIP_HORIZONTAL_PADDING_DP: Float = 12f
    const val STRIP_HEIGHT_DP: Int = 44
    const val MAX_SUGGESTION_COUNT: Int = 6

    fun computeMetrics(density: Float): InlineAutofillMetrics {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val minWidthPx = (MIN_WIDTH_DP * safeDensity).roundToInt().coerceAtLeast(1)
        val maxWidthPx = (MAX_WIDTH_DP * safeDensity).roundToInt().coerceAtLeast(minWidthPx)
        val minHeightPx = (MIN_HEIGHT_DP * safeDensity).roundToInt().coerceAtLeast(1)
        val maxHeightPx = (MAX_HEIGHT_DP * safeDensity).roundToInt().coerceAtLeast(minHeightPx)
        val chipPaddingPx = (CHIP_HORIZONTAL_PADDING_DP * safeDensity).roundToInt().coerceAtLeast(1)
        return InlineAutofillMetrics(
            minWidthPx = minWidthPx,
            minHeightPx = minHeightPx,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            chipHorizontalPaddingPx = chipPaddingPx,
            maxSuggestionCount = MAX_SUGGESTION_COUNT
        )
    }

    /**
     * Inline autofill views bind their `SurfaceControl` to the host display's IME window token, so
     * the strip is displayed only on inline surfaces when no candidate/drawer state obscures it.
     */
    fun shouldShowStrip(
        hasItems: Boolean,
        isOverlayMode: Boolean,
        isComposing: Boolean,
        drawerOpen: Boolean,
        activePanel: KeyboardPanel
    ): Boolean {
        if (!hasItems || isOverlayMode || isComposing || drawerOpen) return false
        return activePanel == KeyboardPanel.PRIMARY || activePanel == KeyboardPanel.NUMBER
    }
}

/**
 * Pure-JVM generation-scoped order tracker so asynchronous suggestion inflations appear in
 * response order and stale callbacks from superseded or cleared sessions are discarded.
 */
class InlineAutofillSessionTracker<T : Any> {
    var generation: Long = 0L
        private set

    private var slots: ArrayList<T?> = ArrayList()
    var items: List<T> = emptyList()
        private set

    fun beginResponse(count: Int): Long {
        generation += 1L
        val safeCount = count.coerceAtLeast(0)
        slots = ArrayList<T?>(safeCount).apply {
            repeat(safeCount) { add(null) }
        }
        items = emptyList()
        return generation
    }

    fun onItemInflated(responseGeneration: Long, index: Int, item: T?): List<T>? {
        if (responseGeneration != generation || index !in slots.indices) return null
        slots[index] = item
        items = slots.filterNotNull()
        return items
    }

    fun clear(): Long {
        generation += 1L
        slots = ArrayList()
        items = emptyList()
        return generation
    }
}

/**
 * API 30+ inline autofill request/response coordinator for [DuoImeService].
 */
@RequiresApi(Build.VERSION_CODES.R)
class InlineAutofillCoordinator {
    private val tracker = InlineAutofillSessionTracker<InlineContentView>()
    private val _suggestionsFlow = MutableStateFlow<List<InlineContentView>>(emptyList())
    val suggestionsFlow: StateFlow<List<InlineContentView>> = _suggestionsFlow.asStateFlow()

    @SuppressLint("RestrictedApi")
    fun createRequest(context: Context, themePreset: DuoThemePreset): InlineSuggestionsRequest {
        val metrics = InlineAutofillPolicy.computeMetrics(context.resources.displayMetrics.density)
        val tokens = themePreset.toColorTokens()
        val chipBg = tokens.keyBackground.toArgb()
        val titleColor = tokens.keyText.toArgb()
        val subtitleColor = tokens.keySecondaryText.toArgb()

        val chipStyle = ViewStyle.Builder()
            .apply {
                val tintedBg = runCatching {
                    Icon.createWithResource(context, R.drawable.bg_inline_autofill_chip).apply {
                        setTint(chipBg)
                    }
                }.getOrNull()
                if (tintedBg != null) {
                    setBackground(tintedBg)
                } else {
                    setBackgroundColor(chipBg)
                }
            }
            .setPadding(metrics.chipHorizontalPaddingPx, 0, metrics.chipHorizontalPaddingPx, 0)
            .build()

        val style = InlineSuggestionUi.newStyleBuilder()
            .setChipStyle(chipStyle)
            .setSingleIconChipStyle(chipStyle)
            .setTitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(titleColor)
                    .setTextSize(TITLE_TEXT_SP)
                    .build()
            )
            .setSubtitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(subtitleColor)
                    .setTextSize(SUBTITLE_TEXT_SP)
                    .build()
            )
            .setStartIconStyle(
                ImageViewStyle.Builder()
                    .setLayoutMargin(0, 0, metrics.chipHorizontalPaddingPx / 2, 0)
                    .build()
            )
            .build()

        val stylesBundle = UiVersions.newStylesBuilder()
            .addStyle(style)
            .build()

        val spec = InlinePresentationSpec.Builder(
            Size(metrics.minWidthPx, metrics.minHeightPx),
            Size(metrics.maxWidthPx, metrics.maxHeightPx)
        )
            .setStyle(stylesBundle)
            .build()

        return InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(metrics.maxSuggestionCount)
            .setSupportedLocales(context.resources.configuration.locales)
            .build()
    }

    fun onResponse(context: Context, response: InlineSuggestionsResponse): Boolean {
        val suggestions = response.inlineSuggestions.take(InlineAutofillPolicy.MAX_SUGGESTION_COUNT)
        detachCurrentViews()
        val responseGen = tracker.beginResponse(suggestions.size)
        _suggestionsFlow.value = emptyList()

        val inflateSize = Size(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        for ((index, suggestion) in suggestions.withIndex()) {
            runCatching {
                suggestion.inflate(context, inflateSize, context.mainExecutor) { view ->
                    val updated = tracker.onItemInflated(responseGen, index, view)
                    if (updated != null) {
                        _suggestionsFlow.value = updated
                    } else {
                        (view?.parent as? ViewGroup)?.removeView(view)
                    }
                }
            }
        }
        return true
    }

    fun clear() {
        tracker.clear()
        detachCurrentViews()
        _suggestionsFlow.value = emptyList()
    }

    private fun detachCurrentViews() {
        for (view in _suggestionsFlow.value) {
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    companion object {
        private const val TITLE_TEXT_SP: Float = 13f
        private const val SUBTITLE_TEXT_SP: Float = 11f
    }
}

/**
 * Horizontally scrollable strip rendering remote [InlineContentView] chips above the inline keyboard.
 */
@RequiresApi(Build.VERSION_CODES.R)
@Composable
internal fun InlineAutofillStrip(
    views: List<InlineContentView>,
    themePreset: DuoThemePreset,
    modifier: Modifier = Modifier
) {
    val bgColor = themePreset.toColorTokens().keyboardBackground
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(InlineAutofillPolicy.STRIP_HEIGHT_DP.dp)
            .background(bgColor)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val density = ctx.resources.displayMetrics.density
                val horizontalPadPx = (8f * density).roundToInt()
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(horizontalPadPx, 0, horizontalPadPx, 0)
                }
                HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    isFillViewport = false
                    addView(
                        container,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            },
            update = { scrollView ->
                val container = scrollView.getChildAt(0) as? LinearLayout ?: return@AndroidView
                val marginEndPx = (6f * scrollView.resources.displayMetrics.density).roundToInt()
                container.removeAllViews()
                for (view in views) {
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.setZOrderedOnTop(true)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = marginEndPx
                    }
                    container.addView(view, lp)
                }
            }
        )
    }
}
