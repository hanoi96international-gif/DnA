package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nachbau eines Bild-Decoders: Er hält [slots] Bilder gleichzeitig, gibt sie nach ihrer Zeit geordnet heraus und wartet, wenn zu viele fertige
 * auf ihre Anzeige warten. Bezugsbilder kosten mehr als Bilder ohne Bezug, jedes etwas anders viel. Gemessen wird, wie spät ein Bild kommt.
 */
class LeadKeeperTest {
    private class Result(val worstUs: Long, val meanUs: Long, val shown: Int, val dropped: Int, val longestGap: Int) {
        override fun toString() = "größter Rückstand ${worstUs / 1000} ms, im Mittel ${meanUs / 1000} ms, gezeigt $shown, ausgelassen $dropped, " +
            "höchstens $longestGap nacheinander"
    }

    /**
     * [speed] = Tempo (1.0 = Echtzeit) bei allen Bildern, [refs] = jedes wievielte Bild ein Bezugsbild ist, [startUs] = so viel vor dem ersten
     * Bild bekommt der Decoder die ersten Daten, [stallAt] = bei diesem Bild steht das Gerät [stallUs].
     */
    private fun play(
        speed: Double, intervalUs: Long = 20_000, refs: Int = 2, slots: Int = 8, outputs: Int = 5, startUs: Long = 250_000,
        frames: Int = 3_000, stallAt: Int = -1, stallUs: Long = 0, keep: Boolean = true, from: Int = 150,
    ): Result {
        val keeper = LeadKeeper()
        val random = java.util.Random(11)
        // Reihenfolge im Strom: Bezugsbild, dann die Bilder davor.
        val order = ArrayList<Int>()
        for (group in 0 until frames / refs) {
            order += group * refs + refs - 1
            for (i in 0 until refs - 1) order += group * refs + i
        }
        val inside = ArrayDeque<Int>()
        val waiting = java.util.PriorityQueue<Int>()
        val held = ArrayDeque<Long>()
        val late = HashMap<Int, Long>()
        val lost = java.util.TreeSet<Int>()
        var next = 0
        var now = -startUs
        val meanCost = intervalUs / speed
        val extra = if (refs == 1) 1.0 else 1.25
        val cheap = if (refs == 1) 1.0 else (refs - 1.25) / (refs - 1)
        while (true) {
            while (inside.size < slots && next < order.size) {
                val n = order[next++]
                val pts = n * intervalUs
                keeper.offer(pts)
                val free = refs > 1 && n % refs != refs - 1
                if (keep && free && keeper.shouldDrop(pts, now, now, 1f)) {
                    lost += n
                    keeper.dropped()
                    continue
                }
                keeper.fed(pts, now)
                inside += n
            }
            val n = inside.removeFirstOrNull() ?: break
            now += (meanCost * (if (n % refs == refs - 1) extra else cheap) * (0.75 + random.nextDouble() * 0.5)).toLong()
            if (n == stallAt) now += stallUs
            waiting += n
            // Heraus darf, wovor nichts mehr fehlt.
            while (waiting.isNotEmpty() && (inside.isEmpty() || waiting.peek()!! < inside.min())) {
                val done = waiting.poll()!!
                while (held.isNotEmpty() && held.first() <= now) held.removeFirst()
                if (held.size >= outputs) now = maxOf(now, held.removeFirst())
                val pts = done * intervalUs
                keeper.out(pts, now, waiting = pts - now > 80_000)
                if (pts - now > 80_000) held += pts - 80_000
                late[done] = now - pts
            }
        }
        val counted = late.filterKeys { it >= from }.values
        var run = 0
        var longest = 0
        for (i in from until frames) if (i in lost) longest = maxOf(longest, ++run) else run = 0
        return Result(counted.max(), counted.sumOf { maxOf(0L, it) } / counted.size, late.size, lost.size, longest)
    }

