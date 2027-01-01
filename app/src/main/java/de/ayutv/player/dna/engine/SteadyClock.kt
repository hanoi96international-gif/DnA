package de.ayutv.player.dna.engine

/**
 * Geglättete Ton-Uhr.
 *
 * Die Tonausgabe meldet ihre Position in Sprüngen (Android: Zeitstempel alle paar Millisekunden mit Unschärfe, Windows: in Schritten des
 * Tonausgangs). Bilder direkt danach getaktet stehen mal etwas zu lang, mal zu kurz – sichtbar als leichtes Ruckeln. Hier läuft die Uhr
 * gleichmäßig mit der echten Zeit und gleicht Abweichungen in kleinen Schritten aus; nur große Sprünge (Spulen, Neuanfang) werden sofort
 * übernommen. Ausgeglichen wird nach vergangener Zeit, nicht je Abfrage: Sonst folgte die Uhr den Schritten der Tonausgabe umso genauer, je
 * öfter jemand fragt – und kurz vor jedem Bild wird sehr oft gefragt.
 *
 * Bis 0.80.5 gab es das nur in der Android-Engine, unter Windows richteten sich die Bilder nach den rohen Schritten. Ohne Android-Klassen,
 * nicht synchronisiert (das macht der Aufrufer), Zeiten in µs.
 */
internal class SteadyClock(private val snapUs: Long = SNAP_US, private val overUs: Long = OVER_US) {
    private var us = 0.0
    private var known = false
    private var realUs = 0L

    /** Angehalten, anderes Tempo, andere Tonausgabe: beim nächsten Messwert neu beginnen. */
    fun reset() {
        known = false
    }

    /** Ab jetzt gelten alle Messwerte um [byUs] verschoben: gleichmäßig weiter, nur an der neuen Stelle. */
    fun move(byUs: Long) {
        us += byUs
    }

    /** Die Tonausgabe meldet [rawUs] zur echten Zeit [nowUs]; [speed] = Tempo der Wiedergabe. */
    fun next(rawUs: Long, nowUs: Long, speed: Float = 1f): Long {
        val passedUs = (nowUs - realUs).coerceAtLeast(0)
        val predicted = us + passedUs * speed
        val diff = rawUs - predicted
        us = if (!known || kotlin.math.abs(diff) > snapUs) rawUs.toDouble() else predicted + diff * minOf(1.0, passedUs.toDouble() / overUs)
        known = true
        realUs = nowUs
        return us.toLong()
    }

    private companion object {
        /** Größere Abweichungen sofort übernehmen, kleinere über diese Zeit ausgleichen. */
        const val SNAP_US = 250_000L
        const val OVER_US = 200_000L
    }
}
