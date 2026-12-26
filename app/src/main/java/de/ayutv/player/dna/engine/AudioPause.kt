package de.ayutv.player.dna.engine

/**
 * Ton-Uhr über Anhalten und Weiterspielen der Tonausgabe (siehe DnaEngineCore.AudioClock). Reine Logik, ohne Gerät prüfbar.
 *
 * Rundgang 03.12. (rot, dna_engine: 96 Bilder in 5 s gezeigt, 137 verworfen): Nach jedem kurzen Ton-Halt zum Aufholen lag
 * das Bild 0,1–0,3 s später schon wieder über 120 ms hinter dem Ton – auch bei einem Decoder mit 100 % Echtzeit („Bild fällt
 * immer wieder 201 ms zurück“). Die drei Halte der Minute waren nach 3 s verbraucht, dazwischen wurden fertige Bilder als
 * „zu spät“ verworfen. Die Uhr sprang nach dem Weiterspielen vor:
 * - Angehalten stand sie beim letzten Zeitstempel der Tonausgabe, ohne die Zeit seitdem – ein Stück vor der Stelle, an der
 *   der Ton tatsächlich angehalten wurde.
 * - Die Tonausgabe spielt nach dem Anhalten noch, was sie schon übernommen hat; die Zeitstempel nach dem Weiterspielen
 *   zählen das mit (im Rundgang ~44 ms je Halt: in 5 s mit 585 ms Halt 91 % statt 88 % gespielt).
 * Das Bild holte so nur bis zu einer Stelle auf, die der Ton längst hinter sich hatte.
 *
 * Jetzt steht die Uhr an der hochgerechneten Stelle beim Anhalten plus dem Nachlauf der Tonausgabe. Den Nachlauf misst sie
 * nach jedem kurzen Anhalten selbst ([settleNs] nach dem Weiterspielen: Wo steht der Ton, wo stünde die Uhr ohne ihn?) – er
 * hängt vom Gerät und vom Ausgang ab und lässt sich vorab nicht erfragen. Negativ heißt: Der Ton setzt später wieder ein.
 * Einzelne Messungen streuen (Emulator: einmal 186 ms daneben); es gilt der Median der letzten drei, bei zweien die
 * kleinere.
 *
 * Angehalten ist ab dem Augenblick, in dem die Engine es sagt ([hold]), nicht erst, wenn die nächste Abfrage es bemerkt: Auf einem
 * beschäftigten Gerät liegen dazwischen Hunderte Millisekunden, und so weit lief die Stelle in der Pause noch weiter.
 */
