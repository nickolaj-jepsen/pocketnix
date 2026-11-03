pluginManagement {
    includeBuild("build-logic")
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
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "pocketnix"
include(":app", ":core", ":core-ui", ":terminal-emulator", ":terminal-view", ":testing")
include(":feature-host")
include(":feature-audio")
include(":feature-notify")
include(":feature-forward")
include(":feature-hostfs")
include(":feature-files")
include(":feature-managed")
include(":feature-terminal")
include(":feature-gui")
include(":engine-disk")
include(":engine-avf")
include(":engine-remote")
include(":engine-qemu")
