package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** Gezeichnet wird höchstens so groß, wie der Film ist ([PaintSize]). */
class PaintSizeTest {
    private val asked = ArrayList<Pair<Int, Int>>()
    private val size = PaintSize { width, height -> asked += width to height }
    private val window = 0 to 0

    /** Ein Bildschirm mit 1920×1080, dahinter die Fläche: Was verlangt ist, gilt ab dem übernächsten Bild. */
    private fun play(filmWidth: Int, filmHeight: Int, pictures: Int = 10, screen: Pair<Int, Int> = 1920 to 1080): Pair<Int, Int> {
        var now = screen
        repeat(pictures) {
            now = (asked.getOrNull(asked.size - 1) ?: window).let { if (it == window) screen else it }
            size.fit(filmWidth, filmHeight, now.first, now.second)
        }
        return now
    }

    @Test
    fun aSmallFilmIsPaintedSmall() {
        size.begin(1280, 720, 1920, 1080)
        assertEquals("gleich von Anfang an", listOf(1280 to 720), asked)
        assertEquals(1280 to 720, play(1280, 720))
        assertEquals("und nur einmal verlangt", 1, asked.size)
    }

    @Test
    fun aLargeFilmIsPaintedAsLargeAsTheScreen() {
        for ((width, height) in listOf(1920 to 1080, 3840 to 2160, 1920 to 1088)) {
            asked.clear()
            size.begin(width, height, 1920, 1080)
            assertEquals("Vom Film davor darf nichts übrig bleiben", listOf(window), asked)
            assertEquals(1920 to 1080, play(width, height))
            assertEquals(1, asked.size)
        }
    }

    /** Werbung in anderer Größe, oder der Film beginnt, bevor seine Größe feststeht. */
    @Test
    fun theFilmChangesItsSize() {
        size.begin(0, 0, 1920, 1080)
        assertEquals(1920 to 1080, play(0, 0))
        for ((film, expected) in listOf((720 to 576) to (720 to 576), (1280 to 720) to (1280 to 720), (1920 to 1080) to (1920 to 1080), (544 to 576) to (544 to 576), (3840 to 2160) to (1920 to 1080)))
            assertEquals("Film $film", expected, play(film.first, film.second))
    }

    /** Ein Handy, hochkant begonnen und dann gedreht: Die Fläche ist erst kleiner als der Film, dann größer. */
    @Test
    fun theScreenIsTurned() {
        size.begin(1280, 720, 1080, 608)
        assertEquals(1080 to 608, play(1280, 720, screen = 1080 to 608))
        assertEquals(1280 to 720, play(1280, 720, screen = 1920 to 1080))
    }

    /** Hält sich die Grafik nicht daran, wird es nicht bei jedem Bild wieder verlangt. */
    @Test
    fun aStubbornScreenIsAskedOnce() {
        size.begin(1280, 720, 1920, 1080)
        repeat(50) { size.fit(1280, 720, 1920, 1080) }
        assertEquals(listOf(1280 to 720), asked)
    }
}
