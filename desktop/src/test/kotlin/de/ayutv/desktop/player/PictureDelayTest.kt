package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureDelayTest {
    private val delay = PictureDelay()
    private var now = 0L

    private fun picture(ms: Int, again: Boolean = false) {
        val picture = Any()
        delay.handed(picture, now)
        delay.drawn(picture, now + ms * 1_000_000L)
        if (again) delay.drawn(picture, now + 500 * 1_000_000L)
        now += 20_000_000
    }

    /** Zeichnen plus ein Bildwechsel des Bildschirms; vorher gibt es nichts auszugleichen. */
    @Test
    fun drawingAndOneRefreshOfTheScreen() {
        delay.rate = 50
        repeat(4) { picture(6) }
        assertEquals(0, delay.us)
        picture(6)
        assertEquals(26_000, delay.us)
        delay.rate = 100
        assertEquals(16_000, delay.us)
        // Rate unbekannt: 60 Hz.
        delay.rate = 0
        assertEquals(22_666, delay.us)
    }

    /** Einzelne Hänger der Oberfläche und Zeichnen ohne neues Bild (Maus bewegt) verschieben nichts, eine langsamere Oberfläche schon. */
    @Test
    fun onlyWhatLastsCounts() {
        delay.rate = 50
        repeat(20) { picture(if (it % 5 == 3) 90 else 6, again = true) }
        assertEquals(26_000, delay.us)
        repeat(25) { picture(15) }
        assertEquals(35_000, delay.us)
        repeat(25) { picture(400) }
        assertEquals(60_000, delay.us)
    }

    /** Am stehenden ersten Bild gemessen: Das gilt vom zweiten an, bis genug laufende gemessen sind. */
    @Test
    fun theFirstPictureTellsHowLongTheNextOnesTake() {
        delay.rate = 50
        assertTrue(!delay.measured)
        val still = delay.Still()
        // So lief es auf dem Prüfrechner: Die ersten warteten noch auf einen freien Platz.
        for (waiting in listOf(18_600L, 13_500L, 8_400L, 6_300L)) assertTrue(!still.add(waiting))
        assertTrue(!delay.measured)
        assertTrue(still.add(6_000))
        assertTrue(delay.measured)
        assertEquals("ein halber Bildwechsel mehr, direkt gezeigt ein ganzer, zusammengesetzt anderthalb", 36_000, delay.us)
        repeat(4) { delay.given(0, 9_000_000) }
        assertEquals(36_000, delay.us)
        delay.given(0, 9_000_000)
        assertEquals(39_000, delay.us)
        // Später zählt nur noch Gemessenes.
        delay.Still().let { later -> repeat(2) { later.add(1_000) } }
        assertEquals(39_000, delay.us)
    }

    /** Wird es nie gleichmäßig, hält das den Film nicht auf: Nach acht Bildern gilt das kürzeste. */
    @Test
    fun anUnsteadyStartEndsToo() {
        delay.rate = 50
        val still = delay.Still()
        val took = listOf(9_000L, 15_000L, 5_000L, 12_000L, 7_000L, 18_000L, 11_000L)
        for (us in took) assertTrue(!still.add(us))
        assertTrue(still.add(20_000))
        assertEquals(35_000, delay.us)
    }

    /** Der kurze Weg greift in die Oberfläche ein: Ändert eine neue Fassung das, fällt es hier auf. */
    @Test
    fun theWaitForTheScreenCanBeSwitchedOff() = assertTrue(ShortWay.possible())

    /** Ein Bild, das inzwischen ersetzt ist, zählt nicht. */
    @Test
    fun replacedPictureDoesNotCount() {
        repeat(10) {
            val old = Any()
            delay.handed(old, now)
            delay.handed(Any(), now + 1)
            delay.drawn(old, now + 5_000_000)
        }
        assertEquals(0, delay.us)
    }

    /**
     * Ein Bildschirm samt Windows: Was bis zum Bildwechsel übergeben ist, setzt Windows zusammen und zeigt es beim nächsten. Direkt gezeigt
     * ist es schon beim nächsten Wechsel zu sehen. Liefert, wie weit die Bilder neben ihrer Zeit lagen (ms, größter Abstand) und wie viele
     * nie zu sehen waren.
     */
    private fun shown(hz: Double, fps: Double, composed: Boolean = true, phaseMs: Double = 3.0, drawMs: () -> Double): Pair<Double, Int> {
        val delay = PictureDelay()
        val period = 1e9 / hz
        delay.rate = Math.round(hz).toInt()
        delay.beat = { ScreenClock.Beat((phaseMs * 1e6).toLong(), period.toLong()) }
        var frames = 1L
        var last = 0L
        var worst = 0.0
        val refreshes = ArrayList<Long>()
        for (i in 0 until 2_000) {
            val wanted = (1e9 + i * 1e9 / fps).toLong()
            // Die Engine fragt bis kurz vor der Abgabe immer wieder nach.
            var at = maxOf(last, wanted - 100_000_000)
            while (wanted - at > delay.leadUs((wanted - at) / 1000, at) * 1000) at += 200_000
            last = at
            val picture = Any()
            delay.handed(picture, at)
            val given = at + (drawMs() * 1e6).toLong()
            if (delay.wanted()) {
                if (composed) frames += 25
                delay.given(at, given, frames)
            }
            val refresh = kotlin.math.ceil((given - phaseMs * 1e6) / period).toLong() + if (composed) 1 else 0
            if (i < 100) continue
            refreshes += refresh
            val seen = (phaseMs * 1e6 + refresh * period).toLong()
            if (kotlin.math.abs(seen - wanted) > kotlin.math.abs(worst * 1e6)) worst = (seen - wanted) / 1e6
        }
        return worst to refreshes.size - refreshes.distinct().size
    }

    /** Auf dem Bildschirm liegt kein Bild weiter als einen halben Bildwechsel neben seinem Ton, auch wenn das Zeichnen verschieden lange dauert. */
    @Test
    fun everyPictureMeetsTheRefreshNextToItsSound() {
        val random = java.util.Random(4)
        val bad = ArrayList<String>()
        for (hz in listOf(59.94, 60.0, 75.0, 120.0, 144.0)) for (fps in listOf(23.976, 25.0, 29.97, 50.0, 59.94)) for (composed in listOf(true, false)) {
            val (worst, lost) = shown(hz, fps, composed) { 2 + random.nextDouble() * if (hz < 100) 8 else 4 }
            val line = "%.2f Bilder auf %.2f Hz, zusammengesetzt=$composed: höchstens %.1f ms, $lost Bilder nie zu sehen".format(fps, hz, worst)
            println(line)
            if (kotlin.math.abs(worst) >= 10 || lost > 2) bad += line
        }
        assertEquals(emptyList<String>(), bad)
    }

    /** Windows zählte auf dem Prüfrechner nicht Bilder, sondern Abfragen: Auf einem zweiten Bildschirm, wo nur selten gefragt wird, kam so jedes Bild einen Bildwechsel zu spät. */
    @Test
    fun aCounterOfQueriesSaysNothing() {
        var queries = 100L
        assertEquals(null, ScreenClock.counted { queries++ })
        assertEquals(null, ScreenClock.counted { null })
        assertEquals(7L, ScreenClock.counted { 7 })
        // Ein echter Zähler, und genau zwischen den beiden Fragen fiel ein Bild.
        val real = ArrayDeque(listOf(7L, 8L, 8L, 8L))
        assertEquals(8L, ScreenClock.counted { real.removeFirst() })

        delay.rate = 60
        repeat(200) { i ->
            val picture = Any()
            delay.handed(picture, now)
            if (i % 25 == 0) delay.given(now, now + 4_000_000, ScreenClock.counted { queries++ })
            now += 20_000_000
        }
        assertTrue(delay.composed)
        // Zeichnen und anderthalb Bildwechsel.
        assertEquals(29_000.0, delay.us.toDouble(), 100.0)
    }
}
