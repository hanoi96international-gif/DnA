package de.ayutv.player.dna.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nachbau eines Decoders, der auch dann nicht nachkommt, wenn alle entbehrlichen Bilder wegfallen: Das Bild darf dem Ton trotzdem nicht
 * hinterherlaufen. Bis 0.80.5 fiel es dort weit über eine Sekunde zurück, bevor es zum nächsten Schlüsselbild sprang (Prüflauf 31.12.2026,
 * Decoder 48 %: „im Mittel 1064 ms spät“).
 */
class SlowDecoderTest {
    private val key = byteArrayOf(0, 0, 1, 0x65, 0x55, 0x55)
    private val needed = byteArrayOf(0, 0, 1, 0x41, 0x55, 0x55)
    private val free = byteArrayOf(0, 0, 1, 0x01, 0x55, 0x55)

    private class Result(val worstUs: Long, val worstAt: Int, val shown: Int, val of: Int, val standUs: Long, val jumps: Int, val lateOnes: Int, val elevenUs: Long = 0) {
        val share get() = shown.toDouble() / of
        override fun toString() = "größter Rückstand ${worstUs / 1000} ms (Bild $worstAt), gezeigt $shown von $of, längstens ${standUs / 1000} ms ohne neues Bild, $jumps Sprünge, $lateOnes Bilder über 10 ms zu spät"
    }

