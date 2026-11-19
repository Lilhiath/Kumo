package com.example.tuio

import com.example.tuio.data.Mentions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MentionsTest {
    private val giuseppe = Mentions.id(ByteArray(32) { 1 })
    private val anna = Mentions.id(ByteArray(32) { 2 })
    private val annaMaria = Mentions.id(ByteArray(32) { 3 })

    @Test
    fun `ognuno vede il nome che ha scelto lui`() {
        // Io l'ho salvato come Pippo, lui si chiama Giuseppe.
        val sent = Mentions.tokenize("@Pippo ciao", listOf("Pippo" to giuseppe))
        assertEquals("@[k:$giuseppe] ciao", sent)
        assertEquals("@Giuseppe ciao", Mentions.plain(sent) { if (it == giuseppe) "Giuseppe" else null })
        assertEquals("@Peppe ciao", Mentions.plain(sent) { if (it == giuseppe) "Peppe" else null })
    }

    @Test
    fun `il nome piu lungo vince e i confini di parola contano`() {
        val names = listOf("Anna" to anna, "Anna Maria" to annaMaria)
        assertEquals("@[k:$annaMaria] ok", Mentions.tokenize("@anna maria ok", names))
        assertEquals("@[k:$anna], ci sei?", Mentions.tokenize("@Anna, ci sei?", names))
        // Indirizzi email e nomi più lunghi non sono menzioni.
        assertEquals("scrivi a mario@anna.it", Mentions.tokenize("scrivi a mario@anna.it", names))
        assertEquals("@Annalisa", Mentions.tokenize("@Annalisa", names))
    }

    @Test
    fun `posizioni evidenziate e membri sconosciuti`() {
        val r = Mentions.render("ciao @[k:$giuseppe] e @[k:$anna]!") { if (it == giuseppe) "Giuseppe" else null }
        assertEquals("ciao @Giuseppe e @?!", r.text)
        assertEquals(2, r.spans.size)
        assertEquals("@Giuseppe", r.text.substring(r.spans[0].first, r.spans[0].second))
        assertTrue(Mentions.mentions("x @[k:$anna] y", anna))
        assertFalse(Mentions.mentions("x @[k:$anna] y", giuseppe))
    }
}
