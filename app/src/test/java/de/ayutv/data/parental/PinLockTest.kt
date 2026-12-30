package de.ayutv.data.parental

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinLockTest {
    @Test
    fun onlyTheRightPinFitsAndTwoStoredValuesNeverLookAlike() {
        val a = PinLock.hash("1234")
        assertTrue(PinLock.matches("1234", a))
        assertFalse(PinLock.matches("1235", a))
        assertFalse(PinLock.matches("", a))
        assertFalse(PinLock.matches("1234", ""))
        assertNotEquals(a, PinLock.hash("1234"))
        assertFalse("1234" in a)
        assertFalse(PinLock.outdated(a))
    }

    @Test
    fun pinsOfEarlierVersionsStillWork() {
        val tv = MessageDigest.getInstance("SHA-256").digest("dna-tv:4711".toByteArray()).joinToString("") { "%02x".format(it) }
        for (stored in listOf(tv, "4711")) {
            assertTrue(PinLock.matches("4711", stored))
            assertFalse(PinLock.matches("0000", stored))
            assertTrue(PinLock.outdated(stored))
        }
    }

    @Test
    fun damagedValuesNeverUnlock() {
        for (stored in listOf("p2:x:y:z", "p2:60000:!!:??", "p2:1000:AAAA")) assertFalse(stored, PinLock.matches("1234", stored))
    }

    @Test
    fun guessingTakesLongerAndLonger() {
        var tries = PinLock.Tries()
        var now = 1_000_000L
        repeat(4) { tries = tries.failed(now); assertEquals(0, tries.waitSeconds(now)) }
        val waits = List(8) { tries = tries.failed(now); tries.waitSeconds(now).also { now += it * 1000 } }
        assertEquals(listOf(30L, 60L, 120L, 240L, 480L, 900L, 900L, 900L), waits)
        assertEquals(0, tries.waitSeconds(now))
        // Alle vierstelligen PINs durchzuprobieren dauert jetzt über 100 Tage.
        assertTrue(10_000L * 900 > 100L * 24 * 3600)
    }

    @Test
    fun theCountSurvivesARestartAndAWrongClock() {
        var tries = PinLock.Tries()
        repeat(5) { tries = tries.failed(50_000L) }
        assertEquals(tries, PinLock.Tries.of(tries.toString()))
        assertEquals(PinLock.Tries(), PinLock.Tries.of(null))
        assertEquals(PinLock.Tries(), PinLock.Tries.of("Unsinn"))
        // Uhr weit zurückgestellt: nie länger als die vorgesehene Pause.
        assertEquals(30L, tries.waitSeconds(-1_000_000_000_000L))
    }
}
