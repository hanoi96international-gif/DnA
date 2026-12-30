package de.ayutv.player.dna.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Um wie viel der Ton schneller oder langsamer spielen soll, damit jedes Bild mittig auf einem Bildwechsel des Displays liegt
 * (siehe DnaEngineCore.DisplaySync). Ohne Android-Klassen.
 *
 * Das klappt nur, wenn die Uhr mitläuft: Sie zählt die gespielten Proben, der Ton muss sie also wirklich schneller machen. Auf dem
 * Fire TV nahm die Tonausgabe das Tempo an, die Uhr blieb aber gleich (Kurzbericht 30.12.: „Ton an Bildwechsel“ stieg in jeder Sekunde
 * um 0,0025 %, von +0,15 % auf +0,29 % in einer Minute, die Lage der Bilder änderte sich nie). Der Regler drehte so immer weiter auf –
 * spielte der Ton dabei wirklich schneller, lief er dem Bild davon, ohne dass es jemand merkte. Deshalb wird jetzt nachgemessen
 * ([ignored]): Kommt vom verlangten Vorsprung bei der Uhr nichts an, bleibt der Ton im normalen Tempo.
 */
internal class SoundPace(private val maxRate: Double = MAX_RATE) {
    private var sumSin = 0.0
    private var sumCos = 0.0
    private var sumAhead = 0L
    private var count = 0
    private var lastMs = NONE
    private var integral = 0.0

    /** Was gerade gilt (0,001 = 0,1 % schneller). */
    var rate = 0.0
        private set

    /** Die Tonausgabe nimmt das Tempo an, die Uhr läuft aber nicht mit: Finger weg. */
    var ignored = false
        private set

    private class Check(val atMs: Long, val askedUs: Double, val aheadUs: Long)

    private val checks = ArrayDeque<Check>()
    private var askedUs = 0.0
    private var misses = 0

    /** Ein Bild: Lage zwischen zwei Bildwechseln (−0,5 … 0,5) und wie weit die Uhr der echten Zeit voraus ist (beliebiger Nullpunkt). */
    fun frame(phase: Double, aheadUs: Long) {
        sumSin += sin(2 * PI * phase)
        sumCos += cos(2 * PI * phase)
        sumAhead += aheadUs
        count++
    }

    /** Einmal je Sekunde das neue Tempo; null = noch nicht dran oder nichts zu ändern. [periodS] = Dauer eines Bildwechsels. */
    fun next(nowMs: Long, periodS: Double): Double? {
        if (lastMs != NONE && nowMs - lastMs < 1_000 || count < MIN_FRAMES) return null
        val sum = hypot(sumSin, sumCos) / count
        // Kreisförmig gemittelt: Lagen knapp vor und knapp nach einem halben Bildwechsel heben sich sonst auf.
        val error = atan2(sumSin, sumCos) / (2 * PI)
        val aheadUs = sumAhead / count
        if (lastMs != NONE) askedUs += rate * (nowMs - lastMs) * 1_000
        lastMs = nowMs
        sumSin = 0.0
        sumCos = 0.0
        sumAhead = 0L
        count = 0
        checkEffect(nowMs, aheadUs)
        if (ignored) return if (rate == 0.0) null else 0.0
        // Bildrate und Display passen nicht zusammen (25 Bilder/s auf 60 Hz): Die Bilder liegen überall, es gibt keine Mitte.
        if (periodS <= 0 || sum < MIN_AGREEMENT) return null
        // Bilder liegen nach dem Bildwechsel (error > 0): Uhr etwas schneller, damit sie früher fällig werden.
        integral = (integral + error * periodS / 120.0).coerceIn(-maxRate, maxRate)
        val wanted = (error * periodS / 10.0 + integral).coerceIn(-maxRate, maxRate)
        return wanted.takeIf { abs(it - rate) > 0.00002 }
    }

    /** Die Tonausgabe spielt jetzt mit [value]. */
    fun applied(value: Double) {
        rate = value
    }

    private fun checkEffect(nowMs: Long, aheadUs: Long) {
        val before = checks.lastOrNull()
        // Uhr gesprungen (Leerlauf, Abgleich von Hand verstellt): Der Vergleich beginnt neu.
        if (before != null && abs(aheadUs - before.aheadUs) > JUMP_US) checks.clear()
        checks.addLast(Check(nowMs, askedUs, aheadUs))
        while (nowMs - checks.first().atMs > WINDOW_MS) checks.removeFirst()
        val first = checks.first()
        val asked = askedUs - first.askedUs
        if (abs(asked) < ASKED_US) return
        if ((aheadUs - first.aheadUs) / asked < EFFECT) {
            if (++misses >= MISSES) ignored = true
        } else {
            misses = 0
            checks.clear()
        }
    }

    /** Angehalten, gepuffert, andere Tonausgabe: von vorn, im normalen Tempo. */
    fun reset() {
        sumSin = 0.0
        sumCos = 0.0
        sumAhead = 0L
        count = 0
        lastMs = NONE
        integral = 0.0
        rate = 0.0
        checks.clear()
        askedUs = 0.0
        misses = 0
        ignored = false
    }

    companion object {
        /** Höchstens so viel schneller/langsamer (0,3 %) – das hört niemand. */
        const val MAX_RATE = 0.003
        private const val NONE = Long.MIN_VALUE
        private const val MIN_FRAMES = 10
        /** So einig (0 … 1) müssen sich die Bilder einer Sekunde über ihre Lage sein. */
        private const val MIN_AGREEMENT = 0.5
        /**
         * Nachmessen, sobald in [WINDOW_MS] so viel Vorsprung verlangt war. Quarze gehen höchstens 0,02 % falsch (5 ms in 25 s): Das
         * allein sieht nie so aus, als käme nichts an.
         */
        private const val ASKED_US = 10_000.0
        private const val WINDOW_MS = 25_000L
        private const val EFFECT = 0.25
        private const val MISSES = 3
        /** Mehr als das je Sekunde kommt nicht vom Tempo (höchstens 3 ms), sondern von einem Sprung. */
        private const val JUMP_US = 8_000L
    }
}
