package com.example.tuio

import com.example.tuio.data.primeSeekable
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.random.Random

/** Riproduce come video e vocali leggono gli allegati cifrati (streaming con seek). */
class SeekableDecryptTest {

    private fun aead(): StreamingAead {
        StreamingAeadConfig.register()
        return KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM_HKDF_4KB"))
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
    }

    @Test
    fun `dimensione e lettura con seek dopo l'inizializzazione`() {
        val aead = aead()
        val aad = "tuio-file:test".toByteArray()
        val data = Random(7).nextBytes(150_000)
        val file = File.createTempFile("tuio", ".bin").apply { deleteOnExit() }
        aead.newEncryptingStream(FileOutputStream(file), aad).use { it.write(data) }

        // Come fa il lettore: apre, chiede la dimensione, si posiziona e legge.
        val ch = primeSeekable(aead.newSeekableDecryptingChannel(FileInputStream(file).channel, aad))
        assertEquals(data.size.toLong(), ch.size())
        ch.position(100_000)
        val buf = ByteBuffer.allocate(1000)
        ch.read(buf)
        assertArrayEquals(data.copyOfRange(100_000, 101_000), buf.array())
        ch.close()
    }
}
