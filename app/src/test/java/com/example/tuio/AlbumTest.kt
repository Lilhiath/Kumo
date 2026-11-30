package com.example.tuio

import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.ui.chat.ALBUM_GAP_MS
import com.example.tuio.ui.chat.buildAlbums
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Grouping of consecutive photos and videos into albums (visual only). */
class AlbumTest {

    private var nextId = 1L
    private val t0 = 1_800_000_000_000L

    private fun media(
        at: Long, outgoing: Boolean = true, mime: String = "image/jpeg", replyTo: String? = null, viewOnce: Int = 0,
        expireMs: Long? = null, timedGroup: String? = null,
    ) =
        Message(
            id = nextId++, uuid = "u$nextId", contactId = 1, outgoing = outgoing, kind = MessageKind.FILE,
            body = "f.jpg", fileMime = mime, fileSize = 1000, transferred = 1000, timestamp = at,
            state = if (outgoing) MessageState.SENT else MessageState.DELIVERED, replyTo = replyTo, viewOnce = viewOnce,
            expireMs = expireMs, timedGroup = timedGroup,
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
    fun oneStaysAloneTwoAreGrouped() {
        val one = buildAlbums(listOf(media(t0)))
        assertTrue(one.anchors.isEmpty())
        assertTrue(one.hidden.isEmpty())
        val two = listOf(media(t0), media(t0 + 1000L))
        val a = buildAlbums(two)
        assertEquals(1, a.anchors.size)
        assertEquals(setOf(two[1].id), a.hidden)
    }

    @Test
    fun textBreaksTheSeries() {
        val list = listOf(media(t0), media(t0 + 1), text(t0 + 2), media(t0 + 3), media(t0 + 4), media(t0 + 5), media(t0 + 6))
        val a = buildAlbums(list)
        assertEquals(2, a.anchors.size)
        assertEquals(2, a.anchors[list[0].id]!!.size)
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
    fun timedMediaGroupOnlyWithTheirOwnGroup() {
        val g = "0b6f1c2e-4f5a-4d0e-9a3b-1c2d3e4f5a6b"
        val list = listOf(
            media(t0), // normale
            media(t0 + 1, expireMs = 60_000, timedGroup = g),
            // same batch, arrived much later: stays in the same album
            media(t0 + 2 + ALBUM_GAP_MS * 5, expireMs = 60_000, timedGroup = g),
            media(t0 + 3 + ALBUM_GAP_MS * 5, expireMs = 60_000), // timed, on its own
            media(t0 + 4 + ALBUM_GAP_MS * 5, expireMs = 60_000), // timed, on its own
        )
        val a = buildAlbums(list)
        assertEquals(setOf(list[1].id), a.anchors.keys)
        assertEquals(listOf(list[1].id, list[2].id), a.anchors[list[1].id]!!.map { it.id })
    }

    @Test
    fun viewOnceAndRepliesAreNeverGrouped() {
        val list = listOf(media(t0), media(t0 + 1, viewOnce = 1), media(t0 + 2, replyTo = "x"), media(t0 + 3), media(t0 + 4))
        val a = buildAlbums(list)
        // Only the last two (normal and close together) make an album; the others stay on their own.
        assertEquals(setOf(list[3].id), a.anchors.keys)
        assertEquals(setOf(list[4].id), a.hidden)
    }
}
