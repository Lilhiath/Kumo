import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** The Noise + ML-KEM code shared with the phone app works on the desktop JVM. */
class SharedCryptoTest {
    private fun keyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    @Test
    fun hybridHandshakeOnDesktop() {
        runBlocking {
            val alice = keyPair()
            val bob = keyPair()
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { ss ->
                val accepted = async(Dispatchers.IO) { ss.accept() }
                val client = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
                val server = accepted.await()
                try {
                    val bobSide = async(Dispatchers.IO) { Noise.respond(server, bob) { _, _ -> ByteArray(0) } }
                    val a = Noise.initiate(client, alice, bob.publicKey, "pc".toByteArray(), postQuantum = true)
                    val b = bobSide.await()!!
                    assertTrue(a.postQuantum && b.postQuantum)
                    a.channel.send("ciao dal PC".toByteArray())
                    assertArrayEquals("ciao dal PC".toByteArray(), b.channel.receive())
                } finally {
                    client.close(); server.close()
                }
            }
        }
    }
}
