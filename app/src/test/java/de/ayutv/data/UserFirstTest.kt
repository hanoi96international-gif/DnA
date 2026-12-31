package de.ayutv.data

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Laden im Hintergrund macht Pause, solange jemand die App bedient – wird aber trotzdem fertig. */
class UserFirstTest {
    private var now = 1_000_000L

    @Before fun ownClock() {
        UserFirst.reset()
        UserFirst.clock = { now }
        UserFirst.sleep = { now += it }
    }

    @After fun tidy() = UserFirst.reset()

    @Test fun nobodyThereMeansNoPause() {
        assertEquals(0, UserFirst.giveWay())
        assertEquals("seit dem Start hat niemand etwas getan", Long.MAX_VALUE, UserFirst.quietMs())
        UserFirst.touched()
        now += UserFirst.QUIET_MS
        assertEquals(0, UserFirst.giveWay())
    }

    @Test fun waitsUntilTheKeysAreQuiet() {
        UserFirst.touched()
        now += 1_000
        assertEquals("den Rest der Ruhezeit", UserFirst.QUIET_MS - 1_000, UserFirst.giveWay())
        // Während der Pause wird noch zweimal gedrückt.
        UserFirst.touched()
        val from = now
        var presses = 2
        UserFirst.giveWay { if (presses > 0 && now - from >= (3 - presses) * 2_000L) { presses--; UserFirst.touched() } }
        assertEquals(4_000 + UserFirst.QUIET_MS, now - from)
    }

    /** Wer minutenlang blättert, darf das Laden nicht für immer anhalten. */
    @Test fun workGetsItsTurnEvenWhileSomeoneKeepsPressing() {
        UserFirst.sleep = { now += it; UserFirst.touched() }
        UserFirst.touched()
        assertEquals(UserFirst.PATIENCE_MS, UserFirst.giveWay())
        // Danach arbeitet es ein Stück durch, dann ist wieder die Bedienung dran.
        now += UserFirst.WORK_MS - 1
        UserFirst.touched()
        assertEquals(0, UserFirst.giveWay())
        now += 1
        UserFirst.touched()
        assertEquals("beim Herunterladen kürzer", 5_000, UserFirst.giveWay(5_000))
    }

    /** Selbst „Aktualisieren“ gedrückt und weiter durch die Menüs: Drei Viertel der Zeit wird geladen, nicht ein Zwölftel (Rückmeldung 31.12.). */
    @Test fun whatSomeoneWaitsForHardlyPauses() {
        val from = now
        var worked = 0L
        while (now - from < 60_000) {
            UserFirst.touched()
            UserFirst.share()
            now += 50
            worked += 50
        }
        assertTrue("nur $worked von ${now - from} ms gearbeitet", worked >= (now - from) * 7 / 10)
        assertTrue("macht gar keine Pause", worked < now - from)
        now += UserFirst.QUIET_MS
        val quiet = now
        UserFirst.share()
        assertEquals("Pause, obwohl niemand etwas tut", quiet, now)
    }

    @Test fun openingTheAppCountsAsUse() {
        UserFirst.reserve(8_000)
        assertEquals(0, UserFirst.quietMs())
        // Eine Taste mittendrin verkürzt die Schonzeit nicht.
        now += 2_000
        UserFirst.touched()
        now += 5_000
        assertEquals(0, UserFirst.quietMs())
        now += 2_000
        assertEquals(1_000, UserFirst.quietMs())
        assertEquals(UserFirst.QUIET_MS - 1_000, UserFirst.giveWay())
    }

    /** Playlist gelöscht: Der wartende Import hört sofort auf, nicht erst nach der Pause. */
    @Test fun aCancelledImportStopsWaiting() {
        UserFirst.touched()
        val from = now
        val stopped = runCatching { UserFirst.giveWay { if (now - from >= 500) error("abgebrochen") } }
        assertEquals("abgebrochen", stopped.exceptionOrNull()?.message)
        assertTrue(now - from < 1_000)
    }

    @Test fun startingLaterNeverMeansNever() = runBlocking {
        UserFirst.reset()
        val began = System.nanoTime()
        var t = 0L
        UserFirst.clock = { t += 100; t }
        // Jemand drückt ununterbrochen: nach der Höchstzeit geht es trotzdem los.
        UserFirst.reserve(1_000_000)
        UserFirst.awaitQuiet(10_000, atMostMs = 300)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 5_000)
    }
}
