package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dolby zum Durchreichen: Rahmen von 1536 Proben, 32 ms. */
class SoundTimesTest {
    private val rate = 48_000
    private val block = 1_536
    private val blockUs = 32_000L

    /** Was der Lautsprecher spielt: je Rahmen seine Zeit im Strom. */
    private class Output(val times: SoundTimes, val block: Int, val rate: Int) {
        val played = ArrayList<Long>()
        private var ms = 0L
        fun send(ptsUs: Long): Boolean {
            ms += 32
            return times.next(ptsUs, block, ms).also { if (it) played += ptsUs }
        }
        /** So weit liegt die Uhr neben dem Rahmen [i], wenn er zu hören ist (µs). */
        fun off(i: Int, first: Long): Long = first + i * block * 1_000_000L / rate + times.shiftAt(i.toLong() * block) - played[i]
    }

    private fun output(first: Long) = Output(SoundTimes(first, rate), block, rate)

    @Test
    fun aSteadyStreamIsLeftAlone() {
        val out = output(1_000_000)
        // Zeiten in 90 kHz gerundet.
        for (i in 0 until 1_000) assertTrue(out.send(1_000_000 + (i * blockUs * 9 / 100) * 100 / 9))
        assertEquals(0L, out.times.totalUs)
        assertEquals(0L, out.times.shiftAt(900L * block))
    }

    @Test
    fun lostFramesDoNotAddUp() {
        val out = output(0)
        // In zehn Minuten geht alle 20 s ein Rahmen verloren: ohne Ausgleich wäre der Ton am Ende fast eine Sekunde voraus.
        val lost = (1..29).map { it * 625 }.toSet()
        for (i in 0 until 18_750) if (i !in lost) out.send(i * blockUs)
        assertEquals("so viel fehlt", 29 * blockUs, out.times.totalUs)
        val worst = out.played.indices.maxOf { kotlin.math.abs(out.off(it, 0)) }
        assertTrue("Bild und Ton höchstens $worst µs auseinander", worst < 1_000)
    }

    @Test
    fun theClockMovesExactlyWhenTheGapIsHeard() {
        val out = output(0)
        for (i in 0 until 100) out.send(i * blockUs)
        // 400 ms Ton fehlen (neu verbunden).
        for (i in 0 until 100) out.send(3_600_000 + i * blockUs)
        assertEquals("vor der Lücke", 0L, out.times.shiftAt(100L * block - 1))
        assertEquals("ab der Lücke", 400_000L, out.times.shiftAt(100L * block))
    }

    @Test
    fun repeatedSoundIsLeftOut() {
        val out = output(0)
        for (i in 0 until 100) out.send(i * blockUs)
        // Nach dem Neuverbinden kommt die letzte Sekunde noch einmal.
        var skipped = 0
        for (i in 69 until 300) if (!out.send(i * blockUs)) skipped++
        assertEquals("zwei Rahmen gehen durch, bis es sicher ist", 29, skipped)
        val worst = (110 until out.played.size).maxOf { kotlin.math.abs(out.off(it, 0)) }
        assertTrue("$worst µs", worst < 1_000)
        assertEquals("danach geht es nahtlos weiter", 100 * blockUs, out.played[102])
    }

    @Test
    fun oneWrongTimeChangesNothing() {
        val out = output(0)
        for (i in 0 until 200) assertTrue(out.send(i * blockUs + if (i % 40 == 7) 90_000 else 0))
        assertEquals(0L, out.times.totalUs)
    }

    @Test
    fun jumpsAreLeftToTheSoundLoop() {
        val out = output(0)
        for (i in 0 until 20) out.send(i * blockUs)
        for (i in 0 until 20) assertTrue(out.send(3_600_000_000L + i * blockUs))
        assertEquals(0L, out.times.totalUs)
    }

    @Test
    fun timesThatNeverFitAreGivenUp() {
        val out = output(0)
        // Unsinnige Zeiten: jede Sekunde 100 ms weiter.
        for (i in 0 until 1_800) out.send(i * blockUs + i / 31 * 100_000L)
        assertTrue("${out.times.totalUs}", out.times.totalUs <= 3_100_000)
    }

    @Test
    fun unknownBlocksAreAlwaysPlayed() {
        val times = SoundTimes(0, rate)
        for (i in 0 until 20) assertTrue(times.next(i * 900_000L, 0, i.toLong()))
        assertFalse(times.shiftAt(1_000) != 0L)
    }
}
