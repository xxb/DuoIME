// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.feedback

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JVM/Android filesystem WAV cache utilities isolated from pure-Kotlin [KeySoundSynthesizer].
 */
internal object KeySoundDiskCache {
    private const val WAV_HEADER_BYTES = 44

    fun isValidCachedWavFile(file: File): Boolean {
        if (!file.isFile) return false
        val fileLen = file.length()
        if (fileLen <= WAV_HEADER_BYTES || fileLen > Int.MAX_VALUE) return false
        val header = readHeaderBytes(file) ?: return false
        return KeySoundSynthesizer.hasValidWavHeader(header, fileLen)
    }

    fun decodeWavPcm16OrNull(file: File): ShortArray? {
        if (!isValidCachedWavFile(file)) return null
        return runCatching {
            KeySoundSynthesizer.decodeWavPcm16OrNull(file.readBytes())
        }.getOrNull()
    }

    fun writeWavAtomically(targetFile: File, wavBytes: ByteArray) {
        val parent = targetFile.parentFile?.apply { mkdirs() } ?: File(".")
        val tmpFile = File.createTempFile("${targetFile.nameWithoutExtension}_", ".wav.tmp", parent)
        try {
            tmpFile.writeBytes(wavBytes)
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    fun cleanupTempCacheFiles(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    private fun readHeaderBytes(file: File): ByteArray? = runCatching {
        val header = ByteArray(WAV_HEADER_BYTES)
        file.inputStream().use { input ->
            var offset = 0
            while (offset < WAV_HEADER_BYTES) {
                val n = input.read(header, offset, WAV_HEADER_BYTES - offset)
                if (n <= 0) break
                offset += n
            }
            if (offset == WAV_HEADER_BYTES) header else null
        }
    }.getOrNull()
}

internal class FileKeySoundPcmStore(
    private val cacheDir: File
) : KeySoundPcmStore {
    override fun readPcm16(style: KeySoundStyle, slot: KeySoundSlot): ShortArray? =
        KeySoundDiskCache.decodeWavPcm16OrNull(wavFileFor(style, slot))

    override fun writePcm16(style: KeySoundStyle, slot: KeySoundSlot, pcm: ShortArray) {
        cacheDir.mkdirs()
        KeySoundDiskCache.writeWavAtomically(wavFileFor(style, slot), KeySoundSynthesizer.encodePcm16ToWav(pcm))
    }

    override fun hasValidCache(style: KeySoundStyle, slot: KeySoundSlot): Boolean =
        KeySoundDiskCache.isValidCachedWavFile(wavFileFor(style, slot))

    override fun prepareCacheDir() {
        cacheDir.mkdirs()
        KeySoundDiskCache.cleanupTempCacheFiles(cacheDir)
    }

    private fun wavFileFor(style: KeySoundStyle, slot: KeySoundSlot): File =
        File(cacheDir, "${style.name.lowercase()}_${slot.name.lowercase()}.wav")
}

internal fun KeySoundSynthesizer.isValidCachedWavFile(file: File): Boolean =
    KeySoundDiskCache.isValidCachedWavFile(file)

internal fun KeySoundSynthesizer.decodeWavPcm16OrNull(file: File): ShortArray? =
    KeySoundDiskCache.decodeWavPcm16OrNull(file)

internal fun KeySoundSynthesizer.writeWavAtomically(targetFile: File, wavBytes: ByteArray) =
    KeySoundDiskCache.writeWavAtomically(targetFile, wavBytes)
