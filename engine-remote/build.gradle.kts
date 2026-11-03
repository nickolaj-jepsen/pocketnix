plugins {
    id("pocketnix.android.library")
}

android {
    defaultConfig.consumerProguardFiles("consumer-rules.pro")
}

dependencies {
    implementation(project(":core"))
    // Only sshj's key-file parsers, which SshDialer never uses, need the PKIX side.
    implementation(libs.sshj) {
        exclude(group = "org.bouncycastle", module = "bcpkix-jdk18on")
        exclude(group = "org.bouncycastle", module = "bcutil-jdk18on")
    }

    testImplementation(project(":testing"))
}
