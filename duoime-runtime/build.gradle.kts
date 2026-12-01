/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

android {
    namespace = "dev.duoime.runtime"
    resourcePrefix = "duoime_"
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

    lint {
        warningsAsErrors = false
        abortOnError = true
        checkDependencies = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":core"))
    api(project(":keyboard-ui"))
    api(project(":duoime-embed"))
    api(project(":engine-rime"))
    api(project(":engine-handwriting"))
    api(project(":engine-voice-offline"))
    implementation(project(":engine-lite"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.register("verifyNoMaterial3") {
    group = "verification"
    description = "Verifies :duoime-runtime runtime classpaths contain zero Material 3 or Material Components."
    doLast {
        val forbidden = listOf("material3", "com.google.android.material")
        val configNames = listOf("debugRuntimeClasspath", "releaseRuntimeClasspath")
        val violations = mutableListOf<String>()
        for (configName in configNames) {
            val config = configurations.findByName(configName)
                ?: error("Expected configuration $configName in :duoime-runtime")
            for (component in config.incoming.resolutionResult.allComponents) {
                val coords = component.id.displayName
                if (forbidden.any { coords.contains(it, ignoreCase = true) }) {
                    violations += "$configName -> $coords"
                }
            }
        }
        if (violations.isNotEmpty()) {
            error("Forbidden Material dependency found in :duoime-runtime:\n${violations.joinToString("\n")}")
        }
    }
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                artifactId = "duoime-runtime"
                from(components["release"])
            }
        }
    }
}
