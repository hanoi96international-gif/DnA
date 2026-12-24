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

    @Test
    fun droppedPairCountsTwice() {
        // 50 Halbbilder/s, eine Hälfte ohne Bezug; ausgelassen werden soll ein Fünftel aller Bilder.
        val pacer = HurryPacer()
        pacer.start()
        pacer.update(0.95, 30_000, 600_000)
        val share = pacer.share
        var dropped = 0
        var firstDropped = false
        val total = 1_000
        for (i in 0 until total) {
            val due = pacer.next()
            val nonRef = i / 2 % 2 == 1
            if (i % 2 == 0) {
                firstDropped = due && nonRef
                if (firstDropped) {
                    pacer.take(2)
                    dropped++
                }
            } else if (firstDropped) dropped++
        }
        assertEquals(share, dropped.toDouble() / total, 0.02)
        assertEquals("nur ganze Paare", 0, dropped % 2)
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
}
