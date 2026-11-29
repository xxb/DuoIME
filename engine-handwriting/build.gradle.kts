/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

abstract class StageHandwritingModelAssetsTask : DefaultTask() {
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val modelSourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputAssetsDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val targetDir = outputAssetsDir.get().asFile.resolve("duoime/handwriting")
        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        val source = modelSourceDir.orNull?.asFile ?: return
        val onnxFile = source.resolve("inference.onnx")
        val dictFile = source.resolve("ppocrv5_dict.txt")
        if (!onnxFile.isFile || !dictFile.isFile) {
            return
        }
        targetDir.mkdirs()
        onnxFile.copyTo(targetDir.resolve("inference.onnx"), overwrite = true)
        dictFile.copyTo(targetDir.resolve("ppocrv5_dict.txt"), overwrite = true)
        val manifestFile = source.resolve("manifest.json")
        if (manifestFile.isFile) {
            manifestFile.copyTo(targetDir.resolve("manifest.json"), overwrite = true)
        }
    }
}

fun readHandwritingEnvKey(envFile: File, key: String): String? {
    if (!envFile.isFile) return null
    val prefix = "$key="
    return envFile.readLines()
        .asSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith(prefix) }
        ?.removePrefix(prefix)
        ?.trim()
        ?.removeSurrounding("\"")
        ?.removeSurrounding("'")
        ?.takeIf { it.isNotEmpty() }
}

fun resolveHandwritingModelDir(candidateRoot: File): File? {
    val onnx = candidateRoot.resolve("inference.onnx")
    val dict = candidateRoot.resolve("ppocrv5_dict.txt")
    return if (onnx.isFile && onnx.length() > 0L && dict.isFile && dict.length() > 0L) {
        candidateRoot
    } else {
        null
    }
}

val modelTag = readHandwritingEnvKey(rootProject.file("native/handwriting/model.env"), "MODEL_TAG")
val propModelDir = providers.gradleProperty("duoime.handwritingModelDir").orNull?.trim()?.takeIf { it.isNotEmpty() }
val envModelDir = providers.environmentVariable("DUOIME_HANDWRITING_MODEL_DIR").orNull?.trim()?.takeIf {
    it.isNotEmpty()
}
val xdgCacheBase = providers.environmentVariable("XDG_CACHE_HOME").orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: "${System.getProperty("user.home")}/.cache"
val defaultModelCacheDir = modelTag?.let { "$xdgCacheBase/duoime/handwriting-model/$it" }

val requireHandwritingModel = providers.gradleProperty("requireHandwritingModel").orNull?.toBoolean() == true ||
    providers.environmentVariable("REQUIRE_HANDWRITING_MODEL").orNull?.trim() == "1"

val resolvedHandwritingModelDir: File? = listOfNotNull(propModelDir, envModelDir, defaultModelCacheDir)
    .asSequence()
    .map(::File)
    .mapNotNull(::resolveHandwritingModelDir)
    .firstOrNull()

if (requireHandwritingModel && resolvedHandwritingModelDir == null) {
    throw GradleException(
        "requireHandwritingModel=true, but inference.onnx and ppocrv5_dict.txt were not found. " +
            "Fetch the pinned Apache-2.0 PP-OCRv5 model via 'bash scripts/fetch_handwriting_model.sh' or pass " +
            "-Pduoime.handwritingModelDir=<dir> / DUOIME_HANDWRITING_MODEL_DIR."
    )
}

kotlin {
    explicitApi()
}

android {
    namespace = "dev.duoime.engine.handwriting"
    compileSdk = 35
    buildToolsVersion = "34.0.0"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
        checkDependencies = true
    }
}

val stageHandwritingModelAssets = tasks.register<StageHandwritingModelAssetsTask>("stageHandwritingModelAssets") {
    group = "build"
    description = "Stages verified external PP-OCRv5 model and dictionary into build assets/duoime/handwriting."
    if (resolvedHandwritingModelDir != null) {
        modelSourceDir.set(resolvedHandwritingModelDir)
    }
    outputAssetsDir.set(layout.buildDirectory.dir("generated/handwritingModelAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            stageHandwritingModelAssets,
            StageHandwritingModelAssetsTask::outputAssetsDir
        )
    }
}

dependencies {
    api(project(":core"))
    implementation(libs.onnxruntime.android)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
