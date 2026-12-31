package de.ayutv.player.dna.engine

/**
 * Geglättete Ton-Uhr.
 *
 * Die Tonausgabe meldet ihre Position in Sprüngen (Android: Zeitstempel alle paar Millisekunden mit Unschärfe, Windows: in Schritten des
 * Tonausgangs). Bilder direkt danach getaktet stehen mal etwas zu lang, mal zu kurz – sichtbar als leichtes Ruckeln. Hier läuft die Uhr
 * gleichmäßig mit der echten Zeit und gleicht Abweichungen in kleinen Schritten aus; nur große Sprünge (Spulen, Neuanfang) werden sofort
 * übernommen.
 *
 * Bis 0.80.5 gab es das nur in der Android-Engine, unter Windows richteten sich die Bilder nach den rohen Schritten. Ohne Android-Klassen,
 * nicht synchronisiert (das macht der Aufrufer), Zeiten in µs.
 */
internal class SteadyClock(private val snapUs: Long = SNAP_US, private val steps: Int = STEPS) {
    private var us = NONE
    private var realUs = 0L

    /** Angehalten, anderes Tempo, andere Tonausgabe: beim nächsten Messwert neu beginnen. */
    fun reset() {
        us = NONE
    }

    /** Die Tonausgabe meldet [rawUs] zur echten Zeit [nowUs]; [speed] = Tempo der Wiedergabe. */
    fun next(rawUs: Long, nowUs: Long, speed: Float = 1f): Long {
        val predicted = if (us == NONE) rawUs else us + ((nowUs - realUs) * speed).toLong()
        val diff = rawUs - predicted
        us = if (kotlin.math.abs(diff) > snapUs) rawUs else predicted + diff / steps
        realUs = nowUs
        return us
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** Größere Abweichungen sofort übernehmen, kleinere über so viele Abfragen ausgleichen. */
        const val SNAP_US = 250_000L
        const val STEPS = 16
    }
}
