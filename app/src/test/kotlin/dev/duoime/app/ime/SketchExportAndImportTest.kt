// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.media.ExifInterface
import android.os.Build
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.ui.sketch.RenderedSketchPng
import dev.duoime.ui.sketch.SketchExportSnapshot
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SketchExportAndImportTest {

    private fun sampleSnapshot(): SketchExportSnapshot = SketchExportSnapshot(
        strokes = listOf(
            SketchStroke(
                id = 1L,
                points = listOf(SketchPoint(0.2f, 0.2f), SketchPoint(0.8f, 0.8f)),
                originMode = SketchMode.WHITEBOARD
            )
        ),
        backgroundBitmap = null,
        aspectRatio = 1.6f
    )

    private class FakeExportPlatform(
        override var sdkInt: Int = Build.VERSION_CODES.TIRAMISU,
        var currentPkg: String? = "com.target.app",
        var currentSession: Long = 1L,
        var commitResult: Boolean = true,
        var hostCmdResult: Boolean = true,
        var clipboardResult: Boolean = true,
        var galleryResult: Boolean = true,
        var shareResult: Boolean = true,
        var commitError: Throwable? = null,
        var grantError: Throwable? = null,
        var hostCmdError: Throwable? = null,
        var rendered: RenderedSketchPng? = RenderedSketchPng(byteArrayOf(1, 2, 3, 4), 800, 500),
        var onRenderHook: (() -> Unit)? = null
    ) : SketchExportPlatform {
        val log = mutableListOf<String>()
        var lastClipboardSensitive: Boolean? = null
        var lastHostCmdPayload: String? = null
        var writeCount: Int = 0

        override fun renderPng(snapshot: SketchExportSnapshot, themePreset: DuoThemePreset): RenderedSketchPng? {
            log += "render:${themePreset.name}"
            onRenderHook?.invoke()
            return rendered
        }

        override fun writeCachePng(pngBytes: ByteArray): CachedSketchPng {
            val idx = ++writeCount
            val uri = "content://dev.duoime.app.fileprovider/sketch_exports/sketch_$idx.png"
            log += "cache:$uri"
            return CachedSketchPng(File("/tmp/fake_$idx.png"), uri)
        }

        override fun currentEditorPackageName(): String? = currentPkg

        override fun currentEditorSessionToken(): Long = currentSession

        override fun commitImageToSink(uri: String, mime: String, label: String): Boolean {
            log += "commitImage:$uri:$mime:$label"
            commitError?.let { throw it }
            return commitResult
        }

        override fun grantReadUriPermission(targetPackage: String, uri: String) {
            log += "grantRead:$targetPackage:$uri"
            grantError?.let { throw it }
        }

        override fun revokeReadUriPermission(uri: String) {
            log += "revokeRead:$uri"
        }

        override fun sendHostImageCommand(commandId: String, jsonPayload: String): Boolean {
            lastHostCmdPayload = jsonPayload
            log += "hostCmd:$commandId"
            hostCmdError?.let { throw it }
            return hostCmdResult
        }

        override fun copyImageUriToClipboard(uri: String, label: String, isSensitive: Boolean): Boolean {
            lastClipboardSensitive = isSensitive
            log += "clipboard:$uri:sensitive=$isSensitive"
            return clipboardResult
        }

        override fun savePngToGalleryApi29Plus(pngBytes: ByteArray, displayName: String): Boolean {
            log += "gallery:$displayName:${pngBytes.size}"
            return galleryResult
        }

        override fun launchShareIntentApi26To28(uri: String, mime: String): Boolean {
            log += "share:$uri:$mime"
            return shareResult
        }
    }

    @Test
    fun cacheManagerEnforcesMaxFilesAnd32MiBCapAndRevokesUriPermissionBeforeDelete() {
        val tmpRoot = Files.createTempDirectory("duoime_sketch_cache_test").toFile()
        try {
            // 1) File count bound (maxFiles = 3): oldest evicted & revoked BEFORE delete
            val dir1 = File(tmpRoot, "count_cap")
            val events = mutableListOf<String>()
            var now = 10_000L
            val mgr1 = SketchCacheManager(
                exportDir = dir1,
                uriForFile = { f -> "content://dev.duoime.app.fileprovider/sketch_exports/${f.name}" },
                revokeUriReadPermission = { uri ->
                    val name = uri.substringAfterLast('/')
                    val existsAtRevoke = File(dir1, name).exists()
                    events += "revoke:$name:existed=$existsAtRevoke"
                },
                maxFiles = 3,
                maxTotalBytes = 1024L * 1024L,
                clockMillis = {
                    now += 100L
                    now
                }
            )

            val written = (1..5).map { idx ->
                mgr1.writePng(ByteArray(128) { idx.toByte() }).also {
                    it.file.setLastModified(now)
                }
            }
            val remainingNames = dir1.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals(3, remainingNames.size)
            assertEquals(written.takeLast(3).map { it.file.name }.sorted(), remainingNames)
            assertEquals(2, events.size)
            assertEquals("revoke:${written[0].file.name}:existed=true", events[0])
            assertEquals("revoke:${written[1].file.name}:existed=true", events[1])
            assertFalse("Evicted file must be deleted after revoke", written[0].file.exists())
            assertFalse("Evicted file must be deleted after revoke", written[1].file.exists())
            assertTrue(
                "Zero leftover .tmp files allowed",
                dir1.listFiles()?.none { it.name.endsWith(".tmp") } == true
            )

            // 2) Byte size bound (maxTotalBytes = 1000 B with maxFiles = 20)
            val dir2 = File(tmpRoot, "byte_cap")
            val byteRevokes = mutableListOf<String>()
            val mgr2 = SketchCacheManager(
                exportDir = dir2,
                uriForFile = { f -> "content://dev.duoime.app.fileprovider/sketch_exports/${f.name}" },
                revokeUriReadPermission = { uri ->
                    val name = uri.substringAfterLast('/')
                    assertTrue("File must still exist when revokeUriPermission fires", File(dir2, name).exists())
                    byteRevokes += name
                },
                maxFiles = 20,
                maxTotalBytes = 1000L,
                clockMillis = {
                    now += 100L
                    now
                }
            )
            val a = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(1_000L) }
            val b = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(2_000L) }
            val c = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(3_000L) }
            assertEquals(listOf(a.file.name), byteRevokes)
            assertFalse(a.file.exists())
            assertTrue(b.file.exists())
            assertTrue(c.file.exists())
            assertTrue(dir2.listFiles()!!.sumOf { it.length() } <= 1000L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun exportCoordinatorRoutesCommitContentExtensionToctouAndDecision4AFallbackCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val snapshot = sampleSnapshot()

        // 0) Empty snapshot -> EXPORT_EMPTY without touching cache
        val emptyPlatform = FakeExportPlatform()
        val emptyCoord = SketchExportCoordinator(emptyPlatform, dispatcher, dispatcher, dispatcher)
        assertEquals(
            SketchStatusCode.EXPORT_EMPTY,
            emptyCoord.export(
                target = SketchExportTarget.COMMIT_CONTENT,
                snapshot = SketchExportSnapshot(emptyList(), null, 1.6f),
                context = SketchExportContext(DuoThemePreset.DARK, false, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        )
        assertTrue(emptyPlatform.log.isEmpty())

        // 1) Channel 1: standard commitContent succeeds -> EXPORT_SENT (never grants extension permission)
        val p1 = FakeExportPlatform(currentPkg = "com.chat.app", currentSession = 1L)
        val c1 = SketchExportCoordinator(p1, dispatcher, dispatcher, dispatcher)
        val res1 = c1.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = listOf("image/*")),
                editorContext = EditorContext(packageName = "com.chat.app"),
                editorSessionToken = 1L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_SENT, res1)
        assertTrue(p1.log.any { it.startsWith("commitImage:") })
        assertTrue(p1.log.none { it.startsWith("grantRead:") || it.startsWith("clipboard:") })

        // 2) Channel 2: extension acceptImageMimes succeeds with read-only grant + JSON payload
        val p2 = FakeExportPlatform(currentPkg = "dev.shelldeck.app", currentSession = 1L)
        val c2 = SketchExportCoordinator(p2, dispatcher, dispatcher, dispatcher)
        val res2 = c2.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.LIGHT,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 1L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_SENT, res2)
        val grantIdx = p2.log.indexOfFirst { it.startsWith("grantRead:dev.shelldeck.app:") }
        val cmdIdx = p2.log.indexOf("hostCmd:sketch_image_uri")
        assertTrue("Expected read-only grant before sendHostCommand: ${p2.log}", grantIdx >= 0 && cmdIdx > grantIdx)
        val parsed = Json.parseToJsonElement(p2.lastHostCmdPayload!!).jsonObject
        assertEquals("image/png", parsed["mime"]?.jsonPrimitive?.content)
        assertEquals(800, parsed["width"]?.jsonPrimitive?.int)
        assertEquals(500, parsed["height"]?.jsonPrimitive?.int)
        assertTrue(parsed["uri"]?.jsonPrimitive?.content?.startsWith("content://") == true)

        // 3) TOCTOU guard: focused package switched mid-render -> MUST NOT grant URI or send host command;
        //    degrades cleanly to Decision 4A clipboard fallback with EXTRA_IS_SENSITIVE when incognito!
        val p3 = FakeExportPlatform(currentPkg = "dev.shelldeck.app", currentSession = 1L).apply {
            onRenderHook = { currentPkg = "com.other.evil" }
        }
        val c3 = SketchExportCoordinator(p3, dispatcher, dispatcher, dispatcher)
        val res3 = c3.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = true,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 1L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res3)
        assertTrue("TOCTOU mismatch must never call grantUriPermission", p3.log.none { it.startsWith("grantRead:") })
        assertTrue("TOCTOU mismatch must never send sketch_image_uri", p3.log.none { it.startsWith("hostCmd:") })
        assertEquals(true, p3.lastClipboardSensitive)

        // 4) Unsupported app -> Decision 4A clipboard fallback
        val p4 = FakeExportPlatform(currentPkg = "com.plain.notes", currentSession = 1L)
        val c4 = SketchExportCoordinator(p4, dispatcher, dispatcher, dispatcher)
        val res4 = c4.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.EINK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(packageName = "com.plain.notes"),
                editorSessionToken = 1L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res4)
        assertEquals(false, p4.lastClipboardSensitive)
    }

    @Test
    fun exportCoordinatorHandlesClipboardIncognitoMediaStoreApi29AndShareFallbackApi26To28() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val snapshot = sampleSnapshot()

        // 1) Explicit CLIPBOARD_PNG sets sensitive flag in incognito mode
        val pClip = FakeExportPlatform(sdkInt = Build.VERSION_CODES.TIRAMISU)
        val cClip = SketchExportCoordinator(pClip, dispatcher, dispatcher, dispatcher)
        assertEquals(
            SketchStatusCode.EXPORT_COPIED,
            cClip.export(
                target = SketchExportTarget.CLIPBOARD_PNG,
                snapshot = snapshot,
                context = SketchExportContext(DuoThemePreset.DARK, true, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        )
        assertEquals(true, pClip.lastClipboardSensitive)

        // 2) SAVE_GALLERY on API 29+ uses MediaStore (zero cache write, zero share intent)
        val p29 = FakeExportPlatform(sdkInt = Build.VERSION_CODES.Q)
        val c29 = SketchExportCoordinator(p29, dispatcher, dispatcher, dispatcher, clockMillis = { 123456L })
        assertEquals(
            SketchStatusCode.EXPORT_SAVED_GALLERY,
            c29.export(
                target = SketchExportTarget.SAVE_GALLERY,
                snapshot = snapshot,
                context = SketchExportContext(DuoThemePreset.LIGHT, false, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        )
        assertTrue(p29.log.contains("gallery:DuoIME_123456.png:4"))
        assertTrue(p29.log.none { it.startsWith("share:") })

        // 3) SAVE_GALLERY on API 26-28 falls back to zero-permission ACTION_SEND chooser
        val p28 = FakeExportPlatform(sdkInt = Build.VERSION_CODES.P)
        val c28 = SketchExportCoordinator(p28, dispatcher, dispatcher, dispatcher)
        assertEquals(
            SketchStatusCode.EXPORT_SHARED,
            c28.export(
                target = SketchExportTarget.SAVE_GALLERY,
                snapshot = snapshot,
                context = SketchExportContext(DuoThemePreset.DARK, false, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        )
        assertTrue(p28.log.any { it.startsWith("share:content://") })
        assertTrue(p28.log.none { it.startsWith("gallery:") })

        // 4) Single-flight Mutex drops overlapping concurrent export cleanly
        val gate = CompletableDeferred<Unit>()
        val pBusy = FakeExportPlatform(sdkInt = Build.VERSION_CODES.Q)
        val cBusy = SketchExportCoordinator(
            platform = object : SketchExportPlatform by pBusy {
                override fun renderPng(snapshot: SketchExportSnapshot, themePreset: DuoThemePreset): RenderedSketchPng {
                    gate.complete(Unit)
                    return RenderedSketchPng(byteArrayOf(9, 9), 100, 100)
                }
            },
            computeDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher
        )
        val first = async {
            cBusy.export(
                SketchExportTarget.SAVE_GALLERY,
                snapshot,
                SketchExportContext(DuoThemePreset.DARK, false, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        }
        val second = async {
            cBusy.export(
                SketchExportTarget.SAVE_GALLERY,
                snapshot,
                SketchExportContext(DuoThemePreset.DARK, false, SinkCapabilities.STANDARD_IME, null, 1L)
            )
        }
        runCurrent()
        assertEquals(SketchStatusCode.EXPORT_SAVED_GALLERY, first.await())
        assertNull("Overlapping concurrent export must be ignored cleanly by single-flight lock", second.await())
    }

    @Test
    fun backgroundImporterEnforcesStreamBoundsResizeMathExifAndMimeFiltering() {
        // 1) MIME matching
        assertTrue(SketchBackgroundImporter.hasAnyImageMime(listOf("image/png")))
        assertTrue(SketchBackgroundImporter.hasAnyImageMime(listOf("text/plain", "IMAGE/JPEG; q=0.8")))
        assertFalse(SketchBackgroundImporter.hasAnyImageMime(listOf("text/plain", "image/", "")))

        // 2) Long-side <= 1280px sizing & power-of-two sampling
        assertEquals(800 to 600, SketchBackgroundImporter.computeTargetDecodeSize(800, 600))
        assertEquals(1280 to 640, SketchBackgroundImporter.computeTargetDecodeSize(2560, 1280))
        assertEquals(640 to 1280, SketchBackgroundImporter.computeTargetDecodeSize(1500, 3000))
        assertEquals(1 to 1, SketchBackgroundImporter.computeTargetDecodeSize(0, 100))

        assertEquals(1, SketchBackgroundImporter.computeSampleSize(1280, 960))
        assertEquals(1, SketchBackgroundImporter.computeSampleSize(2560, 1440))
        assertEquals(2, SketchBackgroundImporter.computeSampleSize(4000, 3000))
        assertEquals(4, SketchBackgroundImporter.computeSampleSize(8000, 6000))

        // 3) EXIF orientations
        assertTrue(SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_NORMAL).isIdentity)
        assertEquals(
            90f,
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_ROTATE_90).rotationDegrees,
            0.01f
        )
        assertEquals(
            270f,
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_ROTATE_270).rotationDegrees,
            0.01f
        )
        assertTrue(
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_FLIP_HORIZONTAL).flipHorizontal
        )
        assertTrue(SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_TRANSPOSE).flipHorizontal)

        // 4) 32 MiB (parameterized for speed) stream read cap rejects empty and oversized streams
        assertNull(
            SketchBackgroundImporter.readBoundedStreamBytes(ByteArrayInputStream(ByteArray(0)), maxBytes = 1024L)
        )
        val okBytes = SketchBackgroundImporter.readBoundedStreamBytes(
            ByteArrayInputStream(ByteArray(1024) { 7 }),
            maxBytes = 1024L
        )
        assertNotNull(okBytes)
        assertEquals(1024, okBytes!!.size)
        assertNull(
            SketchBackgroundImporter.readBoundedStreamBytes(
                ByteArrayInputStream(ByteArray(1025) { 7 }),
                maxBytes = 1024L
            )
        )
    }

    @Test
    fun samePackageDifferentSessionRejectsCommitContentAndExtensionRoutesToClipboardFallback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val snapshot = sampleSnapshot()

        // 1) Same package, different session -> commitContent MUST NOT fire, falls back to clipboard
        val pCommit = FakeExportPlatform(currentPkg = "com.chat.app", currentSession = 10L).apply {
            onRenderHook = { currentSession = 11L }
        }
        val cCommit = SketchExportCoordinator(pCommit, dispatcher, dispatcher, dispatcher)
        val resCommit = cCommit.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = listOf("image/png")),
                editorContext = EditorContext(packageName = "com.chat.app"),
                editorSessionToken = 10L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, resCommit)
        assertTrue("Different session must skip commitImageToSink", pCommit.log.none { it.startsWith("commitImage:") })
        assertTrue(pCommit.log.any { it.startsWith("clipboard:") })

        // 2) Same package, different session -> extension grant & command MUST NOT fire
        val pExt = FakeExportPlatform(currentPkg = "dev.shelldeck.app", currentSession = 20L).apply {
            onRenderHook = { currentSession = 21L }
        }
        val cExt = SketchExportCoordinator(pExt, dispatcher, dispatcher, dispatcher)
        val resExt = cExt.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.LIGHT,
                effectiveIncognito = true,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 20L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, resExt)
        assertTrue("Different session must never grant URI", pExt.log.none { it.startsWith("grantRead:") })
        assertTrue("Different session must never send host cmd", pExt.log.none { it.startsWith("hostCmd:") })
        assertEquals(true, pExt.lastClipboardSensitive)

        // 3) NO_EDITOR_SESSION (0L) rejects both routes cleanly
        val pNoSession = FakeExportPlatform(currentPkg = "com.chat.app", currentSession = NO_EDITOR_SESSION)
        val cNoSession = SketchExportCoordinator(pNoSession, dispatcher, dispatcher, dispatcher)
        val resNoSession = cNoSession.export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = listOf("image/png")),
                editorContext = EditorContext(
                    packageName = "com.chat.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = NO_EDITOR_SESSION
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, resNoSession)
        assertTrue(pNoSession.log.none { it.startsWith("commitImage:") || it.startsWith("grantRead:") })

        // 4) Session advancement rule for DuoImeService.onStartInput
        assertFalse(shouldAdvanceEditorSession(true, true, 100, 100, "com.app", "com.app"))
        assertTrue(shouldAdvanceEditorSession(false, true, 100, 100, "com.app", "com.app"))
        assertTrue(shouldAdvanceEditorSession(true, false, 100, 100, "com.app", "com.app"))
        assertTrue(shouldAdvanceEditorSession(true, true, 100, 101, "com.app", "com.app"))
        assertTrue(shouldAdvanceEditorSession(true, true, 100, 100, "com.app", "com.other"))
    }

    @Test
    fun commitContentAndExtensionExceptionsFallbackToClipboardAndRevokeGrantOnSendFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val snapshot = sampleSnapshot()

        // 1) commitImageToSink throws -> falls back cleanly to Decision 4A clipboard (not EXPORT_FAILED)
        val pCommitThrow = FakeExportPlatform(
            currentPkg = "com.chat.app",
            currentSession = 5L,
            commitError = SecurityException("IPC denied")
        )
        val res1 = SketchExportCoordinator(pCommitThrow, dispatcher, dispatcher, dispatcher).export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = listOf("image/png")),
                editorContext = EditorContext(packageName = "com.chat.app"),
                editorSessionToken = 5L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res1)
        assertTrue(pCommitThrow.log.any { it.startsWith("clipboard:") })

        // 2) grantReadUriPermission throws -> falls back cleanly without calling revoke or sendHostImageCommand
        val pGrantThrow = FakeExportPlatform(
            currentPkg = "dev.shelldeck.app",
            currentSession = 5L,
            grantError = SecurityException("grant blocked")
        )
        val res2 = SketchExportCoordinator(pGrantThrow, dispatcher, dispatcher, dispatcher).export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 5L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res2)
        assertTrue(pGrantThrow.log.none { it.startsWith("hostCmd:") || it.startsWith("revokeRead:") })
        assertTrue(pGrantThrow.log.any { it.startsWith("clipboard:") })

        // 3) sendHostImageCommand returns false -> revokes URI grant BEFORE clipboard fallback
        val pCmdFalse = FakeExportPlatform(
            currentPkg = "dev.shelldeck.app",
            currentSession = 5L,
            hostCmdResult = false
        )
        val res3 = SketchExportCoordinator(pCmdFalse, dispatcher, dispatcher, dispatcher).export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 5L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res3)
        val revokeIdx3 = pCmdFalse.log.indexOfFirst { it.startsWith("revokeRead:") }
        val clipIdx3 = pCmdFalse.log.indexOfFirst { it.startsWith("clipboard:") }
        assertTrue(
            "Expected revokeRead before clipboard fallback: ${pCmdFalse.log}",
            revokeIdx3 >= 0 && clipIdx3 > revokeIdx3
        )

        // 4) sendHostImageCommand throws -> revokes URI grant and falls back cleanly to clipboard
        val pCmdThrow = FakeExportPlatform(
            currentPkg = "dev.shelldeck.app",
            currentSession = 5L,
            hostCmdError = IllegalStateException("dead binder")
        )
        val res4 = SketchExportCoordinator(pCmdThrow, dispatcher, dispatcher, dispatcher).export(
            target = SketchExportTarget.COMMIT_CONTENT,
            snapshot = snapshot,
            context = SketchExportContext(
                themePreset = DuoThemePreset.DARK,
                effectiveIncognito = false,
                sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                editorContext = EditorContext(
                    packageName = "dev.shelldeck.app",
                    extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                ),
                editorSessionToken = 5L
            )
        )
        assertEquals(SketchStatusCode.EXPORT_COPIED_FALLBACK, res4)
        assertTrue(pCmdThrow.log.any { it.startsWith("revokeRead:") })
        assertTrue(pCmdThrow.log.any { it.startsWith("clipboard:") })

        // 5) CancellationException propagates and still revokes extension URI grant
        val pCancel = FakeExportPlatform(
            currentPkg = "dev.shelldeck.app",
            currentSession = 5L,
            hostCmdError = CancellationException("cancelled")
        )
        var caughtCancel = false
        try {
            SketchExportCoordinator(pCancel, dispatcher, dispatcher, dispatcher).export(
                target = SketchExportTarget.COMMIT_CONTENT,
                snapshot = snapshot,
                context = SketchExportContext(
                    themePreset = DuoThemePreset.DARK,
                    effectiveIncognito = false,
                    sinkCapabilities = SinkCapabilities(imageMimeTypes = emptyList()),
                    editorContext = EditorContext(
                        packageName = "dev.shelldeck.app",
                        extension = ExtensionConfig(acceptImageMimes = listOf("image/png"))
                    ),
                    editorSessionToken = 5L
                )
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must be rethrown", caughtCancel)
        assertTrue("Grant must be revoked when cancelled", pCancel.log.any { it.startsWith("revokeRead:") })
    }

    @Test
    fun publishPendingGalleryEntryDeletesPendingRowWhenZeroRowsUpdatedOrPublishThrows() {
        var deleted = false
        assertTrue(publishPendingGalleryEntry(publish = { 1 }, deletePending = { deleted = true }))
        assertFalse(deleted)

        deleted = false
        assertFalse(publishPendingGalleryEntry(publish = { 0 }, deletePending = { deleted = true }))
        assertTrue("updated == 0 must delete pending MediaStore entry", deleted)

        deleted = false
        assertFalse(publishPendingGalleryEntry(publish = { -1 }, deletePending = { deleted = true }))
        assertTrue("negative update count must delete pending MediaStore entry", deleted)

        deleted = false
        assertFalse(
            publishPendingGalleryEntry(
                publish = { throw IllegalStateException("MediaStore failed") },
                deletePending = { deleted = true }
            )
        )
        assertTrue("publish exception must delete pending MediaStore entry", deleted)
    }

    @Test
    fun shouldApplyBackgroundPastePendingPhotoPickAndPickerInitActionEnforceLifecycleInvariants() {
        // Background paste guard: requires matching generation and positive matching session
        assertTrue(shouldApplyBackgroundPaste(startGen = 3L, currentGen = 3L, startSession = 2L, currentSession = 2L))
        assertFalse(shouldApplyBackgroundPaste(startGen = 3L, currentGen = 4L, startSession = 2L, currentSession = 2L))
        assertFalse(shouldApplyBackgroundPaste(startGen = 3L, currentGen = 3L, startSession = 2L, currentSession = 3L))
        assertFalse(shouldApplyBackgroundPaste(startGen = 3L, currentGen = 3L, startSession = 0L, currentSession = 0L))
        assertFalse(shouldApplyBackgroundPaste(startGen = 3L, currentGen = 3L, startSession = 2L, currentSession = 0L))

        // Pending SAF photo-pick guard: requires active input view and stable positive session across engine fence
        assertTrue(shouldApplyPendingPhotoPick(isInputViewActive = true, startSession = 7L, currentSession = 7L))
        assertFalse(shouldApplyPendingPhotoPick(isInputViewActive = false, startSession = 7L, currentSession = 7L))
        assertFalse(shouldApplyPendingPhotoPick(isInputViewActive = true, startSession = 0L, currentSession = 0L))
        assertFalse(shouldApplyPendingPhotoPick(isInputViewActive = true, startSession = 7L, currentSession = 8L))

        // SketchPhotoPickerActivity init-action matrix across configuration-change recreation
        assertEquals(
            PickerInitAction.LAUNCH_PICKER,
            resolvePickerInitAction(launchedPicker = false, pendingUriString = null)
        )
        assertEquals(
            PickerInitAction.LAUNCH_PICKER,
            resolvePickerInitAction(launchedPicker = false, pendingUriString = "   ")
        )
        assertEquals(
            PickerInitAction.RESUME_DECODE,
            resolvePickerInitAction(launchedPicker = true, pendingUriString = "content://media/picker/42")
        )
        assertEquals(
            PickerInitAction.RESUME_DECODE,
            resolvePickerInitAction(launchedPicker = false, pendingUriString = "content://media/picker/42")
        )
        assertEquals(
            PickerInitAction.WAIT_FOR_RESULT,
            resolvePickerInitAction(launchedPicker = true, pendingUriString = null)
        )
        assertEquals(
            PickerInitAction.WAIT_FOR_RESULT,
            resolvePickerInitAction(launchedPicker = true, pendingUriString = "")
        )
    }
}
