package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wann eine stille Verbindung zum Sender als hängend gilt – nachgespielt in simulierter Zeit. */
class LiveSilenceTest {
    /**
     * Ein Sender: [content] sagt, bis zu welcher Sendezeit der Anbieter um die Zeit t liefern kann (ms). Neue Verbindungen
     * bekommen zuerst die letzten [burstMs]. Angekommen ist alles sofort; [hangs] = ab da liefert nur eine neue Verbindung wieder.
     */
    private class Station(val burstMs: Long, val hangs: Long = Long.MAX_VALUE, val content: (Long) -> Long)

    private class Outcome(val reconnects: List<Long>, val stalledMs: Long, val minReserveMs: Long)

    /** Spielt [seconds] mit einem Puffer von höchstens [bufferMs] ab, ein Schritt = 100 ms; [limit] entscheidet über die Geduld. */
    private fun watch(station: Station, seconds: Int, silence: LiveSilence = LiveSilence(), fixedMs: Long = 0): Outcome {
        val reconnects = ArrayList<Long>()
        var stalled = 0L
        var minReserve = Long.MAX_VALUE
        var received = 0L       // Sendezeit, bis zu der etwas da ist
        var played = -1L        // Sendezeit der Wiedergabe
        var connectedAt = 0L
        var firstData = true
        var hung = false
        silence.connected(0)
        for (t in 0L until seconds * 1000L step 100) {
            if (t < connectedAt) {
                // verbindet gerade
            } else {
                if (t >= station.hangs && !hung && reconnects.none { it >= station.hangs }) hung = true
                val until = if (hung) received else station.content(t)
                if (firstData && !hung || until > received) {
                    if (played < 0) played = until - station.burstMs
                    received = maxOf(received, until)
                    firstData = false
                    silence.data(t)
                }
                val reserve = if (played < 0) 0 else received - played
                val cut = if (fixedMs > 0) silence.silentMs(t) >= fixedMs else silence.hanging(t, reserve)
                if (cut) {
                    silence.cut(t)
                    reconnects += t
                    connectedAt = t + RECONNECT_MS
                    firstData = true
                    hung = false
                    silence.connected(connectedAt)
                }
            }
            if (played >= 0 && t >= START_MS) {
                if (received > played) played += 100 else stalled += 100
                if (t > 20_000) minReserve = minOf(minReserve, received - played)
            }
        }
        return Outcome(reconnects, stalled, minReserve)
    }

    /** Wie im Kurzbericht: Abschnitte von 10 s, beim Verbinden die letzten 18,7 s; verbunden wird [phase] ms nach einem Abschnitt. */
    private fun sections(phase: Long = 0, hangs: Long = Long.MAX_VALUE) =
        Station(burstMs = 18_700, hangs) { t -> 100_000 + (t + phase) / 10_000 * 10_000 }

    @Test
    fun sectionsOfTenSecondsStayConnected() {
        for (phase in 0L until 10_000 step 1_000) {
            val before = watch(sections(phase), seconds = 1_800, fixedMs = 6_000)
            assertTrue("so war es: ${before.reconnects.size}", before.reconnects.size > 100)
            val now = watch(sections(phase), seconds = 1_800)
            assertEquals("Phase $phase", emptyList<Long>(), now.reconnects)
            assertEquals(0, now.stalledMs)
            assertTrue("Vorrat ${now.minReserveMs}", now.minReserveMs > 6_000)
        }
    }

    /** Knapper Vorrat (nur ein Abschnitt beim Verbinden): Nach zwei Abbrüchen wird einmal abgewartet, danach ist Ruhe. */
    @Test
    fun learnsTheRhythmEvenWithLittleReserve() {
        val short = Station(burstMs = 8_000) { t -> 100_000 + t / 10_000 * 10_000 }
        val now = watch(short, seconds = 600)
        assertTrue("${now.reconnects}", now.reconnects.size <= 2)
        assertTrue("${now.reconnects}", now.reconnects.all { it < 30_000 })
    }

    /** Bleibt ein Sender mit Abschnitten wirklich hängen, wird rechtzeitig neu verbunden: Das Bild läuft durch. */
    @Test
    fun realHangIsBridgedWithSections() {
        for (hangs in listOf(3_000L, 8_000L, 12_500L, 19_900L, 47_000L, 55_000L, 312_000L)) {
            for (phase in listOf(0L, 3_000L, 7_000L)) {
                val now = watch(sections(phase, hangs), seconds = 900)
                assertEquals("ab $hangs, Phase $phase: ${now.reconnects}", 1, now.reconnects.size)
                assertEquals("ab $hangs, Phase $phase", 0, now.stalledMs)
            }
        }
    }

    /** Ein Sender, der laufend liefert und dann verstummt: wie früher nach 6 s neu verbinden. */
    @Test
    fun steadyStreamReconnectsAfterSixSeconds() {
        val now = watch(Station(15_000, hangs = 60_000) { t -> 100_000 + t }, seconds = 300)
        assertEquals(1, now.reconnects.size)
        assertTrue("${now.reconnects}", now.reconnects.single() - 60_000 in 5_800..6_300)
        assertEquals(0, now.stalledMs)
    }

