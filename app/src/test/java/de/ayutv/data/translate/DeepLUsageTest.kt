package de.ayutv.data.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

class DeepLUsageTest {
    private fun day(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance().apply { clear(); set(year, month - 1, day, 12, 0) }.timeInMillis

    @Before
    fun reset() {
        DeepLUsage.reset()
        DeepLUsage.select("key:fx")
    }

    @Test
    fun countsPerPurposeAndStartsAgainEachMonth() {
        val december = day(2026, 12, 4)
        DeepLUsage.record(DeepLUsage.Purpose.FILM, 60_000, december)
        DeepLUsage.record(DeepLUsage.Purpose.LIVE, 12_400, december)
        DeepLUsage.record(DeepLUsage.Purpose.FILM, 38_000, december)
        assertEquals(mapOf(DeepLUsage.Purpose.FILM to 98_000L, DeepLUsage.Purpose.LIVE to 12_400L), DeepLUsage.counts(december))
        val summary = DeepLUsage.summary(december)
        assertTrue(summary, summary.contains("seit 01.12. gesendet: Filme/Serien 98.000, Sender 12.400"))
        assertEquals(emptyMap<DeepLUsage.Purpose, Long>(), DeepLUsage.counts(day(2027, 1, 2)))
    }

    @Test
    fun holdEndsAfterSixHoursOrWithFreshQuota() {
        val now = day(2026, 12, 4)
        DeepLUsage.exhausted(now)
        assertTrue(DeepLUsage.onHold(now + 1_000))
        assertFalse(DeepLUsage.allows(DeepLUsage.Purpose.FILM, now + 1_000))
        assertTrue(DeepLUsage.summary(now + 1_000).contains("Kontingent leer"))
        assertFalse(DeepLUsage.onHold(now + DeepLUsage.HOLD_MS + 1))
        // Abfrage meldet: weiterhin leer → Sperre bleibt; wieder frei → Sperre endet sofort.
        DeepLUsage.exhausted(now)
        DeepLUsage.noteUsage(500_000, 500_000, now + 1_000)
        assertTrue(DeepLUsage.onHold(now + 2_000))
        DeepLUsage.noteUsage(1_000, 500_000, now + 3_000)
        assertFalse(DeepLUsage.onHold(now + 4_000))
    }

    @Test
    fun channelsStopAboveTheReserveForFilms() {
        val now = day(2026, 12, 4)
        DeepLUsage.noteUsage(300_000, 500_000, now)
        assertEquals(200_000L, DeepLUsage.remaining())
        assertTrue(DeepLUsage.allows(DeepLUsage.Purpose.LIVE, now))
        // Was seit der Abfrage gesendet wurde, zählt mit: 51.000 mehr → 149.000 übrig, unter 30 % von 500.000.
        DeepLUsage.record(DeepLUsage.Purpose.LIVE, 51_000, now)
        assertFalse(DeepLUsage.allows(DeepLUsage.Purpose.LIVE, now))
        assertTrue(DeepLUsage.liveReserved(now))
        assertTrue(DeepLUsage.allows(DeepLUsage.Purpose.FILM, now))
        assertTrue(DeepLUsage.summary(now).contains("Sender ohne DeepL"))
    }

    @Test
    fun unknownQuotaAllowsEverything() {
        assertNull(DeepLUsage.remaining())
        assertTrue(DeepLUsage.allows(DeepLUsage.Purpose.LIVE))
        assertTrue(DeepLUsage.stale())
    }

    /** Die Uhr ging vor, als das Kontingent leer war: Danach darf DeepL nicht bis zu diesem Tag gesperrt bleiben. */
    @Test
    fun aClockThatWasAheadDoesNotBlockDeepL() {
        DeepLUsage.exhausted(day(2027, 6, 1))
        val now = day(2026, 12, 24)
        assertFalse(DeepLUsage.onHold(now))
        assertTrue(DeepLUsage.stale(now))
    }
}
