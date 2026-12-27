package de.ayutv.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Rectangle

/** Wo das Fenster beim nächsten Start steht. Das Vollbild selbst prüft [SelfTest] auf einem echten Windows. */
class WindowControlTest {
    private val left = Rectangle(0, 0, 1920, 1040)
    private val right = Rectangle(1920, 0, 2560, 1400)

    private fun fit(x: Int, y: Int, width: Int, height: Int, vararg screens: Rectangle) = WindowControl.fit(listOf(x, y, width, height), screens.toList())

    @Test
    fun staysWhereItWas() {
        assertEquals(Rectangle(100, 80, 1280, 780), fit(100, 80, 1280, 780, left, right))
        assertEquals(Rectangle(2100, 80, 1280, 780), fit(2100, 80, 1280, 780, left, right))
    }

    @Test
    fun comesBackWhenTheMonitorIsGone() {
        // Stand auf dem zweiten Monitor, der ist abgezogen: in der Mitte neu.
        assertNull(fit(2100, 80, 1280, 780, left))
        // Lag zur Hälfte auf dem ersten: ganz dorthin.
        assertEquals(Rectangle(640, 80, 1280, 780), fit(1300, 80, 1280, 780, left))
        // Nur ein Zipfel der Titelleiste zu sehen: nicht zu greifen.
        assertNull(fit(1900, 80, 1280, 780, left))
    }

    @Test
    fun fitsOnASmallerScreen() {
        val laptop = Rectangle(0, 0, 1366, 728)
        assertEquals(Rectangle(0, 0, 1366, 728), fit(60, 40, 1900, 1000, laptop))
        // Titelleiste über dem oberen Rand: wieder ganz sichtbar.
        assertEquals(Rectangle(10, 0, 1200, 700), fit(10, -30, 1200, 700, laptop))
    }

    @Test
    fun nothingOrNonsenseSaved() {
        assertNull(WindowControl.fit(emptyList(), listOf(left)))
        assertNull(fit(0, 0, 160, 28, left))
        assertNull(fit(0, 0, 1280, 780))
    }
}
