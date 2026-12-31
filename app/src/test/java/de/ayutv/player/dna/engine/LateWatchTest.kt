package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rundgang 29./30.11. (rot): 1080p50, Decoder 98–102 % Echtzeit, Bild im Mittel 123–140 ms hinter der Uhr (höchstens
 * 196–217 ms) – nur 83–118 von 250 Bildern gezeigt, der Rest als „zu spät“ verworfen, kein Ton-Halt zum Aufholen.
 * Der Rückstand schwankte um die Grenze von 120 ms, und jedes Bild knapp darunter setzte die Frist zurück.
 */
class LateWatchTest {
    private val lateUs = 120_000L
    private val onTimeUs = 60_000L
    private val sustainedNs = 1_000_000_000L
    private val frameNs = 20_000_000L // 50 Bilder/s

    private fun watch() = LateWatch(lateUs, onTimeUs, sustainedNs)

    /** Rückstand wie im Rundgang: 80–217 ms, im Mittel ~150 ms, gut jedes vierte Bild knapp unter 120 ms. */
    private val ciBehind: List<Long> = java.util.Random(30).let { r -> List(250) { 80_000L + r.nextInt(138_000) } }

    private fun ciBehindUs(frame: Int): Long = ciBehind[frame]

    /** Die frühere Regel: Jedes Bild bis [lateUs] beginnt die Frist von vorn. */
    private class OldRule(val lateUs: Long, val sustainedNs: Long) {
        var sinceNs = 0L
        fun update(earlyUs: Long, nowNs: Long): Boolean {
            if (earlyUs < -lateUs) {
                if (sinceNs == 0L) sinceNs = nowNs
                return nowNs - sinceNs > sustainedNs
            }
            sinceNs = 0L
            return false
        }
    }

    /** Erstes Bild (Index), bei dem die Frist abgelaufen ist; null = nie in [frames] Bildern. */
    private fun firstSustained(frames: Int, behindUs: (Int) -> Long, update: (Long, Long) -> Boolean): Int? {
        val start = 5_000_000_000L
        for (i in 0 until frames) if (update(-behindUs(i), start + i * frameNs)) return i
        return null
    }

    @Test
    fun ciSequenceReproducesTheOldBug() {
        val behind = (0 until 250).map { ciBehindUs(it) }
        val mean = behind.average() / 1000
        assertTrue("Mittel wie im Rundgang (123–140 ms): $mean", mean in 120.0..160.0)
        assertTrue("Einige Bilder knapp unter der Grenze", behind.count { it <= lateUs } > 40)
        val old = OldRule(lateUs, sustainedNs)
        assertNull("Alte Regel: Halt nie ausgelöst", firstSustained(250, ::ciBehindUs, old::update))
    }

    @Test
    fun jitterAroundTheLimitStillCountsAsSustained() {
        val w = watch()
        val first = firstSustained(250, ::ciBehindUs, w::update)
        assertNotNull("Halt muss innerhalb von 5 s ausgelöst werden", first)
        // Erstes Bild über 120 ms startet die Frist; nach etwas über 1 s (50 Bilder) ist sie abgelaufen.
        val firstLate = (0 until 250).first { ciBehindUs(it) > lateUs }
        assertEquals(firstLate + 51, first)
    }

    @Test
    fun aFrameBackOnTimeRestartsTheWait() {
        val w = watch()
        val t0 = 1_000_000_000L
        // 0,8 s um 150 ms zurück, dann ein pünktliches Bild (50 ms), dann wieder zurück.
        for (i in 0 until 40) assertFalse(w.update(-150_000, t0 + i * frameNs))
        assertFalse(w.update(-50_000, t0 + 40 * frameNs))
        for (i in 41 until 91) assertFalse("Bild $i", w.update(-150_000, t0 + i * frameNs))
        assertFalse(w.update(-150_000, t0 + 91 * frameNs))
        assertTrue(w.update(-150_000, t0 + 92 * frameNs))
    }