    /** 4K in Abschnitten: Der erste Schwall lädt länger als 10 s und sieht aus wie ein fortlaufender Sender. */
    @Test
    fun longFirstBurstIsNotASteadyStream() {
        for (reserve in listOf(20_000L, 0L)) {
            val silence = LiveSilence()
            var t = 0L
            var cuts = 0
            while (t < 600_000) {
                silence.connected(t)
                // 13 s Schwall, danach alle 10 s ein Abschnitt, der 3 s lädt
                val burstEnd = t + 13_000
                while (t <= burstEnd) { silence.data(t); t += 100 }
                var cut = false
                while (!cut && t < 600_000) {
                    if ((t - burstEnd) % 10_000 in 7_000L..9_999L) silence.data(t)
                    cut = silence.hanging(t, reserve)
                    if (cut) { silence.cut(t); cuts++; t += RECONNECT_MS } else t += 100
                }
            }
            assertEquals("Vorrat $reserve", if (reserve > 0) 1 else 2, cuts)
        }
    }

    /** Ein fortlaufender Sender, der ab und zu wirklich hängt: jedes Mal nach 6 s neu verbinden. */
    @Test
    fun rareHangsOfASteadyStreamStayQuick() {
        val silence = LiveSilence()
        var t = 0L
        repeat(5) {
            silence.connected(t)
            val until = t + 120_000
            while (t < until) { silence.data(t); t += 100 }
            assertEquals(6_000, silence.limitMs(20_000))
            t += 6_000
            assertTrue(silence.hanging(t, 14_000))
            silence.cut(t)
            t += RECONNECT_MS
        }
    }

    /** Kein Vorrat (Sender startet gerade) oder nur die Antwort, keine Daten: nicht länger warten als früher. */
    @Test
    fun noPatienceWithoutReserve() {
        val silence = LiveSilence()
        silence.connected(0)
        assertTrue(!silence.hanging(5_900, 60_000) && silence.hanging(6_000, 60_000))
        silence.data(100)
        assertTrue(!silence.hanging(6_000, 0) && silence.hanging(6_100, 0))
        assertTrue(!silence.hanging(6_100, 9_000) && !silence.hanging(15_000, 9_000) && silence.hanging(15_100, 9_000))
    }

    /** Eine einzelne lange Pause prägt sich nicht für immer ein. */
    @Test
    fun oneLongPauseIsForgotten() {
        val silence = LiveSilence()
        silence.connected(0)
        var t = 0L
        silence.data(t)
        for (pause in listOf(1_000L, 3_000L, 13_000L) + List(5) { 4_000L }) {
            t += pause
            assertEquals(if (pause < 2_500) 0 else pause, silence.data(t))
            if (pause == 13_000L) assertEquals(15_000, silence.limitMs(60_000))
        }
        assertEquals(6_500, silence.limitMs(60_000))
    }

    private companion object {
        /** Bis der Player nach dem Start läuft, und wie lange Neuverbinden bis zu neuen Daten dauert (gemessen: 2,4–2,9 s). */
        const val START_MS = 1_500L
        const val RECONNECT_MS = 2_900L
    }

    /** Lehnte der Anbieter beim letzten Mal erst ab (Kurzbericht 24.12., Sky Sport: 8 s Standbild), beginnt das Neuverbinden früher. */
    @Test
    fun slowReconnectNeedsMoreReserve() {
        val silence = LiveSilence()
        fun flow(from: Long) { silence.connected(from); for (t in from..from + 5_000 step 500) silence.data(t) }
        flow(0)
        assertEquals("8 s Vorrat reichen zunächst zum Abwarten", 15_000, silence.limitMs(8_000))
        silence.reconnected(10_000)
        flow(20_000)
        assertEquals("8 s Vorrat reichen nicht mehr: gleich neu verbinden", 6_000, silence.limitMs(8_000))
        assertEquals(15_000, silence.limitMs(12_000))
        // Der nächste Sender weiß es schon.
        assertEquals(6_000, LiveSilence(reconnectMs = 10_000).run { connected(0); data(0); data(500); limitMs(8_000) })
        // Ging es wieder schnell, sinkt die Reserve.
        silence.reconnected(800)
        assertEquals(15_000, silence.limitMs(8_000))
    }

    /** War das Netz minutenlang weg, verlangt die App trotzdem höchstens 14 s Vorrat (der Puffer fasst rund 20 s). */
    @Test
    fun reserveStaysWithinTheBuffer() {
        val silence = LiveSilence(reconnectMs = 180_000)
        silence.connected(0); silence.data(0); silence.data(500)
        assertEquals(15_000, silence.limitMs(14_000))
        assertEquals(6_000, silence.limitMs(13_900))
    }
}
