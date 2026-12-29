/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.0.21"
}

val duoimeVersion = providers.gradleProperty("duoimeVersion")
    .orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: error("Pass -PduoimeVersion=<version> to verify consumer smoke artifacts")

val requireRimeAarNative = providers.gradleProperty("requireRimeAarNative")
    .orNull
    ?.toBoolean() == true

val requireIosKlibs = providers.gradleProperty("requireIosKlibs")
    .orNull
    ?.toBoolean() == true

val aarVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val kmpMetadataVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val kotlinPlatformTypeAttr = Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java)
val kotlinNativeTargetAttr = Attribute.of("org.jetbrains.kotlin.native.target", String::class.java)

val iosArm64KlibVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Usage.USAGE_ATTRIBUTE, objects.named("kotlin-api"))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named("non-jvm"))
        attribute(kotlinPlatformTypeAttr, "native")
        attribute(kotlinNativeTargetAttr, "ios_arm64")
    }
}

val iosSimulatorArm64KlibVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Usage.USAGE_ATTRIBUTE, objects.named("kotlin-api"))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named("non-jvm"))
        attribute(kotlinPlatformTypeAttr, "native")
        attribute(kotlinNativeTargetAttr, "ios_simulator_arm64")
    }
}

dependencies {
    implementation("dev.duoime:core:$duoimeVersion")
    implementation("dev.duoime:engine-lite:$duoimeVersion")
    implementation("dev.duoime:model-download:$duoimeVersion")
    implementation("dev.duoime:engine-voice-online:$duoimeVersion")

    kmpMetadataVerification("dev.duoime:core:$duoimeVersion@module")
    kmpMetadataVerification("dev.duoime:engine-lite:$duoimeVersion@module")
    kmpMetadataVerification("dev.duoime:keyboard-ui:$duoimeVersion@module")
    kmpMetadataVerification("dev.duoime:duoime-embed:$duoimeVersion@module")
    kmpMetadataVerification("dev.duoime:engine-handwriting:$duoimeVersion@module")

    if (requireIosKlibs) {
        for (mod in listOf("core", "engine-lite", "keyboard-ui", "duoime-embed", "engine-handwriting")) {
            iosArm64KlibVerification("dev.duoime:$mod:$duoimeVersion")
            iosSimulatorArm64KlibVerification("dev.duoime:$mod:$duoimeVersion")
        }
    }

    aarVerification("dev.duoime:keyboard-ui-android:$duoimeVersion@aar")
    aarVerification("dev.duoime:duoime-embed-android:$duoimeVersion@aar")
    aarVerification("dev.duoime:duoime-runtime:$duoimeVersion@aar")
    aarVerification("dev.duoime:duoime-settings:$duoimeVersion@aar")
    aarVerification("dev.duoime:engine-rime:$duoimeVersion@aar")
    aarVerification("dev.duoime:engine-handwriting-android:$duoimeVersion@aar")
    aarVerification("dev.duoime:engine-voice-offline:$duoimeVersion@aar")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val verifyKmpMetadata by tasks.registering {
    inputs.files(kmpMetadataVerification)
    if (requireIosKlibs) {
        inputs.files(iosArm64KlibVerification, iosSimulatorArm64KlibVerification)
    }
    doLast {
        val resolvedModules = kmpMetadataVerification.files
        require(resolvedModules.size == 5) {
            "Expected 5 KMP root .module files (core, engine-lite, keyboard-ui, duoime-embed, engine-handwriting), got ${resolvedModules.map { it.name }}"
        }
        resolvedModules.forEach { moduleFile ->
            require(moduleFile.isFile && moduleFile.extension == "module") {
                "Resolved non-module metadata artifact: ${moduleFile.absolutePath}"
            }
            val text = moduleFile.readText(Charsets.UTF_8)
            require("\"metadataApiElements\"" in text) {
                "${moduleFile.name} missing metadataApiElements variant"
            }
            val isJvmModule = moduleFile.name.startsWith("core-") || moduleFile.name.startsWith("engine-lite-")
            if (isJvmModule) {
                require("\"jvmApiElements" in text || "\"jvmRuntimeElements" in text) {
                    "${moduleFile.name} missing expected JVM KMP variants"
                }
            } else {
                require("\"releaseApiElements" in text || "\"releaseRuntimeElements" in text) {
                    "${moduleFile.name} missing expected Android release KMP variants"
                }
            }
            logger.lifecycle("Verified KMP root metadata: ${moduleFile.name} (${moduleFile.length()} bytes)")
        }
        if (requireIosKlibs) {
            val arm64Klibs = iosArm64KlibVerification.files
            val simKlibs = iosSimulatorArm64KlibVerification.files
            require(arm64Klibs.size == 5) {
                "Expected 5 iosArm64 .klib files resolved via root metadata, got ${arm64Klibs.map { it.name }}"
            }
            require(simKlibs.size == 5) {
                "Expected 5 iosSimulatorArm64 .klib files resolved via root metadata, got ${simKlibs.map { it.name }}"
            }
            (arm64Klibs + simKlibs).forEach { klib ->
                require(klib.isFile && klib.extension == "klib" && klib.length() > 0L) {
                    "Invalid resolved iOS .klib artifact: ${klib.absolutePath}"
                }
                logger.lifecycle("Verified iOS KMP klib via root metadata: ${klib.name} (${klib.length()} bytes)")
            }
        }
    }
}

val verifyAars by tasks.registering {
    inputs.files(aarVerification)
    doLast {
        val resolvedAars = inputs.files.files
        require(resolvedAars.size == 7) {
            "Expected 7 AAR files (keyboard-ui-android, duoime-embed-android, duoime-runtime, duoime-settings, " +
                "engine-rime, engine-handwriting-android, engine-voice-offline), got ${resolvedAars.map { it.name }}"
        }
        resolvedAars.forEach { aar ->
            require(aar.isFile && aar.extension == "aar") {
                "Resolved non-AAR artifact: ${aar.absolutePath}"
            }
            ZipFile(aar).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toSet()
                require("AndroidManifest.xml" in entries) {
                    "${aar.name} missing AndroidManifest.xml"
                }
                val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).bufferedReader().readText()
                require(
                    "<service" !in manifest &&
                        "<uses-permission" !in manifest &&
                        "<provider" !in manifest &&
                        "<activity" !in manifest &&
                        "<receiver" !in manifest
                ) {
                    "${aar.name} AndroidManifest must not declare components or permissions"
                }
                require("classes.jar" in entries) {
                    "${aar.name} missing classes.jar"
                }

                val isRuntime = aar.name.startsWith("duoime-runtime-")
                val isSettings = aar.name.startsWith("duoime-settings-")
                val isEmbed = aar.name.startsWith("duoime-embed-")
                val isKeyboardUi = aar.name.startsWith("keyboard-ui-")
                val isRime = aar.name.startsWith("engine-rime-")
                val isHandwriting = aar.name.startsWith("engine-handwriting-")
                val isVoiceOffline = aar.name.startsWith("engine-voice-offline-")

                val classEntries = mutableSetOf<String>()
                ZipInputStream(zip.getInputStream(zip.getEntry("classes.jar"))).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        classEntries += entry.name
                    }
                }
                require(classEntries.none { "dev/duoime/engine/voice/online/" in it || "dev/duoime/model/download/" in it }) {
                    "${aar.name} classes.jar leaked online/download classes"
                }
                if (!isSettings) {
                    require(
                        classEntries.none {
                            "androidx/compose/material3/" in it || "com/google/android/material/" in it
                        }
                    ) {
                        "${aar.name} classes.jar unexpectedly contains Material classes"
                    }
                }
                if (isEmbed || isSettings) {
                    require(classEntries.none { "AndroidKeystoreSecretStore" in it }) {
                        "${aar.name} classes.jar unexpectedly contains AndroidKeystoreSecretStore"
                    }
                }
                if (isEmbed) {
                    val requiredEmbedClasses = listOf(
                        "dev/duoime/embed/DuoImeEmbed.class",
                        "dev/duoime/embed/ChromePolicy.class",
                        "dev/duoime/embed/HostChrome.class",
                        "dev/duoime/embed/KeyboardController.class",
                        "dev/duoime/embed/KeyboardControllerConfig.class",
                        "dev/duoime/embed/KeyboardHostCallbacks.class"
                    )
                    requiredEmbedClasses.forEach { className ->
                        require(className in classEntries) {
                            "${aar.name} missing $className"
                        }
                    }
                }
                if (isKeyboardUi) {
                    val requiredUiClasses = listOf(
                        "dev/duoime/ui/DuoKeyboardSurfaceState.class",
                        "dev/duoime/ui/sketch/SketchBoardState.class",
                        "dev/duoime/ui/theme/DuoThemePreset.class"
                    )
                    requiredUiClasses.forEach { className ->
                        require(className in classEntries) {
                            "${aar.name} missing $className"
                        }
                    }
                }
                if (isRuntime) {
                    val requiredRuntimeClasses = listOf(
                        "dev/duoime/runtime/DuoImeRuntime.class",
                        "dev/duoime/runtime/DuoImeRuntimeConfig.class",
                        "dev/duoime/runtime/host/DuoImeHostBridges.class"
                    )
                    requiredRuntimeClasses.forEach { className ->
                        require(className in classEntries) {
                            "${aar.name} missing $className"
                        }
                    }
                }
                if (isRime) {
                    val requiredRimeClasses = listOf(
                        "dev/duoime/engine/rime/RimeInputEngine.class",
                        "dev/duoime/engine/rime/RimeWorkspaceManager.class"
                    )
                    requiredRimeClasses.forEach { className ->
                        require(className in classEntries) {
                            "${aar.name} missing $className"
                        }
                    }
                }
                if (isSettings) {
                    require("dev/duoime/settings/DuoImeSettingsSectionsConfig.class" in classEntries) {
                        "${aar.name} missing dev/duoime/settings/DuoImeSettingsSectionsConfig.class"
                    }
                }

                val nativeLibs = entries.filter { it.endsWith(".so") }
                if (!isRime) {
                    require(nativeLibs.isEmpty()) {
                        "${aar.name} unexpectedly contains native .so libs: $nativeLibs"
                    }
                } else {
                    require(entries.any { it.startsWith("assets/duoime/rime/") && !it.endsWith("/") }) {
                        "${aar.name} missing starter assets under assets/duoime/rime/"
                    }
                    if (requireRimeAarNative) {
                        require("jni/arm64-v8a/libduoime_rime.so" in entries) {
                            "${aar.name} missing required jni/arm64-v8a/libduoime_rime.so"
                        }
                    }
                }

                if (isHandwriting || isVoiceOffline || isRuntime || isSettings) {
                    val onnxEntries = entries.filter { it.endsWith(".onnx", ignoreCase = true) }
                    require(onnxEntries.isEmpty()) {
                        "${aar.name} must remain zero-weights, found .onnx: $onnxEntries"
                    }
                }
                if (isHandwriting) {
                    val hwAssetEntries = entries.filter { it.startsWith("assets/duoime/handwriting/") && !it.endsWith("/") }
                    require(hwAssetEntries.isEmpty()) {
                        "${aar.name} must not bundle assets/duoime/handwriting/: $hwAssetEntries"
                    }
                }
            }
            logger.lifecycle("Verified AAR artifact: ${aar.name} (${aar.length()} bytes)")
        }
    }
}

val runConsumerSmoke by tasks.registering(JavaExec::class) {
    dependsOn(tasks.named("classes"))
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.duoime.smoke.SmokeCheckKt")
}

tasks.register("verifyConsumer") {
    dependsOn(verifyKmpMetadata, verifyAars, runConsumerSmoke)
}