    @Test
    fun aSlowDecoderNeverFallsBehind() {
        for (speed in listOf(0.97, 0.95, 0.9, 0.85, 0.8, 0.75, 0.7)) {
            val before = play(speed, keep = false)
            val now = play(speed)
            println("1080p50, Decoder $speed: $now (ohne: ${before.worstUs / 1000} ms)")
            assertTrue("Decoder $speed: $now", now.worstUs < 10_000)
            // Nicht mehr auslassen als nötig: was fehlt, plus ein paar vom Einpendeln.
            assertTrue("Decoder $speed: $now", now.dropped < 3_000 * ((1 - speed) * 1.5 + 0.03))
            assertTrue("Decoder $speed: $now", now.longestGap <= 1)
        }
    }

    @Test
    fun filmsAndOtherStreamsToo() {
        for ((interval, refs) in listOf(40_000L to 3, 41_708L to 4, 33_367L to 2, 16_683L to 4)) for (speed in listOf(0.95, 0.85, 0.75)) {
            val now = play(speed, interval, refs)
            println("Bildabstand $interval µs, jedes $refs. mit Bezug, Decoder $speed: $now")
            assertTrue("$interval/$refs/$speed: $now", now.worstUs < 10_000)
            if (speed >= 0.85) assertTrue("$interval/$refs/$speed: $now", now.longestGap <= 1)
        }
    }

    @Test
    fun aDecoderThatKeepsUpLosesNothing() {
        for (outputs in listOf(2, 3, 5, 8)) for (speed in listOf(1.05, 1.3, 3.0)) {
            val now = play(speed, outputs = outputs)
            println("Decoder $speed, $outputs fertige Bilder: $now")
            assertTrue("$speed/$outputs: $now", now.dropped <= 30)
            assertTrue("$speed/$outputs: $now", now.worstUs < 10_000)
        }
    }

    @Test
    fun afterAHiccupThePictureIsBackAtOnce() {
        // Das Gerät steht 300 ms: Eine Sekunde später ist nichts mehr davon übrig.
        for (speed in listOf(0.85, 1.05, 1.5)) {
            val now = play(speed, stallAt = 1_001, stallUs = 300_000, from = 1_060)
            println("Hänger, Decoder $speed: $now")
            assertTrue("$speed: $now", now.worstUs < 10_000)
            if (speed > 1) assertTrue("$speed: $now", now.dropped <= 30)
        }
    }

    @Test
    fun aLateStartIsMadeUp() {
        // Der Decoder bekommt seine ersten Daten erst, als das erste Bild schon dran wäre.
        for (speed in listOf(0.8, 1.05, 1.5)) {
            val now = play(speed, startUs = 0, from = 60)
            println("später Start, Decoder $speed: $now")
            assertTrue("$speed: $now", now.worstUs < 10_000)
        }
    }

    @Test
    fun withoutAMeasurementNothingIsDropped() {
        val keeper = LeadKeeper()
        keeper.offer(0)
        assertEquals(null, keeper.leadUs(0, 5_000_000, 0, 1f))
        assertTrue(!keeper.shouldDrop(0, 5_000_000, 0, 1f))
    }

    /** 1080i: Der Decoder nimmt 25 Bilder je Sekunde und gibt 50 heraus. */
    @Test
    fun twoPicturesFromOneCountOnce() {
        val keeper = LeadKeeper()
        keeper.fed(0, 0)
        for (i in 0 until 60) {
            keeper.offer(i * 40_000L)
            keeper.fed(i * 40_000L + 40_000, i * 40_000L)
            keeper.out(i * 40_000L, i * 40_000L + 15_000, waiting = false)
            keeper.out(i * 40_000L + 20_000, i * 40_000L + 35_000, waiting = false)
        }
        assertEquals(40_000L, keeper.costUs)
        assertEquals(1.0, keeper.speed!!, 0.01)
    }

    @Test
    fun pausesAreNotTheDecodersFault() {
        val keeper = LeadKeeper()
        var now = 0L
        keeper.fed(0, 0)
        for (i in 0 until 60) {
            keeper.offer(i * 20_000L)
            keeper.fed(i * 20_000L + 20_000, now)
            if (i == 30) {
                now += 60_000_000
                keeper.interrupt()
            }
            now += 10_000
            keeper.out(i * 20_000L, now, waiting = false)
        }
        assertEquals(10_000L, keeper.costUs)
    }

