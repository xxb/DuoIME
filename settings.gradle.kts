/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "DuoIME"
include(":core")
include(":model-download")
include(":engine-lite")
include(":engine-rime")
include(":engine-handwriting")
include(":engine-voice-offline")
include(":engine-voice-online")
include(":keyboard-ui")
include(":duoime-embed")
include(":duoime-runtime")
include(":duoime-settings")
include(":app")
