/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.jetbrains.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.binary.compatibility.validator)
}

apiValidation {
    ignoredProjects.addAll(
        listOf(
            "app",
            "engine-rime",
            "engine-handwriting",
            "engine-voice-offline",
            "engine-voice-online"
        )
    )
}

subprojects {
    pluginManager.withPlugin("org.jlleitschuh.gradle.ktlint") {
        configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
            listOf("com.android.application", "com.android.library").forEach { androidPluginId ->
                pluginManager.withPlugin(androidPluginId) {
                    android.set(true)
                }
            }
        }
    }

    pluginManager.withPlugin("io.gitlab.arturbosch.detekt") {
        configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
            buildUponDefaultConfig = false
            config.setFrom(rootProject.files("config/detekt/detekt.yml"))
            val baselineFile = file("detekt-baseline.xml")
            if (baselineFile.exists()) {
                baseline = baselineFile
            }
            source.setFrom(
                files(
                    "src/commonMain/kotlin",
                    "src/jvmMain/kotlin",
                    "src/androidMain/kotlin",
                    "src/iosMain/kotlin",
                    "src/main/java",
                    "src/main/kotlin",
                    "src/offline/java",
                    "src/offline/kotlin",
                    "src/online/java",
                    "src/online/kotlin"
                ).filter { it.exists() }
            )
        }
    }

    pluginManager.withPlugin("maven-publish") {
        group = "dev.duoime"
        version = providers.gradleProperty("duoimeVersion")
            .orNull
            ?.trim()
            ?.removePrefix("v")
            ?.takeIf { it.isNotEmpty() }
            ?: "0.1.0-SNAPSHOT"

        extensions.configure<org.gradle.api.publish.PublishingExtension> {
            val staticRepoDir = providers.gradleProperty("duoime.mavenRepoDir")
                .orNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (staticRepoDir != null) {
                repositories {
                    maven {
                        name = "staticRepo"
                        url = uri(rootProject.file(staticRepoDir))
                    }
                }
            }

            publications.withType<org.gradle.api.publish.maven.MavenPublication>().configureEach {
                pom {
                    name.set("DuoIME ${project.name}")
                    description.set("DuoIME modular Compose IME library (${project.name})")
                    url.set("https://github.com/xxb/DuoIME")
                    licenses {
                        license {
                            name.set("BSD-3-Clause")
                            url.set("https://opensource.org/licenses/BSD-3-Clause")
                        }
                    }
                    scm {
                        url.set("https://github.com/xxb/DuoIME")
                        connection.set("scm:git:https://github.com/xxb/DuoIME.git")
                        developerConnection.set("scm:git:https://github.com/xxb/DuoIME.git")
                    }
                }
            }
        }
    }
}
