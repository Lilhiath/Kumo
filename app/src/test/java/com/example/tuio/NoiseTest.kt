package com.example.tuio

import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            // Alice thinks she is talking to "impostor" but Bob answers: Bob cannot decrypt.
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

    @Test
    fun `hybrid post-quantum handshake - both sides agree and traffic flows`() = withSockets { client, server ->
        val alice = keyPair()
        val bob = keyPair()
        coroutineScopeTest {
            val bobSide = async(Dispatchers.IO) {
                Noise.respond(server, bob) { remoteStatic, payload ->
                    assertArrayEquals(alice.publicKey, remoteStatic)
                    assertEquals("pq hello", String(payload))
                    "pq reply".toByteArray()
                }
            }
            val a = Noise.initiate(client, alice, bob.publicKey, "pq hello".toByteArray(), postQuantum = true)
            val b = bobSide.await()!!
            assertTrue(a.postQuantum)
            assertTrue(b.postQuantum)
            assertEquals("pq reply", String(a.remotePayload))
            a.channel.send(ByteArray(60_000) { (it * 7).toByte() })
            assertArrayEquals(ByteArray(60_000) { (it * 7).toByte() }, b.channel.receive())
            b.channel.send("back".toByteArray())
            assertEquals("back", String(a.channel.receive()))
        }
    }

    @Test
    fun `classic initiator (older Kumo) still accepted by the new responder`() = withSockets { client, server ->
        val alice = keyPair()
        val bob = keyPair()
        coroutineScopeTest {
            val bobSide = async(Dispatchers.IO) { Noise.respond(server, bob) { _, _ -> "ok".toByteArray() } }
            val a = Noise.initiate(client, alice, bob.publicKey, "classic".toByteArray(), postQuantum = false)
            val b = bobSide.await()!!
            assertFalse(a.postQuantum)
            assertFalse(b.postQuantum)
            a.channel.send("x".toByteArray())
            assertEquals("x", String(b.channel.receive()))
        }
    }

    @Test
    fun `post-quantum - a flipped bit in the ML-KEM ciphertext breaks the handshake`() {
        // Alice <-> relay <-> Bob; the relay flips one bit of Bob's ML-KEM ciphertext. The two sides
        // derive different secrets, so Bob cannot decrypt Alice's first Noise message.
        val alice = keyPair()
        val bob = keyPair()
        withSockets { aliceSock, relayA ->
            withSockets { relayB, bobSock ->
                coroutineScopeTest {
                    val bobSide = async(Dispatchers.IO) {
                        bobSock.soTimeout = 3_000
                        runCatching { Noise.respond(bobSock, bob) { _, _ -> ByteArray(0) } }
                    }
                    val relay = async(Dispatchers.IO) {
                        runCatching {
                            val fromA = java.io.DataInputStream(relayA.getInputStream())
                            val toA = java.io.DataOutputStream(relayA.getOutputStream())
                            val fromB = java.io.DataInputStream(relayB.getInputStream())
                            val toB = java.io.DataOutputStream(relayB.getOutputStream())
                            fun copy(i: java.io.DataInputStream, o: java.io.DataOutputStream, tamper: Boolean) {
                                val f = ByteArray(i.readUnsignedShort()).also { i.readFully(it) }
                                if (tamper) f[10] = (f[10].toInt() xor 1).toByte()
                                o.writeShort(f.size); o.write(f); o.flush()
                            }
                            copy(fromA, toB, tamper = false) // KPQ1 || ek
                            copy(fromB, toA, tamper = true)  // ct, tampered
                            copy(fromA, toB, tamper = false) // Noise msg1
                        }
                    }
                    val a = runCatching {
                        aliceSock.soTimeout = 3_000
                        Noise.initiate(aliceSock, alice, bob.publicKey, ByteArray(0), postQuantum = true)
                    }
                    val b = bobSide.await()
                    relay.await()
                    assertTrue("Bob must reject", b.exceptionOrNull() is IOException)
                    assertTrue("Alice must not complete", a.isFailure)
                }
            }
        }
    }

    private suspend fun <T> coroutineScopeTest(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
        kotlinx.coroutines.coroutineScope { block() }
}
