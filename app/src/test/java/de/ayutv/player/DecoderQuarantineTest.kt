package de.ayutv.player

import de.ayutv.player.DecoderQuarantine.Boot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Die Sperre des Bild-Decoders gilt genau bis zum nächsten Start des Geräts. */
class DecoderQuarantineTest {
    @Test
    fun countOfTheDeviceDecides() {
        assertTrue(Boot(41, 1_000_000).same(Boot(41, 9_000_000_000)))
        assertFalse("neu gestartet", Boot(42, 1_000_000).same(Boot(41, 1_000_000)))
    }

    /** Geräte ohne Zähler: Zeitpunkt des Starts, mit etwas Spielraum für eine nachgestellte Uhr. */
    @Test
    fun withoutACountTheTimeDecides() {
        assertTrue(Boot(0, 1_000_000_000).same(Boot(0, 1_000_120_000)))
        assertFalse(Boot(0, 1_000_000_000).same(Boot(0, 1_003_600_000)))
        assertTrue(Boot(0, 1_000_000_000).same(Boot(7, 1_000_060_000)))
    }
}
