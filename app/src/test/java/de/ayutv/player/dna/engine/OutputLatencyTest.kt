package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class OutputLatencyTest {
    @Test
    fun onlyThePartBehindTheBufferCounts() {
        // 250 ms Puffer, Android meldet 420 ms: Bis zum Lautsprecher sind es noch 170 ms.
        assertEquals(170_000L, OutputLatency.beyondBuffer(420, 12_000, 48_000))
    }

    @Test
    fun unknownOrImpossibleIsLeftOut() {
        assertEquals(0L, OutputLatency.beyondBuffer(null, 12_000, 48_000))
        assertEquals(0L, OutputLatency.beyondBuffer(100, 12_000, 48_000))
        assertEquals(0L, OutputLatency.beyondBuffer(60_000, 12_000, 48_000))
        assertEquals(0L, OutputLatency.beyondBuffer(420, 12_000, 0))
    }
}
