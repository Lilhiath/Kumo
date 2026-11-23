package com.example.tuio.tools

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkJsonProtoKeysetFormat
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.KeyTemplates
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Strumenti dello SVILUPPATORE per il registro errori (girano solo sul PC, come test; senza le
 * variabili d'ambiente non fanno nulla e risultano "saltati").
 *
 * 1) Generare la coppia di chiavi (una volta sola):
 *      set KUMO_CRASHLOG_GENKEY=1
 *      gradlew :app:testDebugUnitTest --tests "*CrashLogTool*"
 *    La chiave PRIVATA va in %USERPROFILE%\KumoKeys\crashlog-private-keyset.json (MAI nel progetto,
 *    MAI su GitHub: conservala con cura, senza di lei i registri non si leggono). La pubblica viene
 *    stampata e va in app/src/main/res/raw/crashlog_public_keyset.json.
 *
 * 2) Leggere un registro ricevuto per email (file .kumolog):
 *      set KUMO_CRASHLOG_FILE=C:\percorso\kumo-errors-....kumolog
 *      gradlew :app:testDebugUnitTest --tests "*CrashLogTool*"
 *    Il testo decifrato viene salvato accanto, con estensione .txt.
 *    Nelle versioni release i nomi del codice sono offuscati da R8: per renderli leggibili indica
 *    anche il mapping.txt DI QUELLA VERSIONE (app/build/outputs/mapping/release/mapping.txt,
 *    da conservare a ogni pubblicazione):
 *      set KUMO_CRASHLOG_MAPPING=C:\percorso\mapping-1.11.0-24.txt
 *    e verrà creato anche il file .retraced.txt.
 *
 * 3) Verifica automatica (solo sul PC dello sviluppatore, se la chiave privata c'è): un registro
 *    cifrato con la chiave pubblica dell'app si decifra con la privata.
 */
class CrashLogTool {

    private val keyDir = File(System.getProperty("user.home"), "KumoKeys")
    private val privateKeyFile = File(System.getenv("KUMO_CRASHLOG_KEY") ?: File(keyDir, "crashlog-private-keyset.json").path)

    @Test
    fun generateKeyPair() {
        assumeTrue(System.getenv("KUMO_CRASHLOG_GENKEY") == "1")
        HybridConfig.register()
        check(!privateKeyFile.exists()) { "Esiste già una chiave privata: $privateKeyFile (non la sovrascrivo)" }
        val secretKeys = KeysetHandle.generateNew(KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"))
        keyDir.mkdirs()
        privateKeyFile.writeText(TinkJsonProtoKeysetFormat.serializeKeyset(secretKeys, InsecureSecretKeyAccess.get()))
        val publicJson = TinkJsonProtoKeysetFormat.serializeKeysetWithoutSecret(secretKeys.getPublicKeysetHandle())
        File(keyDir, "crashlog-public-keyset.json").writeText(publicJson)
        println("CHIAVE PRIVATA salvata in: $privateKeyFile")
        println("CHIAVE PUBBLICA:\n$publicJson")
    }

    @Test
    fun decryptLog() {
        val input = System.getenv("KUMO_CRASHLOG_FILE")
        assumeTrue(input != null)
        HybridConfig.register()
        val secretKeys = TinkJsonProtoKeysetFormat.parseKeyset(privateKeyFile.readText(), InsecureSecretKeyAccess.get())
        val hybrid = secretKeys.getPrimitive(RegistryConfiguration.get(), HybridDecrypt::class.java)
        val src = File(input!!)
        val plain = hybrid.decrypt(src.readBytes(), CONTEXT)
        val out = File(src.parentFile, src.nameWithoutExtension + ".txt")
        out.writeBytes(plain)
        println("Registro decifrato in: $out")
        System.getenv("KUMO_CRASHLOG_MAPPING")?.let { mapping -> retrace(File(mapping), out) }
    }

    /** De-offusca i nomi con lo strumento retrace dell'SDK Android (cmdline-tools). */
    private fun retrace(mapping: File, log: File) {
        val sdk = System.getenv("ANDROID_HOME") ?: File(System.getProperty("user.home"), "AppData/Local/Android/Sdk").path
        val tool = File(sdk, "cmdline-tools/latest/bin/" + if (File.separatorChar == '\\') "retrace.bat" else "retrace")
        check(tool.exists()) { "retrace non trovato: $tool (installa Android SDK Command-line Tools)" }
        val out = File(log.parentFile, log.nameWithoutExtension + ".retraced.txt")
        val p = ProcessBuilder(tool.path, mapping.path, log.path).redirectOutput(out).redirectErrorStream(false).start()
        check(p.waitFor() == 0) { "retrace fallito: " + p.errorStream.bufferedReader().readText() }
        println("Registro leggibile in: $out")
    }

    @Test
    fun appPublicKeyMatchesPrivateKey() {
        assumeTrue(privateKeyFile.exists())
        val public = File("src/main/res/raw/crashlog_public_keyset.json").readText()
        val text = "Kumo test\n  at a.b.c(d.kt:1)"
        val sealed = com.example.tuio.diag.CrashLog.encrypt(public, text)
        HybridConfig.register()
        val secretKeys = TinkJsonProtoKeysetFormat.parseKeyset(privateKeyFile.readText(), InsecureSecretKeyAccess.get())
        val plain = secretKeys.getPrimitive(RegistryConfiguration.get(), HybridDecrypt::class.java).decrypt(sealed, CONTEXT)
        org.junit.Assert.assertEquals(text, String(plain))
    }

    companion object {
        /** Deve coincidere con CrashLog.CONTEXT nell'app. */
        val CONTEXT = "kumo-crashlog-v1".toByteArray()
    }
}