    /**
     * [speed] = Tempo (1.0 = Echtzeit) bei allen Bildern, jedes [refs]-te ist ein Bezugsbild (1 = alle), alle [gop] Bilder ein Schlüsselbild,
     * vor dem noch Bilder der Gruppe davor liegen (offen, wie bei Sendern üblich). Gewertet wird ab Bild [from]. [pace] = Abspieltempo ab Bild [paceFrom];
     * bei den Bildern [oddAt] geht die Uhr eine halbe Sekunde nach (der Ton stellt sie nach dem Start neu). [brake] = wie beim Decoder des Geräts
     * ([LeadKeeper.enough]). Er gibt erst etwas heraus, wenn [depth] Bilder in ihm stecken, und arbeitet an [parallel] zugleich.
     */
    private fun play(
        speed: Double, intervalUs: Long = 20_000, refs: Int = 2, gop: Int = 100, slots: Int = 8, outputs: Int = 5, frames: Int = 3_000,
        from: Int = 150, stallAt: Int = -1, stallUs: Long = 0, roomy: Boolean = false, screenUs: Long = 0, freeUs: Long = 80_000,
        pace: Float = 1f, paceFrom: Int = 0, oddAt: IntRange = IntRange.EMPTY, seed: Long = 11,
        brake: Boolean = !roomy, depth: Int = 1, parallel: Int = 1,
    ): Result {
        val skip = LateSkip(Codec.H264.mime)
        val random = java.util.Random(seed)
        val order = ArrayList<Int>()
        for (group in 0 until frames / refs) {
            order += group * refs + refs - 1
            for (i in 0 until refs - 1) order += group * refs + i
        }
        fun isRef(n: Int) = n % refs == refs - 1
        fun isKey(n: Int) = isRef(n) && n / refs % (gop / refs) == 0
        val inside = ArrayDeque<Int>()
        val waiting = java.util.PriorityQueue<Int>()
        val held = ArrayDeque<Long>()
        val late = java.util.TreeMap<Int, Long>()
        val decoded = HashSet<Int>()
        var shownAt = Long.MIN_VALUE
        var jumps = 0
        var wasJumping = false
        var next = 0
        var now = -250_000L
        val meanCost = intervalUs / speed / pace
        fun dueAt(n: Int) = minOf(n, paceFrom) * intervalUs + (maxOf(0, n - paceFrom) * intervalUs / pace).toLong()
        val turnUs = paceFrom * intervalUs
        fun clockAt(us: Long) = minOf(us, turnUs) + (maxOf(0L, us - turnUs) * pace).toLong()
        fun paceAt(us: Long) = if (us < turnUs) 1f else pace
        val dear = if (refs == 1) 1.0 else 1.25
        val cheap = if (refs == 1) 1.0 else (refs - 1.25) / (refs - 1)
        while (true) {
            while (inside.size < slots && next < order.size && !(brake && now > 0 && skip.keeper.enough(now, paceAt(now)))) {
                val at = next++
                val n = order[at]
                val gone = skip.skip(n * intervalUs, if (isKey(n)) key else if (isRef(n)) needed else free, isKey(n), FieldPairs.Part.WHOLE,
                    possible = !isKey(n) && now > 0, clockAt(now + screenUs), now, paceAt(now)) { fromUs ->
                    (at + 1 until minOf(order.size, at + 400)).firstOrNull { isKey(order[it]) && order[it] * intervalUs >= fromUs }?.let { order[it] * intervalUs } ?: Long.MIN_VALUE
                }
                if (skip.jumping && !wasJumping) jumps++
                wasJumping = skip.jumping
                if (gone) continue
                // Alles, worauf es sich bezieht, muss da sein – sonst sind Blöcke zu sehen.
                if (!isKey(n)) {
                    val before = n / refs * refs - 1
                    assertTrue("Bild $n ohne sein Bezugsbild $before", before < 0 || before in decoded)
                    if (!isRef(n)) assertTrue("Bild $n ohne das danach", n / refs * refs + refs - 1 in decoded)
                }
                decoded += n
                inside += n
            }
            if (inside.size < depth && next < order.size) {
                now += 5_000
                continue
            }
            val together = maxOf(1.0, parallel.toDouble() / maxOf(1, inside.size))
            val n = inside.removeFirstOrNull() ?: break
            now += (meanCost * together * (if (isRef(n)) dear else cheap) * (0.75 + random.nextDouble() * 0.5)).toLong()
            if (n == stallAt) now += stallUs
            waiting += n
            while (waiting.isNotEmpty() && (inside.isEmpty() || waiting.peek()!! < inside.min())) {
                val done = waiting.poll()!!
                while (held.isNotEmpty() && held.first() <= now) held.removeFirst()
                val room = if (roomy) skip.room(outputs, 100, paceAt(now)) else outputs
                if (held.size >= room) now = maxOf(now, held.removeFirst())
                val pts = done * intervalUs
                val due = dueAt(done)
                val early = due - now + if (done in oddAt) 500_000 else 0
                if (roomy) skip.keeper.out(pts, now, waiting = held.size >= room - 1, screenUs = screenUs, room = room)
                else skip.keeper.out(pts, now, waiting = early > 80_000, earlyUs = if (now < 0) Long.MIN_VALUE else early, screenUs = screenUs)
                if (due - now > freeUs) held += due - freeUs
                skip.out(pts, now + screenUs - due)
                if (skip.show(pts, now + screenUs - due, if (shownAt == Long.MIN_VALUE) 0 else now - shownAt, now, fed = true)) {
                    late[done] = now + screenUs - due
                    shownAt = maxOf(now, due)
                }
            }
        }
        // Hinter dem letzten Schlüsselbild kommt keins mehr, bei dem es weitergehen könnte.
        val counted = late.subMap(from, frames - gop)
        var stand = 0L
        var last = dueAt(from)
        for ((n, l) in counted) {
            val at = dueAt(n) + maxOf(0L, l)
            stand = maxOf(stand, at - last)
            last = at
        }
        return Result(counted.values.max(), counted.maxBy { it.value }.key, counted.size, frames - gop - from, stand, jumps, counted.values.count { it > 10_000 },
            late.entries.drop(10).firstOrNull()?.let { dueAt(it.key) + maxOf(0L, it.value) } ?: Long.MAX_VALUE)
    }

    /** Alles ausgeben, dann erst prüfen: Eine Änderung an der Vorhersage wirkt meist auf mehrere Fälle. */
    private fun check(cases: List<Pair<String, Result>>, ok: (String, Result) -> Boolean) {
        cases.forEach { (name, result) -> println("$name: $result") }
        val bad = cases.filterNot { (name, result) -> ok(name, result) }
        assertTrue(bad.joinToString("\n") { "${it.first}: ${it.second}" }, bad.isEmpty())
    }

    /**
     * Auch wenn er nur ein Viertel schafft: Was zu sehen ist, passt zum Ton, und das Bild steht nur bis zum nächsten Schlüsselbild, das zu
     * schaffen ist (selten das übernächste).
     */
    @Test
    fun aMuchTooSlowDecoderStaysWithTheSound() {
        for (gop in listOf(50, 100)) check(listOf(0.6, 0.5, 0.48, 0.4, 0.3, 0.25).map { "Decoder $it, Schlüsselbild alle $gop" to play(it, gop = gop) }) { name, now ->
            val speed = name.substringAfter(' ').substringBefore(',').toDouble()
            // Ein Bezugsbild kostet 1,25 Bilder, und vorarbeiten kann er nur ein paar Bilder: Mehr als das ist in langen Gruppen nicht zu holen.
            now.worstUs < 10_000 && now.standUs <= gop * 20_000 + 500_000 && now.share > speed * speed
        }
    }

