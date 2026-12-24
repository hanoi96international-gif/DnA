package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** Filme mit 24 Bildern/s an 50 Hz: welches Tempo, und ob die Bildrate stimmt, auf der es beruht. */
class FilmPaceTest {
    @Test
    fun filmsBecome25OnFiftyHertz() {
        assertEquals(25.0, 24_000.0 / 1001 * FilmPace.factor(23.976f, 50f), 0.0001)
        assertEquals(25.0, 24.0 * FilmPace.factor(24f, 50f), 0.0001)
        assertEquals(25.0, 24.0 * FilmPace.factor(24f, 49.99f), 0.0001)
        assertEquals(25.0, 24.0 * FilmPace.factor(24f, 100f), 0.0001)
    }

    @Test
    fun everythingElseKeepsItsPace() {
        for (fps in listOf(0f, 15f, 25f, 29.97f, 30f, 48f, 50f, 60f)) assertEquals("$fps", 1f, FilmPace.factor(fps, 50f))
        for (hz in listOf(0f, 23.976f, 24f, 25f, 48f, 59.94f, 60f, 72f, 75f, 120f)) assertEquals("$hz", 1f, FilmPace.factor(24f, hz))
    }

    /** Zeitstempel in der Reihenfolge des Decoders: jedes vierte Bild (P) kommt vor den drei B-Bildern davor. */
    private fun decodeOrder(fps: Double, frames: Int, b: Int, roundMs: Boolean): List<Long> {
        val order = ArrayList<Int>().apply { add(0) }
        var p = b + 1
        while (order.size < frames) {
            order += p
            for (i in p - b until p) order += i
            p += b + 1
        }
        return order.take(frames).map { (it * 1_000_000 / fps).let { us -> if (roundMs) Math.round(us / 1_000) * 1_000 else us.toLong() } }
    }

    /** Wie die Engine misst: mit jedem Bild neu, bis es reicht. */
    private fun measured(times: List<Long>, live: Boolean = false): Pair<Float, Float> {
        val seen = HashSet<Long>()
        var early = 0f
        for (t in times) {
            seen += t
            if (early == 0f && seen.size >= FilmPace.EARLY_FRAMES + 8) early = FilmPace.nearest(FilmPace.rateOf(seen, FilmPace.EARLY_FRAMES), live)
            if (seen.size >= 68 && seen.max() - seen.min() >= 3_300_000) return early to FilmPace.nearest(FilmPace.rateOf(seen, 60), live)
        }
        return early to 0f
    }

    @Test
    fun reorderedPicturesDoNotLookLikeAnotherRate() {
        for (roundMs in listOf(false, true)) for (b in 0..7) {
            for ((fps, name) in listOf(24_000.0 / 1001 to 23.976f, 24.0 to 24f, 25.0 to 25f, 30_000.0 / 1001 to 29.97f, 50.0 to 50f)) {
                val (early, final) = measured(decodeOrder(fps, 400, b, roundMs))
                assertEquals("$name mit $b B-Bildern, endgültig", if (fps < 24.5) 24f else name, final, 0.03f)
                assertEquals("$name mit $b B-Bildern, vorläufig", if (fps < 24.5) 24f else name, early, 0.04f)
                // Das Tempo wird nur bei Kinofilmen angepasst.
                assertEquals("$name mit $b B-Bildern", fps < 24.5, FilmPace.factor(early, 50f) != 1f)
            }
        }
    }

    @Test
    fun tooFewOrUnevenPicturesSayNothing() {
        assertEquals(0f, FilmPace.rateOf(listOf(0L, 40_000L), 20))
        assertEquals(0f, FilmPace.nearest(17.3f, live = false))
        assertEquals(50f, FilmPace.nearest(47.7f, live = true))
        assertEquals(48f, FilmPace.nearest(47.95f, live = false))
    }
}
