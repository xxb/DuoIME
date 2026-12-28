/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

internal fun resolveAudioUsage(followSystemRingerMode: Boolean): Int = if (followSystemRingerMode) {
    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
} else {
    AudioAttributes.USAGE_GAME
}

private data class QueuedAudioNote(
    val style: KeySoundStyle,
    val slot: KeySoundSlot,
    val gain: Float,
    val rate: Float
)

private data class AudioHardwareSpec(
    val outputSampleRateHz: Int,
    val burstFrames: Int
)

private class AndroidManagedAudioTrack(val audioTrack: AudioTrack) : ManagedAudioTrack {
    override val isInitialized: Boolean
        get() = audioTrack.state == AudioTrack.STATE_INITIALIZED

    override fun release() {
        runCatching {
            audioTrack.pause()
            audioTrack.flush()
            audioTrack.release()
        }
    }
}

private class AudioStreamSession(
    val outputRateHz: Int,
    val burstFrames: Int,
    val bufferFrames: Int,
    createTrack: (usage: Int) -> AndroidManagedAudioTrack?
) {
    val engine = PolyphonicVoiceEngine(
        outputSampleRateHz = outputRateHz,
        sourceSampleRateHz = KeySoundSynthesizer.SAMPLE_RATE_HZ
    )
    val burstPcm = ShortArray(burstFrames)
    val trackLifecycle = TrackSessionLifecycle(createTrack = createTrack)
    var trackPlaying: Boolean = false
    var targetLeadFrames: Int = (burstFrames * DEFAULT_LEAD_BURSTS)
        .coerceIn(TARGET_LEAD_MIN_FRAMES, TARGET_LEAD_MAX_FRAMES)
        .coerceAtMost(bufferFrames)
    var startThresholdFrames: Int = bufferFrames
    var awaitingPlaybackStart: Boolean = true
    var resumeBaseHeadFrames: Long = 0L
    var writtenFramesSinceResume: Long = 0L
    var lastUnderrunCount: Int = 0
    var pendingOffset: Int = 0
    var pendingCount: Int = 0
    var silentTailBursts: Int = 0

    fun hasWork(noteQueueEmpty: Boolean): Boolean =
        !noteQueueEmpty || engine.hasActiveVoices || silentTailBursts > 0 || pendingCount > 0

    fun resetBufferCursors(headFrames: Long, underrunBaseline: Int) {
        resumeBaseHeadFrames = headFrames
        writtenFramesSinceResume = 0L
        lastUnderrunCount = underrunBaseline
        awaitingPlaybackStart = true
        pendingOffset = 0
        pendingCount = 0
    }

    fun requiredSilentTailBursts(): Int {
        val effectiveLead = maxOf(targetLeadFrames, startThresholdFrames)
        return maxOf(
            MIN_SILENT_TAIL_BURSTS,
            (effectiveLead / burstFrames.coerceAtLeast(1)) + 4
        )
    }

    companion object {
        private const val DEFAULT_LEAD_BURSTS = 3
        private const val TARGET_LEAD_MIN_FRAMES = 256
        private const val TARGET_LEAD_MAX_FRAMES = 960
        private const val MIN_SILENT_TAIL_BURSTS = 8
    }
}

/**
 * Lazily-initialized low-latency `AudioTrack` streaming driver running on a high-priority daemon
 * audio thread (`DuoIME-KeyAudio`).
 *
 * - Uses `USAGE_GAME` (media volume) by default so key sounds work reliably on handhelds/tablets
 *   kept in silent mode, and seamlessly switches to `USAGE_ASSISTANCE_SONIFICATION` when
 *   `followSystemRingerMode` is enabled.
 * - Never creates a worker thread or `AudioTrack` at construction (`Service.onCreate`).
 * - Pauses cleanly after the silent tail during active typing sessions.
 * - Releases the `AudioTrack` after the idle tail when [releaseAfterIdleTail] is called
 *   (`onWindowHidden` / `onFinishInputView`), and tears down immediately on [release] (`onDestroy`).
 */