    /**
     * Beim Öffnen wartet der Ton, bis das erste Bild zu sehen ist, und solange steht der Decoder vor vollen Plätzen. Hat er danach kaum vorgelegt, zählte
     * das als Arbeit: Er sah zu langsam aus, und Bilder fielen ohne Not weg (Windows-Prüfung 01.01.2027).
     */
    @Test
    fun waitingForAFreePlaceIsNotWork() {
        for (threads in listOf(1, 4, 16)) for (after in listOf(3, 6, 12)) {
            val keeper = LeadKeeper()
            keeper.parallel = threads
            var now = 0L
            var next = 0
            repeat(threads) {
                keeper.offer(next * 40_000L)
                keeper.fed(next++ * 40_000L, now)
            }
            for (i in 0 until 60) {
                now += 10_000
                keeper.out(i * 40_000L, now, waiting = false, room = 6)
                if (i == after) {
                    now += 700_000
                    keeper.held(700_000, now)
                }
                keeper.offer(next * 40_000L)
                keeper.fed(next++ * 40_000L, now)
                val speed = keeper.speed ?: continue
                // Mit Threads steht es nach der Pause erst fest, wenn er neue gefüllt hat. Zu langsam ist er auch vorher nicht.
                assertTrue("$threads Threads, gewartet nach $after, Bild $i: Tempo $speed", speed > if (threads == 1 || i > after + 30) 1.5 else 0.98)
            }
        }
    }

    /**
     * Bezieht sich auch auf das mittlere B-Bild ein anderes, sind nach Auslassen alles Entbehrlichen immer zwei zugleich so weit: Zwischen ihnen vergeht
     * keine Zeit, davor die doppelte. Das Tempo mit Bezugsbildern allein ist trotzdem genau so hoch wie das, was der Decoder je Bild braucht.
     */
    @Test
    fun twoAtOnceTookTwiceAsLong() {
        for (ahead in listOf(false, true)) {
            val keeper = LeadKeeper()
            var now = 0L
            fun feed(group: Int) {
                // R4 R2 f1 f3: f fällt weg.
                for ((n, needed) in listOf(group * 4 to true, group * 4 - 2 to true, group * 4 - 3 to false, group * 4 - 1 to false)) {
                    keeper.offer(n * 20_000L)
                    keeper.kind(needed)
                    if (needed) keeper.fed(n * 20_000L, now, true) else keeper.dropped()
                }
            }
            feed(1)
            for (group in 1..60) {
                // Die nächsten hat er schon, er läuft nie leer.
                feed(group + 1)
                now += 2 * 48_000
                keeper.out((group * 4 - 2) * 20_000L, now, waiting = false)
                // Das zweite liegt zwei Bilder weiter vorn, das sieht leicht schon nach Warten aus.
                keeper.out(group * 4 * 20_000L, now, waiting = ahead)
            }
            assertEquals(48_000L, keeper.costUs)
            assertEquals("$ahead", 20.0 / (0.5 * 48), keeper.bestSpeed!!, 0.01)
        }
    }

    /**
     * Was für die Reihenfolge noch warten muss, gibt mancher Decoder erst heraus, wenn das nächste fertig ist. Mit dem war er schon fertig, aber die Zeit davor
     * gehört zum nächsten: Alle 30 ms kommt eins, also braucht er 30 ms je Bild und nicht 20.
     */
    @Test
    fun aPictureKeptForTheOrderTakesNoTimeAway() {
        for (stands in listOf(false, true)) {
            val keeper = LeadKeeper()
            var now = 0L
            fun feed(n: Int) {
                keeper.offer(n * 20_000L)
                keeper.kind(n % 2 == 0)
                keeper.fed(n * 20_000L, now, n % 2 == 0)
            }
            // R2 f1 R4 f3 R6 f5: Ist f1 fertig, kommt f1 heraus, ist R4 fertig, kommt R2.
            feed(2)
            feed(1)
            for (n in 1..120) {
                feed(if (n % 2 == 0) n + 1 else n + 3)
                now += 30_000
                if (stands && n % 10 == 0) {
                    // Zwischendurch stand er 50 ms, weil kein Platz war.
                    now += 50_000
                    keeper.held(50_000, now)
                }
                keeper.out(n * 20_000L, now, waiting = false)
            }
            assertEquals("$stands", 30_000.0, keeper.costUs.toDouble(), if (stands) 2_000.0 else 1.0)
            assertEquals("$stands", 20 / 30.0, keeper.speed!!, 0.05)
        }
    }

