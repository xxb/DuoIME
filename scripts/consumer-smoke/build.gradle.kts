/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import java.util.zip.ZipFile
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

val aarVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    implementation("dev.duoime:core:$duoimeVersion")
    implementation("dev.duoime:engine-lite:$duoimeVersion")
    implementation("dev.duoime:model-download:$duoimeVersion")
    implementation("dev.duoime:engine-voice-online:$duoimeVersion")

    aarVerification("dev.duoime:keyboard-ui:$duoimeVersion@aar")
    aarVerification("dev.duoime:duoime-embed:$duoimeVersion@aar")
    aarVerification("dev.duoime:engine-rime:$duoimeVersion@aar")
    aarVerification("dev.duoime:engine-handwriting:$duoimeVersion@aar")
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

val verifyAars by tasks.registering {
    inputs.files(aarVerification)
    doLast {
        val resolvedAars = inputs.files.files
        require(resolvedAars.size == 5) {
            "Expected 5 AAR files (keyboard-ui, duoime-embed, engine-rime, engine-handwriting, " +
                "engine-voice-offline), got ${resolvedAars.map { it.name }}"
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
                require("<service" !in manifest && "<uses-permission" !in manifest && "<provider" !in manifest) {
                    "${aar.name} AndroidManifest must not declare services, permissions, or providers"
                }
                require("classes.jar" in entries) {
                    "${aar.name} missing classes.jar"
                }

                val isRime = aar.name.startsWith("engine-rime-")
                val isHandwriting = aar.name.startsWith("engine-handwriting-")
                val isVoiceOffline = aar.name.startsWith("engine-voice-offline-")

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

                if (isHandwriting || isVoiceOffline) {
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
    dependsOn(verifyAars, runConsumerSmoke)
}
