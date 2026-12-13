package de.ayutv.player

import de.ayutv.player.SwitchGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchGuardTest {
    private val hz50 = 3
    private val hz60 = 1

    @Test
    fun firstSwitchIsImmediate() {
        val guard = SwitchGuard()
        assertEquals(Decision.Now, guard.decide(hz50, 1_000))
    }

    @Test
    fun switchLongAfterTheLastOneIsImmediate() {
        val guard = SwitchGuard()
        guard.requested(0)
        assertEquals(Decision.Now, guard.decide(hz60, SwitchGuard.RECENT_MS))
    }

    @Test
    fun zappingWaitsForGapAndSettle() {
        val guard = SwitchGuard()
        guard.requested(0)
        // 5 s nach dem letzten Wechsel ein Sender mit anderer Rate: warten bis 20 s nach dem Wechsel (länger als 8 s Verweilen).
        val later = guard.decide(hz60, 5_000)
        assertEquals(Decision.Later(15_000, first = true), later)
        assertEquals(1, guard.deferred)
        // Derselbe Wunsch erneut (Stream meldet seine Rate): gleiche Zielzeit, nicht noch einmal gezählt.
        assertEquals(Decision.Later(5_000, first = false), guard.decide(hz60, 15_000))
        assertEquals(1, guard.deferred)
        assertEquals(Decision.Now, guard.decide(hz60, 20_000))
    }

    @Test
    fun settleCountsFromTheLatestWish() {
        val guard = SwitchGuard()
        guard.requested(0)
        guard.decide(hz60, 5_000)
        // Weitergezappt auf einen Sender mit der Rate, die schon läuft, dann wieder einer mit 60 Hz bei 18 s:
        guard.satisfied()
        // Abstand (20 s) wäre bei 20 s erreicht, aber der Sender muss 8 s laufen: frühestens bei 26 s.
        assertEquals(Decision.Later(8_000, first = true), guard.decide(hz60, 18_000))
        assertEquals(2, guard.deferred)
        assertEquals(Decision.Now, guard.decide(hz60, 26_000))
    }

    @Test
    fun brakeAfterTooManySwitches() {
        val guard = SwitchGuard()
        var t = 0L
        repeat(SwitchGuard.MAX_SWITCHES) {
            assertEquals(Decision.Now, guard.decide(if (it % 2 == 0) hz50 else hz60, t))
            guard.requested(t)
            t += SwitchGuard.RECENT_MS
        }
        val braked = guard.decide(hz50, t)
        assertTrue(braked is Decision.Braked)
        braked as Decision.Braked
        assertTrue(braked.first)
        assertEquals(SwitchGuard.MAX_SWITCHES, braked.count)
        // Frei, sobald der erste Wechsel (bei 0) aus dem Zeitraum fällt.
        assertEquals(SwitchGuard.WINDOW_MS - t, braked.inMs)
        assertFalse((guard.decide(hz50, t + 1_000) as Decision.Braked).first)
        assertEquals(1, guard.braked)
        assertEquals(Decision.Now, guard.decide(hz50, SwitchGuard.WINDOW_MS))
    }

    @Test
    fun ownRequestIsNotCountedTwice() {
        val guard = SwitchGuard()
        guard.requested(0, hz50)
        assertTrue(guard.underway(hz50, 1_000))
        assertFalse(guard.underway(hz60, 1_000))
        guard.observed(1_500)
        assertFalse(guard.underway(hz50, 2_000))
        assertEquals(1, guard.recent(2_000))
        assertEquals(0, guard.unrequested)
    }

    @Test
    fun unansweredRequestIsNoLongerUnderway() {
        val guard = SwitchGuard()
        guard.requested(0, hz50)
        assertFalse(guard.underway(hz50, SwitchGuard.REQUEST_SEEN_MS + 1))
    }

    @Test
    fun refusedSwitchCanBeTriedAgainLater() {
        val guard = SwitchGuard()
        guard.requested(0, hz50)
        // Nach 5 s ohne Meldung gibt der Matcher auf: kein laufender Wechsel mehr, ein zweiter Versuch kommt nach dem Mindestabstand.
        guard.unanswered()
        assertFalse(guard.underway(hz50, 5_000))
        assertEquals(Decision.Later(15_000, first = true), guard.decide(hz50, 5_000))
        assertEquals(Decision.Now, guard.decide(hz50, 20_000))
    }

    @Test
    fun lateSwitchAfterGivingUpCountsExtra() {
        val guard = SwitchGuard()
        guard.requested(0, hz50)
        guard.unanswered()
        // Der Fernseher war nur langsam: Der Wechsel kommt doch noch und zählt zusätzlich (lieber einer zu viel).
        guard.observed(6_000)
        assertEquals(1, guard.unrequested)
        assertEquals(2, guard.recent(6_000))
    }

    @Test
    fun systemSwitchCountsAndDefersTheNextOne() {
        val guard = SwitchGuard()
        guard.requested(0)
        guard.observed(1_500)
        // Kurz darauf schaltet das System selbst um (z. B. Fensteranimation, Startseite des Fire TV).
        guard.observed(30_000)
        assertEquals(2, guard.recent(30_000))
        assertEquals(1, guard.unrequested)
        assertTrue(guard.decide(hz50, 31_000) is Decision.Later)
    }

    @Test
    fun summaryOnlyAfterSomething() {
        val guard = SwitchGuard()
        assertNull(guard.summary(0))
        guard.requested(0)
        guard.decide(hz60, 5_000)
        assertEquals("von der App 1×, beim Zappen aufgeschoben 1×, in den letzten 10 min 1", guard.summary(6_000))
    }
}
