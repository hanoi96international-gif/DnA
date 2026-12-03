package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rundgang 03.12. (0.61.50): Decoder 90 %, beim Auslassen fiel jedes Bild ohne Bezug weg (rund 20 von 50 je Sekunde). */
class HurryPacerTest {
    private val far = 600_000L

    /** [frames] Bilder, [nonRef] sagt je Bild, ob es ohne Bezug ist; liefert die Nummern der weggefallenen. */
    private fun run(p: HurryPacer, frames: Int, nonRef: (Int) -> Boolean = { true }): List<Int> {
        val skipped = ArrayList<Int>()
        for (i in 0 until frames) {
            if (p.next() && nonRef(i)) {
                p.take()
                skipped += i
            }
        }
        return skipped
    }

    @Test
    fun unmeasuredDecoderSkipsEveryFrameWithoutReference() {
        val p = HurryPacer()
        p.update(null, 200_000, far)
        assertEquals(1.0, p.share, 1e-9)
        p.start()
        assertEquals((0 until 50).filter { it % 2 == 1 }, run(p, 50) { it % 2 == 1 })
    }

    @Test
    fun ninetyPercentDecoderSkipsOnlyWhatIsMissingPlusCatchUp() {
        val p = HurryPacer()
        // Gerade zurückgefallen (120 ms): 10 % fehlen, 10 % zum Aufholen, 20 % für den Rückstand.
        p.update(0.9, 120_000, far)
        assertEquals(0.4, p.share, 1e-9)
        p.start()
        assertEquals(20, run(p, 50).size)
        // Fast aufgeholt (40 ms): deutlich weniger.
        p.update(0.9, 40_000, far)
        p.start()
        assertEquals(13, run(p, 50).size)
    }

    @Test
    fun skipsAreSpreadEvenly() {
        val p = HurryPacer()
        p.update(1.0, 90_000, far) // 0,1 + 0,15 = jedes vierte Bild
        p.start()
        val skipped = run(p, 40)
        assertEquals(listOf(3, 7, 11, 15, 19, 23, 27, 31, 35, 39), skipped)
    }

    @Test
    fun farBehindEverythingGoes() {
        val p = HurryPacer()
        p.update(0.9, far, far)
        assertEquals(1.0, p.share, 1e-9)
        p.update(0.5, 0, far)
        assertEquals(0.6, p.share, 1e-9)
    }

    @Test
    fun fastDecoderStillSkipsAMinimum() {
        val p = HurryPacer()
        p.update(1.3, 0, far)
        assertEquals(HurryPacer.MIN_SHARE, p.share, 1e-9)
    }

    @Test
    fun rareFramesWithoutReferenceCatchUpOnlyALittle() {
        // Nur jedes zehnte Bild ohne Bezug, Anteil 0,4: Guthaben wächst auf höchstens zwei Bilder.
        val p = HurryPacer()
        p.update(0.9, 120_000, far)
        p.start()
        val skipped = run(p, 100) { it % 10 == 9 }
        assertEquals((0 until 100).filter { it % 10 == 9 }, skipped)
        // Lange keins: danach höchstens zwei nacheinander.
        val q = HurryPacer()
        q.update(0.9, 120_000, far)
        q.start()
        repeat(30) { q.next() }
        var inRow = 0
        while (q.next() && inRow < 10) {
            q.take()
            inRow++
            q.update(0.9, 120_000, far)
        }
        assertTrue("höchstens zwei nacheinander nachgeholt, waren $inRow", inRow <= 3)
    }

    @Test
    fun startForgetsEarlierCredit() {
        val p = HurryPacer()
        p.update(1.0, 0, far) // 0,1
        repeat(9) { p.next() }
        p.start()
        assertEquals("nach dem Neubeginn erst nach zehn Bildern", listOf(9), run(p, 10))
    }
}
