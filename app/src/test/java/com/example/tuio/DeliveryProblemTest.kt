package com.example.tuio

import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.Contact
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.DeliveryProblem
import com.example.tuio.data.UNREACHABLE_AFTER_MS
import com.example.tuio.data.VerificationMethod
import com.example.tuio.data.deliveryProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeliveryProblemTest {

    private val now = 10L * 24 * 60 * 60 * 1000
    private val hour = 60L * 60 * 1000

    private fun contact(lastSeen: Long? = null, refusedAt: Long? = null, blocked: Boolean = false) = Contact(
        id = 1, name = "Mario", phone = null, publicKey = ByteArray(32), onionKey = ByteArray(32),
        mode = ConnectionMode.FAST, verification = VerificationMethod.NONE, autoAccept = true,
        status = ContactStatus.ACTIVE, createdAt = 0, inviteToken = null, directEndpoints = emptyList(),
        lastSeen = lastSeen, refusedAt = refusedAt, blocked = blocked,
    )

    @Test
    fun `nessun messaggio in coda - nessun avviso`() {
        assertNull(deliveryProblem(contact(refusedAt = now), oldestQueuedAt = null, now = now))
    }

    @Test
    fun `in coda da meno di 2 giorni - nessun avviso`() {
        assertNull(deliveryProblem(contact(), oldestQueuedAt = now - 47 * hour, now = now))
    }

    @Test
    fun `in coda da oltre 2 giorni senza collegamenti - irraggiungibile`() {
        assertEquals(
            DeliveryProblem.UNREACHABLE,
            deliveryProblem(contact(lastSeen = now - 100 * hour), oldestQueuedAt = now - UNREACHABLE_AFTER_MS - hour, now = now),
        )
    }

    @Test
    fun `collegato dopo l'invio - non irraggiungibile`() {
        // Si è collegato dopo che il messaggio è stato messo in coda: è vivo, magari era solo occupato.
        assertNull(deliveryProblem(contact(lastSeen = now - hour), oldestQueuedAt = now - 60 * hour, now = now))
    }

    @Test
    fun `rifiuto della connessione - avviso immediato`() {
        assertEquals(
            DeliveryProblem.REFUSED,
            deliveryProblem(contact(refusedAt = now - hour), oldestQueuedAt = now - hour, now = now),
        )
    }

    @Test
    fun `contatto bloccato - nessun avviso di consegna`() {
        // Lo abbiamo bloccato noi: non ha senso avvisare che i messaggi in coda non partono.
        assertNull(
            deliveryProblem(contact(lastSeen = now - 100 * hour, blocked = true), oldestQueuedAt = now - UNREACHABLE_AFTER_MS - hour, now = now),
        )
    }
}
