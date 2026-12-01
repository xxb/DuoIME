/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    val duoimeMavenUrl = providers.gradleProperty("duoimeMavenUrl")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "https://xxb.github.io/duoime-maven"

    repositories {
        maven {
            name = "duoimeStaticMaven"
            url = uri(duoimeMavenUrl)
            content {
                includeGroup("dev.duoime")
            }
        }
        google {
            content {
                excludeGroup("dev.duoime")
            }
        }
        mavenCentral {
            content {
                excludeGroup("dev.duoime")
            }
        }
    }
}

rootProject.name = "duoime-consumer-smoke"
