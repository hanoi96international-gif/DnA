package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ReportedPositionTest {
    @Test
    fun `alte Stelle bleibt nach dem Sprung die alte`() {
        var player = 120_000L
        val before = ReportedPosition { player }
        player = 121_000
        assertEquals("läuft mit, solange niemand springt", 121_000L, before.get())
        before.leave()
        player = 5_000
        val after = ReportedPosition { player }
        assertEquals(121_000L, before.get())
        assertEquals(5_000L, after.get())
        player = 5_500
        before.leave()
        assertEquals("zweites Festhalten ändert nichts", 121_000L, before.get())
        assertEquals(5_500L, after.get())
    }
}