    @Test
    fun slightlyLateFramesKeepTheWaitRunning() {
        val w = watch()
        val t0 = 0L
        assertFalse(w.update(-130_000, t0))
        // 70–110 ms zurück: nicht pünktlich – die Frist läuft weiter.
        for (i in 1..50) assertFalse(w.update(-(70_000L + i % 5 * 10_000), t0 + i * frameNs))
        assertTrue(w.update(-125_000, t0 + 51 * frameNs))
    }

    @Test
    fun shortSpikeDoesNotTriggerAHold() {
        val w = watch()
        val t0 = 0L
        for (i in 0 until 5) w.update(-180_000, t0 + i * frameNs)
        for (i in 5 until 300) assertFalse(w.update(-20_000, t0 + i * frameNs))
    }

    @Test
    fun onTimePictureNeverCountsAsLate() {
        val w = watch()
        for (i in 0 until 500) assertFalse(w.update(if (i % 2 == 0) 30_000 else -110_000, i * frameNs))
    }

    @Test
    fun restartAfterAHoldThatDidNotCatchUpWaitsTheFullTime() {
        val w = watch()
        for (i in 0..51) w.update(-200_000, i * frameNs)
        assertTrue(w.update(-200_000, 52 * frameNs))
        w.restart(52 * frameNs)
        for (i in 53..102) assertFalse("Bild $i", w.update(-200_000, i * frameNs))
        assertTrue(w.update(-200_000, 103 * frameNs))
    }

    /** Rundgang 31.12.: 212 Bilder fertig, 95 gezeigt. Bis zum Halt gehört jedes Bild auf den Schirm, danach nicht mehr. */
    @Test
    fun lateFramesAreShownUntilTheHoldIsDue() {
        val w = watch()
        assertFalse("pünktlich", w.brief(0))
        for (i in 0..50) {
            w.update(-150_000, i * frameNs)
            assertTrue("Bild $i", w.brief(i * frameNs))
        }
        assertTrue(w.update(-150_000, 51 * frameNs))
        assertFalse("Frist vorbei: nicht dauerhaft hinter dem Ton", w.brief(51 * frameNs))
        w.update(-20_000, 52 * frameNs)
        assertFalse(w.brief(52 * frameNs))
    }

    /** Das Bild liegt ständig 12–115 ms zurück: nie „zu spät“, bis 0.80.5 geschah deshalb nie etwas. */
    @Test
    fun aPictureThatAlwaysHangsBackIsNoticed() {
        val w = watch()
        val random = java.util.Random(3)
        var lateAt = -1
        var lingersAt = -1
        for (i in 0 until 1_500) {
            val behind = 12_000L + random.nextInt(103_000)
            if (w.update(-behind, i * frameNs) && lateAt < 0) lateAt = i
            if (w.lingers(-behind, i * frameNs) && lingersAt < 0) lingersAt = i
        }
        assertEquals("die Regel für „zu spät“ merkt es nie", -1, lateAt)
        assertTrue("nach gut 3 s: Bild $lingersAt", lingersAt in 150..225)
    }

    @Test
    fun aPictureOnTimeNeverHangsBack() {
        val w = watch()
        val random = java.util.Random(4)
        // Früh aus dem Decoder, ab und zu ein Bild deutlich zu spät.
        for (i in 0 until 3_000) assertFalse(w.lingers(if (i % 50 == 0) -110_000L else 80_000L - random.nextInt(100_000), i * frameNs))
    }

    @Test
    fun afterCatchingUpTheObservationStartsAnew() {
        val w = watch()
        var i = 0
        while (!w.lingers(-90_000, i++ * frameNs)) check(i < 1_000)
        w.lingerHandled()
        for (k in 0 until 150) assertFalse(w.lingers(-90_000, (i + k) * frameNs))
    }

    @Test(expected = IllegalArgumentException::class)
    fun onTimeLimitMustNotExceedLateLimit() {
        LateWatch(lateUs = 60_000, onTimeUs = 120_000, sustainedNs = sustainedNs)
    }
}
