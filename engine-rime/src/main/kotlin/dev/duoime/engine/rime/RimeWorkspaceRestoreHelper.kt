// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import java.io.File
import java.nio.file.Files

internal object RimeWorkspaceRestoreHelper {
    private const val USER_YAML_FILE: String = "user.yaml"
    private const val BUILD_DIR_NAME: String = "build"

    fun snapshotUserDirectory(userDir: File, targetDir: File): Boolean = RimeWorkspaceManager.withWorkspaceLock {
        val workspaceRoot = userDir.parentFile
        if (workspaceRoot != null) {
            RimeWorkspaceManager.recoverInterruptedTransactionIfNeeded(
                workspaceRoot = workspaceRoot,
                userDir = userDir,
                stagingDir = File(userDir, BUILD_DIR_NAME)
            )
        }
        if (!userDir.isDirectory) return@withWorkspaceLock false
        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        copyRestorableUserFiles(userDir, targetDir)
        true
    }

    fun restoreUserDirectory(paths: RimeWorkspacePaths, sourceDir: File, deployer: RimeWorkspaceDeployer): Boolean {
        val workspaceRoot = paths.userDir.parentFile ?: return false
        if (!sourceDir.isDirectory) return false
        val token = System.nanoTime()
        val stageDir = File(workspaceRoot, ".restore_stage_$token")
        val backupDir = File(workspaceRoot, ".restore_backup_$token")
        return try {
            RimeWorkspaceManager.withWorkspaceTransaction {
                executeRestoreTransaction(paths, workspaceRoot, sourceDir, stageDir, backupDir, deployer)
            }
        } finally {
            if (stageDir.exists()) {
                stageDir.deleteRecursively()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    private fun executeRestoreTransaction(
        paths: RimeWorkspacePaths,
        workspaceRoot: File,
        sourceUserDir: File,
        stageDir: File,
        backupDir: File,
        deployer: RimeWorkspaceDeployer
    ): Boolean = try {
        copyRestorableUserFiles(sourceUserDir, stageDir)
        if (!File(stageDir, USER_YAML_FILE).isFile) {
            RimeWorkspaceInstaller.ensureMinimalUserYaml(stageDir)
        }
        RimeWorkspaceManager.swapIntoUserDir(paths.userDir, stageDir, backupDir)
        RimeWorkspaceInstaller.prepareStagingForRedeploy(paths, "restore")
        val deployed = runCatching { deployer.deployAndListSchemas() }.getOrNull()
        if (deployed.isNullOrEmpty()) {
            RimeWorkspaceManager.rollbackUserDirAndRedeploy(paths, backupDir, deployer, "restore_rollback")
            false
        } else {
            RimeWorkspaceManager.commitAndCleanupBackup(workspaceRoot, backupDir)
        }
    } catch (_: Throwable) {
        if (backupDir.exists()) {
            RimeWorkspaceManager.rollbackUserDirAndRedeploy(paths, backupDir, deployer, "restore_rollback")
        }
        false
    }

    private fun copyRestorableUserFiles(sourceUserDir: File, stageDir: File) {
        if (!stageDir.exists()) {
            stageDir.mkdirs()
        }
        val walker = sourceUserDir.walkTopDown().onEnter { dir ->
            dir == sourceUserDir || !Files.isSymbolicLink(dir.toPath())
        }
        for (entry in walker) {
            if (entry == sourceUserDir || Files.isSymbolicLink(entry.toPath())) continue
            val relPath = entry.relativeTo(sourceUserDir).invariantSeparatorsPath
            if (isSkippedRestoreRelativePath(relPath)) continue
            if (entry.isDirectory) {
                File(stageDir, relPath).mkdirs()
            } else if (entry.isFile && RimeWorkspaceManager.findForbiddenExtension(relPath) == null) {
                val target = File(stageDir, relPath)
                target.parentFile?.mkdirs()
                entry.copyTo(target, overwrite = true)
            }
        }
    }

    private fun isSkippedRestoreRelativePath(relPath: String): Boolean {
        val segments = relPath.split('/')
        val first = segments.firstOrNull()?.lowercase() ?: return true
        val skippedTop = first == BUILD_DIR_NAME ||
            first == "trash" ||
            first == RimeWorkspaceInstaller.DEPLOY_PENDING_FILE ||
            first == RimeWorkspaceManager.WORKSPACE_TX_MARKER_FILE
        return skippedTop ||
            segments.any { RimeWorkspaceManager.isIgnoredImportDirectory(it) } ||
            RimeWorkspaceManager.isIgnoredImportFile(segments.last())
    }
}
