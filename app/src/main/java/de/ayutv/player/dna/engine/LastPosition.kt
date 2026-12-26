package de.ayutv.player.dna.engine

/**
 * Zuletzt berechnete Wiedergabestelle, für den Hauptthread weitergerechnet (siehe DnaEngineCore.positionUs). Reine Logik, ohne Gerät prüfbar.
 *
 * Stelle, Zeitpunkt, „läuft“ und Tempo gehören zusammen und werden in einem Stück veröffentlicht. Bis 0.75.2 waren es vier einzelne
 * Werte: Las der Hauptthread mittendrin, rechnete er die neue Stelle ab dem alten Zeitpunkt weiter, und die Anzeige sprang vor.
 */
internal class LastPosition {
    private class Value(val us: Long, val nanos: Long, val running: Boolean, val speed: Float) {
        fun at(nowNanos: Long): Long = if (running) us + ((nowNanos - nanos).coerceAtLeast(0) / 1000 * speed).toLong() else us
    }

    @Volatile private var value: Value? = null

    fun note(us: Long, nowNanos: Long, running: Boolean, speed: Float) {
        value = Value(us, nowNanos, running, speed)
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
}
