package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Der Ton-Faden mit einem Decoder, der nicht mitkommt: Der eigene muss ihn ablösen, solange noch Ton bereitliegt. */
class AudioDecoderWatchTest {
    private val rate = 48_000
    private val packetMs = 1024 * 1000.0 / rate

    private class Outcome(val atMs: Long?, val leftMs: Long, val pace: Double, val dry: Boolean)

    /**
     * Die Tonausgabe fasst [roomMs] und spielt los, wenn sie mit [startMs] Ton gefüllt ist (wie Android). [decodeMs]: so lange braucht der Decoder für ein Paket,
     * abhängig von der Zeit; [otherMs]: so lange ist der Ton-Faden je Paket anders beschäftigt.
     */
    private fun play(seconds: Int, speed: Float = 1f, otherMs: (Long) -> Double = { 0.0 }, startMs: Double = 250.0, roomMs: Double = 750.0, decodeMs: (Long) -> Double): Outcome {
        val watch = AudioDecoderWatch()
        var now = 1_000.0
        var frames = 0L
        var waited = 0.0
        var full = 0.0
        var left = 0.0
        var rolling = false
        var dry = false
        fun pass(ms: Double) {
            now += ms
            if (!rolling) return
            left -= ms * speed
            if (left < 0) { dry = true; left = 0.0 }
        }
        while (now < 1_000 + seconds * 1_000) {
            val t = (now - 1_000).toLong()
            decodeMs(t).let { waited += it; pass(it) }
            pass(otherMs(t))
            val room = if (rolling) roomMs else startMs
            if (left + packetMs > room) {
                rolling = true
                val wait = (left + packetMs - room).coerceAtLeast(5.0) / speed
                full += wait
                pass(wait)
            }
            left += packetMs
            frames += 1024
            val pace = watch.check(now.toLong(), frames, rate, speed, waited.toLong(), full.toLong(), left.toLong())
            if (pace != null) return Outcome((now - 1_000).toLong(), left.toLong(), pace, dry)
        }
        return Outcome(null, left.toLong(), 0.0, dry)
    }

    @Test
    fun aDecoderThatKeepsUpStays() {
        assertNull(play(30) { 3.0 }.atMs)
        // Gerade noch schnell genug, und am Anfang muss er die Tonausgabe erst füllen.
        assertNull(play(30) { 19.0 }.atMs)
    }

    /** Gerätetest 01.01.: 33, 78 und 88 %. Bis 0.80.5 dauerte es 3,2 und 6,3 s, und 88 % blieb unbemerkt. */
    @Test
    fun aSlowOneIsReplacedBeforeTheSoundEverStops() {
        for (pace in listOf(0.33, 0.59, 0.78, 0.88, 0.95)) {
            val out = play(60) { packetMs / pace }
            assertNotNull("$pace: nicht bemerkt", out.atMs)
            // Füllen dauert mindestens 250 ms, gemessen wird danach noch einmal so lange.
            assertTrue("$pace: erst nach ${out.atMs} ms", out.atMs!! < 600)
            assertTrue("$pace: schon leer", !out.dry)
            assertEquals(pace, out.pace, 0.08)
        }
    }

    /** Erst lief alles, dann beginnt das Gerät etwas anderes: Die volle Tonausgabe überbrückt, aber nicht für immer. */
    @Test
    fun oneThatBecomesSlowIsReplacedWhileSoundIsLeft() {
        for (pace in listOf(0.2, 0.5, 0.88)) {
            val out = play(120) { t -> if (t < 10_000) 3.0 else packetMs / pace }
            assertNotNull("$pace: nicht bemerkt", out.atMs)
            assertTrue("$pace: schon leer", !out.dry)
            assertTrue("$pace: nur noch ${out.leftMs} ms", out.leftMs in 150..AudioDecoderWatch.RESERVE_MS)
        }
    }

    @Test
    fun aShortStumbleIsForgiven() {
        // 400 ms lang kommt nichts, die volle Tonausgabe reicht dafür.
        assertNull(play(30) { t -> if (t in 10_000..10_020) 400.0 else 3.0 }.atMs)
    }

    /** Der Ton-Faden selbst kommt nicht an die Reihe, oder das Netz liefert nicht: Ein anderer Decoder hülfe nicht. */
    @Test
    fun whatTheDecoderIsNotToBlameFor() {
        assertNull(play(30, otherMs = { 30.0 }) { 2.0 }.atMs)
    }

    @Test
    fun speedCounts() {
        // Doppeltes Tempo: Er braucht 15 ms für 21 ms Ton, gespielt sind sie in 11 ms.
        assertNotNull(play(30, speed = 2f) { 15.0 }.atMs)
        assertNull(play(30, speed = 1f) { 15.0 }.atMs)
        assertNull(play(30, speed = 0.5f) { 30.0 }.atMs)
    }

    @Test
    fun aPauseBeginsANewMeasurement() {
        val watch = AudioDecoderWatch()
        assertNull(watch.check(1_000, 0, rate, 1f, 0, 0, 100))
        watch.reset()
        // Eine halbe Minute später: Die Pause zählt nicht als fehlender Ton.
        assertNull(watch.check(31_000, 1_024, rate, 1f, 25_000, 0, 100))
        assertNull(watch.check(31_020, 2_048, rate, 1f, 25_003, 0, 100))
    }
}
