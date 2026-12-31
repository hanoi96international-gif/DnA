package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LateSkipTest {
    private val free = byteArrayOf(0, 0, 1, 0x01, 0x55, 0x55)
    private val needed = byteArrayOf(0, 0, 1, 0x41, 0x55, 0x55)
    private val whole = FieldPairs.Part.WHOLE

    /** Decoder braucht 30 ms je Bild bei 20 ms Abstand, die Uhr läuft mit. Liefert je Probe, ob sie wegfiel. */
    private fun run(skip: LateSkip, count: Int, possible: Boolean = true, sample: (Int) -> Pair<ByteArray, FieldPairs.Part>): List<Boolean> {
        var now = 0L
        val inside = ArrayDeque<Long>()
        var picture = -1
        return (0 until count).map { i ->
            val (data, part) = sample(i)
            if (part != FieldPairs.Part.SECOND) picture++
            val pts = picture * 20_000L + 100_000
            val gone = skip.skip(pts, data, keyframe = i == 0, part, possible, now, now, 1f)
            if (!gone && part != FieldPairs.Part.SECOND) inside += pts
            if (inside.size >= 4) {
                now += 30_000
                skip.keeper.out(inside.removeFirst(), now, waiting = false)
            }
            gone
        }
    }

    @Test
    fun onlySparePicturesGo() {
        val gone = run(LateSkip(Codec.H264.mime), 600) { (if (it % 2 == 0) needed else free) to whole }
        assertTrue("${gone.count { it }}", gone.count { it } in 180..300)
        assertTrue("Bezugsbilder bleiben", gone.filterIndexed { i, _ -> i % 2 == 0 }.none { it })
    }

    @Test
    fun fieldsGoInPairs() {
        val gone = run(LateSkip(Codec.H264.mime), 1_200) {
            (if (it / 2 % 2 == 0) needed else free) to (if (it % 2 == 0) FieldPairs.Part.FIRST else FieldPairs.Part.SECOND)
        }
        assertTrue("${gone.count { it }}", gone.count { it } in 360..600)
        for (i in gone.indices step 2) assertEquals("Halbbilder ${i / 2}", gone[i], gone[i + 1])
    }

    @Test
    fun aStreamWithoutSparePicturesIsRecognized() {
        val skip = LateSkip(Codec.H264.mime)
        assertFalse(skip.useless)
        assertTrue(run(skip, 200) { needed to whole }.none { it })
        assertTrue(skip.useless)
        assertTrue("unbekanntes Format", LateSkip(Codec.AV1.mime).useless)
    }

    @Test
    fun anEmptySupplyIsNotTheDecodersFault() {
        val skip = LateSkip(Codec.H264.mime)
        assertTrue(run(skip, 300, possible = false) { free to whole }.none { it })
        assertFalse(skip.useless)
    }
}
