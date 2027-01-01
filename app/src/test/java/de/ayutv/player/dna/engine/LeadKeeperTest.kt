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
}
