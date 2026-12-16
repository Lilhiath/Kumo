package com.example.tuio

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The hybrid X25519 + ML-KEM-768 handshake on the real Android runtime (BouncyCastle ML-KEM and
 * Conscrypt ChaCha20-Poly1305), over a loopback socket.
 */
@RunWith(AndroidJUnit4::class)
class NoisePqDeviceTest {

    private fun keyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    @Test
    fun postQuantumHandshakeOnDevice() = runBlocking {
        val alice = keyPair()
        val bob = keyPair()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { ss ->
            val accepted = async(Dispatchers.IO) { ss.accept() }
            val client = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
            val server = accepted.await()
            try {
                val bobSide = async(Dispatchers.IO) { Noise.respond(server, bob) { _, _ -> "ok".toByteArray() } }
                val start = System.nanoTime()
                val a = Noise.initiate(client, alice, bob.publicKey, "hi".toByteArray(), postQuantum = true)
                val ms = (System.nanoTime() - start) / 1_000_000
                val b = bobSide.await()!!
                android.util.Log.i("NoisePqDeviceTest", "hybrid handshake on device: $ms ms")
                assertTrue(a.postQuantum && b.postQuantum)
                val big = ByteArray(50_000) { (it * 3).toByte() }
                a.channel.send(big)
                assertArrayEquals(big, b.channel.receive())
            } finally {
                client.close(); server.close()
            }
        }
    }
}
