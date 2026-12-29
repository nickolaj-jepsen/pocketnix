plugins {
    id("pocketnix.android.application")
    id("pocketnix.third-party-notices")
    alias(libs.plugins.kotlin.compose)
}

// The CLI shares it (nix/go.nix): provision installs the release matching its own version.
val pocketnixVersion = rootProject.file("VERSION").readText().trim()

// From prerelease.yml: `<release>-main.<n>`, main n commits past that release's tag.
val prerelease = project.findProperty("POCKETNIX_PRERELEASE") as? String

android {
    namespace = "dev.nickolaj.pocketnix"

    defaultConfig {
        applicationId = "dev.nickolaj.pocketnix"
        targetSdk = 36
        // Android installs only a higher code over an existing app: major.minor.patch, two digits
        // each, then four for the prerelease, so a build of main sorts between its release and the next.
        // Google Play takes no code above 2100000000, hence the limit on major.
        val (release, build) = prerelease?.let {
            val m = requireNotNull(Regex("""(\d+\.\d+\.\d+)-main\.(\d+)""").matchEntire(it)) {
                "POCKETNIX_PRERELEASE $it isn't <version>-main.<n>"
            }
            m.groupValues[1] to m.groupValues[2].toInt()
        } ?: (pocketnixVersion to 0)
        versionCode = release.split(".").map { it.toInt() }.let { (major, minor, patch) ->
            require(major <= 20 && minor < 100 && patch < 100 && build < 10000) { "$release, build $build, doesn't fit versionCode" }
            (major * 10000 + minor * 100 + patch) * 10000 + build
        }
        versionName = prerelease ?: pocketnixVersion
    }

    // Gradle properties from CI's release job. An unsigned build has no `release` config at all (`app/AGENTS.md`).
    fun releaseProperty(name: String) = project.findProperty("POCKETNIX_RELEASE_$name") as? String
    val keystore = releaseProperty("STORE_FILE")?.let(::file)
    if (keystore != null) {
        // A wrong path would otherwise publish an unsigned release.
        require(keystore.isFile) { "POCKETNIX_RELEASE_STORE_FILE $keystore is not a file" }
        signingConfigs.create("release") {
            storeFile = keystore
            storePassword = releaseProperty("STORE_PASSWORD")
            keyAlias = releaseProperty("KEY_ALIAS")
            keyPassword = releaseProperty("KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    // The QEMU engine execs its binaries from nativeLibraryDir, which needs them extracted at install.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // engine-qemu's QEMU_FIRMWARE is no ELF to strip; each module strips what it packages.
            keepDebugSymbols += "**/libedk2-aarch64.so"
        }
    }
}

tasks.withType<Test>().configureEach {
    // PackageCycleTest's: which modules there are, and their sources.
    inputs.files(rootProject.subprojects.map { fileTree(it.projectDir.resolve("src/main/java")) + files(it.projectDir.resolve("build.gradle.kts")) })
        .withPropertyName("everyModulesSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // GuestNotificationTest's.
    inputs.file("src/main/AndroidManifest.xml")
        .withPropertyName("sourceManifest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(project(":engine-disk"))
    implementation(project(":engine-avf"))
    implementation(project(":engine-qemu"))
    implementation(project(":engine-remote"))
    implementation(project(":feature-audio"))
    implementation(project(":feature-files"))
    implementation(project(":feature-forward"))
    implementation(project(":feature-gui"))
    implementation(project(":feature-host"))
    implementation(project(":feature-hostfs"))
    implementation(project(":feature-managed"))
    implementation(project(":feature-notify"))
    implementation(project(":feature-terminal"))
    implementation(project(":shell"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    // The AVF API isn't in the SDK: this lifts the hidden-API check for this process alone, where
    // a global adb exemption would cover every app.
    implementation(libs.hiddenapibypass)

    testImplementation(project(":testing"))
}