internal class StreamingKeyAudioDriver(
    context: Context,
    private val sampleResolver: (KeySoundStyle, KeySoundSlot) -> ShortArray
) : KeyAudioNoteBackend {
    private val appContext = context.applicationContext
    private val noteQueue = ConcurrentLinkedQueue<QueuedAudioNote>()
    private val queuedCount = AtomicInteger(0)
    private val released = AtomicBoolean(false)
    private val releaseTrackWhenIdle = AtomicBoolean(false)
    private val requestedAudioUsage = AtomicInteger(resolveAudioUsage(followSystemRingerMode = false))
    private val workerLock = Any()

    @Volatile
    private var workerThread: Thread? = null

    override fun enqueue(
        style: KeySoundStyle,
        slot: KeySoundSlot,
        gain: Float,
        rate: Float,
        useSonificationUsage: Boolean
    ) {
        if (released.get()) return
        requestedAudioUsage.set(resolveAudioUsage(useSonificationUsage))
        releaseTrackWhenIdle.set(false)
        val thread = ensureWorkerStarted() ?: return
        noteQueue.offer(QueuedAudioNote(style = style, slot = slot, gain = gain, rate = rate))
        if (queuedCount.incrementAndGet() > MAX_QUEUED_NOTES) {
            if (noteQueue.poll() != null) {
                queuedCount.decrementAndGet()
            }
        }
        LockSupport.unpark(thread)
    }

    override fun releaseAfterIdleTail() {
        val thread = workerThread ?: return
        if (released.get()) return
        releaseTrackWhenIdle.set(true)
        LockSupport.unpark(thread)
    }

    override fun release() {
        if (released.compareAndSet(false, true)) {
            noteQueue.clear()
            queuedCount.set(0)
            LockSupport.unpark(workerThread)
        }
    }

    private fun ensureWorkerStarted(): Thread? {
        workerThread?.let { return it }
        return synchronized(workerLock) {
            if (released.get()) return null
            workerThread ?: Thread(::runAudioLoop, AUDIO_THREAD_NAME).apply {
                isDaemon = true
                workerThread = this
                start()
            }
        }
    }

    private fun runAudioLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val hwSpec = queryAudioHardwareSpec(appContext)
        val bufferFrames = computeStreamBufferFrames(hwSpec.outputSampleRateHz, hwSpec.burstFrames)
        val session = AudioStreamSession(
            outputRateHz = hwSpec.outputSampleRateHz,
            burstFrames = hwSpec.burstFrames,
            bufferFrames = bufferFrames,
            createTrack = { usage ->
                val bufBytes = bufferFrames * BYTES_PER_MONO_16BIT_FRAME
                createPersistentAudioTrack(hwSpec.outputSampleRateHz, bufBytes, usage)?.let(::AndroidManagedAudioTrack)
            }
        )

        try {
            while (!released.get()) {
                stepAudioIteration(session)
            }
        } finally {
            releaseTrack(session)
            session.engine.clear()
        }
    }

    private fun stepAudioIteration(session: AudioStreamSession) {
        if (!session.hasWork(noteQueue.isEmpty())) {
            if (releaseTrackWhenIdle.compareAndSet(true, false)) {
                releaseTrack(session)
            } else if (session.trackPlaying) {
                pauseAndFlushTrack(session)
            }
            if (!session.hasWork(noteQueue.isEmpty()) && !releaseTrackWhenIdle.get() && !released.get()) {
                LockSupport.park()
            }
            return
        }
        if (!stepActivePlayback(session)) {
            LockSupport.parkNanos(TRACK_RETRY_PARK_NANOS)
        }
    }

    private fun stepActivePlayback(session: AudioStreamSession): Boolean {
        val track = ensureTrack(session) ?: run {
            drainDiscardPendingNotes()
            session.engine.clear()
            session.silentTailBursts = 0
            session.pendingCount = 0
            return false
        }

        drainNotesIntoEngine(session)
        if (!session.trackPlaying && !primeAndStartTrack(track, session)) {
            releaseTrack(session)
            return false
        }

        updateLeadForUnderruns(track, session)
        var queuedFrames = computeQueuedFrames(track, session)
        val queuedLimit = resolveEffectiveQueuedLimit(
            targetLeadFrames = session.targetLeadFrames,
            startThresholdFrames = session.startThresholdFrames,
            awaitingPlaybackStart = session.awaitingPlaybackStart
        )
        while (shouldContinueStreaming(session) && queuedFrames < queuedLimit) {
            drainNotesIntoEngine(session)
            val written = writeNextChunk(track, session)
            if (written < 0) {
                releaseTrack(session)
                return false
            }
            if (written == 0) break
            queuedFrames += written
        }

        if (shouldContinueStreaming(session)) {
            LockSupport.parkNanos(ACTIVE_POLL_NANOS)
        }
        return true
    }

    private fun shouldContinueStreaming(session: AudioStreamSession): Boolean =
        session.trackLifecycle.shouldContinueStreaming(
            released = released.get(),
            requestedUsage = requestedAudioUsage.get(),
            hasWork = session.hasWork(noteQueue.isEmpty())
        )

    private fun ensureTrack(session: AudioStreamSession): AudioTrack? = session.trackLifecycle.ensureTrack(
        requestedUsage = requestedAudioUsage.get(),
        onBeforeRelease = { resetSessionAfterRelease(session) },
        onCreated = { wrapped ->
            session.trackPlaying = false
            configureTrackStartThreshold(wrapped.audioTrack, session, session.targetLeadFrames)
            session.resetBufferCursors(
                readUnsignedHeadFrames(wrapped.audioTrack),
                readUnderrunCount(wrapped.audioTrack)
            )
        }
    )?.audioTrack

    private fun primeAndStartTrack(track: AudioTrack, session: AudioStreamSession): Boolean {
        session.resetBufferCursors(readUnsignedHeadFrames(track), readUnderrunCount(track))
        val primeTarget = maxOf(session.targetLeadFrames, session.startThresholdFrames)
        while (!released.get() && session.writtenFramesSinceResume < primeTarget) {
            drainNotesIntoEngine(session)
            val written = writeNextChunk(track, session)
            if (written < 0) return false
            if (written == 0) break
        }
        if (session.writtenFramesSinceResume <= 0L) return false
        return runCatching {
            track.play()
            session.trackPlaying = true
            true
        }.getOrDefault(false)
    }

    private fun writeNextChunk(track: AudioTrack, session: AudioStreamSession): Int {
        if (session.pendingCount == 0) {
            val activeAfterMix = session.engine.mixFrames(session.burstPcm, session.burstFrames)
            if (activeAfterMix) {
                session.silentTailBursts = session.requiredSilentTailBursts()
            } else if (session.silentTailBursts > 0) {
                session.silentTailBursts--
            }
            session.pendingOffset = 0
            session.pendingCount = session.burstFrames
        }

        val written = runCatching {
            track.write(
                session.burstPcm,
                session.pendingOffset,
                session.pendingCount,
                AudioTrack.WRITE_NON_BLOCKING
            )
        }.getOrElse { AudioTrack.ERROR_DEAD_OBJECT }

        if (written > 0) {
            session.pendingOffset += written
            session.pendingCount -= written
            session.writtenFramesSinceResume += written
        }
        return written
    }

    private fun drainNotesIntoEngine(session: AudioStreamSession) {
        var armedVoices = false
        while (true) {
            val note = noteQueue.poll() ?: break
            queuedCount.decrementAndGet()
            val samples = runCatching { sampleResolver(note.style, note.slot) }.getOrNull() ?: continue
            if (samples.isNotEmpty()) {
                session.engine.noteOn(samples, gain = note.gain, rate = note.rate)
                armedVoices = true
            }
        }
        if (armedVoices) {
            session.silentTailBursts = session.requiredSilentTailBursts()
        }
    }

    private fun drainDiscardPendingNotes() {
        while (noteQueue.poll() != null) {
            queuedCount.decrementAndGet()
        }
    }

    private fun updateLeadForUnderruns(track: AudioTrack, session: AudioStreamSession) {
        val underruns = readUnderrunCount(track)
        if (underruns > session.lastUnderrunCount) {
            session.lastUnderrunCount = underruns
            val capacityFrames = maxOf(session.bufferFrames, readTrackCapacityFrames(track))
            val grown = (session.targetLeadFrames + session.burstFrames).coerceAtMost(capacityFrames)
            configureTrackStartThreshold(track, session, grown)
        }
    }

    private fun configureTrackStartThreshold(track: AudioTrack, session: AudioStreamSession, desiredFrames: Int) {
        val capacityFrames = maxOf(session.bufferFrames, readTrackCapacityFrames(track))
        val clamped = desiredFrames.coerceIn(session.burstFrames.coerceAtLeast(1), capacityFrames)
        val appliedBuffer = runCatching { track.setBufferSizeInFrames(clamped) }.getOrDefault(-1)
        val effectiveLead = if (appliedBuffer > 0) appliedBuffer else clamped
        session.targetLeadFrames = effectiveLead
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { track.setStartThresholdInFrames(effectiveLead) }
        }
        session.startThresholdFrames = readStartThresholdFrames(track, session.bufferFrames)
    }

    private fun readTrackCapacityFrames(track: AudioTrack): Int =
        runCatching { track.bufferCapacityInFrames }.getOrDefault(0)

    private fun readStartThresholdFrames(track: AudioTrack, fallbackFrames: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val startThreshold = runCatching { track.startThresholdInFrames }.getOrDefault(-1)
            if (startThreshold > 0) return startThreshold
        }
        val effectiveBuffer = runCatching { track.bufferSizeInFrames }.getOrDefault(-1)
        if (effectiveBuffer > 0) return effectiveBuffer
        val capacity = readTrackCapacityFrames(track)
        return if (capacity > 0) capacity else fallbackFrames
    }

    private fun computeQueuedFrames(track: AudioTrack, session: AudioStreamSession): Long {
        val curHead = readUnsignedHeadFrames(track)
        val base = session.resumeBaseHeadFrames
        val playedFrames = when {
            curHead >= base -> curHead - base
            base - curHead > HALF_UINT32_RANGE -> curHead + (FULL_UINT32_RANGE - base)
            else -> {
                session.resumeBaseHeadFrames = curHead
                0L
            }
        }
        if (playedFrames > 0L) {
            session.awaitingPlaybackStart = false
        }
        return (session.writtenFramesSinceResume - playedFrames).coerceAtLeast(0L)
    }

    private fun pauseAndFlushTrack(session: AudioStreamSession) {
        val track = session.trackLifecycle.track?.audioTrack ?: return
        runCatching {
            track.pause()
            track.flush()
        }
        session.trackPlaying = false
        session.resetBufferCursors(readUnsignedHeadFrames(track), readUnderrunCount(track))
    }

    private fun releaseTrack(session: AudioStreamSession) {
        session.trackLifecycle.releaseTrack {
            resetSessionAfterRelease(session)
        }
    }

    private fun resetSessionAfterRelease(session: AudioStreamSession) {
        session.trackPlaying = false
        session.pendingOffset = 0
        session.pendingCount = 0
        session.silentTailBursts = 0
    }

    private fun queryAudioHardwareSpec(context: Context): AudioHardwareSpec {
        val am = runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        val sampleRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.coerceIn(MIN_OUTPUT_RATE_HZ, MAX_OUTPUT_RATE_HZ)
            ?: PolyphonicVoiceEngine.DEFAULT_OUTPUT_SAMPLE_RATE_HZ
        val burstFrames = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.coerceIn(MIN_BURST_FRAMES, MAX_BURST_FRAMES)
            ?: DEFAULT_BURST_FRAMES
        return AudioHardwareSpec(outputSampleRateHz = sampleRate, burstFrames = burstFrames)
    }

    private fun computeStreamBufferFrames(outputRateHz: Int, burstFrames: Int): Int {
        val minBufBytes = runCatching {
            AudioTrack.getMinBufferSize(
                outputRateHz,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        }.getOrDefault(0).coerceAtLeast(burstFrames * BYTES_PER_MONO_16BIT_FRAME * DEFAULT_BUFFER_BURSTS)
        val minFrames = (minBufBytes + 1) / BYTES_PER_MONO_16BIT_FRAME
        return maxOf(minFrames, burstFrames * DEFAULT_BUFFER_BURSTS)
    }

    private fun createPersistentAudioTrack(outputRateHz: Int, bufBytes: Int, audioUsage: Int): AudioTrack? =
        buildTrackWithMode(outputRateHz, bufBytes, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, audioUsage)
            ?: buildTrackWithMode(outputRateHz, bufBytes, AudioTrack.PERFORMANCE_MODE_NONE, audioUsage)

    private fun buildTrackWithMode(outputRateHz: Int, bufBytes: Int, perfMode: Int, audioUsage: Int): AudioTrack? =
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(audioUsage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(outputRateHz)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufBytes)
                .setPerformanceMode(perfMode)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track
            } else {
                runCatching { track.release() }
                null
            }
        }.getOrNull()

    private fun readUnsignedHeadFrames(track: AudioTrack): Long =
        runCatching { track.playbackHeadPosition.toLong() and UINT32_MASK }.getOrDefault(0L)

    private fun readUnderrunCount(track: AudioTrack): Int = runCatching { track.underrunCount }.getOrDefault(0)

    companion object {
        private const val AUDIO_THREAD_NAME = "DuoIME-KeyAudio"
        private const val MAX_QUEUED_NOTES = 48
        private const val BYTES_PER_MONO_16BIT_FRAME = 2
        private const val MIN_OUTPUT_RATE_HZ = 22_050
        private const val MAX_OUTPUT_RATE_HZ = 96_000
        private const val MIN_BURST_FRAMES = 64
        private const val MAX_BURST_FRAMES = 512
        private const val DEFAULT_BURST_FRAMES = 192
        private const val DEFAULT_BUFFER_BURSTS = 6
        private const val ACTIVE_POLL_NANOS = 2_000_000L
        private const val TRACK_RETRY_PARK_NANOS = 250_000_000L
        private const val UINT32_MASK = 0xFFFF_FFFFL
        private const val HALF_UINT32_RANGE = 0x8000_0000L
        private const val FULL_UINT32_RANGE = 0x1_0000_0000L
    }
}

internal fun resolveEffectiveQueuedLimit(
    targetLeadFrames: Int,
    startThresholdFrames: Int,
    awaitingPlaybackStart: Boolean
): Int = if (awaitingPlaybackStart) {
    maxOf(targetLeadFrames, startThresholdFrames)
} else {
    targetLeadFrames
}
