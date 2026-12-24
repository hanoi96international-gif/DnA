package de.ayutv.ui

import android.view.KeyEvent
import de.ayutv.ui.components.CardKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OK auf einer Kachel: kurz, gehalten, und Tasten, die woanders gedrückt wurden. */
class CardKeysTest {
    private val events = ArrayList<String>()
    private var hasLong = true
    private val keys = CardKeys({ events += "OK" }, { if (hasLong) ({ events += "lang" }) else null })
    private fun down(repeat: Int = 0, code: Int = KeyEvent.KEYCODE_DPAD_CENTER) = keys.handle(KeyEvent.ACTION_DOWN, code, repeat)
    private fun up(code: Int = KeyEvent.KEYCODE_DPAD_CENTER) = keys.handle(KeyEvent.ACTION_UP, code, 0)

    @Test fun shortPress() {
        assertTrue(down())
        assertEquals("erst beim Loslassen", emptyList<String>(), events)
        assertTrue(up())
        assertEquals(listOf("OK"), events)
    }

    @Test fun heldPressActsOnce() {
        down(); down(1); down(2); down(3); up()
        assertEquals(listOf("lang"), events)
        down(); up()
        assertEquals("danach wieder normal", listOf("lang", "OK"), events)
    }

    @Test fun heldWithoutLongAction() {
        hasLong = false
        down(); down(1); down(2); up()
        assertEquals(listOf("OK"), events)
    }

    @Test fun releaseOfAPressFromElsewhere() {
        up()
        down(5); up()
        assertEquals("OK wurde nicht auf dieser Kachel gedrückt", emptyList<String>(), events)
        down(); keys.reset(); up()
        assertEquals("Auswahl ging dazwischen weg", emptyList<String>(), events)
    }

    @Test fun otherKeysPassThrough() {
        assertFalse(down(code = KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(up(code = KeyEvent.KEYCODE_BACK))
        assertTrue(down(code = KeyEvent.KEYCODE_ENTER)); assertTrue(up(code = KeyEvent.KEYCODE_ENTER))
        assertTrue(down(code = KeyEvent.KEYCODE_NUMPAD_ENTER)); assertTrue(up(code = KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(listOf("OK", "OK"), events)
    }
}