    /** Ohne entbehrliche Bilder fehlen je Bildgruppe nur so viele, wie der Decoder nicht schafft – kein Halt über die halbe Gruppe. */
    @Test
    fun aStreamWithoutSparePicturesToo() {
        check(listOf(0.97, 0.93, 0.9, 0.85, 0.7, 0.5).map { "$it" to play(it, intervalUs = 40_000, refs = 1, gop = 50, from = 100) }) { name, now ->
            val speed = name.toDouble()
            now.worstUs < 10_000 && now.standUs <= 2_100_000 && now.share > if (speed >= 0.9) speed * 0.95 else speed * speed * 0.8
        }
    }

    /**
     * Der eigene Decoder und der von Windows dürfen vorarbeiten: Dann ist fast jedes Bild zu sehen, das er schafft – auch bei 50 Bildern/s,
     * wo sechs fertige Bilder nur 120 ms reichen.
     */
    @Test
    fun aDecoderWithRoomWorksAhead() {
        val cases = listOf(20_000L, 40_000L).flatMap { interval -> listOf(0.9, 0.7, 0.5).map { Triple(it, interval, (2_000_000 / interval).toInt()) } }
        check(cases.map { (speed, interval, gop) ->
            val few = play(speed, interval, refs = 1, gop = gop, outputs = 6, from = 2 * gop)
            println("Decoder $speed, ${1_000_000 / interval} Bilder/s, nur sechs Plätze: $few")
            "$speed, ${1_000_000 / interval} Bilder/s" to play(speed, interval, refs = 1, gop = gop, outputs = 6, from = 2 * gop, roomy = true)
        }) { name, now -> now.worstUs < 10_000 && now.standUs < 2_000_000 && now.share > name.substringBefore(',').toDouble() * 0.85 }
    }

    /** Solange sein Tempo noch nicht gemessen ist, sind ein paar der ersten Bilder zu spät, dann nie wieder. */
    @Test
    fun theFirstSecondIsBoundedToo() {
        check(listOf(0.6, 0.48, 0.3).map { "ab dem ersten Bild, Decoder $it" to play(it, from = 0) }) { _, now -> now.worstUs < 250_000 && now.lateOnes <= 3 }
    }

    /** Ein Hänger ist kein langsamer Decoder: nicht springen. Bis er aufgeholt ist, bleiben die späten Bilder weg. */
    @Test
    fun whoeverKeepsUpNeverJumps() {
        val cases = listOf(1, 2, 3).flatMap { refs ->
            // Ohne entbehrliche Bilder hilft unter Echtzeit nichts anderes als springen. Knapp darüber auch: Er bräuchte Sekunden.
            listOf(0.8, 0.9, 1.0, 1.05, 1.5, 3.0).filter { refs > 1 || it > 1.05 }
                .map { "jedes $refs. mit Bezug, Decoder $it, einmal 300 ms Hänger" to play(it, refs = refs, gop = 96, stallAt = 1_001, stallUs = 300_000) }
        }
        // Ein Decoder unter Echtzeit holt 300 ms nicht in einer halben Sekunde auf: Dort steht das Bild etwas länger, statt neben dem Ton zu laufen.
        check(cases) { name, now -> 
            val slow = "Decoder 0." in name || "Decoder 1.0," in name
            now.jumps == 0 && now.lateOnes <= (if (slow) 1 else 0) && now.standUs < if (slow) 1_100_000 else 550_000
        }
    }