    /**
     * Galten Bezugsbilder einmal für zu teuer, sprang das Bild immer ein Schlüsselbild zu weit. Danach wartete der Decoder auf uns, und solange zählte nichts: Es
     * blieb dabei, jede zweite Sekunde stand das Bild. Auch wer wartet, braucht höchstens so lange, wie zwischen zwei Bildern vergeht.
     */
    @Test
    fun aTooHighCostIsCorrectedWhileWaiting() {
        val keeper = LeadKeeper()
        var now = 0L
        var n = 0
        fun feed(n: Int) {
            keeper.offer(n * 20_000L)
            keeper.kind(true)
            keeper.fed(n * 20_000L, now, true)
        }
        fun pictures(count: Int, each: Long, waiting: Boolean) = repeat(count) {
            // Eins hat er immer schon, er läuft nie leer.
            feed(n + 1)
            now += each
            keeper.out(n++ * 20_000L, now, waiting)
        }
        feed(0)
        pictures(40, 60_000, waiting = false)
        assertEquals(1 / 3.0, keeper.likelySpeed!!, 0.01)
        pictures(20, 30_000, waiting = true)
        // Eins hat er noch vor sich, dieses wäre das zweite.
        val took = 1_000_000 - keeper.leadUs(now + 1_000_000, now, now, 1f, needed = true)!!
        assertTrue("Vorhersage ${took / 1000} ms für zwei Bilder", took in 55_000..100_000)
    }

    /**
     * Hält die App so viele fertige Bilder zurück, wie der Decoder überhaupt hergibt, steht er. Dieser Halt ist keine Arbeit: Gezählt sah ein Decoder mit
     * 40 ms je Bild nach jedem Sprung aus wie einer mit 95, und das nächste Schlüsselbild galt als unerreichbar.
     */
    @Test
    fun aStandstillIsNotWork() {
        val keeper = LeadKeeper()
        var now = 0L
        var n = 0
        fun feed() {
            keeper.offer(n * 20_000L)
            keeper.kind(true)
            keeper.fed(n * 20_000L, now, true)
            // Er kommt nicht nach, das nächste fällt weg.
            keeper.dropped()
            n++
        }
        repeat(3) { feed() }
        for (i in 0 until 200) {
            // Jedes zehnte wird zurückgehalten, und er fängt erst 70 ms später mit dem nächsten an.
            now += if (i % 10 == 0 && i > 0) 110_000 else 40_000
            val back = i % 10 == 9
            keeper.out(i * 20_000L, now, waiting = back, earlyUs = if (back) 150_000 else 30_000, kept = if (back) 1 else 0)
            feed()
            if (i > 20) assertTrue("nach Bild $i: ${keeper.costUs / 1000} ms", keeper.costUs in 38_000..44_000)
        }
    }

