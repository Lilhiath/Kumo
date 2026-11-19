package com.example.tuio

import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class NoiseTest {

    private fun keyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    private fun <T> withSockets(block: suspend (client: Socket, server: Socket) -> T): T = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { ss ->
            val accepted = async(Dispatchers.IO) { ss.accept() }
            val client = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
            val server = accepted.await()
            try {
                block(client, server)
            } finally {
                client.close(); server.close()
            }
        }
    }

    @Test
    fun `handshake IK e messaggi cifrati in entrambe le direzioni`() = withSockets { client, server ->
        val alice = keyPair()
        val bob = keyPair()
        coroutineScopeTest {
            val bobSide = async(Dispatchers.IO) {
                Noise.respond(server, bob) { remoteStatic, payload ->
                    assertArrayEquals(alice.publicKey, remoteStatic)
                    assertEquals("ciao da Alice", String(payload))
                    "ciao da Bob".toByteArray()
                }
            }
            val aliceResult = Noise.initiate(client, alice, bob.publicKey, "ciao da Alice".toByteArray())
            val bobResult = bobSide.await()!!

            assertEquals("ciao da Bob", String(aliceResult.remotePayload))
            aliceResult.channel.send("messaggio 1".toByteArray())
            aliceResult.channel.send(ByteArray(60_000) { it.toByte() })
            assertEquals("messaggio 1", String(bobResult.channel.receive()))
            assertArrayEquals(ByteArray(60_000) { it.toByte() }, bobResult.channel.receive())
            bobResult.channel.send("risposta".toByteArray())
            assertEquals("risposta", String(aliceResult.channel.receive()))
        }
    }

    @Test
    fun `chiave statica sbagliata - handshake fallisce`() = withSockets { client, server ->
        val alice = keyPair()
        val bob = keyPair()
        val impostor = keyPair()
        coroutineScopeTest {
            val bobSide = async(Dispatchers.IO) {
                runCatching { Noise.respond(server, bob) { _, _ -> ByteArray(0) } }
            }
            // Alice crede di parlare con "impostor" ma risponde Bob: Bob non riesce a decifrare.
            runCatching { client.soTimeout = 2_000; Noise.initiate(client, alice, impostor.publicKey, ByteArray(0)) }
            val r = bobSide.await()
            if (r.isSuccess) fail("Il responder non doveva accettare")
            assert(r.exceptionOrNull() is IOException)
        }
    }

    @Test
    fun `responder rifiuta chiavi sconosciute`() = withSockets { client, server ->
        val alice = keyPair()
        val bob = keyPair()
        coroutineScopeTest {
            val bobSide = async(Dispatchers.IO) { Noise.respond(server, bob) { _, _ -> null } }
            val aliceSide = async(Dispatchers.IO) {
                runCatching { client.soTimeout = 2_000; Noise.initiate(client, alice, bob.publicKey, ByteArray(0)) }
            }
            assertNull(bobSide.await())
            server.close()
            assert(aliceSide.await().isFailure)
        }
    }

    private suspend fun <T> coroutineScopeTest(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
        kotlinx.coroutines.coroutineScope { block() }
}