    /**
     * Ein Decoder, der mitkommt, aber nur wenige Bilder vorlegen kann: Bei 60 Bildern/s sind drei fertige 50 ms, und 25 davon vergehen bis zum
     * Bildwechsel. Es darf trotzdem keins wegfallen.
     */
    @Test
    fun littleLeadIsNotALateDecoder() {
        val cases = listOf(16_667L to 3, 16_667L to 4, 16_667L to 5, 20_000L to 3, 20_000L to 4, 40_000L to 2, 40_000L to 3).flatMap { (interval, outputs) ->
            listOf(1.15, 1.5, 3.0).flatMap { speed -> listOf(0L, 25_000L).flatMap { screen -> listOf(0L, 80_000L).map { free ->
                "${1_000_000 / interval} Bilder/s, $outputs fertige, Decoder $speed, Schirm $screen, frei $free" to play(speed, interval, slots = 4, outputs = outputs, screenUs = screen, freeUs = free)
            } } }
        }
        // Der Ton stellt die Uhr nach dem Start neu; schneller abspielen; und der eigene Decoder wie der von Windows mit sechs fertigen Bildern.
        val more = listOf(16_667L, 20_000L, 40_000L).flatMap { interval -> listOf(1.15, 1.5, 3.0).flatMap { speed ->
            val name = "${1_000_000 / interval} Bilder/s, Decoder $speed"
            listOf(
                "$name, Uhr neu gestellt" to play(speed, interval, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0, oddAt = 30..32),
                "$name, Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, pace = 2f),
                "$name, mittendrin Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, pace = 2f, paceFrom = 1_000),
                "$name, eigener Decoder, mittendrin Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true, pace = 2f, paceFrom = 1_000),
                "$name, Tempo 1.05" to play(speed, interval, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0, pace = 1.05f),
                "$name, eigener Decoder" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true),
                "$name, jedes Bild mit Bezug" to play(speed, interval, refs = 1, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0),
                "$name, jedes dritte mit Bezug" to play(speed, interval, refs = 3, gop = 96, slots = 4, outputs = 4, screenUs = 25_000, freeUs = 0),
                "$name, eigener Decoder, jedes Bild mit Bezug" to play(speed, interval, refs = 1, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true),
                "$name, eigener Decoder, Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true, pace = 2f),
            )
        } }
        check(cases + more) { _, now -> now.share > 0.995 && now.jumps == 0 && now.lateOnes == 0 }
    }

    /** Und ist so einer wirklich zu langsam, bleibt das Bild trotzdem beim Ton. */
    @Test
    fun aSlowDecoderWithLittleLeadStaysWithTheSound() {
        val cases = listOf(16_667L to 4, 20_000L to 3, 20_000L to 4, 20_000L to 6, 40_000L to 3).flatMap { (interval, outputs) ->
            listOf(0.97, 0.9, 0.8, 0.7, 0.5).map { speed ->
                "$speed, ${1_000_000 / interval} Bilder/s, $outputs fertige" to
                    play(speed, interval, gop = (2_000_000 / interval).toInt() / 2 * 2, slots = 4, outputs = outputs, screenUs = 25_000, freeUs = 0)
            }
        }
        // Reichen schon die Bezugsbilder über das hinaus, was er schafft (0.5), kann er mit so wenigen Puffern nach einem Sprung kaum vorarbeiten.
        check(cases) { name, now -> now.lateOnes == 0 && now.share > name.substringBefore(',').toDouble().let { if (it < 0.6) 0.12 else it - 0.13 } }
    }

    /** Kommt jedes Bild zu spät, ohne dass es am Decoder liegt, oder ist kein Schlüsselbild in Reichweite: zeigen, nicht stehen lassen. */
    @Test
    fun picturesThatStayLateAreShown() {
        val skip = LateSkip(Codec.H264.mime)
        val shown = (0 until 100).count { skip.show(it * 20_000L, 40_000, if (it == 0) 0 else 20_000, it * 20_000L, fed = true) }
        assertTrue("nur $shown von 100 gezeigt", shown >= 48)
        val starved = LateSkip(Codec.H264.mime)
        assertTrue((0 until 100).all { starved.show(it * 20_000L, 40_000, 20_000, it * 20_000L, fed = false) })
        // Schlüsselbilder nur alle 10 s: Springen hieße, sekundenlang nichts zu zeigen.
        val rare = play(0.7, intervalUs = 40_000, refs = 1, gop = 250, from = 260, frames = 2_000)
        println("Schlüsselbild alle 10 s, Decoder 0.7: $rare")
        assertTrue("$rare", rare.standUs <= 3_200_000 && rare.worstUs < 3_000_000 && rare.share > 0.45)
    }

    /** Springt die Zeit im Strom oder wird neu verbunden, während bis zu einem Schlüsselbild ausgelassen wird, geht es beim nächsten weiter. */
    @Test
    fun aJumpEndsWhenTheStreamGoesOnElsewhere() {
        for (backUs in longArrayOf(500_000, 60_000_000)) {
            val skip = LateSkip("")
            var now = 0L
            var pts = 100_000_000L
            val inside = ArrayDeque<Long>()
            // Ein Decoder mit halbem Tempo, jedes Bild wird gebraucht: Er muss springen.
            while (!skip.jumping) {
                assertTrue("springt nie", pts < 160_000_000L)
                val key = pts % 2_000_000L == 0L
                if (!skip.skip(pts, ByteArray(8), key, FieldPairs.Part.WHOLE, !key, 100_000_000L + now, now, 1f)) {
                    inside.addLast(pts)
                    if (inside.size > 4) {
                        now += 80_000
                        skip.keeper.out(inside.removeFirst(), now, waiting = false)
                    }
                }
                pts += 40_000
            }
            skip.reset()
            val key = pts - pts % 40_000 - backUs
            assertTrue(skip.skip(key - 40_000, ByteArray(8), false, FieldPairs.Part.WHOLE, false, 0, now, 1f))
            assertFalse("$backUs", skip.skip(key, ByteArray(8), true, FieldPairs.Part.WHOLE, false, 0, now, 1f))
            assertFalse(skip.jumping)
            assertFalse("altes Ziel gilt noch", skip.replaced(key + 40_000))
        }
    }

    /** Nicht nur in einem Lauf: Kein einziges Bild ist mehr als 10 ms hinter dem Ton zu sehen, auch nicht kurz nach dem Start. */
    @Test
    fun noSinglePictureIsLate() {
        check(listOf(0.97, 0.93, 0.9, 0.85, 0.7).flatMap { speed -> listOf(Triple(40_000L, 1, 50), Triple(20_000L, 1, 50), Triple(20_000L, 2, 100)).map { (interval, refs, gop) ->
            "$speed, ${1_000_000 / interval} Bilder/s, jedes $refs. mit Bezug" to
                (1L..30L).map { play(speed, intervalUs = interval, refs = refs, gop = gop, from = 100, frames = 1_500, seed = it) }.maxBy { it.worstUs }
        } }) { _, now -> now.worstUs < 10_000 }
    }

    /**
     * Ein Sender geht auf, und der Decoder schafft ihn nur halb: Das Bild steht höchstens bis zum nächsten Schlüsselbild, nicht bis zum übernächsten.
     * Gerätetest 31.12., Decoder 47 %, elf Bilder auf Vorrat in ihm: 2,8 s statt 1,2 s bis zum elften Bild.
     */
    @Test
    fun openingAChannelReachesTheNextKeyframe() {
        for (speed in listOf(0.42, 0.45, 0.47)) {
            fun eleventh(brake: Boolean) = (1L..30L).map { play(speed, gop = 50, from = 0, slots = 11, outputs = 4, frames = 400, seed = it, brake = brake).elevenUs / 1000 }.sorted()
            val before = eleventh(false)
            val now = eleventh(true)
            println("Decoder $speed, elftes Bild: ohne Bremse nach ${before[15]} bis ${before.last()} ms, mit nach ${now[15]} bis ${now.last()} ms")
            assertTrue("ohne Bremse geht es auch: Der Test prüft nichts", before.last() > 1_900)
            assertTrue("Decoder $speed: $now", now.last() < 1_400)
        }
    }

    /** Die Bremse trifft nur, wer nicht nachkommt – auch nicht die, die erst mit neun Bildern etwas herausgeben oder an neun zugleich arbeiten. */
    @Test
    fun theBrakeHarmsNobody() {
        for (depth in listOf(1, 5, 9)) for (parallel in listOf(1, 9)) for (speed in listOf(0.5, 0.7, 0.8, 0.95, 1.1, 1.5, 3.0)) {
            fun all(brake: Boolean) = (1L..10L).map { play(speed, gop = 50, from = 0, slots = 11, outputs = 4, frames = 1_200, seed = it, brake = brake, depth = depth, parallel = parallel) }
            fun share(results: List<Result>) = results.sumOf { it.shown }.toDouble() / results.sumOf { it.of }
            val before = all(false)
            val now = all(true)
            val name = "Decoder $speed, gibt ab $depth heraus, arbeitet an $parallel zugleich: ${"%.3f".format(share(now))} statt ${"%.3f".format(share(before))} der Bilder"
            println(name)
            assertTrue(name, share(now) > share(before) - if (speed < 0.9) 0.05 else 0.005)
            if (speed > 0.9) assertTrue("$name, Halt ${now.maxOf { it.standUs }}", now.maxOf { it.standUs } <= before.maxOf { it.standUs } + 20_000)
        }
    }
}