    /**
     * Ist die Bildfläche voll, steckt im Abstand zum nächsten Bild auch das Warten. Zählte nur jeder kürzere, sank der Wert mit jedem Bild, denn mal geht es schneller,
     * mal langsamer: Ein Decoder mit 106 % galt für 129 %, bekam alle Bilder und fiel immer weiter zurück.
     */
    @Test
    fun aFullScreenDoesNotMakeItLookFaster() {
        val keeper = LeadKeeper()
        var now = 0L
        for (n in 0 until 400) {
            keeper.offer(n * 40_000L)
            keeper.kind(true)
            keeper.fed(n * 40_000L, now, true)
            if (n < 3) continue
            val full = n > 60
            now += if (!full) 38_000 else if (n % 2 == 0) 26_000 else 54_000
            keeper.out((n - 3) * 40_000L, now, waiting = false, earlyUs = if (full) 170_000 else 30_000)
            if (n > 20) assertEquals("nach Bild $n", 38_000.0, keeper.costUs.toDouble(), 1_500.0)
        }
        // Ist er wirklich schneller geworden, zeigt es der Mittelwert.
        for (n in 400 until 600) {
            keeper.offer(n * 40_000L)
            keeper.kind(true)
            keeper.fed(n * 40_000L, now, true)
            now += if (n % 2 == 0) 20_000 else 30_000
            keeper.out((n - 3) * 40_000L, now, waiting = false, earlyUs = 170_000)
        }
        assertTrue("${keeper.costUs}", keeper.costUs < 30_000)
    }

    /** Läuft die Uhr noch nicht, liegen die fertigen Bilder da und warten auf ihren Start, und der Decoder mit. Bei zwei Plätzen zählten so 176 ms als Arbeit. */
    @Test
    fun waitingForTheClockIsNotWork() {
        val keeper = LeadKeeper()
        var now = 0L
        fun feed(n: Int) {
            keeper.offer(n * 40_000L)
            keeper.kind(n % 2 == 0)
            keeper.fed(n * 40_000L, now, n % 2 == 0)
        }
        // R2 f1 R4 f3: Ein Paar ist zusammen fertig, nach zweimal 20 ms.
        for (n in listOf(2, 1, 4, 3)) feed(n)
        for (pair in 0 until 12) {
            now += if (pair == 2) 200_000 else 40_000
            // Bis dahin lief die Uhr nicht.
            val early = if (pair < 2) Long.MIN_VALUE else 30_000L
            keeper.out((pair * 2 + 1) * 40_000L, now, waiting = false, earlyUs = early)
            keeper.out((pair * 2 + 2) * 40_000L, now, waiting = false, earlyUs = if (pair < 2) early else early + 40_000)
            feed(pair * 2 + 6)
            feed(pair * 2 + 5)
            if (keeper.costUs > 0) assertEquals("nach Paar $pair", 20_000.0, keeper.costUs.toDouble(), 2_500.0)
        }
        assertEquals(20_000.0, keeper.costUs.toDouble(), 2_500.0)
    }

    /**
     * In einer schweren Szene kamen nur Bezugsbilder heraus, 60 ms jedes. Danach kommen alle, im Mittel nach 20 ms: Was ein Bezugsbild allein braucht, zeigt sich nicht
     * mehr. Die Vorhersage rechnete weiter mit 60 und hielt pünktliche Bilder für viel zu spät.
     */
    @Test
    fun theForecastForgetsAHardScene() {
        val keeper = LeadKeeper()
        var now = 0L
        var n = 0
        fun feed() {
            keeper.offer(n * 40_000L)
            keeper.kind(n % 2 == 0)
            keeper.fed(n * 40_000L, now, n % 2 == 0)
            n++
        }
        // Erst nur jedes zweite.
        repeat(40) {
            keeper.offer(n * 40_000L)
            keeper.kind(true)
            keeper.fed(n * 40_000L, now, true)
            keeper.offer((n + 1) * 40_000L)
            keeper.kind(false)
            keeper.dropped()
            if (it >= 2) {
                now += 60_000
                keeper.out((n - 4) * 40_000L, now, waiting = false)
            }
            n += 2
        }
        val first = n
        repeat(120) {
            feed()
            if (n - first < 4) return@repeat
            now += 20_000
            keeper.out((n - 4) * 40_000L, now, waiting = false)
        }
        assertEquals(20_000L, keeper.costUs)
        // Drei stecken noch in ihm, dieses wäre das vierte.
        val took = 1_000_000 - keeper.leadUs(now + 1_000_000, now, now, 1f, needed = true)!!
        assertTrue("Vorhersage ${took / 1000} ms für vier Bilder", took in 70_000..100_000)
    }

