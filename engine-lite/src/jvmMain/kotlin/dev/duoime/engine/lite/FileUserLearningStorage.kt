// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JVM/Android atomic-file implementation of [UserLearningStorage] isolated from [UserLearningStore]
 * so the core store logic stays decoupled from `java.io.File` / `java.nio.file`.
 */
internal class FileUserLearningStorage(
    private val file: File
) : UserLearningStorage {
    private val fileIoLock = Any()

    init {
        require(file.parentFile != null) {
            "UserLearningStore backingFile must specify an explicit parent directory: ${file.path}"
        }
    }

    override fun readPayload(): String? = synchronized(fileIoLock) {
        if (!file.exists()) return null
        file.readText(Charsets.UTF_8)
    }

    override fun writePayload(payload: String) {
        synchronized(fileIoLock) {
            val parent = requireNotNull(file.parentFile) {
                "UserLearningStore backingFile must specify an explicit parent directory: ${file.path}"
            }.apply { mkdirs() }
            val tmpFile = File.createTempFile("${file.nameWithoutExtension}_", ".json.tmp", parent)
            try {
                tmpFile.writeText(payload, Charsets.UTF_8)
                moveReplacingTarget(tmpFile, file)
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }
    }

    private fun moveReplacingTarget(tmpFile: File, targetFile: File) {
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
    }
}
