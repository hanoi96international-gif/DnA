package de.ayutv.player.dna.engine

/**
 * Zuletzt berechnete Wiedergabestelle, für den Hauptthread weitergerechnet (siehe DnaEngineCore.positionUs). Reine Logik, ohne Gerät prüfbar.
 *
 * Stelle, Zeitpunkt, „läuft“ und Tempo gehören zusammen und werden in einem Stück veröffentlicht. Bis 0.75.1 waren es vier einzelne
 * Werte: Las der Hauptthread mittendrin, rechnete er die neue Stelle ab dem alten Zeitpunkt weiter, und die Anzeige sprang vor.
 *
 * Die Uhr fürs Bild geht beim Anhalten um die Zeit zurück, die der Ton zum Wiedereinsetzen braucht (bis 0,25 s, siehe [AudioPause]): Das Bild wartet so
 * auf ihn. Die Anzeige geht das nichts an. Bis 0.80.5 sprang sie mit, und mit ihr die Stelle, an der angehalten wurde (`keys` 01.01.: 252 ms zurück).
 */
internal class LastPosition {
    private class Value(val us: Long, val nanos: Long, val running: Boolean, val speed: Float) {
        fun at(nowNanos: Long): Long = if (running) us + ((nowNanos - nanos).coerceAtLeast(0) / 1000 * speed).toLong() else us
    }

    @Volatile private var value: Value? = null

    /** Die Uhr steht zur Zeit [nowNanos] auf [us]. Liegt sie ein Stück hinter der Anzeige, wartet diese, statt zurückzugehen. */
    fun note(us: Long, nowNanos: Long, running: Boolean, speed: Float) {
        val before = value
        if (before != null && !before.running && !running) return
        val aheadUs = if (before != null && running && speed > 0) before.at(nowNanos) - us else 0L
        value = if (aheadUs in 1..WAIT_MAX_US) Value(us + aheadUs, nowNanos + (aheadUs * 1000 / speed).toLong(), true, speed)
        else Value(us, nowNanos, running, speed)
    }

    fun clear() {
        value = null
    }

    /** Letzter Wert ohne Weiterrechnen (null = noch keiner). */
    fun known(): Long? = value?.us

    /** Weitergerechnet bis [nowNanos]; null = keiner da oder er läuft und ist älter als [maxAgeNs]. Steht die Uhr, gilt er, egal wie alt. */
    fun at(nowNanos: Long, maxAgeNs: Long = Long.MAX_VALUE): Long? =
        value?.takeIf { !it.running || nowNanos - it.nanos <= maxAgeNs }?.at(nowNanos)

    /** Ab [nowNanos] angehalten: Die Anzeige bleibt dort stehen, wo sie gerade war. */
    fun stop(nowNanos: Long, maxAgeNs: Long) {
        val v = value ?: return
        if (v.running) value = Value(at(nowNanos, maxAgeNs) ?: v.us, nowNanos, false, v.speed)
    }

    /** Ab [nowNanos] läuft es von derselben Stelle weiter. */
    fun go(nowNanos: Long) {
        val v = value ?: return
        if (!v.running) value = Value(v.us, nowNanos, true, v.speed)
    }

    private companion object {
        /** Weiter zurück ist ein Zeitsprung im Strom. */
        const val WAIT_MAX_US = 2 * AudioPause.MAX_DRAIN_US
    }
}
