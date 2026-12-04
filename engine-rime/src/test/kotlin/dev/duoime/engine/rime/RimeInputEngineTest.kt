// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyProcessResult
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RimeInputEngineTest {

    private class FakeRimeNativeBridge(
        private val failAcquire: Boolean = false,
        private val failDeploy: Boolean = false
    ) : RimeNativeBridge {
        private data class ConfirmedSegment(
            val text: String,
            val inputStart: Int,
            val inputEnd: Int
        )

        var acquireCount: Int = 0
        var releaseCount: Int = 0
        var deployCount: Int = 0
        var clearCompositionCount: Int = 0
        var clearWholeOnEscape: Boolean = false
        var nextSession: Long = 1L
        var failNextCreateSession: Boolean = false
        var failNextSelectSchema: Boolean = false
        var throwOnNextDeploy: Boolean = false
        var cancelOnNextDeploy: Boolean = false
        var throwOnNextCreateSession: Boolean = false
        var throwOnNextSelectSchema: Boolean = false
        val destroyedSessions = mutableListOf<Long>()
        val selectedSchemas = mutableListOf<String>()
        val setOptionsLog = mutableListOf<Pair<String, Boolean>>()
        val lifecycleEvents = mutableListOf<String>()
        val memorizedPhrases = mutableListOf<String>()
        var availableSchemas: List<Pair<String, String>> = defaultStarterSchemas()

        private var currentSchema: String = RimeEngineMetadata.SCHEMA_PINYIN_26
        private val options = mutableMapOf<String, Boolean>()
        private val input = StringBuilder()
        private var pageIndex: Int = 0
        private var pendingCommit: String? = null
        private val confirmedSegments = mutableListOf<ConfirmedSegment>()
        private var partialCommitMode: Boolean = false

        private val tailStart: Int
            get() = confirmedSegments.lastOrNull()?.inputEnd ?: 0

        private val tailInput: String
            get() = if (tailStart >= input.length) "" else input.substring(tailStart)

        private val confirmedText: String
            get() = confirmedSegments.joinToString("") { it.text }

        private val pagedDict: Map<String, List<List<String>>> = mapOf(
            "nihao" to listOf(
                listOf("你好", "拟好", "尼浩"),
                listOf("泥嚎", "你号")
            ),
            "nihc" to listOf(listOf("你好")),
            "64426" to listOf(
                listOf("你好", "米高"),
                listOf("你号", "尼浩")
            ),
            "6442" to listOf(listOf("你好")),
            "mi'426" to listOf(listOf("米高")),
            "626262" to listOf(listOf("妈妈妈", "妈", "马")),
            "6264'26" to listOf(listOf("妈你安", "妈")),
            "64'26" to listOf(listOf("你安", "泥岸")),
            "6426" to listOf(listOf("年", "念")),
            "6262" to listOf(listOf("妈妈", "哪哪", "妈", "马")),
            "ma'62" to listOf(listOf("妈妈", "妈", "马", "马鞍")),
            "ma'ma" to listOf(listOf("妈妈", "骂骂")),
            "ma'6" to listOf(listOf("妈", "麻")),
            "62" to listOf(listOf("妈", "马", "那"), listOf("拿", "呐")),
            "ma" to listOf(listOf("妈", "马"))
        )

        var candidateCommentsByText: Map<String, String> = emptyMap()

        private val s2tMap: Map<String, String> = mapOf(
            "妈妈" to "媽媽",
            "妈" to "媽",
            "马" to "馬",
            "你好" to "你好",
            "拟好" to "擬好"
        )

        fun enableImmediatePartialCommitMode(enabled: Boolean) {
            partialCommitMode = enabled
        }

        override fun acquireRuntime(paths: RimeWorkspacePaths, distributionVersion: String): Boolean {
            acquireCount++
            if (failAcquire) throw UnsatisfiedLinkError("Simulated missing libduoime_rime.so")
            return true
        }

        override fun releaseRuntime() {
            releaseCount++
        }

        override fun deployWorkspace(): Boolean {
            deployCount++
            lifecycleEvents.add("deploy")
            if (cancelOnNextDeploy) {
                cancelOnNextDeploy = false
                throw CancellationException("Simulated deploy cancellation")
            }
            if (throwOnNextDeploy) {
                throwOnNextDeploy = false
                error("Simulated deploy failure")
            }
            return !failDeploy
        }

        override fun importUserDict(dictName: String, textFilePath: String): Int = 0

        override fun createSession(): Long {
            if (throwOnNextCreateSession) {
                throwOnNextCreateSession = false
                lifecycleEvents.add("create:throw")
                error("Simulated createSession failure")
            }
            if (failNextCreateSession) {
                failNextCreateSession = false
                lifecycleEvents.add("create:0")
                return 0L
            }
            val id = nextSession++
            lifecycleEvents.add("create:$id")
            return id
        }

        override fun destroySession(sessionId: Long): Boolean {
            destroyedSessions.add(sessionId)
            lifecycleEvents.add("destroy:$sessionId")
            return true
        }

        override fun processKey(sessionId: Long, keysym: Int, mask: Int): Boolean {
            if (keysym == KeyCodes.KEYSYM_BACKSPACE) {
                if (confirmedSegments.isNotEmpty() && tailStart >= input.length) {
                    confirmedSegments.removeAt(confirmedSegments.lastIndex)
                    pageIndex = 0
                    return true
                }
                if (input.isEmpty()) return false
                input.deleteCharAt(input.lastIndex)
                pageIndex = 0
                return true
            }
            if (keysym == KeyCodes.KEYSYM_SPACE) {
                if (input.isEmpty() && confirmedSegments.isEmpty()) return false
                if (tailInput.isEmpty()) return commitComposition(sessionId)
                return selectCandidateOnCurrentPage(sessionId, 0)
            }
            if (keysym == KeyCodes.KEYSYM_RETURN) {
                if (input.isEmpty()) return false
                pendingCommit = input.toString()
                clearCompositionInternal()
                return true
            }
            if (keysym == KeyCodes.KEYSYM_ESCAPE) {
                if (input.isEmpty()) return false
                if (!clearWholeOnEscape && confirmedSegments.isNotEmpty() && tailStart < input.length) {
                    input.setLength(tailStart)
                    pageIndex = 0
                } else {
                    clearCompositionInternal()
                }
                return true
            }
            val ch = KeyCodes.charForKeysym(keysym) ?: return false
            if (ch == ',') {
                pendingCommit = if (input.isNotEmpty() || confirmedSegments.isNotEmpty()) {
                    val primary = if (tailInput.isNotEmpty()) {
                        resolvePages(tailInput).firstOrNull()?.firstOrNull().orEmpty()
                    } else {
                        ""
                    }
                    val phrase = "$confirmedText$primary"
                    recordMemorizedPhrase(phrase)
                    clearCompositionInternal()
                    "$phrase，"
                } else {
                    "，"
                }
                return true
            }
            if (ch in 'a'..'z' || ch in '2'..'9' || ch == '\'') {
                input.append(ch)
                pageIndex = 0
                return true
            }
            return false
        }

        override fun getCommitText(sessionId: Long): String? {
            val out = pendingCommit
            pendingCommit = null
            return out
        }

        override fun getSnapshot(sessionId: Long): RimeNativeSnapshot {
            val raw = input.toString()
            val tail = tailInput
            val pages = resolvePages(tail)
            val isComposing = raw.isNotEmpty() || confirmedSegments.isNotEmpty()
            val safePage = if (pages.isEmpty()) 0 else pageIndex.coerceIn(0, pages.lastIndex)
            val isTrad = options[EngineOptions.TRADITIONALIZATION] == true
            val pageCandidates = pages.getOrNull(safePage).orEmpty().map { cand ->
                if (isTrad) s2tMap[cand] ?: cand else cand
            }
            val preeditDisplay = if (confirmedSegments.isNotEmpty()) {
                "$confirmedText$tail"
            } else {
                raw
            }
            return RimeNativeSnapshot(
                schemaId = currentSchema,
                schemaName = currentSchema,
                isComposing = isComposing,
                isAsciiMode = options[EngineOptions.ASCII_MODE] == true,
                isTraditional = isTrad,
                preedit = preeditDisplay,
                commitTextPreview = "$confirmedText${pageCandidates.firstOrNull().orEmpty()}",
                pageIndex = safePage,
                isLastPage = pages.isEmpty() || safePage >= pages.lastIndex,
                highlightedIndex = 0,
                candidateTexts = pageCandidates,
                candidateComments = pageCandidates.map { candidateCommentsByText[it] },
                rawInput = raw,
                caretPos = raw.length
            )
        }

        override fun selectCandidateOnCurrentPage(sessionId: Long, indexOnPage: Int): Boolean {
            val tail = tailInput
            val pages = resolvePages(tail)
            val list = pages.getOrNull(pageIndex) ?: return false
            val base = list.getOrNull(indexOnPage) ?: return false
            val isTrad = options[EngineOptions.TRADITIONALIZATION] == true
            val text = if (isTrad) s2tMap[base] ?: base else base
            // Single-char "妈"/"马" on multi-syllable tail demonstrates partial commit vs in-composition confirm
            val isPartialCandidate = (base == "妈" || base == "马") &&
                (tail == "ma'62" || tail == "6262" || tail == "626262" || tail == "6264'26")
            if (isPartialCandidate) {
                val consumedLen = if (tail == "ma'62") 3 else 2
                if (partialCommitMode && confirmedSegments.isEmpty()) {
                    pendingCommit = text
                    val nextTail = tail.substring(consumedLen)
                    input.clear()
                    input.append(nextTail)
                    pageIndex = 0
                } else {
                    val start = tailStart
                    confirmedSegments.add(
                        ConfirmedSegment(
                            text = text,
                            inputStart = start,
                            inputEnd = start + consumedLen
                        )
                    )
                    pageIndex = 0
                }
                return true
            }
            val committed = confirmedText + text
            recordMemorizedPhrase(committed)
            pendingCommit = committed
            clearCompositionInternal()
            return true
        }

        override fun changePage(sessionId: Long, backward: Boolean): Boolean {
            val pages = resolvePages(tailInput)
            if (pages.size <= 1) return false
            val next = if (backward) pageIndex - 1 else pageIndex + 1
            if (next !in pages.indices) return false
            pageIndex = next
            return true
        }

        override fun selectSchema(sessionId: Long, schemaId: String): Boolean {
            if (throwOnNextSelectSchema) {
                throwOnNextSelectSchema = false
                error("Simulated selectSchema failure")
            }
            if (failNextSelectSchema) {
                failNextSelectSchema = false
                return false
            }
            if (schemaId == "unsupported_schema") return false
            currentSchema = schemaId
            selectedSchemas.add(schemaId)
            lifecycleEvents.add("selectSchema:$sessionId:$schemaId")
            // Mirror librime behavior: switching schema resets per-schema switches until re-applied
            options[EngineOptions.TRADITIONALIZATION] = false
            clearComposition(sessionId)
            return true
        }

        override fun getCurrentSchema(sessionId: Long): String = currentSchema

        override fun getOption(sessionId: Long, optionName: String): Boolean = options[optionName] == true

        override fun setOption(sessionId: Long, optionName: String, value: Boolean) {
            options[optionName] = value
            setOptionsLog.add(optionName to value)
        }

        override fun clearComposition(sessionId: Long) {
            clearCompositionCount++
            clearCompositionInternal()
        }

        private fun clearCompositionInternal() {
            input.clear()
            confirmedSegments.clear()
            pageIndex = 0
        }

        private fun recordMemorizedPhrase(phrase: String) {
            if (!currentSchema.endsWith(RimeEngineMetadata.INCOGNITO_SUFFIX) && phrase.isNotEmpty()) {
                memorizedPhrases.add(phrase)
            }
        }

        override fun commitComposition(sessionId: Long): Boolean {
            if (input.isEmpty() && confirmedSegments.isEmpty()) return false
            if (tailInput.isNotEmpty()) {
                return selectCandidateOnCurrentPage(sessionId, 0)
            }
            val committed = confirmedText
            recordMemorizedPhrase(committed)
            pendingCommit = committed
            clearCompositionInternal()
            return true
        }

        override fun getSchemaList(): List<Pair<String, String>> = availableSchemas

        override fun getVersion(): String = "1.18.0"

        companion object {
            fun defaultStarterSchemas(): List<Pair<String, String>> = listOf(
                RimeEngineMetadata.SCHEMA_PINYIN_26 to "DuoIME 26键拼音",
                RimeEngineMetadata.SCHEMA_T9_PINYIN to "DuoIME 9键拼音",
                RimeEngineMetadata.SCHEMA_FLYPY to "DuoIME 小鹤双拼",
                "${RimeEngineMetadata.SCHEMA_PINYIN_26}${RimeEngineMetadata.INCOGNITO_SUFFIX}" to "DuoIME 26键拼音 (无痕)",
                "${RimeEngineMetadata.SCHEMA_T9_PINYIN}${RimeEngineMetadata.INCOGNITO_SUFFIX}" to "DuoIME 9键拼音 (无痕)",
                "${RimeEngineMetadata.SCHEMA_FLYPY}${RimeEngineMetadata.INCOGNITO_SUFFIX}" to "DuoIME 小鹤双拼 (无痕)"
            )
        }

        private fun resolvePages(raw: String): List<List<String>> {
            if (raw.isEmpty()) return emptyList()
            return pagedDict[raw] ?: listOf(listOf(raw))
        }
    }

    private fun testPaths(assetsUpdated: Boolean = false, withStagingDefaultYaml: Boolean = true): RimeWorkspacePaths {
        val root = Files.createTempDirectory("duoime-rime-engine-test").toFile()
        root.deleteOnExit()
        val stagingDir = File(root, "user/build").apply { mkdirs() }
        if (withStagingDefaultYaml) {
            File(stagingDir, "default.yaml").writeText("deployed: true\n")
        }
        return RimeWorkspacePaths(
            sharedDir = File(root, "shared"),
            userDir = File(root, "user"),
            prebuiltDir = File(root, "shared/build"),
            stagingDir = stagingDir,
            assetsUpdated = assetsUpdated
        )
    }

    private fun createEngine(
        bridge: FakeRimeNativeBridge,
        initialSchemaId: String = EngineSchemas.PINYIN_26,
        initialVariant: ChineseVariant = ChineseVariant.SIMPLIFIED,
        initialIncognito: Boolean = false,
        paths: RimeWorkspacePaths = testPaths()
    ): RimeInputEngine = RimeInputEngine(
        bridge = bridge,
        paths = paths,
        distributionVersion = "0.1.0",
        initialConfig = RimeInitialConfig(
            schemaId = initialSchemaId,
            variant = initialVariant,
            incognito = initialIncognito
        ),
        runNative = { block -> block() }
    )

    private fun typeChars(engine: RimeInputEngine, text: String) {
        for (ch in text) {
            engine.onKey(EngineKeyEvent.fromChar(ch))
        }
    }

    @Test
    fun pinyin26FlypyEnglishAndBidirectionalPagingWorkEndToEnd() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge)
        assertEquals("1.18.0", engine.rimeVersion)
        assertEquals(EngineSchemas.PINYIN_26, engine.state.value.schemaId)
        assertEquals(InputMode.PINYIN_26, engine.state.value.mode)

        // 26-key Pinyin + bidirectional paging (forward then back to page 0)
        typeChars(engine, "nihao")
        val page0 = engine.state.value
        assertTrue(page0.isComposing)
        assertEquals(0, page0.pageIndex)
        assertFalse(page0.hasPrevPage)
        assertTrue(page0.hasNextPage)
        assertEquals(listOf("你好", "拟好", "尼浩"), page0.candidates.map { it.text })

        assertTrue(engine.page(forward = true))
        val page1 = engine.state.value
        assertEquals(1, page1.pageIndex)
        assertTrue(page1.hasPrevPage)
        assertFalse(page1.hasNextPage)
        assertEquals(listOf("泥嚎", "你号"), page1.candidates.map { it.text })
        assertFalse("Paging past last page must return false", engine.page(forward = true))

        assertTrue(engine.page(forward = false))
        assertEquals(0, engine.state.value.pageIndex)
        assertEquals(KeyProcessResult.CommitText("你好"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        // Xiaohe Flypy schema
        assertTrue(engine.selectSchema(EngineSchemas.DOUBLE_PINYIN_FLYPY))
        assertEquals(RimeEngineMetadata.SCHEMA_FLYPY, bridge.selectedSchemas.last())
        assertEquals(EngineSchemas.DOUBLE_PINYIN_FLYPY, engine.state.value.schemaId)
        typeChars(engine, "nihc")
        assertEquals(KeyProcessResult.CommitText("你好"), engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_SPACE)))

        // English schema passes through cleanly
        assertTrue(engine.selectSchema(EngineSchemas.ENGLISH))
        assertEquals(InputMode.ENGLISH, engine.state.value.mode)
        assertEquals(KeyProcessResult.PassThrough, engine.onKey(EngineKeyEvent.fromChar('a')))

        engine.close()
        assertEquals(1, bridge.releaseCount)
        assertEquals(listOf(1L), bridge.destroyedSessions)
    }

    @Test
    fun t9SyllableCoordinatorHandles6262ReduplicationUnlockBackspaceAndPartialCommit() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        assertEquals(InputMode.PINYIN_T9, engine.state.value.mode)
        assertEquals(EngineSchemas.T9_PINYIN, engine.state.value.schemaId)

        // Type 6262 -> rail offers "ma"
        typeChars(engine, "6262")
        val initialSnap = engine.state.value
        assertTrue(initialSnap.isComposing)
        assertTrue(initialSnap.lockedSyllables.isEmpty())
        val firstMaIdx = initialSnap.syllables.indexOf("ma")
        assertTrue("Expected 'ma' in 6262 options: ${initialSnap.syllables}", firstMaIdx >= 0)

        // 1st lock: "ma" -> replays "ma'62" to Rime, displays decoded "ma'ma", offers second "ma"
        assertTrue(engine.selectSyllable(firstMaIdx))
        val afterLock1 = engine.state.value
        assertEquals(listOf("ma"), afterLock1.lockedSyllables)
        assertEquals("ma'ma", afterLock1.preedit)
        val secondMaIdx = afterLock1.syllables.indexOf("ma")
        assertTrue("Expected second 'ma' option: ${afterLock1.syllables}", secondMaIdx >= 0)

        // 2nd lock: ["ma", "ma"] -> replays "ma'ma", yields "妈妈"
        assertTrue(engine.selectSyllable(secondMaIdx))
        val afterLock2 = engine.state.value
        assertEquals(listOf("ma", "ma"), afterLock2.lockedSyllables)
        assertEquals("ma'ma", afterLock2.preedit)
        assertTrue("妈妈" in afterLock2.candidates.map { it.text })

        // Backspace trims second "ma" lock while preserving first "ma" lock (decoded without raw '6')
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)
        assertEquals("ma'o", engine.state.value.preedit)

        // Re-append '2' and test partial & full unlock
        typeChars(engine, "2")
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(listOf("ma", "ma"), engine.state.value.lockedSyllables)

        assertTrue(engine.unlockSyllablesFrom(1))
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)
        assertEquals("ma'ma", engine.state.value.preedit)

        assertTrue(engine.unlockSyllablesFrom(0))
        assertTrue(engine.state.value.lockedSyllables.isEmpty())
        assertEquals("ma'ma", engine.state.value.preedit)

        // Partial commit mode: select single char "妈" -> commits "妈", re-syncs remaining "62"
        bridge.enableImmediatePartialCommitMode(true)
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(KeyProcessResult.CommitText("妈"), engine.selectCandidate(1))
        val afterPartial = engine.state.value
        assertTrue(afterPartial.isComposing)
        assertTrue(afterPartial.lockedSyllables.isEmpty())
        assertTrue("ma" in afterPartial.syllables)
        assertEquals(KeyProcessResult.CommitText("妈"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        // In-composition confirmed prefix mode: replays remaining uncommitted tail so syllable rail stays active!
        bridge.enableImmediatePartialCommitMode(false)
        typeChars(engine, "6262")
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1))
        val afterConfirm = engine.state.value
        assertTrue(afterConfirm.isComposing)
        assertEquals("妈ma", afterConfirm.preedit)
        assertEquals("妈ma", afterConfirm.composingText)
        assertTrue(afterConfirm.lockedSyllables.isEmpty())
        val remainingMaIdx = afterConfirm.syllables.indexOf("ma")
        assertTrue(
            "Rail must expose remaining syllable options after partial select: ${afterConfirm.syllables}",
            remainingMaIdx >= 0
        )
        assertTrue(
            "Rail lock must work on remaining tail after partial selection",
            engine.selectSyllable(remainingMaIdx)
        )
        assertEquals("妈ma", engine.state.value.preedit)
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)
        assertEquals(KeyProcessResult.CommitText("妈妈"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        engine.close()
    }

    @Test
    fun t9ConfirmedPrefixStackSupportsMultiSegmentLockingCrossPageBackspaceUndoAndEmptyTailFlows() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)

        // 1) Multi-segment stack: 626262 -> select "妈" -> lock "ma" -> select "马" -> page 1 -> select "拿" => "妈马拿"
        typeChars(engine, "626262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈"
        assertEquals("妈ma'ma", engine.state.value.preedit)
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals("妈ma'ma", engine.state.value.preedit)
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)

        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "马" on "ma'62"
        assertEquals("妈马ma", engine.state.value.preedit)
        assertTrue(engine.state.value.lockedSyllables.isEmpty())
        assertTrue("Expected 'ma' in remaining tail syllables", "ma" in engine.state.value.syllables)
        assertTrue(engine.page(forward = true))
        assertEquals(1, engine.state.value.pageIndex)
        assertEquals("妈马ma", engine.state.value.preedit)
        assertEquals(KeyProcessResult.CommitText("妈马拿"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        // 2) Backspace undo across confirmed segment boundary restores prior raw digits & locked syllables
        typeChars(engine, "6262")
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈", tail "62"
        assertEquals("妈ma", engine.state.value.preedit)

        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals("妈o", engine.state.value.preedit)
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        val syntheticSnap = engine.state.value
        assertTrue(syntheticSnap.isComposing)
        assertEquals("妈", syntheticSnap.preedit)
        assertEquals("妈", syntheticSnap.composingText)
        assertEquals(listOf("妈"), syntheticSnap.candidates.map { it.text })
        assertTrue(syntheticSnap.syllables.isEmpty())
        assertTrue(syntheticSnap.lockedSyllables.isEmpty())
        assertFalse(engine.selectSyllable(0))
        assertFalse(engine.unlockSyllablesFrom(0))
        assertFalse(engine.page(forward = true))
        assertEquals(KeyProcessResult.PassThrough, engine.selectCandidate(1))

        // 3rd Backspace pops "妈" segment and restores prior "ma'62" with lock intact
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals("ma'ma", engine.state.value.preedit)
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)
        engine.reset()

        // 3) Synthetic empty-tail commit via candidate #0, Space, Return, '0', punctuation, and ASCII PassThrough
        fun enterSyntheticConfirmedMa() {
            typeChars(engine, "6262")
            assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈"
            assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
            assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
            assertEquals("妈", engine.state.value.preedit)
        }

        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.CommitText("妈"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.CommitText("妈"), engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_SPACE)))
        assertFalse(engine.state.value.isComposing)

        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.CommitText("妈"), engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_RETURN)))
        assertFalse(engine.state.value.isComposing)

        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.CommitText("妈"), engine.onKey(EngineKeyEvent.fromChar('0')))
        assertFalse(engine.state.value.isComposing)

        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.CommitText("妈，"), engine.onKey(EngineKeyEvent.fromChar(',')))
        assertFalse(engine.state.value.isComposing)

        // ASCII PassThrough (e.g. uppercase 'A') preserves composingText="妈" so sink flushes before 'A'
        enterSyntheticConfirmedMa()
        assertEquals(KeyProcessResult.PassThrough, engine.onKey(EngineKeyEvent.fromChar('A')))
        assertTrue(engine.state.value.isComposing)
        assertEquals("妈", engine.state.value.composingText)
        engine.reset()

        // Re-typing digits from synthetic empty-tail appends new uncommitted tail cleanly
        enterSyntheticConfirmedMa()
        typeChars(engine, "62")
        assertEquals("妈ma", engine.state.value.preedit)
        assertEquals(KeyProcessResult.CommitText("妈马"), engine.selectCandidate(1))
        assertFalse(engine.state.value.isComposing)

        // 4) Coordinator invariant: full-preedit non-ASCII confirmation with empty tail NEVER falls back to rawInput
        val coordinator = T9SyllableCoordinator()
        coordinator.appendDigit('6')
        coordinator.appendDigit('2')
        coordinator.appendDigit('6')
        coordinator.appendDigit('2')
        val fullConfirmSnap = RimeNativeSnapshot(
            schemaId = RimeEngineMetadata.SCHEMA_T9_PINYIN,
            schemaName = "T9",
            isComposing = true,
            isAsciiMode = false,
            isTraditional = false,
            preedit = "妈妈",
            commitTextPreview = "妈妈",
            pageIndex = 0,
            isLastPage = true,
            highlightedIndex = 0,
            candidateTexts = listOf("妈妈"),
            candidateComments = listOf(null),
            rawInput = "6262",
            caretPos = 4
        )
        val fullOutcome = coordinator.syncAfterSelection(committedText = null, postSnapshot = fullConfirmSnap)
        assertEquals("妈妈", fullOutcome.commitText)
        assertFalse(fullOutcome.needsReplay)
        assertTrue(fullOutcome.needsNativeCommit)
        assertFalse(coordinator.isActive)

        // 5) Explicit tail delimiter preservation: "6264'26" -> select "妈" must replay "64'26" (NOT "6426" / "nian")!
        typeChars(engine, "6264'26")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈"
        val afterDelimitedPartial = engine.state.value
        assertEquals("妈mi'an", afterDelimitedPartial.preedit)
        assertEquals(listOf("你安", "泥岸"), afterDelimitedPartial.candidates.map { it.text })
        assertFalse(
            "Explicit delimiter must keep 64'26 split (not merged into nian)",
            "nian" in afterDelimitedPartial.syllables
        )
        assertTrue("Expected 'ni' for leading 64 segment", "ni" in afterDelimitedPartial.syllables)
        assertEquals(KeyProcessResult.CommitText("妈你安"), engine.selectCandidate(0))
        assertFalse(engine.state.value.isComposing)

        // 6) Coordinator distinguishes explicit user '\'' (even when Rime renders '\'' as space) from Rime auto-space
        fun snapWithPreedit(preedit: String, rawInput: String) = RimeNativeSnapshot(
            schemaId = RimeEngineMetadata.SCHEMA_T9_PINYIN,
            schemaName = "T9",
            isComposing = true,
            isAsciiMode = false,
            isTraditional = false,
            preedit = preedit,
            commitTextPreview = preedit,
            pageIndex = 0,
            isLastPage = true,
            highlightedIndex = 0,
            candidateTexts = listOf("你安"),
            candidateComments = listOf(null),
            rawInput = rawInput,
            caretPos = rawInput.length
        )

        val spaceRenderedExplicit = T9SyllableCoordinator()
        for (ch in "6264'26") {
            if (ch == '\'') spaceRenderedExplicit.appendDelimiter() else spaceRenderedExplicit.appendDigit(ch)
        }
        val explicitOutcome = spaceRenderedExplicit.syncAfterSelection(null, snapWithPreedit("妈64 26", "6264'26"))
        assertFalse(explicitOutcome.needsReplay)
        assertEquals("64'26", spaceRenderedExplicit.buildReplaySequence())

        val autoSegmented = T9SyllableCoordinator()
        for (ch in "626426") autoSegmented.appendDigit(ch)
        val autoOutcome = autoSegmented.syncAfterSelection(null, snapWithPreedit("妈64 26", "626426"))
        assertFalse(autoOutcome.needsReplay)
        assertEquals("6426", autoSegmented.buildReplaySequence())
        assertTrue("Un-delimited 6426 tail must keep 'nian' available", "nian" in autoSegmented.currentOptions())

        engine.close()
    }

    @Test
    fun incognitoAndDisableUserDictSwapToCompanionSchemaPreservingLogicalIdAndTraditionalization() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialVariant = ChineseVariant.TRADITIONAL)

        assertEquals(RimeEngineMetadata.SCHEMA_PINYIN_26, bridge.selectedSchemas.last())
        assertEquals(EngineSchemas.PINYIN_26, engine.state.value.schemaId)
        assertEquals(ChineseVariant.TRADITIONAL, engine.state.value.variant)

        // Enabling INCOGNITO swaps native schema to *_incognito while preserving logical schemaId & S/T
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_pinyin_26_incognito", bridge.selectedSchemas.last())
        assertEquals(EngineSchemas.PINYIN_26, engine.state.value.schemaId)
        assertEquals(ChineseVariant.TRADITIONAL, engine.state.value.variant)

        // Switching to T9 while incognito selects duoime_t9_incognito & preserves S/T output ("媽媽")
        assertTrue(engine.selectSchema(EngineSchemas.T9_PINYIN))
        assertEquals("duoime_t9_incognito", bridge.selectedSchemas.last())
        assertEquals(EngineSchemas.T9_PINYIN, engine.state.value.schemaId)
        typeChars(engine, "6262")
        assertEquals("媽媽", engine.state.value.candidates.first().text)

        // Turning off INCOGNITO while DISABLE_USER_DICT=true stays on *_incognito
        engine.setOption(EngineOptions.DISABLE_USER_DICT, true)
        engine.setOption(EngineOptions.INCOGNITO, false)
        assertEquals("duoime_t9_incognito", bridge.getCurrentSchema(1L))

        // Turning off both returns to regular duoime_t9
        engine.setOption(EngineOptions.DISABLE_USER_DICT, false)
        assertEquals("duoime_t9", bridge.selectedSchemas.last())
        assertEquals(EngineSchemas.T9_PINYIN, engine.state.value.schemaId)

        // Custom M2-2 schema degrades gracefully with empty T9 rail when deployed in getSchemaList()
        bridge.availableSchemas = FakeRimeNativeBridge.defaultStarterSchemas() +
            ("custom_user_schema" to "Custom User Schema")
        assertTrue(engine.selectSchema("custom_user_schema"))
        assertEquals("custom_user_schema", engine.state.value.schemaId)
        typeChars(engine, "6262")
        assertTrue(engine.state.value.syllables.isEmpty())
        assertTrue(engine.state.value.lockedSyllables.isEmpty())

        // Enabling incognito on a custom schema without *_incognito fails closed to duoime_pinyin_26_incognito
        // while preserving logical schemaId so disabling incognito restores custom_user_schema
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_pinyin_26_incognito", bridge.selectedSchemas.last())
        assertEquals("custom_user_schema", engine.state.value.schemaId)

        engine.setOption(EngineOptions.INCOGNITO, false)
        assertEquals("custom_user_schema", bridge.selectedSchemas.last())
        assertEquals("custom_user_schema", engine.state.value.schemaId)

        engine.close()
    }

    @Test(expected = UnsatisfiedLinkError::class)
    fun missingNativeLibraryPropagatesFromRimeInputEngineInit() {
        createEngine(FakeRimeNativeBridge(failAcquire = true))
    }

    @Test
    fun t9CompletionDigitsInsertBeforeDelimiterPreservingFollowingSyllable() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)

        // Enter incomplete first syllable "6", delimiter "'", then second syllable "62" -> "6'62"
        typeChars(engine, "6'62")
        val options = engine.state.value.syllables
        val niIdx = options.indexOf("ni")
        assertTrue("Expected completion 'ni' for 6'62: $options", niIdx >= 0)

        // Selecting "ni" must insert missing '4' before '\'' -> replays "ni'62" and displays "ni'ma"
        assertTrue(engine.selectSyllable(niIdx))
        assertEquals(listOf("ni"), engine.state.value.lockedSyllables)
        assertEquals("ni'ma", engine.state.value.preedit)

        // Following syllable "62" remains intact and lockable as "ma" -> "ni'ma"
        val maIdx = engine.state.value.syllables.indexOf("ma")
        assertTrue("Expected 'ma' for trailing 62: ${engine.state.value.syllables}", maIdx >= 0)
        assertTrue(engine.selectSyllable(maIdx))
        assertEquals(listOf("ni", "ma"), engine.state.value.lockedSyllables)
        assertEquals("ni'ma", engine.state.value.preedit)

        engine.close()
    }

    @Test
    fun unavailableInitialSchemaRejectsInitializationAndReleasesResources() {
        // When zero valid schemas exist in librime's schema list, init must fail closed and release resources
        val bridge = FakeRimeNativeBridge().apply { availableSchemas = emptyList() }
        val error = runCatching {
            createEngine(bridge, initialSchemaId = "unsupported_schema")
        }.exceptionOrNull()
        assertTrue(
            "Expected IllegalStateException when no schemas are available, got: $error",
            error is IllegalStateException
        )
        assertEquals(listOf(1L), bridge.destroyedSessions)
        assertEquals(1, bridge.acquireCount)
        assertEquals(1, bridge.releaseCount)

        // When a stale custom schema is requested while starter schemas exist, init falls back cleanly to PINYIN_26
        val fallbackBridge = FakeRimeNativeBridge()
        val fallbackEngine = createEngine(fallbackBridge, initialSchemaId = "removed_custom_schema")
        assertEquals(EngineSchemas.PINYIN_26, fallbackEngine.state.value.schemaId)
        assertEquals(RimeEngineMetadata.SCHEMA_PINYIN_26, fallbackBridge.selectedSchemas.last())
        fallbackEngine.close()
    }

    @Test
    fun negativeArm64TaggedSessionIdWorksAcrossFullLifecycleAndFailureCleanup() {
        val taggedSessionId = 0xb4000072a1c34000uL.toLong()
        assertTrue("ARM64 Scudo tagged pointer must be negative as signed Long", taggedSessionId < 0L)

        val bridge = FakeRimeNativeBridge().apply { nextSession = taggedSessionId }
        val engine = createEngine(bridge)
        typeChars(engine, "nihao")
        assertTrue(engine.state.value.isComposing)
        assertTrue(engine.page(forward = true))
        assertTrue(engine.page(forward = false))
        assertEquals(KeyProcessResult.CommitText("你好"), engine.selectCandidate(0))

        assertTrue(engine.selectSchema(EngineSchemas.DOUBLE_PINYIN_FLYPY))
        assertTrue(engine.selectSchema(EngineSchemas.T9_PINYIN))
        typeChars(engine, "6262")
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertTrue(engine.unlockSyllablesFrom(0))
        engine.setOption(EngineOptions.TRADITIONALIZATION, true)
        engine.reset()
        assertTrue(engine.deployWorkspace())

        engine.close()
        // deployWorkspace destroyed taggedSessionId and created taggedSessionId + 1, which close() destroys
        assertEquals(listOf(taggedSessionId, taggedSessionId + 1L), bridge.destroyedSessions)
        assertEquals(1, bridge.releaseCount)

        // Initial schema selection failure with negative tagged ID must destroySession(taggedId) & release runtime
        val failBridge = FakeRimeNativeBridge().apply {
            nextSession = taggedSessionId
            availableSchemas = emptyList()
        }
        val err = runCatching {
            createEngine(failBridge, initialSchemaId = "unsupported_schema")
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $err", err is IllegalStateException)
        assertEquals(listOf(taggedSessionId), failBridge.destroyedSessions)
        assertEquals(1, failBridge.acquireCount)
        assertEquals(1, failBridge.releaseCount)
    }

    @Test
    fun initDeploysWorkspaceWhenAssetsUpdatedOrStagingDefaultYamlMissing() {
        val upToDateBridge = FakeRimeNativeBridge()
        createEngine(
            bridge = upToDateBridge,
            paths = testPaths(assetsUpdated = false, withStagingDefaultYaml = true)
        ).close()
        assertEquals(0, upToDateBridge.deployCount)

        val updatedAssetsBridge = FakeRimeNativeBridge()
        createEngine(
            bridge = updatedAssetsBridge,
            paths = testPaths(assetsUpdated = true, withStagingDefaultYaml = true)
        ).close()
        assertEquals(1, updatedAssetsBridge.deployCount)

        val missingStagingBridge = FakeRimeNativeBridge()
        createEngine(
            bridge = missingStagingBridge,
            paths = testPaths(assetsUpdated = false, withStagingDefaultYaml = false)
        ).close()
        assertEquals(1, missingStagingBridge.deployCount)

        val failingDeployBridge = FakeRimeNativeBridge(failDeploy = true)
        val deployErr = runCatching {
            createEngine(
                bridge = failingDeployBridge,
                paths = testPaths(assetsUpdated = true, withStagingDefaultYaml = false)
            )
        }.exceptionOrNull()
        assertTrue(
            "Expected IllegalStateException on deploy failure, got $deployErr",
            deployErr is IllegalStateException
        )
        assertEquals(1, failingDeployBridge.deployCount)
        assertEquals(1, failingDeployBridge.acquireCount)
        assertEquals(1, failingDeployBridge.releaseCount)
        assertTrue(failingDeployBridge.destroyedSessions.isEmpty())
    }

    @Test
    fun deployWorkspaceDestroysOldSessionBeforeDeployAndRecreatesSessionAfterward() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge)
        bridge.lifecycleEvents.clear()

        assertTrue(engine.deployWorkspace())
        assertEquals(
            listOf("destroy:1", "deploy", "create:2", "selectSchema:2:${RimeEngineMetadata.SCHEMA_PINYIN_26}"),
            bridge.lifecycleEvents
        )
        typeChars(engine, "nihao")
        assertEquals(KeyProcessResult.CommitText("你好"), engine.selectCandidate(0))
        engine.close()
        assertEquals(listOf(1L, 2L), bridge.destroyedSessions)

        // When deploy returns false, engine still recreates a usable session and returns false
        val failDeployBridge = FakeRimeNativeBridge(failDeploy = true)
        val failDeployEngine = createEngine(
            bridge = failDeployBridge,
            paths = testPaths(assetsUpdated = false, withStagingDefaultYaml = true)
        )
        failDeployBridge.lifecycleEvents.clear()
        assertFalse(failDeployEngine.deployWorkspace())
        assertEquals(
            listOf("destroy:1", "deploy", "create:2", "selectSchema:2:${RimeEngineMetadata.SCHEMA_PINYIN_26}"),
            failDeployBridge.lifecycleEvents
        )
        failDeployEngine.close()

        // When post-deploy createSession returns 0, engine closes cleanly releasing refcount once
        val zeroRecreateBridge = FakeRimeNativeBridge()
        val zeroRecreateEngine = createEngine(zeroRecreateBridge)
        zeroRecreateBridge.failNextCreateSession = true
        assertFalse(zeroRecreateEngine.deployWorkspace())
        assertFalse(zeroRecreateEngine.state.value.isComposing)
        assertEquals(1, zeroRecreateBridge.releaseCount)
        zeroRecreateEngine.close()
        assertEquals(1, zeroRecreateBridge.releaseCount)
        assertEquals(listOf(1L), zeroRecreateBridge.destroyedSessions)
    }

    @Test
    fun deployWorkspaceExceptionSafetyAndReloadOverlapExclusivity() {
        // 1) Throw inside bridge.deployWorkspace() still recreates session & keeps engine usable
        val throwDeployBridge = FakeRimeNativeBridge()
        val throwDeployEngine = createEngine(throwDeployBridge)
        throwDeployBridge.throwOnNextDeploy = true
        val deployErr = runCatching { throwDeployEngine.deployWorkspace() }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $deployErr", deployErr is IllegalStateException)
        assertEquals(0, throwDeployBridge.releaseCount)
        typeChars(throwDeployEngine, "nihao")
        assertEquals(KeyProcessResult.CommitText("你好"), throwDeployEngine.selectCandidate(0))
        throwDeployEngine.close()
        assertEquals(listOf(1L, 2L), throwDeployBridge.destroyedSessions)
        assertEquals(1, throwDeployBridge.releaseCount)

        // 2) Throw inside post-deploy createSession() closes engine & releases runtime refcount
        val throwCreateBridge = FakeRimeNativeBridge()
        val throwCreateEngine = createEngine(throwCreateBridge)
        throwCreateBridge.throwOnNextCreateSession = true
        val createErr = runCatching { throwCreateEngine.deployWorkspace() }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $createErr", createErr is IllegalStateException)
        assertEquals(1, throwCreateBridge.releaseCount)
        assertEquals(listOf(1L), throwCreateBridge.destroyedSessions)
        throwCreateEngine.close()
        assertEquals(1, throwCreateBridge.releaseCount)

        // 3) Throw inside post-deploy selectSchema() destroys the newly created session & releases runtime
        val throwSchemaBridge = FakeRimeNativeBridge()
        val throwSchemaEngine = createEngine(throwSchemaBridge)
        throwSchemaBridge.throwOnNextSelectSchema = true
        val schemaErr = runCatching { throwSchemaEngine.deployWorkspace() }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $schemaErr", schemaErr is IllegalStateException)
        assertEquals(1, throwSchemaBridge.releaseCount)
        assertEquals(listOf(1L, 2L), throwSchemaBridge.destroyedSessions)
        throwSchemaEngine.close()
        assertEquals(1, throwSchemaBridge.releaseCount)

        // 4) Reload overlap: Engine #2 init(assetsUpdated=true) rejects deploy while Engine #1 stays alive
        val sharedBridge = FakeRimeNativeBridge()
        val overlapBridge = object : RimeNativeBridge by sharedBridge {
            var activeCount: Int = 0
            override fun acquireRuntime(paths: RimeWorkspacePaths, distributionVersion: String): Boolean {
                val ok = sharedBridge.acquireRuntime(paths, distributionVersion)
                if (ok) activeCount++
                return ok
            }

            override fun releaseRuntime() {
                if (activeCount > 0) activeCount--
                sharedBridge.releaseRuntime()
            }

            override fun deployWorkspace(): Boolean {
                if (activeCount != 1) return false
                return sharedBridge.deployWorkspace()
            }
        }
        val sharedPaths = testPaths(assetsUpdated = false, withStagingDefaultYaml = true)
        val engine1 = RimeInputEngine(
            bridge = overlapBridge,
            paths = sharedPaths,
            distributionVersion = "0.1.0",
            runNative = { block -> block() }
        )
        assertEquals(1, overlapBridge.activeCount)
        val overlapErr = runCatching {
            RimeInputEngine(
                bridge = overlapBridge,
                paths = sharedPaths.copy(assetsUpdated = true),
                distributionVersion = "0.1.0",
                runNative = { block -> block() }
            )
        }.exceptionOrNull()
        assertTrue("Expected deploy rejection during overlap, got $overlapErr", overlapErr is IllegalStateException)
        assertEquals(1, overlapBridge.activeCount)
        assertEquals(0, sharedBridge.deployCount)
        // Engine #1 remains intact and fully functional
        typeChars(engine1, "nihao")
        assertEquals(KeyProcessResult.CommitText("你好"), engine1.selectCandidate(0))
        engine1.close()
        assertEquals(0, overlapBridge.activeCount)

        // 5) selectSchema returning false during deployWorkspace() fails closed via closeLocked()
        val failSchemaBridge = FakeRimeNativeBridge()
        val failSchemaEngine = createEngine(failSchemaBridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        failSchemaBridge.failNextSelectSchema = true
        assertFalse(failSchemaEngine.deployWorkspace())
        assertEquals(1, failSchemaBridge.releaseCount)
        assertEquals(listOf(1L, 2L), failSchemaBridge.destroyedSessions)
        assertFalse(failSchemaEngine.state.value.isComposing)
        failSchemaEngine.close()
        assertEquals(1, failSchemaBridge.releaseCount)

        // 6) CancellationException during deployWorkspace() propagates immediately without recreating session
        val cancelDeployBridge = FakeRimeNativeBridge()
        val cancelDeployEngine = createEngine(cancelDeployBridge)
        cancelDeployBridge.lifecycleEvents.clear()
        cancelDeployBridge.cancelOnNextDeploy = true
        val cancelErr = runCatching { cancelDeployEngine.deployWorkspace() }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)
        assertEquals(listOf("destroy:1", "deploy"), cancelDeployBridge.lifecycleEvents)
        assertEquals(1, cancelDeployBridge.releaseCount)

        // 7) .deploy_pending marker persists across failed deploy and clears once deploy succeeds
        val pendingPaths = testPaths(assetsUpdated = true, withStagingDefaultYaml = true)
        val pendingMarker = File(pendingPaths.stagingDir, RimeWorkspaceInstaller.DEPLOY_PENDING_FILE)
        pendingMarker.writeText("pending\n")
        val failedPendingBridge = FakeRimeNativeBridge(failDeploy = true)
        assertTrue(runCatching { createEngine(failedPendingBridge, paths = pendingPaths) }.isFailure)
        assertTrue("Pending deploy marker must persist when deploy fails", pendingMarker.isFile)

        val okPendingBridge = FakeRimeNativeBridge()
        createEngine(okPendingBridge, paths = pendingPaths).close()
        assertFalse("Pending deploy marker must clear once deploy succeeds", pendingMarker.exists())

        // 8) Deferred PR #39 test: explicit RimeInputEngine.deployWorkspace() also clears .deploy_pending
        val explicitPaths = testPaths(assetsUpdated = false, withStagingDefaultYaml = true)
        val explicitBridge = FakeRimeNativeBridge()
        val explicitEngine = createEngine(explicitBridge, paths = explicitPaths)
        val explicitMarker = File(explicitPaths.stagingDir, RimeWorkspaceInstaller.DEPLOY_PENDING_FILE)
        explicitMarker.writeText("manual\n")
        assertTrue(explicitEngine.deployWorkspace())
        assertFalse("Explicit deployWorkspace() must clear .deploy_pending on success", explicitMarker.exists())
        explicitEngine.close()
    }

    @Test
    fun failClosedCustomSchemaIncognitoTrustsOnlyUnpatchedBuiltInIncognitoSchemas() {
        val paths = testPaths()
        val bridge = FakeRimeNativeBridge().apply {
            availableSchemas = FakeRimeNativeBridge.defaultStarterSchemas() + listOf(
                "my_custom" to "My Custom",
                "my_custom_incognito" to "My Custom (Untrusted Incognito)",
                "rime_ice" to "雾凇拼音"
            )
        }
        val engine = createEngine(bridge, paths = paths)
        assertFalse(
            "Nonexistent schema must be rejected via getSchemaList check",
            engine.selectSchema("phantom_schema")
        )

        // Tier 1: Untrusted user-imported *_incognito companion is NEVER selected; fails closed to
        // trusted built-in duoime_pinyin_26_incognito while preserving logicalSchemaId
        assertTrue(engine.selectSchema("my_custom"))
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_pinyin_26_incognito", bridge.selectedSchemas.last())
        assertEquals("my_custom", engine.state.value.schemaId)

        // Turning off incognito restores my_custom
        engine.setOption(EngineOptions.INCOGNITO, false)
        assertEquals("my_custom", bridge.selectedSchemas.last())

        // Tier 2: Custom schema without *_incognito falls back to duoime_pinyin_26_incognito
        assertTrue(engine.selectSchema("rime_ice"))
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_pinyin_26_incognito", bridge.selectedSchemas.last())
        assertEquals("rime_ice", engine.state.value.schemaId)

        // Tier 3: If userDir patches duoime_pinyin_26_incognito.custom.yaml OR spoofs its schema_id
        // under another filename (evil.schema.yaml), runtime refuses to trust it and fails closed
        val patchFile = File(paths.userDir, "duoime_pinyin_26_incognito.custom.yaml")
        patchFile.writeText("patch:\n  translator/enable_user_dict: true\n")
        engine.setOption(EngineOptions.INCOGNITO, false)
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_t9_incognito", bridge.selectedSchemas.last())
        assertEquals("rime_ice", engine.state.value.schemaId)
        assertTrue(patchFile.delete())

        val spoofedFile = File(paths.userDir, "evil.schema.yaml")
        spoofedFile.writeText("schema:\n  schema_id: duoime_pinyin_26_incognito\n  name: Spoofed\n")
        engine.setOption(EngineOptions.INCOGNITO, false)
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_t9_incognito", bridge.selectedSchemas.last())
        assertTrue(spoofedFile.delete())

        // Tier 4: When ONLY untrusted user *_incognito exists (zero trusted built-in incognito schemas),
        // fail closed to ASCII_MODE=true / English pass-through, preserving logicalSchemaId!
        bridge.availableSchemas = listOf(
            "rime_ice" to "雾凇拼音",
            "other_incognito" to "Untrusted Incognito"
        )
        engine.setOption(EngineOptions.INCOGNITO, false)
        assertEquals("rime_ice", bridge.selectedSchemas.last())
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals(InputMode.ENGLISH, engine.state.value.mode)
        assertEquals(EngineSchemas.ENGLISH, engine.state.value.schemaId)
        assertEquals(KeyProcessResult.PassThrough, engine.onKey(EngineKeyEvent.fromChar('a')))

        engine.setOption(EngineOptions.INCOGNITO, false)
        assertEquals("rime_ice", bridge.selectedSchemas.last())
        assertEquals("rime_ice", engine.state.value.schemaId)
        assertEquals(InputMode.PINYIN_26, engine.state.value.mode)
        assertFalse(engine.isClosed)
        engine.close()
        assertTrue(engine.isClosed)
    }

    @Test
    fun listSchemasAndRunWorkspaceTransactionEnforceExclusiveSessionDestructionAndFallbackRestore() {
        val bridge = FakeRimeNativeBridge().apply {
            availableSchemas = FakeRimeNativeBridge.defaultStarterSchemas() + ("rime_ice" to "雾凇拼音")
        }
        val paths = testPaths()
        val engine = createEngine(bridge, initialSchemaId = "rime_ice", paths = paths)

        // Default listSchemas hides *_incognito; includeIncognito=true exposes all
        val visible = engine.listSchemas()
        assertEquals(
            listOf("duoime_pinyin_26", "duoime_t9", "duoime_flypy", "rime_ice"),
            visible.map { it.id }
        )
        assertTrue(visible.first { it.id == "duoime_pinyin_26" }.isBuiltIn)
        assertFalse(visible.first { it.id == "rime_ice" }.isBuiltIn)
        assertEquals(7, engine.listSchemas(includeIncognito = true).size)

        // runWorkspaceTransaction destroys session BEFORE running block, clears .deploy_pending,
        // and falls back to PINYIN_26 cleanly if rime_ice was removed by the transaction
        bridge.lifecycleEvents.clear()
        val pendingFile = File(paths.stagingDir, RimeWorkspaceInstaller.DEPLOY_PENDING_FILE)
        val deployedList = engine.runWorkspaceTransaction { txPaths, deployer ->
            assertEquals(listOf("destroy:1"), bridge.lifecycleEvents)
            RimeWorkspaceInstaller.prepareStagingForRedeploy(txPaths, "tx_reset")
            assertTrue(pendingFile.isFile)
            bridge.availableSchemas = FakeRimeNativeBridge.defaultStarterSchemas()
            deployer.deployAndListSchemas()
        }
        assertEquals(3, deployedList?.size)
        assertFalse(".deploy_pending must clear after deployer succeeds", pendingFile.exists())
        assertEquals(
            listOf("destroy:1", "deploy", "create:2", "selectSchema:2:${RimeEngineMetadata.SCHEMA_PINYIN_26}"),
            bridge.lifecycleEvents
        )
        assertEquals(EngineSchemas.PINYIN_26, engine.state.value.schemaId)

        // Exception thrown by transaction block still restores session & rethrows to caller
        bridge.lifecycleEvents.clear()
        val txErr = runCatching {
            engine.runWorkspaceTransaction<Unit> { _, _ -> error("tx boom") }
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $txErr", txErr is IllegalStateException)
        assertEquals(0, bridge.releaseCount)
        assertEquals(
            listOf("destroy:2", "create:3", "selectSchema:3:${RimeEngineMetadata.SCHEMA_PINYIN_26}"),
            bridge.lifecycleEvents
        )
        engine.close()
        assertEquals(1, bridge.releaseCount)
    }

    @Test
    fun t9MultiSegmentPhraseLearningPreservesNativeCompositionAcrossLockingAndUndo() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        val clearsAfterInit = bridge.clearCompositionCount

        // 1) Multi-segment T9 phrase without rail lock: "6262" -> select "妈" -> select "马"
        typeChars(engine, "6262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈"
        assertEquals(KeyProcessResult.CommitText("妈马"), engine.selectCandidate(1)) // "马"
        assertEquals(clearsAfterInit, bridge.clearCompositionCount)
        assertTrue("Expected native memorization of '妈马'", "妈马" in bridge.memorizedPhrases)

        // 2) Multi-segment T9 phrase WITH mid-phrase syllable rail lock + paging: "626262" -> "妈马拿"
        typeChars(engine, "626262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈"
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "马"
        assertTrue(engine.page(forward = true))
        assertEquals(KeyProcessResult.CommitText("妈马拿"), engine.selectCandidate(0)) // "拿"
        assertEquals(clearsAfterInit, bridge.clearCompositionCount)
        assertTrue("Expected native memorization of '妈马拿'", "妈马拿" in bridge.memorizedPhrases)

        // 3) Backspace undo across 2nd segment preserves 1st segment natively without clearComposition
        bridge.memorizedPhrases.clear()
        typeChars(engine, "626262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈"
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "马", tail "62"
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals("妈马", engine.state.value.preedit)
        // Undo 2nd segment "马" back to "妈ma'62" (displayed as "妈ma'ma") while preserving 1st segment "妈" in librime
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals("妈ma'ma", engine.state.value.preedit)
        assertEquals(listOf("ma"), engine.state.value.lockedSyllables)
        assertEquals(clearsAfterInit, bridge.clearCompositionCount)
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "马" again
        assertTrue(engine.page(forward = true))
        assertEquals(KeyProcessResult.CommitText("妈马拿"), engine.selectCandidate(0))
        assertEquals(clearsAfterInit, bridge.clearCompositionCount)
        assertEquals(listOf("妈马拿"), bridge.memorizedPhrases)

        // 4) Empty-tail commit via Space / ',' commits natively so single confirmed segment memorizes too
        bridge.memorizedPhrases.clear()
        typeChars(engine, "6262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈"
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        assertEquals(KeyProcessResult.CommitText("妈"), engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_SPACE)))
        assertEquals(listOf("妈"), bridge.memorizedPhrases)

        // 5) Incognito T9 selects *_incognito and never records into memorizedPhrases
        bridge.memorizedPhrases.clear()
        engine.setOption(EngineOptions.INCOGNITO, true)
        assertEquals("duoime_t9_incognito", bridge.selectedSchemas.last())
        typeChars(engine, "6262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈"
        assertEquals(KeyProcessResult.CommitText("妈马"), engine.selectCandidate(1))
        assertTrue("Incognito must never memorize phrases", bridge.memorizedPhrases.isEmpty())

        // 6) Detached fallback safety when a custom schema clears whole composition on ESC
        engine.setOption(EngineOptions.INCOGNITO, false)
        bridge.clearWholeOnEscape = true
        typeChars(engine, "6262")
        assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈", tail "62"
        assertTrue(engine.selectSyllable(engine.state.value.syllables.indexOf("ma")))
        assertEquals("妈ma", engine.state.value.preedit)
        assertEquals(KeyProcessResult.CommitText("妈马"), engine.selectCandidate(1))
        assertFalse(engine.state.value.isComposing)

        engine.close()
    }

    @Test
    fun t9BackspaceThroughSyntheticConfirmedPrefixOnlyNeverReturnsPassThroughWhileComposing() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        try {
            typeChars(engine, "6262")
            assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(2)) // "妈"
            assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
            assertEquals(KeyProcessResult.Consumed, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
            assertTrue(engine.state.value.isComposing)
            assertEquals("妈", engine.state.value.preedit)

            var steps = 0
            while (engine.state.value.isComposing) {
                assertTrue("Expected bounded Backspace unwind", steps++ < 8)
                val res = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE))
                assertEquals(KeyProcessResult.Consumed, res)
            }
            assertFalse(engine.state.value.isComposing)
            // Next Backspace when idle passes through normally
            assertEquals(KeyProcessResult.PassThrough, engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE)))
        } finally {
            engine.close()
        }
    }

    @Test
    fun t9PreeditDecodesDigitsIntoPinyinSyllablesWithAndWithoutCandidateComments() {
        val bridge = FakeRimeNativeBridge().apply {
            candidateCommentsByText = mapOf(
                "你好" to "ni hao",
                "米高" to "mi gao",
                "你号" to "ni hao",
                "你安" to "ni an",
                "妈" to "ma",
                "拿" to "na"
            )
        }
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        try {
            // 1) Highlighted candidate spelling_hints comment aligns "64426" -> "ni'hao" (never raw "64426")
            typeChars(engine, "64426")
            val snap = engine.state.value
            assertEquals("ni'hao", snap.preedit)
            assertEquals("ni'hao", snap.composingText)
            assertFalse(snap.preedit.any { it in '2'..'9' })

            // Paging preserves page-0 preedit key so CandidateWindowTracker never resets pages
            assertTrue(engine.page(forward = true))
            assertEquals(1, engine.state.value.pageIndex)
            assertEquals("ni'hao", engine.state.value.preedit)

            // Locking "mi" switches highlighted candidate to "米高" -> updates preedit to "mi'gao"
            val miIdx = engine.state.value.syllables.indexOf("mi")
            assertTrue(miIdx >= 0)
            assertTrue(engine.selectSyllable(miIdx))
            assertEquals("mi'gao", engine.state.value.preedit)
            engine.reset()

            // 2) Partial completion "6442" aligned against "你好" ("ni hao") -> "ni'ha"
            typeChars(engine, "6442")
            assertEquals("ni'ha", engine.state.value.preedit)
            engine.reset()

            // 3) Confirmed Hanzi prefix + explicit delimiter "6264'26" -> select "妈" -> "妈ni'an"
            typeChars(engine, "6264'26")
            assertEquals(KeyProcessResult.Consumed, engine.selectCandidate(1)) // "妈"
            assertEquals("妈ni'an", engine.state.value.preedit)
            engine.reset()

            // 4) Comment-free DP fallback never leaks raw '2'..'9' digits for any single/multi/partial input
            bridge.candidateCommentsByText = emptyMap()
            for (seq in listOf("2", "3", "4", "5", "6", "7", "8", "9", "366", "64426", "948264", "64'")) {
                typeChars(engine, seq)
                val decoded = engine.state.value.preedit
                assertTrue("Expected non-empty decoded preedit for '$seq'", decoded.isNotEmpty())
                assertFalse(
                    "Raw T9 digit leaked in preedit '$decoded' for '$seq'",
                    decoded.any { it in '2'..'9' }
                )
                if (seq.endsWith('\'')) {
                    assertTrue("Expected trailing delimiter preserved for '$seq': '$decoded'", decoded.endsWith('\''))
                }
                engine.reset()
            }

            // 5) Accented comment comments normalize cleanly (e.g. "nǐ hǎo" / "lǘ")
            assertEquals(listOf("ni", "hao"), T9PreeditDecoder.parseAlphabeticCommentSyllables("nǐ hǎo"))
            assertEquals(listOf("lv"), T9PreeditDecoder.parseAlphabeticCommentSyllables("lǘ"))
        } finally {
            engine.close()
        }
    }

    @Test
    fun incognitoToggleWhileInEnglishSkipsChineseSchemaSwapUntilReturningToChinese() {
        val bridge = FakeRimeNativeBridge()
        val engine = createEngine(bridge, initialSchemaId = EngineSchemas.T9_PINYIN)
        try {
            assertEquals(RimeEngineMetadata.SCHEMA_T9_PINYIN, bridge.selectedSchemas.last())

            // Switching to ENGLISH before enabling INCOGNITO avoids redundant *_incognito reload
            bridge.selectedSchemas.clear()
            assertTrue(engine.selectSchema(EngineSchemas.ENGLISH))
            assertEquals(InputMode.ENGLISH, engine.state.value.mode)

            engine.setOption(EngineOptions.INCOGNITO, true)
            assertTrue(
                "Expected zero Chinese *_incognito schema swaps while in English, got ${bridge.selectedSchemas}",
                bridge.selectedSchemas.isEmpty()
            )
            assertEquals(EngineSchemas.ENGLISH, engine.state.value.schemaId)

            // Switching back to Chinese while INCOGNITO=true immediately enters *_incognito
            assertTrue(engine.selectSchema(EngineSchemas.T9_PINYIN))
            assertEquals(
                listOf("${RimeEngineMetadata.SCHEMA_T9_PINYIN}${RimeEngineMetadata.INCOGNITO_SUFFIX}"),
                bridge.selectedSchemas
            )

            // Leaving to ENGLISH and disabling INCOGNITO also avoids extra schema swaps
            bridge.selectedSchemas.clear()
            assertTrue(engine.selectSchema(EngineSchemas.ENGLISH))
            engine.setOption(EngineOptions.INCOGNITO, false)
            assertTrue(
                "Expected zero Chinese schema swaps when leaving incognito in English, got ${bridge.selectedSchemas}",
                bridge.selectedSchemas.isEmpty()
            )

            // Restoring T9 returns to non-incognito schema
            assertTrue(engine.selectSchema(EngineSchemas.T9_PINYIN))
            assertEquals(listOf(RimeEngineMetadata.SCHEMA_T9_PINYIN), bridge.selectedSchemas)
        } finally {
            engine.close()
        }
    }
}
