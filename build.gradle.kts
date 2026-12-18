import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.13.0"
}

group = "app.kumo"
version = "0.1.0"

// Java 21: Gradle runs on Android Studio's JBR 25, but packaging needs a JDK with jpackage (that
// JBR has none): a JetBrains Runtime / any JDK 21 found by Gradle (e.g. ~/.jdks/jbr-21) is used to
// compile, run and bundle into the installers and the portable ZIP.
val jdk = JavaLanguageVersion.of(21)
kotlin { jvmToolchain(21) }

// Pure-JVM code shared with the Android app (Noise handshake, ML-KEM), copied at build time from
// ../app so there is ONE implementation: a protocol change in the phone app reaches the desktop
// at the next build. Only files with no Android imports can be listed here.
val sharedFromAndroid = listOf(
    "com/example/tuio/crypto/Noise.kt",
    "com/example/tuio/crypto/MlKem.kt",
    "com/example/tuio/crypto/Onion.kt",
    "com/example/tuio/crypto/Sha3.kt",
    "com/example/tuio/crypto/SafetyCode.kt",
    "com/example/tuio/link/LinkProtocol.kt",
    "com/example/tuio/data/Mentions.kt",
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
    // Message store of the desktop account: SQLite with SQLCipher encryption (as on the phone).
    implementation("io.github.willena:sqlite-jdbc:3.53.4.0")
    // JSON of the peer protocol frames (the phone uses Android's org.json: same library).
    implementation("org.json:json:20250517")
    // Images received by the desktop account are decoded ONLY with this pure-Java (memory-safe)
    // decoder, never with the native ones (Skia, libjpeg): a crafted image can't corrupt memory.
    implementation("org.apache.commons:commons-imaging:1.0.0-alpha6")
    // Voice notes (AAC in MP4) are decoded ONLY with this pure-Java (memory-safe) code, never with
    // native codecs; see account/VoicePlayer.kt for the limits.
    implementation("org.jcodec:jcodec:0.2.5")
    // Voice notes recorded here: Opus (pure-Java port of libopus) in Ogg, written by our own code.
    // Its decoder plays them back (and Ogg Opus notes from others) with the same memory-safety rule.
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

compose.desktop {
    application {
        mainClass = "app.kumo.desktop.MainKt"
        javaHome = javaToolchains.launcherFor { languageVersion.set(jdk) }.get().metadata.installationPath.asFile.absolutePath
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "Kumo"
            packageVersion = "0.1.0"
            // The whole JRE: no module missing at runtime (crypto, JNA, Tor control); trim later.
            includeAllModules = true
            windows {
                // Installed for the current user only (%LOCALAPPDATA%): no admin rights needed.
                perUserInstall = true
                dirChooser = true
                shortcut = true
                menuGroup = "Kumo"
                // Fixed: later MSIs upgrade this installation instead of adding a second one.
                upgradeUuid = "3f6c2b1e-8d4a-4c7e-9b25-6a1d0e7f4c93"
            }
        }
    }
}

// Portable version: the same app, unpacked, with an empty KumoData folder next to Kumo.exe. Its
// presence switches the app to portable mode (data in that folder, passphrase instead of the OS
// key store): unzip anywhere, even without admin rights, or on a USB stick.
val packagePortableZip = tasks.register<Zip>("packagePortableZip") {
    group = "distribution"
    dependsOn("createDistributable")
    archiveFileName.set("Kumo-portable-${project.version}-${System.getProperty("os.name").substringBefore(' ').lowercase()}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("portable"))
    from(layout.buildDirectory.dir("compose/binaries/main/app"))
    from(layout.projectDirectory.file("portable/LEGGIMI.txt")) { into("Kumo/KumoData") }
}
