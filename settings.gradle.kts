pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("androidx(\\..*)?")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google(\\..*)?")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            content {
                includeGroupByRegex("androidx(\\..*)?")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google(\\..*)?")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "pocketnix"

include(
    ":app",
    ":core",
    ":core-ui",
    ":engine-avf",
    ":engine-disk",
    ":engine-qemu",
    ":engine-remote",
    ":feature-audio",
    ":feature-files",
    ":feature-forward",
    ":feature-gui",
    ":feature-host",
    ":feature-hostfs",
    ":feature-managed",
    ":feature-notify",
    ":feature-terminal",
    ":shell",
    ":terminal-emulator",
    ":terminal-view",
    ":testing"
)
