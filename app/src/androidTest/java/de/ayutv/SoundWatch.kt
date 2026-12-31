package de.ayutv

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import de.ayutv.player.dna.engine.AudioStats
import java.io.File

/**
 * Sieht dem Ton-Faden vom ersten Ton an alle 40 ms zu. Läuft die Tonausgabe leer, steht danach im Protokoll, was in der Sekunde davor
 * war: wie viel Ton sie noch hatte, wo der Faden stand, ob er rechnete, schlief oder auf die Platte wartete (R, S, D laut Kernel) und wie
 * lange ihn die Speicherbereinigung anhielt. Nur mit Summen über ein ganzes Fenster ließ sich das nicht sagen (Lauf vom 31.12.).
 */
class SoundWatch(private val tag: String, private val name: String, private val stats: () -> AudioStats?) {
    private class Moment(val atMs: Long, val leftMs: Long?, val gcMs: Long, val place: String)

    @Volatile private var ended = false
    /** Leerläufe seit dem ersten Ton. */
    @Volatile var underruns = 0
        private set
    private val supply = ArrayList<Long>()
    private var sound: Thread? = null
    private var stat: File? = null
    private val gcAtStart = gc("art.gc.blocking-gc-time")
    private val worker = Thread({ watch() }, "ton-blick").apply { start() }

    fun end() {
        ended = true
        worker.join(2_000)
        Log.i(tag, "$name Vorrat vom ersten Ton an, alle 2 s: ${supply.joinToString(" ") { "%.1f".format(java.util.Locale.GERMANY, it / 1000.0) }} s")
        Log.i(tag, "$name ab dem ersten Ton: leer $underruns×, Speicherbereinigung hielt Fäden ${gc("art.gc.blocking-gc-time") - gcAtStart} ms an, " +
            "${gc("art.gc.gc-count")} Bereinigungen seit App-Start")
    }

    private fun gc(stat: String): Long = Debug.getRuntimeStat(stat)?.toLongOrNull() ?: 0L

    private fun place(): String {
        // Nur suchen, wenn es ihn neu gibt: Alle Stapel zu lesen hielte jedes Mal alle Fäden an.
        val thread = sound?.takeIf { it.isAlive } ?: find() ?: return "kein Ton-Faden"
        val kernel = runCatching { stat?.readText() }.getOrNull()?.substringAfterLast(") ")?.take(1)
        val at = thread.stackTrace.take(3).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        return "$kernel ${thread.state} $at"
    }

    private fun find(): Thread? {
        val all = arrayOfNulls<Thread>(Thread.activeCount() + 20)
        val thread = all.take(Thread.enumerate(all)).firstOrNull { it?.name == THREAD }
        sound = thread
        stat = File("/proc/self/task").list().orEmpty().map { File("/proc/self/task/$it/stat") }.lastOrNull { f -> runCatching { "($THREAD)" in f.readText() }.getOrDefault(false) }
        return thread
    }

    /** Geschriebener Ton, den die Tonausgabe laut ihrem Zeitstempel noch nicht gespielt hat. */
    private fun left(s: AudioStats): Long? {
        if (s.stampFrames < 0) return null
        val played = s.stampFrames + (System.nanoTime() - s.stampNanos) / 1e9 * s.rate * s.speed
        return ((s.writtenFrames - played) * 1000 / s.rate).toLong()
    }

    private fun watch() {
        val last = ArrayDeque<Moment>()
        var soundSince = 0L
        var count = -1
        var logged = 0
        while (!ended) {
            val s = stats()
            if (s != null) {
                val now = SystemClock.elapsedRealtime()
                if (soundSince == 0L) soundSince = now
                if (now - soundSince >= supply.size * 2_000L) supply += s.inputAheadMs
                last += Moment(now - soundSince, left(s), gc("art.gc.blocking-gc-time") - gcAtStart, place())
                if (last.size > 25) last.removeFirst()
                // Neue Tonausgabe (anderes Tempo): Ihr Zähler beginnt von vorn.
                if (count >= 0 && s.underruns > count) {
                    underruns += s.underruns - count
                    if (logged++ < MOST_LOGGED) {
                        Log.i(tag, "$name leer nach ${now - soundSince} ms (+${s.underruns - count}):")
                        last.forEach { Log.i(tag, "    ${it.atMs} ms: noch ${it.leftMs ?: "?"} ms Ton, Bereinigung ${it.gcMs} ms, ${it.place}") }
                        last.clear()
                    }
                }
                count = s.underruns
            }
            Thread.sleep(40)
        }
    }

    private companion object {
        const val THREAD = "dna-audio"
        const val MOST_LOGGED = 6
    }
}
