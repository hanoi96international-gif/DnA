package de.ayutv.ui

import android.view.KeyEvent
import de.ayutv.ui.components.OwnPress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OK auf den Knöpfen der Bibliothek: Woanders gedrückt und hier losgelassen löst nichts aus. */
class OwnPressTest {
    private val press = OwnPress()
    private fun down(repeat: Int = 0, code: Int = KeyEvent.KEYCODE_DPAD_CENTER) = press.isForeign(KeyEvent.ACTION_DOWN, code, repeat)
    private fun up(code: Int = KeyEvent.KEYCODE_DPAD_CENTER) = press.isForeign(KeyEvent.ACTION_UP, code, 0)

    @Test fun pressedAndReleasedHere() {
        assertFalse(down()); assertFalse(up())
        assertFalse(down()); assertFalse(down(1)); assertFalse(down(2)); assertFalse("gehalten", up())
    }

    @Test fun pressedElsewhere() {
        assertTrue("losgelassen", up())
        assertTrue("gehalten", down(1)); assertTrue(down(2)); assertTrue(up())
        assertFalse("danach wieder normal", down()); assertFalse(up())
    }

    @Test fun focusLeftInBetween() {
        assertFalse(down()); press.reset(); assertTrue(up())
    }

    @Test fun otherKeysPassThrough() {
        assertFalse(down(code = KeyEvent.KEYCODE_DPAD_RIGHT)); assertFalse(up(code = KeyEvent.KEYCODE_BACK))
        assertTrue(up(code = KeyEvent.KEYCODE_ENTER)); assertTrue(up(code = KeyEvent.KEYCODE_NUMPAD_ENTER))
    }
}
