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

    private fun contact(callsDisabled: Boolean = false, autoAccept: Boolean = true, blocked: Boolean = false) = Contact(
        id = 1, name = "Bea", phone = null, publicKey = ByteArray(32), onionKey = ByteArray(32),
        mode = ConnectionMode.FAST, verification = VerificationMethod.NONE, autoAccept = autoAccept,
        status = ContactStatus.ACTIVE, createdAt = 0, inviteToken = null, directEndpoints = emptyList(),
        lastSeen = null, refusedAt = null, blocked = blocked, callsDisabled = callsDisabled,
    )

    @Test
    fun callsDisabledChangesEquality() {
        assertNotEquals(contact(callsDisabled = false), contact(callsDisabled = true))
    }

    @Test
    fun canCallFollowsTheFlags() {
        assertTrue(contact().canCall)
        assertFalse(contact(callsDisabled = true).canCall)
        assertFalse(contact(blocked = true).canCall)
    }
}
