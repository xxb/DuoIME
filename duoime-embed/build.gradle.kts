/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
    `maven-publish`
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

kotlin {
    explicitApi()
    applyDefaultHierarchyTemplate()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(project(":keyboard-ui"))
            implementation(project(":engine-lite"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.ui)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
            implementation(libs.kotlinx.coroutines.android)
        }
        androidUnitTest.dependencies {
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

android {
    namespace = "dev.duoime.embed"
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

    buildFeatures {
        compose = true
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
        checkDependencies = true
    }
}

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
    stabilityConfigurationFile = rootProject.layout.projectDirectory.file("config/compose/stability.conf")
}

tasks.register("verifyNoMaterial3") {
    group = "verification"
    description = "Verifies :duoime-embed Android and KMP/iOS classpaths contain zero Material 3 or Material Components."
    doLast {
        val forbidden = listOf("material3", "com.google.android.material")
        val isMacOs = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true)
        val requiredConfigs = buildList {
            add("debugRuntimeClasspath")
            add("releaseRuntimeClasspath")
            add("metadataCommonMainCompileClasspath")
            if (isMacOs) {
                add("metadataIosMainCompileClasspath")
                add("iosArm64CompileKlibraries")
                add("iosSimulatorArm64CompileKlibraries")
            }
        }
        val violations = mutableListOf<String>()
        for (configName in requiredConfigs) {
            val config = configurations.findByName(configName)
                ?: error("Expected configuration $configName in :duoime-embed")
            require(config.isCanBeResolved) {
                "Configuration $configName in :duoime-embed must be resolvable for Material 3 verification"
            }
            val components = config.incoming.resolutionResult.allComponents
            require(components.size > 1) {
                "Configuration $configName in :duoime-embed resolved empty component graph (vacuous Material 3 check)"
            }
            for (component in components) {
                val coords = component.id.displayName
                if (forbidden.any { coords.contains(it, ignoreCase = true) }) {
                    violations += "$configName -> $coords"
                }
            }
        }
        if (violations.isNotEmpty()) {
            error("Forbidden Material dependency found in :duoime-embed:\n${violations.joinToString("\n")}")
        }
    }
}
