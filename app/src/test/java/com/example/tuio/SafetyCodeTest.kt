package com.example.tuio

import com.example.tuio.crypto.SafetyCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.random.Random

class SafetyCodeTest {

    private fun key() = Random.nextBytes(32)

    @Test
    fun `entrambi i telefoni vedono lo stesso codice`() {
        val alice = key()
        val bob = key()
        assertEquals(SafetyCode.compute(alice, bob), SafetyCode.compute(bob, alice))
        assertEquals(6, SafetyCode.compute(alice, bob).size)
    }

    @Test
    fun `una chiave sostituita produce un codice diverso`() {
        val alice = key()
        val bob = key()
        val attacker = key()
        assertNotEquals(SafetyCode.compute(alice, bob), SafetyCode.compute(alice, attacker))
    }
}