internal class AudioPause(
    private val settleNs: Long = SETTLE_NS,
    private val maxPauseNs: Long = MAX_PAUSE_NS,
    private val maxDrainUs: Long = MAX_DRAIN_US,
) {
    /** Nachlauf der Tonausgabe nach dem Anhalten (µs), aus den letzten Messungen. */
    var drainUs = 0L
        private set

    /** Die letzten Messungen des Nachlaufs (µs), älteste zuerst. */
    val samples: List<Long> get() = history.toList()
    private val history = ArrayDeque<Long>()

    private var frozenUs = Long.MIN_VALUE
    private var drainAtPauseUs = 0L
    private var pausedNanos = 0L
    private var resumedNanos = 0L
    private var awaitingStamp = false
    private var learning = false
    private var underrunsAtResume = -1

    private class Hold(val from: Long) {
        /** Zeitpunkt des Weiterspielens, 0 = dauert an. */
        @Volatile var until = 0L
    }

    @Volatile private var hold: Hold? = null
    private var noticed: Hold? = null
    private var stopped = false

    /** Die Engine hält an ([nowNanos]) bzw. spielt weiter ([release]). Wartet auf nichts, darf vom Hauptthread kommen. */
    fun hold(nowNanos: Long) {
        if (hold?.until != 0L) hold = Hold(nowNanos)
    }

    fun release(nowNanos: Long) {
        hold?.let { if (it.until == 0L) it.until = nowNanos }
    }

    /**
     * Bei jeder Abfrage der Uhr: Läuft sie? Bemerkt Anhalten und Weiterspielen, auch einen ganzen Halt zwischen zwei Abfragen.
     * [outputPlays] = die Tonausgabe spielt; [positionAt] = hochgerechnete Stelle zu einem Zeitpunkt (null = unbekannt).
     */
    fun follow(outputPlays: Boolean, nowNanos: Long, speed: Float, underruns: () -> Int, positionAt: (Long) -> Long?): Boolean {
        val held = hold
        val until = held?.until ?: -1L
        var resumedAt = nowNanos
        fun stopAt(nanos: Long) {
            stopped = true
            pause(bridgeUs(nanos, speed) ?: positionAt(nanos), nanos)
        }
        if (held != null && held !== noticed) {
            noticed = held
            if (!stopped) {
                stopAt(held.from)
                if (until > 0L) resumedAt = until
            }
        }
        if (until == 0L || !outputPlays) {
            if (!stopped) stopAt(nowNanos)
            return false
        }
        if (stopped) {
            stopped = false
            resume(resumedAt, underruns())
        }
        return true
    }

    /** Messungen derselben Tonausgabe übernehmen (beim vorigen Strom). */
    fun preset(samples: List<Long>) {
        history.clear()
        samples.takeLast(HISTORY).forEach { history.addLast(it) }
        drainUs = combined()
    }

    private fun combined(): Long {
        val sorted = history.sorted()
        val value = when (sorted.size) {
            0 -> 0L
            1 -> sorted[0]
            2 -> if (kotlin.math.abs(sorted[0]) <= kotlin.math.abs(sorted[1])) sorted[0] else sorted[1]
            else -> sorted[sorted.size / 2]
        }
        return value.coerceIn(-maxDrainUs, maxDrainUs)
    }

    /** Tonausgabe angehalten; [positionUs] = Stelle der Uhr in diesem Moment, hochgerechnet (null = unbekannt). */
    fun pause(positionUs: Long?, nowNanos: Long) {
        frozenUs = positionUs ?: Long.MIN_VALUE
        drainAtPauseUs = drainUs
        pausedNanos = nowNanos
        awaitingStamp = false
        learning = false
    }

    /** Uhr, solange angehalten: die Stelle, an der der Ton weiterspielen wird. [retry]: Stelle, falls beim Anhalten unbekannt. */
    fun pausedUs(retry: () -> Long?): Long? {
        if (frozenUs == Long.MIN_VALUE) retry()?.let { frozenUs = it }
        return if (frozenUs == Long.MIN_VALUE) null else frozenUs + drainAtPauseUs
    }

    /** Tonausgabe spielt wieder (ab [nowNanos]); [underruns] = Leerläufe bisher (-1 = unbekannt). */
    fun resume(nowNanos: Long, underruns: Int) {
        resumedNanos = nowNanos
        awaitingStamp = true
        learning = frozenUs != Long.MIN_VALUE && nowNanos - pausedNanos <= maxPauseNs
        underrunsAtResume = underruns
    }

    /** Zeitstempel der Tonausgabe gelten erst, wenn sie nach diesem Zeitpunkt genommen wurden (0 = alle). */
    val stampsAfterNanos: Long get() = if (awaitingStamp) resumedNanos else 0L

    /** Ein frischer Zeitstempel ist da: ab jetzt gilt er. */
    fun freshStamp() {
        awaitingStamp = false
    }

    /** Bis zum ersten frischen Zeitstempel nach dem Weiterspielen: Uhr ab der Stelle beim Anhalten; sonst null. */
    fun bridgeUs(nowNanos: Long, speed: Float): Long? =
        if (awaitingStamp && frozenUs != Long.MIN_VALUE) expectedUs(nowNanos, speed) else null

    /** Ist jetzt die Messung des Nachlaufs fällig ([settle])? */
    fun settleDue(nowNanos: Long): Boolean = learning && !awaitingStamp && nowNanos - resumedNanos >= settleNs

    /**
     * Uhr laut Tonausgabe nach dem Weiterspielen ([actualUs]). Einmal, [settleNs] danach: den Abstand zur fortgezählten
     * Stelle beim Anhalten als Nachlauf übernehmen. Liefert den gemessenen Abstand (µs), sonst null.
     */
    fun settle(actualUs: Long, nowNanos: Long, speed: Float, underruns: Int): Long? {
        if (!settleDue(nowNanos)) return null
        learning = false
        // Leergelaufen: Der Ton stand zwischendurch – der Abstand sagt nichts über den Nachlauf.
        if (underruns >= 0 && underrunsAtResume >= 0 && underruns != underrunsAtResume) return null
        val jump = actualUs - expectedUs(nowNanos, speed)
        history.addLast((drainAtPauseUs + jump).coerceIn(-maxDrainUs, maxDrainUs))
        while (history.size > HISTORY) history.removeFirst()
        drainUs = combined()
        return jump
    }

    private fun expectedUs(nowNanos: Long, speed: Float): Long =
        frozenUs + drainAtPauseUs + ((nowNanos - resumedNanos).coerceAtLeast(0) / 1000 * speed).toLong()

    companion object {
        /** So lange nach dem Weiterspielen wird gemessen (die ersten Zeitstempel sind noch unruhig). */
        const val SETTLE_NS = 400_000_000L
        /** Nur kurzes Anhalten zählt (Halt zum Aufholen, kurzes Puffern); danach kann die Tonausgabe ruhen. */
        const val MAX_PAUSE_NS = 5_000_000_000L
        /** Mehr Nachlauf ist kein Nachlauf, sondern ein Fehler der Zeitstempel. */
        const val MAX_DRAIN_US = 250_000L
        /** So viele Messungen zählen. */
        const val HISTORY = 3
    }
}
