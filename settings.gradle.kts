// SPDX-License-Identifier: Apache-2.0

import java.io.File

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

buildCache {
    local {
        System.getenv("HARMONY_GRADLE_BUILD_CACHE_DIR")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { dirPath ->
                directory = File(dirPath)
            }
    }
}

rootProject.name = "HarmonyQwen4"
include(":app")
