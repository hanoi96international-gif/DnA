package de.ayutv.player

import de.ayutv.player.AppRestart.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRestartTest {
    private val now = 1_766_500_000_000L

    private fun decide(last: Long = 0, recording: Boolean = false, visible: Boolean = true) = AppRestart.decide(now, last, recording, visible)

    @Test
    fun restartsOnceThenAsksForTheDevice() {
        assertEquals(Decision.RESTART, decide())
        // Hängt er gleich wieder, hilft es nicht: nicht im Kreis neu starten.
        assertEquals(Decision.TRIED, decide(last = now))
        assertEquals(Decision.TRIED, decide(last = now - AppRestart.AGAIN_AFTER_MS + 1))
        assertEquals(Decision.RESTART, decide(last = now - AppRestart.AGAIN_AFTER_MS))
    }

    @Test
    fun clockSetBackDoesNotBlock() = assertEquals(Decision.RESTART, decide(last = now + 60_000))

    @Test
    fun neverInterruptsARecordingOrStartsUnseen() {
        assertEquals(Decision.BUSY, decide(recording = true))
        assertEquals(Decision.NOT_VISIBLE, decide(visible = false))
        assertEquals(Decision.NOT_VISIBLE, decide(recording = true, visible = false))
    }
}
