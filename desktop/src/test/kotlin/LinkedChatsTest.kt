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

    private fun tempFile(size: Int): java.io.File = java.io.File.createTempFile("kumo-put", ".bin").apply {
        deleteOnExit()
        writeBytes(ByteArray(size) { (it % 251).toByte() })
    }

    @Test
    fun `file to the phone - chunks in order, then the phone's ok`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val file = tempFile(LinkProtocol.DATA_CHUNK * 2 + 100)
        val result = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(3, file, "didascalia") }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        val begin = sent.first()
        assertEquals(LinkProtocol.T_PUT, begin["t"])
        assertEquals("3", begin["chat"])
        assertEquals(file.length().toString(), begin["size"])
        assertEquals("didascalia", begin["caption"])
        val data = sent.filter { it["t"] == LinkProtocol.T_PUT_DATA }
        assertEquals(3, data.size)
        val joined = data.map { LinkProtocol.unb64(it["data"]!!) }.reduce { a, b -> a + b }
        assertArrayEquals(file.readBytes(), joined)
        assertTrue(data.all { it["req"] == begin["req"] })
        c.onFrame(mapOf("t" to LinkProtocol.T_PUT_OK, "req" to begin["req"]!!))
        assertTrue(result.await())
        assertTrue("done files leave the list", c.outgoing.value.isEmpty())
    }

    @Test
    fun `file refused by the phone, too big, or the session lost`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val refused = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, tempFile(100), null) }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_PUT, "req" to sent.first()["req"]!!))
        assertFalse(refused.await())
        assertTrue("a failure stays visible", c.outgoing.value.single().failed)
        c.dismiss(c.outgoing.value.single().req)
        assertTrue(c.outgoing.value.isEmpty())

        sent.clear()
        val lost = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, tempFile(100), null) }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        c.onDisconnected()
        assertFalse(lost.await())

        val empty = java.io.File.createTempFile("kumo-empty", ".bin").apply { deleteOnExit() }
        sent.clear()
        assertFalse(c.sendFile(1, empty, null))
        assertTrue("nothing sent for an empty file", sent.isEmpty())
    }

    @Test
    fun `cancel tells the phone and leaves no failure`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        // A slow phone: each frame takes a moment, so the cancel arrives mid-file.
        val c = LinkedChats().apply { sendFrame = { sent += it; Thread.sleep(2); true } }
        val file = tempFile(LinkProtocol.DATA_CHUNK * 200)
        val result = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, file, null) }
        while (sent.count { it["t"] == LinkProtocol.T_PUT_DATA } < 3) yield()
        c.cancelSend(c.outgoing.value.single().req)
        assertFalse(result.await())
        assertEquals(LinkProtocol.T_CANCEL, sent.last()["t"])
        assertTrue(sent.none { it["t"] == LinkProtocol.T_PUT_END })
        assertTrue(c.outgoing.value.isEmpty())
    }

    @Test
    fun `poll and place requests`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        assertTrue(c.sendPoll(9, " Quando? ", listOf("Lun", " ", "Mar"), multi = true))
        assertEquals(mapOf("t" to LinkProtocol.T_SEND_POLL, "chat" to "9", "q" to "Quando?", "multi" to "1", "o0" to "Lun", "o1" to "Mar"), sent.last())
        assertTrue(c.sendLocation(9, 45.4642, 9.19, "Milano"))
        assertEquals("45.4642", sent.last()["lat"])
        assertEquals("Milano", sent.last()["label"])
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
