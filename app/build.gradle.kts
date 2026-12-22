plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// True when an .aab is being built (see the ABI splits below).
val buildingBundle = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }

android {
    namespace = "com.example.tuio"
    compileSdk {
        // 37.2: required by tor-android 0.4.9.x (targetSdk stays 37)
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Public identifier on Google Play (Kumo): it can NEVER be changed after publishing.
        // The code namespace (com.example.tuio) is internal and not visible.
        applicationId = "app.kumo.messenger"
        minSdk = 28
        targetSdk = 37
        // Must be increased for EVERY .aab uploaded to Play Console (even if not published).
        versionCode = 46
        versionName = "1.20.4"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Native debug symbols for Play Console. Verified (26/11/2026): libtor, libsqlcipher and
            // libgojni (IPtProxy) already ship without .symtab or .debug_info, only .dynsym (which stays
            // in the library and is enough for Play to name exported functions). So today the .aab
            // contains no symbols and the Play Console warning can be ignored; the setting stays
            // because if a library ever ships with symbols they will be included automatically. They
            // never end up on the user's phone. R8's mapping.txt (Kotlin code) is a separate thing.
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            // R8 optimization on the whole app. Do NOT restrict it with packageScope: optimizing only
            // androidx/kotlin/kotlinx, R8 moved Kotlin classes out of their package and the app
            // crashed at launch (IllegalAccessError on kotlin.sequences) in release only.
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // The language can also be chosen inside the app: all translations must be installed,
    // otherwise Google Play would download only the phone's one.
    bundle {
        language {
            enableSplit = false
        }
    }
    // One APK per CPU architecture for GitHub Releases / IzzyOnDroid / Obtainium: Tor and IPtProxy
    // weigh ~30-37 MB per architecture, so a universal APK would be ~150 MB.
    // AGP refuses to build an .aab with ABI splits on, so they are enabled only when no bundle task
    // was requested ("Generate Signed App Bundle" keeps working; Play splits by ABI by itself).
    // 32-bit x86 is left out: the bundled native libraries do not fully support it.
    splits {
        abi {
            isEnable = !buildingBundle
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }
}

/**
 * Every R8 run keeps its own copy of mapping.txt in build/outputs/mapping-archive, named after the
 * version and the start of its pg_map_id (the same id is stamped in the dex). The signed APKs and
 * the signed .aab are two separate R8 runs that can differ, and the second one overwrites
 * mapping.txt: without this the GitHub APKs' mapping was lost.
 */
tasks.matching { it.name == "minifyReleaseWithR8" }.configureEach {
    // R8's own output: outputs/mapping/release/mapping.txt is only copied from it later.
    val mapping = project.layout.buildDirectory.file("intermediates/mapping/release/minifyReleaseWithR8/mapping.txt")
    val archive = project.layout.buildDirectory.dir("outputs/mapping-archive")
    val version = project.extensions.getByType<com.android.build.api.dsl.ApplicationExtension>().defaultConfig.versionName ?: "unknown"
    doLast {
        val m = mapping.get().asFile
        if (!m.exists()) return@doLast
        val id = m.useLines { lines ->
            lines.take(50).firstOrNull { it.startsWith("# pg_map_id: ") }?.removePrefix("# pg_map_id: ")?.take(12)
        } ?: "noid"
        val dir = archive.get().asFile.apply { mkdirs() }
        m.copyTo(File(dir, "mapping-$version-$id.txt"), overwrite = true)
    }
}

/**
 * Kumo's license (GPLv3) shown in the app (Settings → Legal notes → Open source licenses) is the
 * LICENSE at the repository root, copied into the assets on every build: a single text, always
 * identical to the one published on GitHub. The libraries' licenses live in
 * src/main/assets/licenses/ instead.
 */
abstract class CopyKumoLicenseTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val dir = outputDir.get().asFile.resolve("licenses").apply { mkdirs() }
        licenseFile.get().asFile.copyTo(dir.resolve("gpl-3.0.txt"), overwrite = true)
    }
}

val copyKumoLicense = tasks.register<CopyKumoLicenseTask>("copyKumoLicense") {
    licenseFile.set(rootProject.layout.projectDirectory.file("LICENSE"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyKumoLicense, CopyKumoLicenseTask::outputDir)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.compose.material.icons.core)

    // Security: cryptography (Tink + Android Keystore) and encrypted database (SQLCipher)
    implementation(libs.tink.android)
    // ML-KEM-768 (post-quantum key exchange in the Noise handshake): pure Java, the same on every
    // Android version; R8 keeps only the ML-KEM classes.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.sqlite)

    // Invites: QR codes (no dependency on Google Play Services)
    implementation(libs.zxing.core)
    implementation(libs.zxing.android.embedded)

    // Serverless P2P network: embedded Tor (onion services) + control via jtorctl, which
    // tor-android bundles since 0.4.9.18.1 (a separate jtorctl gives duplicate classes)
    implementation(libs.tor.android)
    // Tor bridges (obfs4 / Snowflake) for networks where Tor is blocked: off by default
    implementation(libs.iptproxy)

    // App lock with the phone's fingerprint / PIN
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)

    // App language chosen by the user (per-app language), also on Android < 13
    implementation(libs.androidx.appcompat)

    // Emoji panel in the chat (all emoji, recents and skin tones), as on WhatsApp
    implementation(libs.androidx.emoji2.emojipicker)

    // Video playback in the chat, read directly from encrypted storage (never plaintext on disk)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui.compose)
    // Videos downscaled to 720p before sending ("normal" quality): they arrive much sooner over Tor
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)
    // Video calls: camera frames for the H.264 encoder and the small preview of my camera
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}