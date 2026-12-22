import app.kumo.desktop.link.LinkedChats
import com.example.tuio.link.LinkProtocol
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The computer's side of the linked session: chat pictures and cards (phone 1.20.2). */
class LinkedChatsTest {
    private fun chats(sent: MutableList<Map<String, String>>) = LinkedChats().apply { sendFrame = { sent += it; true } }

    @Test
    fun `chat list carries photo version and muted, old phones none`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "1", "name" to "Anna", "photo" to "abcDEF123", "muted" to "1"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "2", "name" to "Old phone"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "3", "name" to "Bad", "photo" to "x".repeat(200)))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_END))
        val list = c.chats.value!!
        assertEquals("abcDEF123", list[0].photo)
        assertTrue(list[0].muted)
        assertNull(list[1].photo)
        assertFalse(list[1].muted)
        assertNull("oversized version ignored", list[2].photo)
    }

    @Test
    fun `photo request names the chat, without a message id`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val photo = async { c.fetchPhoto(7) }
        while (sent.isEmpty()) yield()
        val req = sent.single()
        assertEquals(LinkProtocol.T_GET, req["t"])
        assertEquals(LinkProtocol.W_PHOTO, req["what"])
        assertEquals("7", req["chat"])
        assertNull(req["id"])
        val jpeg = byteArrayOf(1, 2, 3)
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA_BEGIN, "req" to req["req"]!!, "size" to "3", "mime" to "image/jpeg"))
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA, "req" to req["req"]!!, "data" to LinkProtocol.b64(jpeg)))
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA_END, "req" to req["req"]!!))
        assertArrayEquals(jpeg, photo.await())
    }

    @Test
    fun `refused or oversized photo gives null`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val refused = async { c.fetchPhoto(1) }
        while (sent.isEmpty()) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_GET, "req" to sent.last()["req"]!!))
        assertNull(refused.await())
        val big = async { c.fetchPhoto(2) }
        while (sent.size < 2) yield()
        val r = sent.last()["req"]!!
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA, "req" to r, "data" to LinkProtocol.b64(ByteArray(LinkProtocol.PHOTO_MAX_BYTES + 1))))
        assertNull(big.await())
        assertEquals("the phone is told to stop", LinkProtocol.T_CANCEL, sent.last()["t"])
    }

    @Test
    fun `card request and answer`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        assertTrue(c.requestInfo(5))
        assertEquals(mapOf("t" to LinkProtocol.T_INFO, "chat" to "5"), sent.single())
        c.onFrame(mapOf("t" to LinkProtocol.T_INFO, "chat" to "5", "name" to "Gruppo", "group" to "1", "members" to "2", "m0n" to "Io", "m0me" to "1", "m1n" to "Anna", "m1a" to "1"))
        val info = c.info.value!!
        assertEquals(5L, info.chat)
        assertTrue(info.flag("group"))
        assertEquals("Anna", info["m1n"])
        assertTrue(info.flag("m1a"))
        c.onFrame(mapOf("t" to LinkProtocol.T_INFO, "name" to "no chat"))
        assertEquals("a card without a chat is ignored", 5L, c.info.value!!.chat)
    }
}
