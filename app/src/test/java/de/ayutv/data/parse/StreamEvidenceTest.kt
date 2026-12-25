package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamEvidenceTest {
    private val day = 24 * 3_600_000L

    @Test
    fun oneShowIsNotEnough() {
        val once = StreamEvidence.add(null, "Kanal.4.de", "Dortmund - Leipzig", 0)
        assertFalse(once.holds(1))
        // Dieselbe Sendung noch einmal eingeschaltet: zählt nicht doppelt.
        val again = StreamEvidence.add(once, "Kanal.4.de", "Dortmund - Leipzig", 1_000)
        assertFalse(again.holds(2_000))
        val second = StreamEvidence.add(again, "Kanal.4.de", "Köln - Bremen", 7 * day)
        assertTrue(second.holds(7 * day))
        assertTrue(second.holds(20 * day))
    }

    @Test
    fun itExpiresAndCanBeRefuted() {
        val sure = StreamEvidence("Kanal.4.de", 2, "Köln - Bremen", 0)
        assertFalse("ohne Bestätigung verfallen", sure.holds(22 * day))
        assertTrue("bestätigt", StreamEvidence.confirm(sure, "Kanal.4.de", 20 * day)!!.holds(40 * day))
        assertNull("eigener Eintrag passt", StreamEvidence.confirm(sure, "Kanal.3.de", day))
        assertEquals(1, StreamEvidence.add(sure, "Kanal.5.de", "Mainz - Ulm", day).count)
        assertEquals(1, StreamEvidence.add(sure, "Kanal.4.de", "Mainz - Ulm", 22 * day).count)
    }

    @Test
    fun storedAndReadBack() {
        val e = StreamEvidence("Kanal 4.de", 3, "A – B\tC", 12_345)
        assertEquals(e.copy(title = "A – B C"), StreamEvidence.decode(e.encode()))
        for (bad in listOf(null, "", "Kanal.4.de", "a\tb\tc\td", "\t1\t2\tx")) assertNull("$bad", StreamEvidence.decode(bad))
    }

    @Test
    fun oldAutomaticAssignmentsAreRecognised() {
        fun automatic(name: String, id: String) = de.ayutv.data.EpgOverrides.automatic(name, id)
        assertTrue(automatic("DE: FUSSBALL KANAL 1 HD (SAT)", "Fussball.Kanal.2.de"))
        assertTrue(automatic("DE: FUSSBALL KANAL 1 HD (SAT)", "Fussball Kanal 1.at"))
        // Von Hand: anderer Sender, oder kein Sport.
        assertFalse(automatic("DE: FUSSBALL KANAL 1 HD", "Filmkanal.de"))
        assertFalse(automatic("DE: FILMKANAL 2", "Filmkanal.1.de"))
    }
}
