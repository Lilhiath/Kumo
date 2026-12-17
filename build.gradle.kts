import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.13.0"
}

group = "app.kumo"
version = "0.1.0"

// Android Studio's bundled JDK (JBR 25): nothing else to install to build.
kotlin { jvmToolchain(25) }

// Pure-JVM code shared with the Android app (Noise handshake, ML-KEM), copied at build time from
// ../app so there is ONE implementation: a protocol change in the phone app reaches the desktop
// at the next build. Only files with no Android imports can be listed here.
val sharedFromAndroid = listOf(
    "com/example/tuio/crypto/Noise.kt",
    "com/example/tuio/crypto/MlKem.kt",
    "com/example/tuio/crypto/Onion.kt",
    "com/example/tuio/crypto/Sha3.kt",
    "com/example/tuio/link/LinkProtocol.kt",
)
val syncShared = tasks.register<Sync>("syncShared") {
    from("../app/src/main/java") { sharedFromAndroid.forEach { include(it) } }
    into(layout.buildDirectory.dir("shared-src"))
}
sourceSets.main { kotlin.srcDir(syncShared) }

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    // Same crypto libraries as the phone app.
    implementation("com.google.crypto.tink:tink:1.24.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // Tor for Windows / Linux / Mac, compiled and packaged by the kmp-tor project, driven by the
    // same control library as the phone app (jtorctl).
    implementation("io.matthewnelson.kmp-tor:resource-exec-tor:409.5.0")
    implementation("info.guardianproject:jtorctl:0.4.5.7")
    // QR shown to the phone when linking (same encoder as the phone app).
    implementation("com.google.zxing:core:3.5.4")
    // Windows DPAPI for the master key of the local files (see SecretVault).
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

compose.desktop {
    application {
        mainClass = "app.kumo.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "Kumo"
            packageVersion = "0.1.0"
        }
    }
}
