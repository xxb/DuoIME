/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

abstract class GenerateIosBundledDictTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val coreDictFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val s2tFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val englishWordsFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val pkgDir = File(outputDir.get().asFile, "dev/duoime/engine/lite").apply { mkdirs() }
        val outFile = File(pkgDir, "IosBundledDictData.kt")
        val sb = StringBuilder(1_100_000)
        sb.appendLine("// SPDX-License-Identifier: BSD-3-Clause")
        sb.appendLine("// Copyright (c) 2026 DuoIME Contributors")
        sb.appendLine("package dev.duoime.engine.lite")
        sb.appendLine()
        sb.appendLine("internal object IosBundledDictData {")
        emitChunkedSource(sb, "coreDict", coreDictFile.get().asFile)
        emitChunkedSource(sb, "s2t", s2tFile.get().asFile)
        emitChunkedSource(sb, "englishWords", englishWordsFile.get().asFile)
        sb.appendLine("}")
        outFile.writeText(sb.toString(), Charsets.UTF_8)
    }

    private fun emitChunkedSource(sb: StringBuilder, name: String, file: File) {
        val lines = file.readLines(Charsets.UTF_8)
        val chunks = mutableListOf<String>()
        val cur = StringBuilder(32_768)
        for (line in lines) {
            if (cur.length + line.length + 1 > 30_000 && cur.isNotEmpty()) {
                chunks += cur.toString()
                cur.setLength(0)
            }
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(line)
        }
        if (cur.isNotEmpty()) chunks += cur.toString()

        sb.appendLine("    fun ${name}Lines(): Sequence<String> = sequence {")
        for (idx in chunks.indices) {
            sb.appendLine("        yieldAll(${name}Part$idx().lineSequence())")
        }
        sb.appendLine("    }")
        for ((idx, chunk) in chunks.withIndex()) {
            sb.append("    private fun ${name}Part$idx(): String = \"")
            appendEscaped(sb, chunk)
            sb.appendLine("\"")
        }
    }

    private fun appendEscaped(sb: StringBuilder, text: String) {
        for (ch in text) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '$' -> sb.append("\\$")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
    }
}

val generateIosBundledDictionaries = tasks.register<GenerateIosBundledDictTask>("generateIosBundledDictionaries") {
    group = "build"
    description = "Generates embedded TSV dictionary data strictly for Apple/iOS targets."
    coreDictFile.set(layout.projectDirectory.file("src/jvmMain/resources/duoime/dict/core_dict.tsv"))
    s2tFile.set(layout.projectDirectory.file("src/jvmMain/resources/duoime/dict/s2t.tsv"))
    englishWordsFile.set(layout.projectDirectory.file("src/jvmMain/resources/duoime/dict/en_words.tsv"))
    outputDir.set(layout.buildDirectory.dir("generated/iosBundledDict/kotlin"))
}

kotlin {
    explicitApi()
    applyDefaultHierarchyTemplate()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
        }
        iosMain {
            kotlin.srcDir(generateIosBundledDictionaries.flatMap { it.outputDir })
        }
    }
}

tasks.configureEach {
    if (name.startsWith("runKtlintCheckOver") || name.startsWith("runKtlintFormatOver")) {
        // Keep generated dictionary chunks out of ktlint; hand-written sources stay strictly checked.
    }
}

ktlint {
    filter {
        exclude { entry -> entry.file.path.contains("/build/generated/") }
    }
}

tasks.register("test") {
    group = "verification"
    description = "Runs JVM unit tests for compatibility with existing single-target verification commands."
    dependsOn("jvmTest")
}
