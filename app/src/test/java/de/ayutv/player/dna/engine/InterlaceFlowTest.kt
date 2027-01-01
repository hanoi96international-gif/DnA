package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InterlaceFlowTest {
    /** [perPicture] Ausgaben je Bild des Senders (25 Bilder/s, als zwei Halbbilder oder Vollbild). */
    private fun InterlaceFlow.play(pictures: Int, perPicture: Int, fields: Boolean, pictureUs: Long = 40_000L, startUs: Long = 0) = apply {
        for (i in 0 until pictures) {
            if (fields) repeat(2) { input(field = true) } else input(field = false)
            repeat(perPicture) { k -> output(startUs + i * pictureUs + k * pictureUs / perPicture) }
        }
    }

    @Test
    fun wholePicturesAreDoubledByTheApp() {
        for (fields in listOf(true, false)) {
            val flow = InterlaceFlow().play(150, perPicture = 1, fields = fields)
            assertEquals(40_000L, flow.intervalUs)
            assertFalse(flow.decoderConverts)
            assertTrue(flow.decoderConvertsNot)
            assertEquals(fields, flow.separateFields)
        }
    }

    @Test
    fun decoderThatConvertsItselfIsRecognised() {
        for (fields in listOf(true, false)) {
            val flow = InterlaceFlow().play(150, perPicture = 2, fields = fields)
            assertEquals(20_000L, flow.intervalUs)
            assertTrue(flow.decoderConverts)
            assertFalse(flow.decoderConvertsNot)
        }
    }

    /** Nach dem Leeren des Decoders (Sprung zum Schlüsselbild) fehlen Ausgaben zu dem, was hineinging: Daraus darf kein anderer Schluss werden. */
    @Test
    fun emptyingTheDecoderProvesNothing() {
        for (perPicture in listOf(1, 2)) {
            val flow = InterlaceFlow().play(150, perPicture, fields = true)
            for (round in 1..40) {
                // Zwölf Bilder hinein, vier heraus, der Rest ist weg.
                repeat(24) { flow.input(field = true) }
                for (k in 0 until 4 * perPicture) flow.output(round * 1_000_000L + 6_000_000 + k * 40_000L / perPicture)
                flow.emptied()
                assertEquals("Runde $round, $perPicture je Bild", perPicture == 2, flow.decoderConverts)
                assertEquals("Runde $round, $perPicture je Bild", perPicture == 1, flow.decoderConvertsNot)
            }
        }
    }

    @Test
    fun threePicturesOutForOneIn() {
        // Kurzbericht 24.12.: rund 73 Bilder/s aus einem 1080i-Sender mit 25 Bildern/s – fast genau 3 × 25. Egal wie der Decoder die drei
        // auf die 40 ms verteilt: Nichts darf doppelt gezeichnet werden, und er gilt als einer, der selbst umrechnet.
        for (times in listOf(listOf(0L, 0L, 20_000L), listOf(0L, 20_000L, 20_000L), listOf(0L, 13_333L, 26_667L))) {
            val flow = InterlaceFlow()
            var drawn = 0
            for (i in 0 until 150) {
                repeat(2) { flow.input(field = true) }
                for (t in times) if (flow.output(i * 40_000L + t)) {
                    drawn++
                    if (InterlaceFlow.drawSecondField(flow.intervalUs, secondAtNs = 1, nowNs = 0) && flow.measured) drawn++
                }
            }
            assertEquals("$times", 150 * times.distinct().size, drawn)
            assertTrue("$times", flow.decoderConverts)
            assertFalse("$times", flow.decoderConvertsNot)
        }
    }

    @Test
    fun fiftyWholePicturesPerSecondProveNothing() {
        // 1080p50 oder 720p50 mit erlaubten Halbbildern: ein Bild hinein, eins heraus.
        val flow = InterlaceFlow().play(300, perPicture = 1, fields = false, pictureUs = 20_000L)
        assertEquals(20_000L, flow.intervalUs)
        assertFalse(flow.decoderConverts)
        assertFalse(flow.decoderConvertsNot)
    }

    @Test
    fun missingPicturesDoNotLookLikeFewerPictures() {
        // Der Fehler aus dem Kurzbericht: Der Decoder liefert 50 Bilder/s, jedes dritte fehlt.
        val flow = InterlaceFlow()
        for (i in 0 until 200) if (i % 3 != 0) flow.output(i * 20_000L)
        assertEquals(20_000L, flow.intervalUs)
        // Ein langer Aussetzer ändert auch nichts.
        flow.output(200 * 20_000L + 860_000L)
        assertEquals(20_000L, flow.intervalUs)
    }

    @Test
    fun sameTimeTwiceIsNotDrawnAgain() {
        val flow = InterlaceFlow()
        var drawn = 0
        for (i in 0 until 100) {
            if (flow.output(i * 20_000L)) drawn++
            if (i % 2 == 0 && flow.output(i * 20_000L + 3_000)) drawn++
        }
        assertEquals(100, drawn)
        assertEquals(50L, flow.duplicates)
        assertEquals(20_000L, flow.intervalUs)
    }

    @Test
    fun sixtyFieldsPerSecondAreNotDuplicates() {
        val flow = InterlaceFlow()
        for (i in 0 until 60) assertTrue(flow.output(i * 1_000_000L / 60))
        assertTrue(flow.intervalUs in 16_000L..17_000L)
    }

    @Test
    fun jumpInTimeStartsOver() {
        val flow = InterlaceFlow().play(20, perPicture = 1, fields = false)
        assertTrue(flow.output(90_000_000_000L))
        assertTrue(flow.output(5_000_000L))
        assertEquals(40_000L, flow.intervalUs)
    }

    @Test
    fun secondFieldOnlyInTime() {
        assertTrue(InterlaceFlow.drawSecondField(40_000L, secondAtNs = 100, nowNs = 99))
        assertFalse("schon vorbei", InterlaceFlow.drawSecondField(40_000L, secondAtNs = 100, nowNs = 100))
        assertFalse("Decoder rechnet selbst um", InterlaceFlow.drawSecondField(20_000L, secondAtNs = 100, nowNs = 0))
        // Das zweite liegt in der Mitte zum nächsten Bild, auch wenn der Film schneller oder langsamer läuft.
        assertEquals(20_000_100L, InterlaceFlow.secondAtNs(100, 40_000L, 1f))
        assertEquals(10_000_100L, InterlaceFlow.secondAtNs(100, 40_000L, 2f))
        assertEquals(40_000_100L, InterlaceFlow.secondAtNs(100, 40_000L, 0.5f))
    }

    // ---------------------------------------------------------------- Halbbild-Paare

    @Test
    fun fieldsArePaired() {
        val pairs = FieldPairs()
        val parts = listOf(0, 1, null, 1, 0, 0, 1, 0, null, 0, 1).map { pairs.next(it) }
        val w = FieldPairs.Part.WHOLE
        val f = FieldPairs.Part.FIRST
        val s = FieldPairs.Part.SECOND
        // Das achte: Dem Halbbild fehlt sein zweites, danach geht es richtig weiter.
        assertEquals(listOf(f, s, w, f, s, f, s, f, w, f, s), parts)
    }

    // ---------------------------------------------------------------- Sprünge im Kreis

    @Test
    fun thirdJumpWithReserveRestartsTheDecoder() {
        val loop = JumpLoop()
        assertFalse(loop.jumped(0, 5_000_000))
        assertFalse(loop.jumped(5_000, 5_000_000))
        assertTrue(loop.jumped(10_000, 5_000_000))
        // Danach mindestens 30 s Ruhe, dann wieder erst beim dritten Sprung.
        for (t in listOf(12_000L, 14_000L, 16_000L, 35_000L, 39_000L)) assertFalse(loop.jumped(t, 5_000_000))
        assertTrue(loop.jumped(41_000, 5_000_000))
    }

    @Test
    fun rareJumpsAndEmptyReserveDoNot() {
        val rare = JumpLoop()
        for (i in 0 until 50) assertFalse(rare.jumped(i * 15_000L, 5_000_000))
        val empty = JumpLoop()
        for (i in 0 until 50) assertFalse(empty.jumped(i * 1_000L, 1_000_000))
    }

    @Test
    fun atMostThreeTimesPerStream() {
        val loop = JumpLoop()
        assertEquals(3, (0 until 600).count { loop.jumped(it * 1_000L, 5_000_000) })
        loop.reset()
        assertEquals(3, (0 until 600).count { loop.jumped(it * 1_000L, 5_000_000) })
    }

    @Test
    fun fieldParityNeedsInterlacedStream() {
        val info = H264Sps.Info(1920, 1080, interlaced = false, bitDepth = 8, chroma = 1)
        assertNull(H264Sps.fieldParity(byteArrayOf(0, 0, 0, 1, 0x41, 1, 2, 3), info))
    }

    /** So rechnet der Entflechter: das zweite Halbbild liegt in der Mitte bis zum nächsten Bild, das er bekommt. */
    private fun halves(pictures: List<Long>): List<Long> {
        val times = FieldTimes()
        val out = ArrayList<Long>()
        for ((n, at) in pictures.withIndex()) {
            times.picture(at)
            if (n == 0) continue
            out += times.timeUs(pictures[n - 1])
            out += times.timeUs((pictures[n - 1] + at) / 2)
        }
        out += times.timeUs(pictures.last())
        out += times.timeUs(FieldTimes.NONE)
        return out
    }

    @Test
    fun bothHalvesHaveTheirOwnTime() {
        assertEquals((0L until 40L).map { it * 20_000 }, halves((0L until 20L).map { it * 40_000 }))
    }

    /** Das Bild bei 320 ms fiel aus: Das zweite Halbbild davor gehört zu 300 ms, nicht zu 320. */
    @Test
    fun aSkippedPictureDoesNotMoveTheSecondHalf() {
        val pictures = (0L until 20L).map { it * 40_000 }
        assertEquals(pictures.filter { it != 320_000L }.flatMap { listOf(it, it + 20_000) }, halves(pictures - 320_000L))
    }

    @Test
    fun emptyingStartsTheHalvesAnew() {
        val times = FieldTimes()
        for (n in 0L..9L) times.picture(n * 40_000)
        times.timeUs(320_000)
        times.emptied()
        times.picture(2_000_000)
        assertEquals(2_000_000L, times.timeUs(2_000_000))
        times.picture(2_120_000)
        assertEquals(2_020_000L, times.timeUs(2_060_000))
    }
}
