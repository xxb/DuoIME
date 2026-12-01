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

val aarVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    implementation("dev.duoime:core:$duoimeVersion")
    implementation("dev.duoime:engine-lite:$duoimeVersion")

    aarVerification("dev.duoime:keyboard-ui:$duoimeVersion@aar")
    aarVerification("dev.duoime:duoime-embed:$duoimeVersion@aar")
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
        require(resolvedAars.size == 2) {
            "Expected 2 AAR files (keyboard-ui & duoime-embed), got ${resolvedAars.map { it.name }}"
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
                require("classes.jar" in entries) {
                    "${aar.name} missing classes.jar"
                }
                val nativeLibs = entries.filter { it.endsWith(".so") }
                require(nativeLibs.isEmpty()) {
                    "${aar.name} unexpectedly contains native .so libs: $nativeLibs"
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
