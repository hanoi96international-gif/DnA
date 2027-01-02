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
    private class Result(val shown: Int, val lateMs: Int, val standMs: Int, val decoded: Int, val first: Int, val lates: Int, val worstMs: Int) {
        override fun toString() = "$shown von 250 Bildern in 5 s, höchstens $lateMs ms zu spät, Halt höchstens $standMs ms, dekodiert $decoded, in der ersten Sekunde $first, " +
            "von Anfang an $lates zu spät, höchstens $worstMs ms"
    }

    /**
     * 50 Bilder/s, jedes zweite entbehrlich. Ein Bild zu dekodieren dauert [decodeMs], es zu zeichnen [paintMs]. Solange dekodiert wird, bleiben der Grafik nur
     * [left] der Rechenzeit. Ohne [aware] wie bis 0.80.5: Die Anzeige nimmt, was im Vorrat vorn liegt, und der Decoder wartet auf sie.
     * Übergeben dauert [handMs], und wartet das vorige noch auf seine Zeit, bis es zu sehen ist ([HandoverWait]): Die Bildfläche hat drei Plätze. Negativ = sie hat beliebig viele.
     *
     * [paints] = so lange dauert das Zeichnen Bild für Bild. Dann beginnt es wie beim Öffnen: Das erste ist schon zu sehen, danach kommt die Probe, und braucht die Anzeige mehr
     * Zeit, beginnt der Ton mit Stille.
     */
    private fun play(decodeMs: Int, paintMs: Int, left: Double = 1.0, aware: Boolean = true, paints: List<Int>? = null, handMs: Int = -1): Result {
        val skip = LateSkip(Codec.H264.mime)
        val display = DisplayPace()
        if (aware) skip.display = display
        var drawn = 0
        // Dieses ist von der Probe schon fertig gezeichnet.
        var held = -1
        if (paints != null) {
            display.shown(0, paints[0] * 1000L, paints[drawn++] * 1000L)
            while (display.rehearses(20_000, 1f)) display.rehearsed(0, paints[drawn++] * 1000L)
            held = 1
        }
        // Die Zeit des ersten Bildes liegt so weit voraus.
        val soundMs = display.runUpUs(25_000, 20_000, 1f).let { if (it > 0) maxOf(PictureLead.RUN_UP_US, it) / 1000 else 0 }.toInt()
        fun due(n: Int) = n * 20 + soundMs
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
        var inTime = false
        var paintAhead = 0
        var handing = -1
        var handUntil = 0
        var previousAt = Int.MIN_VALUE
        val wait = HandoverWait()
        val seen = java.util.TreeMap<Int, Int>()
        var shownAt = 0
        val toScreen = 25_000L
        var room = 6
        fun slow() = aware && display.tooSlow(20_000, 1f)
        fun lateUs(n: Int, now: Int) = toScreen + (if (n == held) 0 else if (aware) display.paintUs else 3_000) - (due(n) - now) * 1000L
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
                    else display.thin(ready.map { it * 20_000L }, (due(ready.last()) - now) * 1000L, 20_000, toScreen, 1f)
                    if (excess >= 0) ready.removeAt(excess)
                }
                if (ready.size >= room) break
                ready += outcome.removeFirst()
            }
            while (decoding < 0 && outcome.isEmpty() && next < order.size) {
                val n = order[next++]
                val key = n % 50 == 1
                val data = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else if (n % 2 == 1) 0x41 else 0x01, 0, 0)
                val clock = (now - soundMs) * 1000L + toScreen + if (aware) display.paintUs else 3_000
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
                if (paints != null && showing == 0) {
                    seen[0] = 0
                    showing = -1
                }
            }
            if (showing >= 0 && handing < 0 && paintLeft == 0.0) {
                if (aware && display.skips(lateUs(showing, now), (now - shownAt) * 1000L, 20_000, 1f, next = ready.isNotEmpty())) {
                    showing = -1
                    continue
                }
                paintAhead = if (aware) (display.aheadUs(toScreen, 20_000, 1f) / 1000).toInt() else 24
                if (due(showing) - now <= paintAhead) {
                    if (aware) display.finish(20_000, 1f)
                    paintLeft = if (showing == held) 0.5 else (paints?.let { it[drawn++ % it.size] } ?: paintMs).toDouble()
                    paintFrom = now
                    inTime = lateUs(showing, now) <= LateSkip.LATEST_US
                }
            } else if (showing >= 0 && handing >= 0) {
                if (now >= handUntil) {
                    wait.begin()
                    wait.handed(handing * 1_000_000L, now * 1_000_000L, maxOf(handing + 24, due(showing)) * 1_000_000L)
                    if (aware && showing != held) display.shown(0, (handing - paintFrom) * 1000L, (now - paintFrom) * 1000L, wait.waitedUs)
                    previousAt = maxOf(handing + 24, due(showing))
                    handing = -1
                    showing = -1
                }
            } else if (showing >= 0) {
                paintLeft -= if (decoding >= 0) left else 1.0
                if (paintLeft <= 0) {
                    if (aware && display.misses((due(showing) - now) * 1000L, toScreen, (now - shownAt) * 1000L) && inTime) {
                        display.shown(0, (now - paintFrom) * 1000L, (now - paintFrom) * 1000L)
                        showing = -1
                        continue
                    }
                    // Fertig gezeichnet; zu sehen ist es frühestens zu seiner Zeit.
                    seen[showing] = maxOf(0, now + 24 - due(showing))
                    shownAt = now
                    handing = now
                    handUntil = if (handMs < 0) now else maxOf(now + handMs, previousAt)
                }
            }
        }
        // Ab der vierten Sekunde, da ist alles gemessen.
        val counted = seen.subMap(200, 1_300)
        val times = counted.map { (n, late) -> n * 20 + late }
        return Result(counted.size * 250 / 1_100, counted.values.maxOrNull() ?: -1, times.zipWithNext { a, b -> b - a }.maxOrNull() ?: 99_999, decoded, seen.headMap(50).size,
            seen.values.count { it > 10 }, seen.values.max())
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

    /**
     * So war es auf dem Testgerät wirklich ([MeasuredPaints]): Gleich nach dem Öffnen ist jedes Bild, das zu sehen ist, zu seiner Zeit zu sehen. Ohne die Probe lief der Ton los, sobald der
     * Decoder 80 ms voraus war. Gezeichnet war da erst eins: 270 Bilder kamen zu spät, bis 412 ms, und in der ersten Sekunde waren nur rund 150 in allen 21 Anläufen pünktlich.
     */
    @Test
    fun theFirstPicturesAreInTimeToo() {
        val runs = MeasuredPaints.starts.map { play(10, 0, paints = it, handMs = 10) }
        runs.forEachIndexed { n, run -> println("Gerät ${n / 7 + 1}, Anlauf ${n % 7 + 1}: $run") }
        assertEquals("zu spät", 0, runs.sumOf { it.lates })
        assertTrue("erste Sekunde zusammen ${runs.sumOf { it.first }}", runs.sumOf { it.first } >= 380)
        assertTrue("erste Sekunde ${runs.map { it.first }}", runs.all { it.first >= 13 })
        // Auch danach zeigt sie mehr als vorher (91, 84 und 80 im Mittel).
        for ((device, before) in listOf(91, 84, 80).withIndex()) {
            val shown = runs.subList(device * 7, device * 7 + 7).map { it.shown }
            assertTrue("Gerät ${device + 1}: $shown, vorher $before", shown.average() >= before)
        }
    }

    /** Kommt die Anzeige mit, fehlt auch gleich nach dem Öffnen kein Bild, und keins ist zu spät. Ohne die Probe war das zweite bei 50 Hz immer 10 bis 20 ms hinter dem Ton. */
    @Test
    fun aFastDisplayIsInTimeFromTheSecondPicture() {
        for (hand in listOf(0, 2, 5)) for (paint in listOf(1, 3, 5, 8, 10, 12, 14)) {
            val run = play(8, 0, paints = listOf(60) + List(1_500) { paint }, handMs = hand)
            println("Zeichnen $paint ms, Übergeben $hand ms: $run")
            assertEquals("Zeichnen $paint ms, Übergeben $hand ms: $run", 50, run.first)
            assertEquals("Zeichnen $paint ms, Übergeben $hand ms: $run", 250, run.shown)
            assertEquals("Zeichnen $paint ms, Übergeben $hand ms: $run", 0, run.lates)
        }
    }

    /**
     * Die Bildfläche hat nur drei Plätze, und das Übergeben kostet auch etwas: Trotzdem ist es mindestens so viel, wie bei gleichmäßigem Takt geht, und jedes zu seiner Zeit. Als nur
     * eine deutlich zu langsame etwas ausließ, kamen bei 22 ms je Bild alle 208 zu spät, die in 5 s zu sehen waren.
     */
    @Test
    fun anEvenPaceOnASurfaceWithThreePlaces() {
        val bad = ArrayList<String>()
        for (hand in listOf(0, 2, 5, 10)) for (paint in listOf(3, 8, 12, 14, 16, 18, 19, 20, 21, 22, 23, 24, 25, 26, 28, 30, 34, 40, 45, 60, 100)) {
            val run = play(12, paint, handMs = hand)
            // Jedes n-te Bild: Es ist fertig, bevor das nächste drankommt, und zwei dauern nicht länger als der Weg des einen auf den Schirm und das Zeichnen des anderen.
            val every = (1..50).first { paint + hand < it * 20 && paint + 24 <= it * 40 }
            val name = "Zeichnen $paint ms, Übergeben $hand ms: $run, jedes $every. wären ${250 / every}"
            println(name)
            if (run.shown < 250 / every * 9 / 10 || run.lateMs > 10) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** War die Anzeige nur eine Zeit lang gestört, zeigt sie danach wieder jedes Bild. Als das Warten beim Übergeben noch mitzählte, fehlten in 5 s 4 bis 13. */
    @Test
    fun aDisplayThatWasDisturbedRecovers() {
        for (fast in listOf(3, 8, 12)) {
            val run = play(10, 0, paints = List(20) { fast } + List(30) { 70 } + List(1_500) { fast }, handMs = 2)
            println("Erst 30 Bilder zu 70 ms, dann $fast ms: $run")
            assertEquals("$fast ms: $run", 250, run.shown)
            assertEquals("$fast ms: $run", 0, run.lates)
        }
    }

    /** Eine schnelle Anzeige zeigt es mit dem ersten Probebild und braucht keine Stille. Eine langsame ist nach dreien erkannt, eine sehr langsame eher. */
    @Test
    fun theRehearsalShowsHowFastItIs() {
        fun rehearse(firstMs: Int, paintMs: Int): Pair<Int, Long> {
            val display = DisplayPace()
            display.shown(1_000, firstMs * 1_000L, firstMs * 1_000L)
            assertTrue("Ohne den Abstand der Bilder sagt es nichts", !display.rehearses(0, 1f))
            var count = 0
            while (display.rehearses(20_000, 1f)) {
                display.rehearsed(1_000, paintMs * 1_000L)
                count++
            }
            return count to display.runUpUs(25_000, 20_000, 1f)
        }
        for (paint in listOf(1, 4, 8)) assertEquals("$paint ms", 1 to 0L, rehearse(150, paint))
        for (paint in listOf(14, 20)) assertEquals("$paint ms", 3 to 0L, rehearse(150, paint))
        for (paint in listOf(30, 45, 70)) {
            val (count, runUpUs) = rehearse(150, paint)
            assertEquals("$paint ms", 3, count)
            assertTrue("$paint ms: $runUpUs", runUpUs >= 25_000 + paint * 1_000)
        }
        val (count, runUpUs) = rehearse(900, 400)
        assertEquals(2, count)
        assertTrue("$runUpUs", runUpUs >= 425_000)
    }

    /** Wartet das Übergeben nur darauf, dass das vorige zu sehen ist, ist die Anzeige nicht langsam ([HandoverWait]). Auf dem Testgerät zählte ein Bild so 50 ms, das nach 32 fertig war. */
    @Test
    fun waitingForTheScreenIsNotDrawing() {
        val display = DisplayPace()
        val wait = HandoverWait()
        var now = 0L
        for (n in 1..60) {
            val from = now
            val drawn = from + 12_000
            // Zwei Bilder im Voraus: Erst ist das vorige dran, dann ist ein Platz frei.
            val handed = maxOf(drawn + 1_000, n * 20_000L + 20_000)
            wait.begin()
            wait.handed(drawn * 1_000, handed * 1_000, (n * 20_000L + 40_000) * 1_000)
            display.shown(1_000, drawn - from, handed - from, wait.waitedUs)
            now = handed
        }
        assertEquals(100, display.percent(20_000, 1f))
        // Auf ein langsames Zeichnen kommt es dagegen an, ob es wartet oder nicht.
        repeat(60) { display.shown(1_000, 40_000, 60_000, 20_000) }
        assertTrue("${display.percent(20_000, 1f)}", display.percent(20_000, 1f) in 45..52)
    }

    /** Fertig gezeichnet, aber zu spät: Das Bild geht nicht auf den Schirm. Steht das vorige schon lange, doch. */
    @Test
    fun aPictureThatIsTooLateIsNotHandedOver() {
        val display = DisplayPace()
        repeat(20) { display.shown(1_000, 40_000, 41_000) }
        assertTrue(!display.misses(leftUs = 30_000, toScreenUs = 25_000, sinceShownUs = 60_000))
        assertTrue(!display.misses(leftUs = 18_000, toScreenUs = 25_000, sinceShownUs = 60_000))
        assertTrue(display.misses(leftUs = 16_000, toScreenUs = 25_000, sinceShownUs = 60_000))
        assertTrue(display.misses(leftUs = -90_000, toScreenUs = 25_000, sinceShownUs = 200_000))
        assertTrue(!display.misses(leftUs = -90_000, toScreenUs = 25_000, sinceShownUs = 2_000_000))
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
