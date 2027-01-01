package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.FieldPairs.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Der eigene Decoder ist schnell genug, aber die Anzeige nicht ([DisplayPace]). Nachgebaut sind seine beiden Threads, wie sie in der App arbeiten: Der eine
 * dekodiert in einen Vorrat, der andere nimmt das nächste Bild, wartet auf seine Zeit, zeichnet und übergibt es.
 */
class SlowDisplayTest {
    private class Result(val shown: Int, val lateMs: Int, val standMs: Int, val decoded: Int) {
        override fun toString() = "$shown von 250 Bildern in 5 s, höchstens $lateMs ms zu spät, Halt höchstens $standMs ms, dekodiert $decoded"
    }

    /**
     * 50 Bilder/s, jedes zweite entbehrlich. Ein Bild zu dekodieren dauert [decodeMs], es zu zeichnen [paintMs]. Solange dekodiert wird, bleiben der Grafik nur
     * [left] der Rechenzeit. Ohne [aware] wie bis 0.80.5: Die Anzeige nimmt, was im Vorrat vorn liegt, und der Decoder wartet auf sie.
     */
    private fun play(decodeMs: Int, paintMs: Int, left: Double = 1.0, aware: Boolean = true): Result {
        val skip = LateSkip(Codec.H264.mime)
        val display = DisplayPace()
        if (aware) skip.display = display
        val order = (0 until 750).flatMap { listOf(it * 2 + 1, it * 2) }
        val ready = ArrayDeque<Int>()
        val waiting = java.util.PriorityQueue<Int>()
        var next = 0
        var decoding = -1
        var decodeLeft = 0
        val outcome = ArrayDeque<Int>()
        var decoded = 0
        var showing = -1
        var paintLeft = 0.0
        var paintFrom = 0
        var paintAhead = 0
        val seen = java.util.TreeMap<Int, Int>()
        var shownAt = 0
        val toScreen = 25_000L
        var room = 6
        fun slow() = aware && display.tooSlow(20_000, 1f)
        fun lateUs(n: Int, now: Int) = toScreen + (if (aware) display.paintUs else 3_000) - (n * 20 - now) * 1000L
        for (now in -300 until 28_000) {
            // Dekodier-Thread.
            if (decoding >= 0 && --decodeLeft <= 0) {
                decoded++
                waiting += decoding
                // Heraus kommen sie nach ihrer Zeit: Eins hält der Decoder zurück, denn das nächste kann davor liegen.
                while (waiting.size > 1) outcome += waiting.poll()!!
                decoding = -1
            }
            while (outcome.isNotEmpty()) {
                val n = outcome.first()
                skip.keeper.out(n * 20_000L, now * 1000L, waiting = ready.size >= room - 1, screenUs = toScreen + display.paintUs, room = room)
                if (now > 0 && !skip.show(n * 20_000L, lateUs(n, now), (now - shownAt) * 1000L, now * 1000L, fed = true)) {
                    outcome.removeFirst()
                    continue
                }
                if (aware) room = display.room(6, 15, 20_000, toScreen, 1f)
                if (ready.size >= room && slow()) {
                    val excess = if (display.tooLate(lateUs(ready.first(), now), 20_000, 1f)) 0
                    else display.thin(ready.map { it * 20_000L }, (ready.last() * 20 - now) * 1000L, 20_000, toScreen, 1f)
                    if (excess >= 0) ready.removeAt(excess)
                }
                if (ready.size >= room) break
                ready += outcome.removeFirst()
            }
            while (decoding < 0 && outcome.isEmpty() && next < order.size) {
                val n = order[next++]
                val key = n % 50 == 1
                val data = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else if (n % 2 == 1) 0x41 else 0x01, 0, 0)
                val clock = now * 1000L + toScreen + if (aware) display.paintUs else 3_000
                if (skip.skip(n * 20_000L, data, key, Part.WHOLE, possible = !key && now > 0, clock, now * 1000L, 1f) { from ->
                        (next until order.size).firstOrNull { order[it] % 50 == 1 && order[it] * 20_000L >= from }?.let { order[it] * 20_000L } ?: Long.MIN_VALUE
                    }) continue
                decoding = n
                decodeLeft = decodeMs
            }
            // Anzeige-Thread.
            if (showing < 0 && ready.isNotEmpty() && now >= 0) {
                showing = ready.removeFirst()
                paintLeft = 0.0
            }
            if (showing >= 0 && paintLeft == 0.0) {
                if (aware && display.skips(lateUs(showing, now), (now - shownAt) * 1000L, 20_000, 1f)) {
                    showing = -1
                    continue
                }
                paintAhead = if (aware) (display.aheadUs(toScreen, 20_000, 1f) / 1000).toInt() else 24
                if (showing * 20 - now <= paintAhead) {
                    paintLeft = paintMs.toDouble()
                    paintFrom = now
                }
            } else if (showing >= 0) {
                paintLeft -= if (decoding >= 0) left else 1.0
                if (paintLeft <= 0) {
                    if (aware) display.shown(0, (now - paintFrom) * 1000L, (now - paintFrom) * 1000L)
                    // Fertig gezeichnet; zu sehen ist es frühestens zu seiner Zeit.
                    seen[showing] = maxOf(0, now + 24 - showing * 20)
                    shownAt = now
                    showing = -1
                }
            }
        }
        // Ab der vierten Sekunde, da ist alles gemessen.
        val counted = seen.subMap(200, 1_300)
        val times = counted.map { (n, late) -> n * 20 + late }
        return Result(counted.size * 250 / 1_100, counted.values.maxOrNull() ?: -1, times.zipWithNext { a, b -> b - a }.maxOrNull() ?: 99_999, decoded)
    }

    /** So viele Bilder, wie sie zeichnen kann, sind zu sehen, und jedes zu seiner Zeit. Vorher waren es weniger, und jedes kam zu spät. */
    @Test
    fun aSlowDisplayShowsWhatItCan() {
        val bad = ArrayList<String>()
        for ((decode, paint, left) in listOf(Triple(12, 30, 1.0), Triple(12, 60, 1.0), Triple(12, 100, 1.0), Triple(15, 200, 1.0), Triple(14, 40, 0.3), Triple(14, 80, 0.3), Triple(16, 60, 0.15), Triple(12, 300, 1.0), Triple(12, 500, 1.0), Triple(12, 1_000, 1.0), Triple(14, 200, 0.3))) {
            val before = play(decode, paint, left, aware = false)
            val now = play(decode, paint, left)
            val name = "Dekodieren $decode ms, Zeichnen $paint ms, daneben bleiben ${(left * 100).toInt()} %"
            println("$name: vorher $before")
            println("$name: jetzt $now")
            val possible = 5_000 / paint
            if (now.lateMs > 10) bad += "$name: $now"
            if (left == 1.0 && now.shown < possible * 8 / 10) bad += "$name: $now, möglich $possible"
            if (now.shown < before.shown * 9 / 10) bad += "$name: $now, vorher $before"
            if (now.standMs > maxOf(200, paint * 4)) bad += "$name: $now"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Der Decoder ist ebenfalls zu langsam: Auch dann bleibt das Bild nicht stehen, und es sind nicht weniger als vorher. */
    @Test
    fun aSlowDecoderAndASlowDisplay() {
        val bad = ArrayList<String>()
        for ((decode, paint, left) in listOf(Triple(22, 60, 1.0), Triple(25, 60, 1.0), Triple(30, 100, 1.0), Triple(40, 100, 1.0), Triple(30, 60, 0.3), Triple(50, 200, 1.0))) {
            val before = play(decode, paint, left, aware = false)
            val now = play(decode, paint, left)
            val name = "Dekodieren $decode ms, Zeichnen $paint ms, daneben bleiben ${(left * 100).toInt()} %"
            println("$name: vorher $before")
            println("$name: jetzt $now")
            if (now.lateMs > 10) bad += "$name: $now"
            if (now.shown < before.shown * 8 / 10) bad += "$name: $now, vorher $before"
            if (now.standMs > maxOf(1_000, before.standMs * 5 / 4)) bad += "$name: $now, vorher $before"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Eine Anzeige, die mitkommt, zeigt jedes Bild, und dekodiert wird alles – auch wenn sie dabei regelmäßig auf einen freien Platz wartet. */
    @Test
    fun aFastDisplayLosesNothing() {
        for (paint in listOf(3, 8, 15)) assertEquals("Zeichnen $paint ms", 250, play(10, paint).shown)
        val display = DisplayPace()
        repeat(100) { display.shown(1_000, 4_000, 20_000) }
        assertTrue((0 until 50).all { display.worth(it * 20_000L, needed = false, intervalUs = 20_000, playSpeed = 1f) })
        assertEquals(100, display.percent(20_000, 1f))
        assertEquals(6, display.room(6, 30, 20_000, 25_000, 1f))
        assertEquals(-1, display.thin((0L until 6).map { it * 20_000 }, 0, 20_000, 25_000, 1f))
    }

    /** Ein einzelnes langes Zeichnen, etwa das erste, macht sie nicht langsam. */
    @Test
    fun oneHiccupIsNotASlowDisplay() {
        val display = DisplayPace()
        display.shown(1_000, 900_000, 900_000)
        repeat(3) { display.shown(1_000, 5_000, 30_000) }
        assertTrue(!display.tooSlow(20_000, 1f))
        repeat(40) { display.shown(1_000, 5_000, 6_000) }
        display.shown(1_000, 5_000, 120_000)
        assertTrue(!display.tooSlow(20_000, 1f))
    }

    /** Hochladen und Zeichnen dürfen sich überschneiden: Zusammen dauern sie länger als ein Bild, die Grafikkarte kommt trotzdem mit. Dann fehlt kein Bild, nur beginnt das Zeichnen früher. */
    @Test
    fun uploadingAndDrawingMayOverlap() {
        val display = DisplayPace()
        repeat(40) { display.shown(12_000, 30_000, 31_000) }
        assertTrue(!display.tooSlow(20_000, 1f))
        assertEquals(1, (0 until 8).count { display.finish(20_000, 1f).also { finished -> display.shown(12_000, if (finished) 30_000 else 0, if (finished) 31_000 else 20_000) } })
        assertEquals(30_000, display.paintUs)
        assertEquals(55_000, display.aheadUs(25_000, 20_000, 1f))
        // Ist das Zeichnen allein zu langsam, wird auf jedes Bild gewartet.
        repeat(20) { display.shown(12_000, 70_000, 71_000) }
        assertTrue((0 until 8).all { display.finish(20_000, 1f).also { display.shown(12_000, 70_000, 71_000) } })
    }

    /**
     * Android nimmt ein Bild für den Bildwechsel, den es einen vorher vorbereitet. Wer dann noch zeichnet, ist erst einen später zu sehen: Mit festen 24 ms war das bei
     * einem Film mit 24 Hz jedes Bild, 42 ms hinter seinem Ton. Bei jedem Tempo des Fernsehers ist das Zeichnen rechtzeitig fertig.
     */
    @Test
    fun theLeadFitsTheScreen() {
        for (hz in listOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0, 120.0)) for (paintMs in listOf(1, 5, 12, 25)) {
            val period = (1_000_000 / hz).toLong()
            val display = DisplayPace()
            fun ready(): Long = display.aheadUs(period * 3 / 2, 41_708, 1f) - paintMs * 1_000
            if (paintMs <= 5) assertTrue("$hz Hz, noch nicht gemessen: ${ready()}", ready() >= period)
            repeat(40) { display.shown(500, paintMs * 1_000L, paintMs * 1_000L + 500) }
            assertTrue("$hz Hz, $paintMs ms: ${ready()}", ready() >= period)
            // Aber nicht so früh, dass keine Fläche mehr frei ist: Zwei warten, eine ist zu sehen.
            if (paintMs <= 5) assertTrue("$hz Hz, $paintMs ms: ${display.aheadUs(period * 3 / 2, 41_708, 1f)}", hz > 60 || display.aheadUs(period * 3 / 2, 41_708, 1f) <= period * 2)
        }
    }

    /** Dekodiert wird nur, was sie auch zeigen kann – und immer, worauf sich ein anderes Bild bezieht. */
    @Test
    fun onlyWhatCanBeShownIsDecoded() {
        val display = DisplayPace()
        repeat(20) { display.shown(1_000, 80_000, 100_000) }
        assertEquals(20, display.percent(20_000, 1f))
        // R4 R2 f1 f3, R8 R6 f5 f7 …
        val kept = (0 until 50).flatMap { g -> listOf(g * 4 + 4 to true, g * 4 + 2 to true, g * 4 + 1 to false, g * 4 + 3 to false) }
            .filter { (n, needed) -> display.worth(n * 20_000L, needed, 20_000, 1f) }
        assertEquals(100, kept.count { it.second })
        assertTrue("${kept.count { !it.second }} entbehrliche", kept.count { !it.second } <= 10)
    }

    /** Springen die Bildzeiten, zurück oder voraus, geht es danach genauso weiter. Was vorher geplant war, darf nichts aufhalten. */
    @Test
    fun aJumpInTimeChangesNothing() {
        fun kept(display: DisplayPace, fromUs: Long) = (0 until 100).count { display.worth(fromUs + it * 20_000L, needed = false, intervalUs = 20_000, playSpeed = 1f) }
        for (jump in listOf(-3_600_000_000L, -5_000_000L, 5_000_000L, 3_600_000_000L)) {
            val display = DisplayPace()
            repeat(20) { display.shown(1_000, 50_000, 50_000) }
            val before = kept(display, 10_000_000_000L)
            assertTrue("$before von 100", before in 36..44)
            assertEquals("Sprung um ${jump / 1_000_000} s", before, kept(display, 10_002_000_000L + jump))
        }
    }
}
