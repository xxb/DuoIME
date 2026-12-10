// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.res.Configuration
import dev.duoime.app.dualscreen.DualScreenSessionController
import dev.duoime.app.dualscreen.OverlaySurface
import dev.duoime.app.dualscreen.PlacementEvaluationSnapshot
import dev.duoime.app.settings.AppLanguage
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.Language
import dev.duoime.core.policy.DisplayCandidate
import dev.duoime.core.policy.DisplayKind
import dev.duoime.core.policy.DisplayPlacementInput
import dev.duoime.embed.ChromePolicy
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardControllerConfig
import dev.duoime.embed.KeyboardHostCallbacks
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.runtime.DuoImePostureKeys
import dev.duoime.runtime.PostureSchemeCoordinator
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StandalonePostureWiringTest {

    private class InMemorySettingsStore(initial: DuoImeSettings = DuoImeSettings()) : DuoImeSettingsStore {
        private var state = initial

        override fun load(): DuoImeSettings = state

        override fun save(settings: DuoImeSettings) {
            state = settings
        }

        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable = AutoCloseable {}
    }

    private class FakeOverlaySurface : OverlaySurface {
        override var isShowing: Boolean = false
        override var attachedDisplayId: Int = -1
        private var lastHeight: Float = -1f
        private var lastTheme: DuoThemePreset? = null

        override fun isShowingOn(displayId: Int, heightFraction: Float, themePreset: DuoThemePreset): Boolean =
            isShowing && attachedDisplayId == displayId && lastHeight == heightFraction && lastTheme == themePreset

        override fun show(targetDisplayId: Int, heightFraction: Float, themePreset: DuoThemePreset): Boolean {
            isShowing = true
            attachedDisplayId = targetDisplayId
            lastHeight = heightFraction
            lastTheme = themePreset
            return true
        }

        override fun hide() {
            isShowing = false
        }

        override fun detach() {
            isShowing = false
            attachedDisplayId = -1
        }

        override fun resetVisibilityTracking() = Unit
    }

    @Test
    fun resolveStandalonePostureKeyMapsOverlayPortraitLandscapeAndFallbackDimensions() {
        assertEquals(
            DuoImePostureKeys.OVERLAY,
            resolveStandalonePostureKey(isOverlay = true, orientation = Configuration.ORIENTATION_PORTRAIT)
        )
        assertEquals(
            DuoImePostureKeys.OVERLAY,
            resolveStandalonePostureKey(isOverlay = true, orientation = Configuration.ORIENTATION_LANDSCAPE)
        )
        assertEquals(
            DuoImePostureKeys.PORTRAIT,
            resolveStandalonePostureKey(isOverlay = false, orientation = Configuration.ORIENTATION_PORTRAIT)
        )
        assertEquals(
            DuoImePostureKeys.LANDSCAPE,
            resolveStandalonePostureKey(isOverlay = false, orientation = Configuration.ORIENTATION_LANDSCAPE)
        )
        assertEquals(
            DuoImePostureKeys.PORTRAIT,
            resolveStandalonePostureKey(
                isOverlay = false,
                orientation = Configuration.ORIENTATION_UNDEFINED,
                widthPx = 1080,
                heightPx = 1920
            )
        )
        assertEquals(
            DuoImePostureKeys.LANDSCAPE,
            resolveStandalonePostureKey(
                isOverlay = false,
                orientation = Configuration.ORIENTATION_UNDEFINED,
                widthPx = 1920,
                heightPx = 1080
            )
        )
        assertEquals(
            DuoImePostureKeys.PORTRAIT,
            resolveStandalonePostureKey(isOverlay = false, orientation = Configuration.ORIENTATION_UNDEFINED)
        )
        assertEquals(
            DuoImePostureKeys.HARDWARE_KEYBOARD,
            resolveStandalonePostureKey(
                isOverlay = false,
                orientation = Configuration.ORIENTATION_LANDSCAPE,
                isHardwareKeyboard = true
            )
        )
        assertEquals(
            DuoImePostureKeys.OVERLAY,
            resolveStandalonePostureKey(
                isOverlay = true,
                orientation = Configuration.ORIENTATION_LANDSCAPE,
                isHardwareKeyboard = true
            )
        )
    }

    @Test
    fun standaloneSessionPersistsAndRestoresSchemesAcrossOverlayPortraitAndLandscape() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemorySettingsStore(
            DuoImeSettings(
                preferredLanguage = Language.CHINESE,
                chineseScheme = ChineseScheme.PINYIN_26
            )
        )
        var currentOrientation = Configuration.ORIENTATION_PORTRAIT
        var swapToSameScreen = true

        lateinit var postureCoordinator: PostureSchemeCoordinator
        val initialPostureKey = resolveStandalonePostureKey(isOverlay = false, orientation = currentOrientation)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = store.load().toKeyboardPrefs(),
                initialPostureKey = initialPostureKey,
                initialPostureScheme = store.load().postureSchemes[initialPostureKey]
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                onPostureSchemeChanged = { key, scheme ->
                    postureCoordinator.onPostureSchemeChanged(key, scheme)
                }
            )
        )
        postureCoordinator = PostureSchemeCoordinator(
            settingsStore = store,
            onApplyPosture = { key, scheme -> controller.updatePosture(key, scheme) },
            initialPostureKey = initialPostureKey
        )
        advanceUntilIdle()

        val dualDisplays = listOf(
            DisplayCandidate(displayId = 0, kind = DisplayKind.BUILT_IN, isOn = true),
            DisplayCandidate(displayId = 1, kind = DisplayKind.BUILT_IN, isOn = true)
        )
        val sessionController = DualScreenSessionController(
            overlaySurface = FakeOverlaySurface(),
            evaluatePlacementInput = {
                PlacementEvaluationSnapshot(
                    input = DisplayPlacementInput(
                        displays = dualDisplays,
                        sourceDisplayId = 0,
                        hasOverlayPermission = true,
                        systemImePin = false,
                        perAppInlineOverride = false,
                        swapToSameScreen = swapToSameScreen,
                        overlayHiddenByHost = false,
                        apiLevel = 35
                    ),
                    themePreset = DuoThemePreset.DARK
                )
            },
            onOverlayApplied = {
                postureCoordinator.onPostureChanged(
                    resolveStandalonePostureKey(isOverlay = true, orientation = currentOrientation)
                )
            },
            onInlineApplied = {
                postureCoordinator.onPostureChanged(
                    resolveStandalonePostureKey(isOverlay = false, orientation = currentOrientation)
                )
            }
        )

        // 1) Start inline portrait and select T9
        sessionController.onStartInputView()
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.PORTRAIT, controller.uiState.value.activePostureKey)
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_T9, store.load().postureSchemes[DuoImePostureKeys.PORTRAIT])
        assertEquals(ChineseScheme.PINYIN_26, store.load().chineseScheme)

        // 2) Swap to opposite-screen overlay -> falls back to global 26-key, then select Shuangpin
        swapToSameScreen = false
        sessionController.onSwapScreenToggled(false)
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.OVERLAY, controller.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)

        controller.setChineseScheme(ChineseScheme.XIAOHE_SHUANGPIN)
        advanceUntilIdle()
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, store.load().postureSchemes[DuoImePostureKeys.OVERLAY])

        // 3) Swap back to inline while rotated to landscape -> uncustomized landscape uses global 26-key
        currentOrientation = Configuration.ORIENTATION_LANDSCAPE
        swapToSameScreen = true
        sessionController.onSwapScreenToggled(true)
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.LANDSCAPE, controller.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // 4) Rotate back to portrait while staying inline -> restores remembered T9
        currentOrientation = Configuration.ORIENTATION_PORTRAIT
        postureCoordinator.onPostureChanged(
            resolveStandalonePostureKey(isOverlay = false, orientation = currentOrientation)
        )
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.PORTRAIT, controller.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 5) Swap back to overlay -> restores remembered Xiaohe Shuangpin
        swapToSameScreen = false
        sessionController.onSwapScreenToggled(false)
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.OVERLAY, controller.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(ChineseScheme.PINYIN_26, store.load().chineseScheme)

        controller.close()

        // 6) Service restart restores persisted portrait T9 scheme immediately
        val persisted = store.load()
        val restarted = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = persisted.toKeyboardPrefs(),
                initialPostureKey = DuoImePostureKeys.PORTRAIT,
                initialPostureScheme = persisted.postureSchemes[DuoImePostureKeys.PORTRAIT]
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.PORTRAIT, restarted.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_T9, restarted.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, restarted.uiState.value.activeLayout.mode)
        restarted.close()
    }

    @Test
    fun standaloneChromePolicyCarriesAppLanguageLocaleOverride() {
        val systemPolicy = ChromePolicy.APP_DEFAULT.copy(uiLocale = AppLanguage.SYSTEM.toLocale())
        assertNull(systemPolicy.uiLocale)

        val enPolicy = ChromePolicy.APP_DEFAULT.copy(uiLocale = AppLanguage.EN.toLocale())
        assertEquals("en", enPolicy.uiLocale?.toLanguageTag())

        val zhTwPolicy = ChromePolicy.APP_DEFAULT.copy(uiLocale = AppLanguage.ZH_TW.toLocale())
        assertEquals("zh-TW", zhTwPolicy.uiLocale?.toLanguageTag())
    }
}
