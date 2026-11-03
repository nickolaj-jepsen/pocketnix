plugins {
    id("pocketnix.android.library")
}

// The executables from Nix (nix/android.nix), as <abi>/lib*.so. Arm64 only, so x86_64 debug builds carry neither.
val qemuJniLibs: String? = providers.environmentVariable("POCKETNIX_QEMU_JNILIBS").orNull

android {
    // QemuNative's native half.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
    // QEMU_FIRMWARE is no ELF to strip; :app says the same for its own task.
    packaging.jniLibs.keepDebugSymbols += "**/libedk2-aarch64.so"
    qemuJniLibs?.let { sourceSets.getByName("main").jniLibs.directories.add(it) }
}

// Outside Nix a debug build goes without; a release would ship with no QEMU and nothing would notice.
val requireQemuJniLibs = tasks.register("requireQemuJniLibs") {
    val dir = qemuJniLibs
    doLast {
        require(dir != null && File(dir).isDirectory) { "POCKETNIX_QEMU_JNILIBS ($dir) is no directory: build through nix run .#gradle" }
    }
}
tasks.matching { it.name == "mergeReleaseJniLibFolders" }.configureEach { dependsOn(requireQemuJniLibs) }

dependencies {
    implementation(project(":core"))
    implementation(project(":engine-disk"))

    testImplementation(project(":testing"))
}