    /**
     * Beginnt eine schwere Szene, muss das nach ein paar Bildern feststehen und nicht erst, wenn der Durchschnitt über 48 es zeigt. Einzelne Hänger sind keine, und auch nicht,
     * wenn nach dem Auslassen nur noch Bezugsbilder übrig sind, die immer etwas mehr Arbeit machen.
     */
    @Test
    fun theStartOfAHardSceneIsNoticedAtOnce() {
        fun cost(after: (Int) -> Long, needed: (Int) -> Boolean = { it % 2 == 0 }): Long {
            val keeper = LeadKeeper()
            val random = java.util.Random(3)
            var now = 0L
            for (n in 0 until 92) {
                // Ab Bild 84 die neue Szene, drei steckten da schon in ihm.
                val k = n - 3
                keeper.offer(n * 20_000L)
                keeper.kind(needed(n))
                keeper.fed(n * 20_000L, now, needed(n))
                if (k < 0) continue
                now += ((if (k < 80) (if (needed(k)) 21_000 else 15_000) else after(k - 80)) * (0.85 + random.nextDouble() * 0.3)).toLong()
                keeper.out(k * 20_000L, now, waiting = false)
            }
            return keeper.costUs
        }
        // Neun Bilder, jedes braucht doppelt so lange.
        assertEquals(36_000.0, cost({ 36_000 }).toDouble(), 4_000.0)
        // Zwei Hänger, dazwischen alles wie vorher.
        assertEquals(18_000.0, cost({ if (it == 2 || it == 5) 100_000 else 18_000 }).toDouble(), 5_000.0)
        // Nur noch Bezugsbilder.
        assertEquals(18_500.0, cost({ 22_000 }, { it % 2 == 0 || it >= 80 }).toDouble(), 2_000.0)
    }

    /** Wer an mehreren Bildern zugleich arbeitet, stünde mit wenigen zum Teil still: Er bekommt so viele, wie er für volles Tempo braucht. Ein anderer nicht. */
    @Test
    fun theBrakeKnowsHowManyADecoderNeeds() {
        for ((together, most) in listOf(1 to 6..6, 9 to 11..16)) {
            val keeper = LeadKeeper()
            var now = 0L
            var n = 0
            val ready = ArrayDeque<Long>()
            val threads = LongArray(together)
            val inside = ArrayList<Int>()
            repeat(600) {
                while (ready.size < 16 && !keeper.enough(now, 1f)) {
                    keeper.offer(n * 20_000L)
                    keeper.kind(true)
                    keeper.fed(n++ * 20_000L, now, true)
                    keeper.dropped()
                    val thread = threads.indices.minBy { threads[it] }
                    threads[thread] = maxOf(now, threads[thread]) + 40_000L * together
                    ready += threads[thread]
                }
                if (it > 300) inside += ready.size
                now = maxOf(now, ready.removeFirst())
                keeper.out((n - ready.size - 1) * 20_000L, now, waiting = false, earlyUs = 0)
            }
            assertTrue("arbeitet an $together zugleich: ${inside.max()}", inside.max() in most)
        }
    }

    /**
     * Gerätetest 02.01. (`bild3`): Nach einem gezeigten Bild dauert das nächste 45 ms, nach einem ungezeigten 30. Fällt jedes dritte ungezeigt weg, sind es im Mittel 40, und der
     * Decoder galt für 50 % schnell. Sind seine Bilder zu sehen, schafft er 44. Läuft alles glatt, ist beides dasselbe.
     */
    @Test
    fun speedCountsWithPicturesThatAreShown() {
        fun measure(shownMs: Long, goneMs: Long, goneEvery: Int): Pair<Double, Double> {
            val keeper = LeadKeeper()
            var now = 0L
            for (n in 0 until 200) {
                val pts = n * 20_000L
                keeper.offer(pts)
                keeper.fed(pts, now)
                if (n < 4) continue
                val gone = goneEvery > 0 && (n - 1) % goneEvery == 0
                now += (if (gone) goneMs else shownMs) * 1_000
                keeper.out(pts - 80_000, now, waiting = false)
                if (goneEvery == 0 || n % goneEvery != 0) keeper.given()
            }
            return keeper.speed!! to keeper.showingSpeed!!
        }
        val (mixed, showing) = measure(shownMs = 45, goneMs = 30, goneEvery = 3)
        assertEquals(0.50, mixed, 0.01)
        assertEquals(0.444, showing, 0.01)
        val (all, same) = measure(shownMs = 16, goneMs = 16, goneEvery = 0)
        assertEquals(1.25, all, 0.01)
        assertEquals(1.25, same, 0.01)
        // Ohne ein einziges gezeigtes gibt es nichts Besseres als den Durchschnitt.
        val (onlyGone, unknown) = measure(shownMs = 30, goneMs = 30, goneEvery = 1)
        assertEquals(onlyGone, unknown, 0.0)
    }

