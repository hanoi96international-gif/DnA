package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverMemoryTest {
    private val dolby = 6
    private val minute = 60_000L
    private val memory = ReceiverMemory()
    private var asked = 0
    private fun supported(now: Long, answer: Boolean = true) = memory.supported(dolby, now) { asked++; answer }

    /** Der Fehler: mitten im Umschalten gefragt, „nein“ blieb bis zum Neustart der App. */
    @Test
    fun answerDuringSwitchingIsAskedAgainSoon() {
        memory.restless(1_000)
        assertFalse(supported(2_000, answer = false))
        assertFalse("nicht bei jeder Abfrage neu", supported(3_000))
        assertEquals(1, asked)
        assertTrue(supported(6_000))
    }

    @Test
    fun answersExpire() {
        assertFalse(supported(0, answer = false))
        assertFalse(supported(30_000))
        assertTrue(supported(61_000))
        assertTrue("gilt fünf Minuten", supported(5 * minute, answer = false))
        assertFalse(supported(7 * minute, answer = false))
    }

    @Test
    fun hangsWhileSwitchingDoNotCount() {
        for (i in 0 until 5) {
            memory.restless(i * minute)
            assertFalse(memory.failed(dolby, hard = false, nowMs = i * minute + 6_000))
        }
        memory.hdmi(plugged = false, nowMs = 10 * minute)
        assertFalse(memory.failed(dolby, hard = true, nowMs = 10 * minute + 500))
        assertTrue(supported(11 * minute))
    }

    @Test
    fun twoRealHangsBlockForAWhile() {
        assertFalse(memory.failed(dolby, hard = false, nowMs = 0))
        assertTrue("einmal ist keinmal", supported(1_000))
        assertTrue(memory.failed(dolby, hard = false, nowMs = 2 * minute))
        assertFalse(supported(3 * minute))
        assertTrue("nach zehn Minuten wieder", supported(13 * minute))
        // Geht es wieder nicht: jedes Mal länger.
        assertTrue(memory.failed(dolby, hard = true, nowMs = 14 * minute))
        assertFalse(supported(33 * minute))
        assertTrue(supported(35 * minute))
        memory.works(dolby)
        assertTrue(memory.failed(dolby, hard = true, nowMs = 40 * minute))
        assertTrue("lief dazwischen: wieder zehn Minuten", supported(51 * minute))
    }

    @Test
    fun reconnectedReceiverGetsAnotherChance() {
        assertTrue(memory.failed(dolby, hard = true, nowMs = 0))
        memory.hdmi(plugged = false, nowMs = 2 * minute)
        memory.hdmi(plugged = true, nowMs = 2 * minute + 5_000)
        assertTrue(supported(2 * minute + 6_000))
    }

    /** Der Receiver meldet sich wegen des misslungenen Versuchs selbst ab: nicht bei jedem Sender von vorn. */
    @Test
    fun reconnectCausedByTheFailureKeepsTheBlock() {
        assertTrue(memory.failed(dolby, hard = true, nowMs = 60 * minute))
        memory.hdmi(plugged = false, nowMs = 60 * minute + 1_000)
        memory.hdmi(plugged = true, nowMs = 60 * minute + 3_000)
        assertFalse(supported(61 * minute))
    }
}
