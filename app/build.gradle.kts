plugins {
    id("pocketnix.android.application")
    alias(libs.plugins.kotlin.compose)
}

// The CLI shares it (nix/go.nix): provision installs the release matching its own version.
val pocketnixVersion = rootProject.file("VERSION").readText().trim()

android {
    namespace = "dev.nickolaj.pocketnix"

    defaultConfig {
        applicationId = "dev.nickolaj.pocketnix"
        targetSdk = 36
        // Android installs only a higher code over an existing app: major.minor.patch, two digits each.
        versionCode = pocketnixVersion.split(".").map { it.toInt() }.let { (major, minor, patch) ->
            require(minor < 100 && patch < 100) { "VERSION $pocketnixVersion doesn't fit versionCode" }
            major * 10000 + minor * 100 + patch
        }
        versionName = pocketnixVersion
    }

    // CI passes the release key as Gradle properties; without them release builds stay unsigned.
    val releaseStore = project.findProperty("POCKETNIX_RELEASE_STORE_FILE") as? String
    signingConfigs {
        if (releaseStore != null) {
            // A wrong path would otherwise publish an unsigned release.
            require(file(releaseStore).isFile) { "POCKETNIX_RELEASE_STORE_FILE $releaseStore is not a file" }
            create("release") {
                storeFile = file(releaseStore)
                storePassword = project.findProperty("POCKETNIX_RELEASE_STORE_PASSWORD") as? String
                keyAlias = project.findProperty("POCKETNIX_RELEASE_KEY_ALIAS") as? String
                keyPassword = project.findProperty("POCKETNIX_RELEASE_KEY_PASSWORD") as? String
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The QEMU engine execs its binaries from nativeLibraryDir, which needs them extracted at install.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    // The AVF API is @SystemApi and VirtualMachineCustomImageConfig is @hide; this lifts the
    // hidden-API check for this process only (a global adb exemption would cover every app).
    implementation(libs.hiddenapibypass)
    implementation(project(":core"))
    implementation(project(":core-ui"))
    implementation(project(":feature-host"))
    implementation(project(":feature-audio"))
    implementation(project(":feature-notify"))
    implementation(project(":feature-forward"))
    implementation(project(":feature-hostfs"))
    implementation(project(":feature-files"))
    implementation(project(":feature-managed"))
    implementation(project(":feature-terminal"))
    implementation(project(":feature-gui"))
    implementation(project(":engine-disk"))
    implementation(project(":engine-avf"))
    implementation(project(":engine-remote"))
    implementation(project(":engine-qemu"))

    testImplementation(project(":testing"))
    // SkeletonTest and AgentIntegrationTest read a pty stream and a tab's emulator themselves.
    testImplementation(project(":terminal-view"))
}
