package de.ayutv.player.dna.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DnaLogTest {
    @After
    fun tearDown() = DnaLog.clear()

    @Test
    fun journalKeepsOrderAndTime() {
        DnaLog.clear()
        DnaLog.i("a", "eins")
        DnaLog.routine("a", "zwei")
        DnaLog.w("a", "drei")
        val all = DnaLog.journal()
        assertEquals(listOf("eins", "zwei", "⚠ drei"), all.map { it.substringAfter(' ') })
        assertTrue(all.toString(), all.all { Regex("""\d\d:\d\d:\d\d\.\d{3} .*""").matches(it) })
        assertEquals(all.takeLast(2), DnaLog.journal(2))
    }

    /** Statuszeilen alle paar Sekunden dürfen nicht verdrängen, was beim Start war. */
    @Test
    fun routineLinesDoNotPushOutTheStart() {
        DnaLog.clear()
        DnaLog.i("a", "Start")
        repeat(500) { DnaLog.routine("a", "Status $it") }
        val all = DnaLog.journal()
        assertEquals("Start", all.first().substringAfter(' '))
        assertEquals("Status 499", all.last().substringAfter(' '))
        assertEquals(41, all.size)
    }
}
