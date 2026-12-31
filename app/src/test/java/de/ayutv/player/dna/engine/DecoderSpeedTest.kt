package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderSpeedTest {
    private val meter = DecoderSpeed(firstWindowMs = 1_000, windowMs = 2_000)
    private var nowMs = 10_000L
    private var ptsUs = 0L

    /** [count] Bilder, alle [everyMs] eins, mit [frameUs] Abstand im Strom. */
    private fun frames(count: Int, everyMs: Long, frameUs: Long = 20_000, landedUs: Long = Long.MIN_VALUE, interrupted: Boolean = false) = repeat(count) {
        nowMs += everyMs
        ptsUs += frameUs
        meter.note(nowMs, ptsUs, landedUs, interrupted)
    }

    @Test
    fun aSteadyDecoderIsMeasuredAsItIs() {
        frames(60, 20)
        assertTrue(meter.measured)
        assertEquals(1.0, meter.speed, 0.01)
        frames(200, 40)
        assertEquals(0.5, meter.speed, 0.01)
    }

    /** Rundgang 31.12.: 50 Bilder/s im Strom, der Decoder schafft 34, nach einer halben Sekunde ging es beim Schlüsselbild bei 1000 ms weiter. */
    @Test
    fun aJumpToAKeyFrameIsNotTheDecodersWork() {
        frames(5, 29)
        val landed = 1_000_000L
        nowMs += 29
        ptsUs = landed
        meter.note(nowMs, ptsUs, landed, false)
        frames(40, 29)
        assertTrue(meter.measured)
        assertEquals(20.0 / 29, meter.speed, 0.01)
    }

    /** Ein Decoder mit 9 von 24 Bildern/s fällt nach jedem Sprung gleich wieder zurück: Gemessen wird er trotzdem. */
    @Test
    fun aVerySlowDecoderIsMeasuredAcrossManyJumps() {
        frames(1, 110, 41_667)
        repeat(6) {
            frames(5, 110, 41_667)
            nowMs += 110
            ptsUs += 1_500_000
            meter.note(nowMs, ptsUs, ptsUs, false)
        }
        assertTrue(meter.measured)
        assertEquals(41.667 / 110, meter.speed, 0.01)
    }

    @Test
    fun aGapInTheStreamIsNotTheDecodersWork() {
        frames(20, 40)
        ptsUs += 2_000_000
        frames(20, 40)
        assertTrue(meter.measured)
        assertEquals(0.5, meter.speed, 0.01)
    }

    /** Neu verbunden, die Zeit im Strom beginnt von vorn. */
    @Test
    fun aStreamThatStartsOverIsStillMeasured() {
        frames(20, 40)
        ptsUs = 0
        frames(20, 40)
        assertTrue(meter.measured)
        assertEquals(0.5, meter.speed, 0.01)
    }

    @Test
    fun pausesAndHoldsDoNotCount() {
        frames(20, 40)
        frames(100, 5, interrupted = true)
        assertFalse(meter.measured)
        // Angehalten: lange kein Bild.
        nowMs += 5_000
        frames(20, 40)
        assertFalse(meter.measured)
        frames(10, 40)
        assertTrue(meter.measured)
        assertEquals(0.5, meter.speed, 0.01)
    }
}
