package com.example.tuio

import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.ui.chat.ALBUM_GAP_MS
import com.example.tuio.ui.chat.buildAlbums
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Raggruppamento di foto e video consecutivi in album (solo visivo). */
class AlbumTest {

    private var nextId = 1L
    private val t0 = 1_800_000_000_000L

    private fun media(at: Long, outgoing: Boolean = true, mime: String = "image/jpeg", replyTo: String? = null, viewOnce: Int = 0) =
        Message(
            id = nextId++, uuid = "u$nextId", contactId = 1, outgoing = outgoing, kind = MessageKind.FILE,
            body = "f.jpg", fileMime = mime, fileSize = 1000, transferred = 1000, timestamp = at,
            state = if (outgoing) MessageState.SENT else MessageState.DELIVERED, replyTo = replyTo, viewOnce = viewOnce,
        )

    private fun text(at: Long) = Message(
        id = nextId++, uuid = "u$nextId", contactId = 1, outgoing = true, kind = MessageKind.TEXT,
        body = "ciao", fileMime = null, fileSize = 0, transferred = 0, timestamp = at, state = MessageState.SENT,
    )

    @Test
    fun fourOrMoreBecomeOneAlbum() {
        val list = (0 until 6).map { media(t0 + it * 1000L, mime = if (it % 2 == 0) "image/jpeg" else "video/mp4") }
        val a = buildAlbums(list)
        assertEquals(1, a.anchors.size)
        assertEquals(6, a.anchors[list.first().id]!!.size)
        assertEquals(list.drop(1).map { it.id }.toSet(), a.hidden)
    }

    @Test
    fun threeStaySeparate() {
        val a = buildAlbums((0 until 3).map { media(t0 + it * 1000L) })
        assertTrue(a.anchors.isEmpty())
        assertTrue(a.hidden.isEmpty())
    }

    @Test
    fun textBreaksTheSeries() {
        val list = listOf(media(t0), media(t0 + 1), text(t0 + 2), media(t0 + 3), media(t0 + 4), media(t0 + 5), media(t0 + 6))
        val a = buildAlbums(list)
        assertEquals(1, a.anchors.size)
        assertEquals(4, a.anchors[list[3].id]!!.size)
    }

    @Test
    fun otherSenderOrLongPauseBreaksTheSeries() {
        val mine = (0 until 4).map { media(t0 + it) }
        val theirs = (0 until 4).map { media(t0 + 10 + it, outgoing = false) }
        val later = (0 until 4).map { media(t0 + 20 + ALBUM_GAP_MS + it) }
        val a = buildAlbums(mine + theirs + later)
        assertEquals(3, a.anchors.size)
    }

    @Test
    fun viewOnceAndRepliesAreNeverGrouped() {
        val list = listOf(media(t0), media(t0 + 1, viewOnce = 1), media(t0 + 2, replyTo = "x"), media(t0 + 3), media(t0 + 4))
        assertTrue(buildAlbums(list).anchors.isEmpty())
    }
}
