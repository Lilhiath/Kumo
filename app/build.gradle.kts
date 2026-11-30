plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.tuio"
    compileSdk {
        // 37.2: richiesto da tor-android 0.4.9.x (targetSdk resta 37)
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Identificativo pubblico su Google Play (Kumo): NON si potrà più cambiare dopo la
        // pubblicazione. Il namespace del codice (com.example.tuio) è interno e non si vede.
        applicationId = "app.kumo.messenger"
        minSdk = 28
        targetSdk = 37
        // Da aumentare a OGNI .aab caricato su Play Console (anche se non pubblicato).
        versionCode = 31
        versionName = "1.15.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Simboli di debug nativi per Play Console. Verificato (26/11/2026): libtor, libsqlcipher e
            // libgojni (IPtProxy) arrivano già senza .symtab né .debug_info, solo .dynsym (che resta
            // nella libreria e basta a Play per i nomi delle funzioni esportate). Oggi quindi l'.aab
            // non contiene simboli e l'avviso di Play Console si può ignorare; l'impostazione resta
            // perché se una libreria arriverà con i simboli verranno inclusi da soli. Non finiscono
            // mai sul telefono dell'utente. Il mapping.txt di R8 (codice Kotlin) è un'altra cosa.
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            // Ottimizzazione R8 sull'app intera. NON limitarla con packageScope: ottimizzando solo
            // androidx/kotlin/kotlinx, R8 spostava classi Kotlin fuori dal loro pacchetto e l'app
            // si chiudeva all'avvio (IllegalAccessError su kotlin.sequences) solo nella release.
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
    // La lingua si sceglie anche dentro l'app: tutte le traduzioni devono essere installate,
    // altrimenti Google Play scaricherebbe solo quella del telefono.
    bundle {
        language {
            enableSplit = false
        }
    }
}

/**
 * La licenza di Kumo (GPLv3) mostrata nell'app (Impostazioni → Note legali → Licenze open source)
 * è la LICENSE alla radice del repository, copiata negli asset a ogni build: un solo testo,
 * sempre uguale a quello pubblicato su GitHub. Le licenze delle librerie stanno invece in
 * src/main/assets/licenses/.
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

    // Sicurezza: crittografia (Tink + Android Keystore) e database cifrato (SQLCipher)
    implementation(libs.tink.android)
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.sqlite)

    // Inviti: QR code (nessuna dipendenza da Google Play Services)
    implementation(libs.zxing.core)
    implementation(libs.zxing.android.embedded)

    // Rete P2P senza server: Tor embedded (onion service) + controllo via jtorctl
    implementation(libs.tor.android)
    implementation(libs.jtorctl)
    // Bridge Tor (obfs4 / Snowflake) per le reti dove Tor è bloccato: spenti di default
    implementation(libs.iptproxy)

    // Blocco app con impronta / PIN del telefono
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)

    // Lingua dell'app scelta dall'utente (per-app language), anche su Android < 13
    implementation(libs.androidx.appcompat)

    // Pannello emoji in chat (tutte le emoji, recenti e tonalità della pelle), come su WhatsApp
    implementation(libs.androidx.emoji2.emojipicker)

    // Riproduzione video in chat, letti direttamente dall'archivio cifrato (mai in chiaro su disco)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui.compose)
    // Video ridotti a 720p prima dell'invio (qualità "normale"): arrivano molto prima via Tor
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}