    /**
     * So schickt ein Sender seine Bilder (Testkanal, „bild“): erst das spätere Bezugsbild, dann die davor. Ihr Abstand sind 20 ms, gerechnet wurden 21,3 bis 22,9. Jeder Decoder galt
     * damit für 6 bis 14 % schneller, als er ist. Zwei Halbbilder mit derselben Zeit zählen wie bisher einzeln.
     */
    @Test
    fun theSpacingDoesNotDependOnTheOrderOfThePictures() {
        val orders = mapOf(
            "der Reihe nach" to listOf(0), "jedes zweite voraus" to listOf(1, 0), "Dreiergruppen" to listOf(2, 0, 1), "Vierergruppen" to listOf(3, 1, 0, 2),
            "Achtergruppen" to listOf(7, 3, 1, 0, 2, 5, 4, 6),
        )
        for ((name, order) in orders) for (spacingUs in listOf(16_667L, 20_000L, 40_000L)) for (fields in 1..2) {
            val keeper = LeadKeeper()
            val wrong = ArrayList<String>()
            repeat(fields) { keeper.offer(0) }
            for (group in 0 until 60) for (at in order) repeat(fields) {
                keeper.offer((1 + group * order.size + at) * spacingUs)
                val seen = fields + group * order.size * fields + order.indexOf(at) * fields + it + 1
                val error = keeper.intervalUs * fields.toDouble() / spacingUs - 1
                // Die ersten acht Halbbilder einer Achtergruppe sind vier Zeiten mit lauter Lücken: Daraus ist der Abstand noch nicht zu lesen.
                if (seen < 16 && fields == 2) return@repeat
                if (keeper.intervalUs > 0 && kotlin.math.abs(error) > if (fields == 1) 0.001 else 0.03) wrong += "nach $seen: ${keeper.intervalUs}"
            }
            assertTrue("$name, $spacingUs µs, $fields je Zeit: $wrong", wrong.isEmpty())
        }
    }

    /** Stockt er jedes zwanzigste Mal 80 ms, gehört das dazu: Mit 45 ms je Bild und 4 im Mittel dafür schafft er 41 %, nicht 44. Was danach schneller kommt, auch. */
    @Test
    fun hangsCountForTheSpeed() {
        for (back in listOf(false, true)) {
            val keeper = LeadKeeper()
            var now = 0L
            val told = ArrayList<Double>()
            for (n in 0 until 1_000) {
                val pts = n * 20_000L
                keeper.offer(pts)
                keeper.fed(pts, now)
                if (n < 4) continue
                val gone = (n - 1) % 3 == 0
                now += (if (gone) 30_000L else 45_000L) + if (n % 20 == 0) 80_000 else if (back && n % 20 in 1..4) -20_000 else 0
                keeper.out(pts - 80_000, now, waiting = false)
                if (n % 3 != 0) keeper.given()
                if (n > 100) told += keeper.showingSpeed!!
            }
            assertEquals("holt danach auf: $back", if (back) 20.0 / 45 else 20.0 / 49, told.average(), 0.012)
        }
    }

