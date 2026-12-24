package de.ayutv.player

import de.ayutv.player.AppRestart.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRestartTest {
    private val now = 1_766_500_000_000L

    private fun decide(last: Long = 0, recording: Boolean = false, visible: Boolean = true, blocked: Boolean = false) =
        AppRestart.decide(now, last, recording, visible, blocked)

    @Test
    fun restartsOnceThenLeavesTheDecoderAlone() {
        assertEquals(Decision.RESTART, decide())
        // Hängt er gleich wieder, hilft es nicht: nicht im Kreis neu starten.
        assertEquals(Decision.QUARANTINE, decide(last = now))
        assertEquals(Decision.QUARANTINE, decide(last = now - AppRestart.AGAIN_AFTER_MS + 1))
        assertEquals(Decision.RESTART, decide(last = now - AppRestart.AGAIN_AFTER_MS))
    }

    @Test
    fun neverRestartsAgainOnceBlocked() {
        assertEquals(Decision.GIVE_UP, decide(blocked = true))
        assertEquals(Decision.GIVE_UP, decide(last = now, recording = true, blocked = true))
    }

    @Test
    fun clockSetBackDoesNotBlock() = assertEquals(Decision.RESTART, decide(last = now + 60_000))

    @Test
    fun neverInterruptsARecordingOrStartsUnseen() {
        assertEquals(Decision.SOFTWARE, decide(recording = true))
        assertEquals(Decision.NOT_VISIBLE, decide(visible = false))
        assertEquals(Decision.NOT_VISIBLE, decide(recording = true, visible = false))
    }
}
