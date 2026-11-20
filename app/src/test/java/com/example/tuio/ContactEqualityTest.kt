package com.example.tuio

import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.Contact
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.VerificationMethod
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contact.equals decide se la UI si aggiorna (StateFlow scarta i valori "uguali"): ogni campo
 * mostrato deve contare. Era il bug dell'interruttore delle chiamate, che non si aggiornava.
 */
class ContactEqualityTest {

    private fun contact(
        callsDisabled: Boolean = false, autoAccept: Boolean = true, blocked: Boolean = false,
        status: ContactStatus = ContactStatus.ACTIVE,
    ) = Contact(
        id = 1, name = "Bea", phone = null, publicKey = ByteArray(32), onionKey = ByteArray(32),
        mode = ConnectionMode.FAST, verification = VerificationMethod.NONE, autoAccept = autoAccept,
        status = status, createdAt = 0, inviteToken = null, directEndpoints = emptyList(),
        lastSeen = null, refusedAt = null, blocked = blocked, callsDisabled = callsDisabled,
    )

    @Test
    fun callsDisabledChangesEquality() {
        assertNotEquals(contact(callsDisabled = false), contact(callsDisabled = true))
    }

    /** Cassaforte: i messaggi non partono mai, quindi nessun avviso "non consegnati da 2 giorni". */
    @Test
    fun vaultNeverShowsDeliveryWarning() {
        val threeDaysAgo = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        org.junit.Assert.assertNull(com.example.tuio.data.deliveryProblem(contact(status = ContactStatus.VAULT), threeDaysAgo))
        org.junit.Assert.assertNotNull(com.example.tuio.data.deliveryProblem(contact(), threeDaysAgo))
    }

    @Test
    fun canCallFollowsTheFlags() {
        assertTrue(contact().canCall)
        assertFalse(contact(callsDisabled = true).canCall)
        assertFalse(contact(blocked = true).canCall)
    }
}
