package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.FieldPairs.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Ein schneller Decoder, der fast nur auf einen freien Platz für sein nächstes fertiges Bild wartet, wie der von Windows: Gerade geöffnet stockt er ein paarmal, weil der Rechner
 * noch anderes zu tun hat. Solange kein Bild dadurch zu spät käme, fällt auch keins weg.
 */
class WaitingDecoderTest {
    private class Result(val dropped: List<Int>, val worstUs: Long, val costUs: Long)

    /** Ein Bild dauert [workUs], das wievielte mindestens [stallUs]. Halbbilder: Aus jedem Bild werden zwei, sechs haben Platz. */
    private fun play(workUs: Long = WORK_US, count: Int = 60, stallUs: (Int) -> Long): Result {
        val skip = LateSkip(Codec.H264.mime)
        val order = (0 until count / 3).flatMap { listOf(it * 3 + 3, it * 3 + 1, it * 3 + 2) }.let { listOf(0) + it }
        val ready = ArrayDeque<Long>()
        val dropped = ArrayList<Int>()
        // Das erste Bild ist zu sehen, der Ton beginnt 700 ms später.
        val soundUs = 700_000L
        var now = 0L
        var worst = Long.MIN_VALUE
        var held: Int? = null
        for ((at, n) in order.withIndex()) {
            val key = n % 30 == 0
            val needed = n % 3 == 0
            val data = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else if (needed) 0x41 else 0x01, 0, 0)
            if (skip.skip(n * FRAME_US, data, key, Part.WHOLE, possible = !key && now > soundUs, now - soundUs, now, 1f) { Long.MIN_VALUE }) {
                dropped += n
                continue
            }
            now += maxOf(workUs, stallUs(at))
            // Ein Bezugsbild gibt er erst heraus, wenn das nächste kommt.
            val out = if (needed) held.also { held = n } else n
            if (out == null) continue
            ready.removeAll { it <= now }
            skip.keeper.out(out * FRAME_US, now, waiting = ready.size >= ROOM - 1, screenUs = 0, room = ROOM)
            for (half in 0..1) {
                val due = soundUs + out * FRAME_US + half * FRAME_US / 2
                worst = maxOf(worst, now - due)
                ready.removeAll { it <= now }
                if (ready.size >= ROOM) {
                    val from = now
                    now = ready.first()
                    ready.removeFirst()
                    skip.keeper.held(now - from, now)
                }
                ready += due
            }
        }
        return Result(dropped, worst, skip.keeper.costUs)
    }

    /**
     * Er braucht 1 ms je Bild und stockt in der ersten Sekunde ein paarmal 20 bis 90 ms, dazwischen gehen mindestens zwei glatt. Zuerst zählte sein Warten als Arbeit: Gemessen waren 40 ms
     * je Bild, die Dauer eines Bildes, und mit ein paar Hängern galt er als zu langsam, obwohl er immer mehr als ein Bild voraus war.
     */
    @Test
    fun aFastDecoderThatStumblesLosesNothing() {
        var ahead = 0
        val wrong = ArrayList<String>()
        for (seed in 0 until 3_000L) {
            val random = Random(seed)
            val stalls = HashMap<Int, Long>()
            for (at in 1 until 20) if (at - 1 !in stalls && at - 2 !in stalls && random.nextInt(2) == 0) stalls[at] = 20_000L + random.nextInt(70_000)
            val result = play { stalls[it] ?: 0L }
            if (result.worstUs > -50_000) continue
            ahead++
            if (result.dropped.isNotEmpty()) wrong += "Anlauf $seed: ohne ${result.dropped}, immer ${-result.worstUs / 1000} ms voraus, ${result.costUs / 1000} ms je Bild"
        }
        println("Schneller Decoder mit Hängern: ${wrong.size} von $ahead Anläufen verlieren Bilder")
        assertTrue("nur $ahead Anläufe", ahead > 1_500)
        assertTrue("$wrong", wrong.isEmpty())
    }

    /** Gemessen wird, was er arbeitet, nicht, wie lange er auf einen Platz wartet. */
    @Test
    fun onlyItsWorkCounts() {
        for (ms in listOf(1L, 10L, 20L, 30L, 39L)) assertEquals("$ms ms je Bild", ms, play(ms * 1_000) { 0 }.costUs / 1_000)
    }

    /** Wird er zu langsam, nachdem er lange nur gewartet hat, kommt trotzdem kein Bild zu spät: Der Vorlauf reicht, bis es auffällt. */
    @Test
    fun aDecoderThatBecomesSlowIsNoticedInTime() {
        for (ms in listOf(42L, 50L, 60L)) {
            val result = play(2_000, 400) { if (it > 150) ms * 1_000 else 0 }
            println("Erst 2 ms je Bild, dann $ms: ohne ${result.dropped.size}, schlimmstens ${result.worstUs / 1000} ms")
            assertTrue("$ms ms je Bild: ${result.worstUs / 1000} ms zu spät", result.worstUs <= 0)
        }
    }

    private companion object {
        const val FRAME_US = 40_000L
        const val WORK_US = 1_000L
        const val ROOM = 6
    }
}
