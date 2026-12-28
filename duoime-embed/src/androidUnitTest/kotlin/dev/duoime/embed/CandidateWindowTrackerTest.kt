// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CandidateWindowTrackerTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val events = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            events.add("commit:$text")
        }

        override fun setComposing(text: CharSequence?) {
            events.add("compose:${text ?: "<clear>"}")
        }

        override fun deleteBackward(count: Int) {
            events.add("delete:$count")
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            events.add("key:$keyCode:$metaState")
        }

        override fun performEditorAction(action: Int) {
            events.add("action:$action")
        }

        override fun sendHostCommand(id: String, payload: String): Boolean {
            events.add("host:$id:$payload")
            return true
        }
    }

    private fun typeChars(controller: KeyboardController, text: String) {
        for (ch in text) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
    }

    @Test
    fun trackerAutoAppendsMultiPageCandidatesPreservesPage0ForSpaceAndSelectsCrossPage() {
        val engine = LiteInputEngine.createDefault()
        val tracker = CandidateWindowTracker()

        engine.onKey(dev.duoime.core.engine.EngineKeyEvent.fromChar('y'))
        engine.onKey(dev.duoime.core.engine.EngineKeyEvent.fromChar('i'))
        tracker.syncWithSnapshot(engine.state.value)

        val page0Count = tracker.items.size
        assertTrue("Expected non-empty page 0 candidates for 'yi'", page0Count > 0)
        assertTrue("Expected more pages for 'yi'", tracker.hasMore)
        val primaryText = tracker.items[0].text

        // Load page 1 -> appends new items AND keeps engine on page 0
        assertTrue(tracker.loadMore(engine))
        assertEquals("Engine must remain on page 0 after loadMore", 0, engine.state.value.pageIndex)
        assertTrue("Page 1 must expand window candidates", tracker.items.size > page0Count)
        assertEquals(1, tracker.items[page0Count].pageIndex)

        val page1TargetIdx = page0Count
        val page1TargetText = tracker.items[page1TargetIdx].text

        // Load page 2 as well, then select an item from page 1 cleanly
        if (tracker.hasMore) {
            assertTrue(tracker.loadMore(engine))
            assertEquals(0, engine.state.value.pageIndex)
        }
        val commitResult = tracker.selectWindowCandidate(engine, page1TargetIdx)
        assertEquals(dev.duoime.core.model.KeyProcessResult.CommitText(page1TargetText), commitResult)
        assertFalse(engine.state.value.isComposing)
        assertTrue(tracker.items.isEmpty())

        // Re-compose 'yi', load page 1, and press Space -> must still commit page 0's primaryText
        engine.onKey(dev.duoime.core.engine.EngineKeyEvent.fromChar('y'))
        engine.onKey(dev.duoime.core.engine.EngineKeyEvent.fromChar('i'))
        tracker.syncWithSnapshot(engine.state.value)
        assertTrue(tracker.loadMore(engine))
        val spaceRes = engine.onKey(dev.duoime.core.engine.EngineKeyEvent(KeyCodes.KEYSYM_SPACE))
        assertEquals(dev.duoime.core.model.KeyProcessResult.CommitText(primaryText), spaceRes)
    }

    @Test
    fun controllerWindowSelectionCommitPanelSymbolKeepOpenAndT9ComposingLayoutWorkEndToEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) Multi-page window append & cross-page selection via KeyboardController
        typeChars(controller, "yi")
        advanceUntilIdle()
        val initialSize = controller.uiState.value.windowCandidates.size
        assertTrue(initialSize > 0)
        assertTrue(controller.uiState.value.hasMoreWindowCandidates)

        controller.loadMoreCandidates()
        advanceUntilIdle()
        val expanded = controller.uiState.value.windowCandidates
        assertTrue(expanded.size > initialSize)
        val page1Candidate = expanded[initialSize]
        assertEquals(1, page1Candidate.pageIndex)

        sink.events.clear()
        controller.selectWindowCandidate(page1Candidate.globalIndex)
        advanceUntilIdle()
        assertEquals(listOf("commit:${page1Candidate.text}", "compose:<clear>"), sink.events)
        assertTrue(controller.uiState.value.windowCandidates.isEmpty())

        // 2) CommitPanelSymbol: keepOpen = true keeps SYMBOL panel open; keepOpen = false closes unlocked panel
        typeChars(controller, "nihao")
        advanceUntilIdle()
        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        assertFalse(controller.uiState.value.derived.panelLocked)
        sink.events.clear()

        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("★", keepOpen = true))
        advanceUntilIdle()
        assertEquals(listOf("commit:你好", "compose:<clear>", "commit:★"), sink.events)
        assertEquals(
            "Long-press CommitPanelSymbol(keepOpen=true) must keep SYMBOL panel open",
            KeyboardPanel.SYMBOL,
            controller.uiState.value.derived.panel
        )

        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("☆", keepOpen = false))
        advanceUntilIdle()
        assertEquals(listOf("commit:☆"), sink.events)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        // 3) Tapping 9 from EN (SelectChineseScheme(PINYIN_T9)) switches to CHINESE + T9; composing updates T9 keys
        controller.setLanguage(Language.ENGLISH)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)

        controller.dispatchKeyAction(KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9))
        advanceUntilIdle()
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)
        assertTrue(controller.uiState.value.activeLayout.id.startsWith("t9_idle"))

        typeChars(controller, "64")
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertTrue(controller.uiState.value.activeLayout.id.startsWith("t9_comp"))
        assertTrue(
            controller.uiState.value.activeLayout.rows[1].keys.any { it.action == KeyAction.ClearPreedit }
        )
        controller.close()
    }

    @Test
    fun loadMorePublishesHasMoreFalseWhenTrailingPageIsExhausted() = runTest {
        val failingPageEngine = object : InputEngine {
            private val _state = MutableStateFlow(
                EngineSnapshot(
                    preedit = "yi",
                    composingText = "yi",
                    candidates = listOf(
                        CandidateItem(text = "一", indexOnPage = 0),
                        CandidateItem(text = "以", indexOnPage = 1)
                    ),
                    pageIndex = 0,
                    hasNextPage = true,
                    isComposing = true
                )
            )
            override val state: StateFlow<EngineSnapshot> = _state

            override fun onKey(event: EngineKeyEvent): KeyProcessResult = KeyProcessResult.Consumed

            override fun selectCandidate(indexOnPage: Int): KeyProcessResult = KeyProcessResult.PassThrough

            override fun page(forward: Boolean): Boolean = false

            override fun setOption(name: String, on: Boolean) = Unit

            override fun selectSchema(id: String): Boolean = true

            override fun reset() {
                _state.value = EngineSnapshot.EMPTY
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { failingPageEngine }
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.hasMoreWindowCandidates)

        // When page(true) returns false, loadMore sets hasMore=false and controller must publish that transition
        controller.loadMoreCandidates()
        advanceUntilIdle()
        assertFalse(
            "Stale hasMoreWindowCandidates=true must clear when loadMore exhausts pages",
            controller.uiState.value.hasMoreWindowCandidates
        )
        controller.close()
    }

    @Test
    fun windowCandidateHighlightTracksNonZeroPage0Page1AndRestoredEngineStateAfterLoadMore() = runTest {
        val pagedEngine = object : InputEngine {
            private val pages = listOf(
                listOf(
                    CandidateItem(text = "一", indexOnPage = 0),
                    CandidateItem(text = "以", indexOnPage = 1),
                    CandidateItem(text = "已", indexOnPage = 2)
                ),
                listOf(
                    CandidateItem(text = "意", indexOnPage = 0),
                    CandidateItem(text = "义", indexOnPage = 1)
                ),
                listOf(
                    CandidateItem(text = "亿", indexOnPage = 0)
                )
            )
            private var currentPage = 0
            private var currentHighlight = 1
            private val _state = MutableStateFlow(snapshotFor(currentPage, currentHighlight))
            override val state: StateFlow<EngineSnapshot> = _state

            private fun snapshotFor(page: Int, highlight: Int): EngineSnapshot = EngineSnapshot(
                preedit = "yi",
                composingText = "yi",
                candidates = pages[page],
                highlightedIndex = highlight,
                pageIndex = page,
                hasPrevPage = page > 0,
                hasNextPage = page < pages.lastIndex,
                isComposing = true
            )

            fun moveHighlight(indexOnPage: Int) {
                currentHighlight = indexOnPage
                _state.value = snapshotFor(currentPage, currentHighlight)
            }

            override fun onKey(event: EngineKeyEvent): KeyProcessResult {
                moveHighlight((currentHighlight + 1) % pages[currentPage].size)
                return KeyProcessResult.Consumed
            }

            override fun selectCandidate(indexOnPage: Int): KeyProcessResult = KeyProcessResult.PassThrough

            override fun page(forward: Boolean): Boolean {
                val target = if (forward) currentPage + 1 else currentPage - 1
                if (target !in pages.indices) return false
                currentPage = target
                currentHighlight = 0
                _state.value = snapshotFor(currentPage, currentHighlight)
                return true
            }

            override fun setOption(name: String, on: Boolean) = Unit

            override fun selectSchema(id: String): Boolean = true

            override fun reset() {
                _state.value = EngineSnapshot.EMPTY
            }
        }

        // 1) Direct tracker: non-zero highlight on page 0 -> updates on same page -> moves onto page 1
        val tracker = CandidateWindowTracker()
        tracker.syncWithSnapshot(pagedEngine.state.value)
        assertEquals(listOf(false, true, false), tracker.items.map { it.highlighted })

        pagedEngine.moveHighlight(2)
        tracker.syncWithSnapshot(pagedEngine.state.value)
        assertEquals(listOf(false, false, true), tracker.items.map { it.highlighted })

        // loadMore loads page 1 and restores page 0 (pagedEngine.page(false) sets highlight=0 on page 0) ->
        // window items must match engine.state.value (pageIndex=0, highlightedIndex=0)!
        assertTrue(tracker.loadMore(pagedEngine))
        assertEquals(0, pagedEngine.state.value.pageIndex)
        assertEquals(0, pagedEngine.state.value.highlightedIndex)
        assertEquals(
            listOf(true, false, false, false, false),
            tracker.items.map { it.highlighted }
        )

        // Move engine to page 1 with non-zero highlight -> highlight shifts cleanly onto page 1 item
        assertTrue(pagedEngine.page(forward = true))
        pagedEngine.moveHighlight(1)
        tracker.syncWithSnapshot(pagedEngine.state.value)
        assertEquals(
            listOf(false, false, false, false, true),
            tracker.items.map { it.highlighted }
        )

        // loadMore from page 1 appends page 2 and restores page 1 -> highlight aligns with restored engine state
        assertTrue(tracker.loadMore(pagedEngine))
        assertEquals(1, pagedEngine.state.value.pageIndex)
        val expectedHighlightIdx = tracker.items.indexOfFirst {
            it.pageIndex == pagedEngine.state.value.pageIndex &&
                it.indexOnPage == pagedEngine.state.value.highlightedIndex
        }
        assertTrue(expectedHighlightIdx >= 0)
        assertEquals(listOf(expectedHighlightIdx), tracker.items.indices.filter { tracker.items[it].highlighted })

        // 2) Controller end-to-end: highlight sync across onKey/page/loadMore + KeyAction.SelectSyllable dispatch
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9))
        typeChars(controller, "326426")
        advanceUntilIdle()
        val danIdx = controller.uiState.value.snapshot.syllables.indexOf("dan")
        assertTrue(danIdx >= 0)
        controller.dispatchKeyAction(KeyAction.SelectSyllable(danIdx))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.preedit.startsWith("dan'"))
        assertTrue("蛋糕" in controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.SelectSyllable(-1))
        advanceUntilIdle()
        assertTrue("fang" in controller.uiState.value.snapshot.syllables)
        controller.close()

        val highlightController = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { pagedEngine }
        )
        advanceUntilIdle()
        assertTrue(highlightController.uiState.value.windowCandidates.any { it.highlighted })
        highlightController.pageCandidates(forward = false)
        advanceUntilIdle()
        assertEquals(0, highlightController.uiState.value.snapshot.pageIndex)
        assertEquals(
            listOf(0),
            highlightController.uiState.value.windowCandidates.indices.filter {
                highlightController.uiState.value.windowCandidates[it].highlighted
            }
        )
        // Dispatching an engine key advances highlight on page 0 -> controller publishes updated highlight
        highlightController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('a')))
        advanceUntilIdle()
        assertEquals(
            listOf(1),
            highlightController.uiState.value.windowCandidates.indices.filter {
                highlightController.uiState.value.windowCandidates[it].highlighted
            }
        )
        // loadMoreCandidates restores page 0 with highlight=0 -> controller publishes exact restored highlight
        highlightController.loadMoreCandidates()
        advanceUntilIdle()
        assertEquals(
            listOf(0),
            highlightController.uiState.value.windowCandidates.indices.filter {
                highlightController.uiState.value.windowCandidates[it].highlighted
            }
        )
        highlightController.close()
    }

    @Test
    fun expandedCandidatesPrefetchAutoCollapseAndSurvivePartialSelection() = runTest {
        val multiPagePartialEngine = object : InputEngine {
            private var stage = 0 // 0 = initial multi-page, 1 = remaining tail multi-page, 2 = idle
            private var currentPage = 0
            private val stagePages: List<List<List<CandidateItem>>> = listOf(
                List(6) { page ->
                    List(8) { idx -> CandidateItem(text = "初${page}_$idx", indexOnPage = idx) }
                },
                List(5) { page ->
                    List(8) { idx -> CandidateItem(text = "尾${page}_$idx", indexOnPage = idx) }
                },
                emptyList()
            )
            private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
            override val state: StateFlow<EngineSnapshot> = _state

            private fun publish() {
                val pages = stagePages[stage]
                if (pages.isEmpty()) {
                    _state.value = EngineSnapshot.EMPTY
                    return
                }
                val safePage = currentPage.coerceIn(0, pages.lastIndex)
                currentPage = safePage
                _state.value = EngineSnapshot(
                    mode = InputMode.PINYIN_T9,
                    preedit = if (stage == 0) "6262" else "妈62",
                    composingText = if (stage == 0) "6262" else "妈62",
                    candidates = pages[safePage],
                    highlightedIndex = 0,
                    pageIndex = safePage,
                    hasPrevPage = safePage > 0,
                    hasNextPage = safePage < pages.lastIndex,
                    isComposing = true
                )
            }

            override fun onKey(event: EngineKeyEvent): KeyProcessResult {
                if (event.keysym == KeyCodes.KEYSYM_BACKSPACE) {
                    stage = 2
                    publish()
                    return KeyProcessResult.Consumed
                }
                stage = 0
                currentPage = 0
                publish()
                return KeyProcessResult.Consumed
            }

            override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
                if (stage == 0) {
                    stage = 1
                    currentPage = 0
                    publish()
                    return KeyProcessResult.Consumed
                }
                if (stage == 1) {
                    val chosen = stagePages[1].getOrNull(currentPage)?.getOrNull(indexOnPage)?.text ?: "尾"
                    stage = 2
                    currentPage = 0
                    publish()
                    return KeyProcessResult.CommitText("妈$chosen")
                }
                return KeyProcessResult.PassThrough
            }

            override fun page(forward: Boolean): Boolean {
                val pages = stagePages[stage]
                val next = if (forward) currentPage + 1 else currentPage - 1
                if (next !in pages.indices) return false
                currentPage = next
                publish()
                return true
            }

            override fun setOption(name: String, on: Boolean) = Unit

            override fun selectSchema(id: String): Boolean = true

            override fun reset() {
                stage = 2
                currentPage = 0
                publish()
            }
        }

        // Direct tracker prefetchAtLeast loads >= 32 items while restoring engine back to page 0
        multiPagePartialEngine.onKey(EngineKeyEvent.fromChar('6'))
        val tracker = CandidateWindowTracker()
        tracker.syncWithSnapshot(multiPagePartialEngine.state.value)
        assertEquals(8, tracker.items.size)
        assertTrue(tracker.prefetchAtLeast(multiPagePartialEngine, minItems = 32, maxLoadSteps = 4))
        assertEquals(32, tracker.items.size)
        assertEquals(0, multiPagePartialEngine.state.value.pageIndex)
        assertFalse(
            "Already >= 32 items should not fetch extra pages",
            tracker.prefetchAtLeast(multiPagePartialEngine, 32, 4)
        )
        multiPagePartialEngine.reset()

        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { multiPagePartialEngine }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Toggling expand while idle stays clamped to false
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)

        // Compose -> expand -> prefetches >= 32 items while keeping engine at page 0
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('6')))
        advanceUntilIdle()
        assertEquals(8, controller.uiState.value.windowCandidates.size)
        controller.dispatchKeyAction(KeyAction.ToggleCandidateExpand)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        assertTrue(controller.uiState.value.windowCandidates.size >= 32)
        assertEquals(0, controller.uiState.value.snapshot.pageIndex)

        // Partial selection keeps expanded panel open AND auto-prefetches remaining tail pages!
        controller.selectWindowCandidate(1)
        advanceUntilIdle()
        assertTrue(
            "Partial selection must keep expanded candidate panel open",
            controller.uiState.value.derived.candidatesExpanded
        )
        assertEquals("妈62", controller.uiState.value.snapshot.preedit)
        assertTrue(
            "Remaining tail must auto-prefetch >= 32 items, got ${controller.uiState.value.windowCandidates.size}",
            controller.uiState.value.windowCandidates.size >= 32
        )
        assertEquals("尾0_0", controller.uiState.value.windowCandidates.first().text)

        // Final candidate selection commits and auto-collapses expanded panel
        sink.events.clear()
        controller.selectWindowCandidate(10)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        assertEquals(listOf("commit:妈尾1_2", "compose:<clear>"), sink.events)

        // Collapse action collapses cleanly; ClearPreedit and Backspace-to-empty auto-collapse
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('6')))
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.collapseCandidates()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)

        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)

        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('6')))
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        controller.close()
    }
}
