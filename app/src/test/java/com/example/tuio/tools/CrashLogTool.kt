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
 * DEVELOPER tools for the error log (they run only on the PC, as tests; without the environment
 * variables they do nothing and are reported as "skipped").
 *
 * 1) Generate the key pair (only once):
 *      set KUMO_CRASHLOG_GENKEY=1
 *      gradlew :app:testDebugUnitTest --tests "*CrashLogTool*"
 *    The PRIVATE key goes in %USERPROFILE%\KumoKeys\crashlog-private-keyset.json (NEVER in the project,
 *    NEVER on GitHub: keep it safe, without it the logs cannot be read). The public one is
 *    printed and goes in app/src/main/res/raw/crashlog_public_keyset.json.
 *
 * 2) Read a log received by email (.kumolog file):
 *      set KUMO_CRASHLOG_FILE=C:\path\kumo-errors-....kumolog
 *      gradlew :app:testDebugUnitTest --tests "*CrashLogTool*"
 *    The decrypted text is saved next to it, with a .txt extension.
 *    In release builds code names are obfuscated by R8: to make them readable also pass the
 *    mapping.txt OF THAT VERSION (app/build/outputs/mapping/release/mapping.txt, to be kept for
 *    every release):
 *      set KUMO_CRASHLOG_MAPPING=C:\path\mapping-1.11.0-24.txt
 *    and a .retraced.txt file will be created too.
 *
 * 3) Automatic check (only on the developer's PC, if the private key is present): a log encrypted
 *    with the app's public key is decrypted with the private one.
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

    /** De-obfuscates names with the Android SDK retrace tool (cmdline-tools). */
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
        /** Must match CrashLog.CONTEXT in the app. */
        val CONTEXT = "kumo-crashlog-v1".toByteArray()
    }
}