    /**
     * Gerätetest 02.01. (`bild2`): 27 ms für ein Bild, und 13 mehr für jedes, das dabei auf dem Schirm erscheint. Abgegeben wird es 100 ms früher. Nach jedem Sprung sind das vier
     * oder fünf Bilder, bei denen noch keins erscheint: Die zählten als gezeigt, und das Zeigen schien fast nichts zu kosten.
     */
    @Test
    fun showingCostsWhenThePictureAppears() {
        val keeper = LeadKeeper()
        val appears = ArrayDeque<Long>()
        var now = 0L
        for (n in 0 until 400) {
            val pts = n * 20_000L
            keeper.offer(pts)
            keeper.kind(needed = true)
            keeper.fed(pts, now)
            if (n < 4) continue
            var ready = now + 27_000
            while (appears.isNotEmpty() && appears.first() + 10_000 <= ready) {
                appears.removeFirst()
                ready += 13_000
            }
            now = ready
            // Zwölf zeigt er, acht sind zu spät.
            val seen = n % 20 < 12
            keeper.out(pts - 80_000, now, waiting = false, earlyUs = if (seen) 100_000 else -50_000)
            if (seen) {
                keeper.given()
                appears.addLast(now + 100_000)
            }
        }
        assertEquals(27.0, keeper.hiddenCostUs / 1_000.0, 1.5)
        assertEquals(20.0 / 40, keeper.shownSpeed!!, 0.03)
        assertEquals(20.0 / 27, keeper.hiddenSpeed!!, 0.05)
    }

    /** Dieselben Zeiten, und jedes dritte fällt weg: Ohne Zeigen schafft er 30 ms je Bild. Kostet das Zeigen nichts, gibt es diesen Wert nicht. */
    @Test
    fun speedWithoutShowing() {
        fun measure(shownMs: Long, goneMs: Long): LeadKeeper {
            val keeper = LeadKeeper()
            var now = 0L
            for (n in 0 until 200) {
                val pts = n * 20_000L
                keeper.offer(pts)
                keeper.kind(needed = true)
                keeper.fed(pts, now)
                if (n < 4) continue
                now += (if ((n - 1) % 3 == 0) goneMs else shownMs) * 1_000
                keeper.out(pts - 80_000, now, waiting = false)
                if (n % 3 != 0) keeper.given()
            }
            return keeper
        }
        val keeper = measure(shownMs = 45, goneMs = 30)
        assertEquals(20.0 / 30, keeper.hiddenSpeed!!, 0.01)
        assertEquals(30_000.0, keeper.hiddenCostUs.toDouble(), 500.0)
        val even = measure(shownMs = 30, goneMs = 30)
        assertEquals(null, even.hiddenSpeed)
        assertEquals(even.neededCostUs, even.hiddenCostUs)
    }

    /**
     * Gleichmäßige Arbeit, jedes dreißigste Bild hängt 60 bis 120 ms, und die Zeit holt er danach wieder auf. Das ist keine schwere Szene. Ein- bis zweimal in 5 s galt es doch
     * dafür, und danach war er für eine bis drei Sekunden bis zu doppelt so teuer (Nachbau mit den Zeiten von `bild1`).
     */
    @Test
    fun aHangIsNoHardScene() {
        var worst = 0L
        for (seed in 1L..40L) {
            val random = java.util.Random(seed)
            val keeper = LeadKeeper()
            var now = 0L
            var owed = 0L
            for (n in 0 until 1_000) {
                val pts = n * 20_000L
                keeper.offer(pts)
                keeper.fed(pts, now)
                if (n < 4) continue
                var took = (30_000 * (0.6 + random.nextDouble() * 0.8)).toLong()
                val sooner = minOf(owed, took * 6 / 10)
                owed -= sooner
                took -= sooner
                if (random.nextInt(30) == 0) (60_000L + random.nextInt(60_000)).let {
                    took += it
                    owed += it
                }
                now += took
                keeper.out(pts - 80_000, now, waiting = false)
                if (n > 60) worst = maxOf(worst, keeper.costUs)
            }
        }
        println("höchstens ${worst / 1000} ms je Bild")
        assertTrue("galt für ${worst / 1000} statt 30 ms je Bild", worst < 42_000)
    }
}
