package de.ayutv.player.dna.engine

import kotlin.math.abs
import kotlin.math.round

/**
 * Filme an einem Display mit festen 50 Hz: Kinofilme haben 24 (23,976) Bilder je Sekunde, das geht in 50 nicht auf. Jedes Bild
 * stand deshalb zwei Bildwechsel, etwa jedes zwölfte drei – zweimal je Sekunde ein kleiner Ruck, bei Schwenks gut zu sehen. Mit
 * 25 Bildern/s steht jedes genau zwei. Fernsehsender und DVDs machen es in Europa seit jeher so: der ganze Film gut 4 % schneller,
 * hier bei gleicher Tonhöhe.
 */
internal object FilmPace {
    /** Nur für den Rundgang: Der Emulator hat 60 Hz. */
    @Volatile var testDisplayHz = 0f

    /** Tempo für einen Film mit [fps] Bildern/s an einem Display mit [displayHz]; 1 = nichts zu tun. */
    fun factor(fps: Float, displayHz: Float): Float {
        if (fps !in 23.9f..24.1f) return 1f
        // Nur Displays, auf denen 25 Bilder/s aufgehen (50, 100 Hz) – 24, 48, 60 und 120 Hz haben ihren eigenen Takt.
        val steps = displayHz / 25f
        if (steps < 1.9f || abs(steps - round(steps)) > 0.02f || round(steps).toInt() % 2 != 0) return 1f
        return if (fps < 23.99f) 25f * 1001 / 24_000 else 25f / 24
    }

    /**
     * Bildrate aus Zeitstempeln (µs, jeder einmal, beliebige Reihenfolge); 0 = noch zu wenige oder zu ungleichmäßig. Die letzten
     * zählen nicht: B-Bilder kommen erst nach dem Bild, vor dem sie gezeigt werden, dort sind noch Lücken. Früher zählten sie mit –
     * ein Film mit 25 Bildern/s kam so auf 24.
     */
    fun rateOf(timesUs: Collection<Long>, minFrames: Int): Float {
        if (timesUs.size < minFrames + REORDER) return 0f
        val sorted = timesUs.toLongArray().apply { sort() }
        val last = sorted.size - 1 - REORDER
        val span = sorted[last] - sorted[0]
        if (span <= 0) return 0f
        return (last * 1_000_000.0 / span).toFloat()
    }

    /** Übliche Rate nahe [fps]; 0 = keine. */
    fun nearest(fps: Float, live: Boolean): Float {
        // Live-Fernsehen sendet nie 24/48 fps (das sind Kinofilme): dort nur die Fernseh-Bildraten. 47,7 fps eines
        // Senders mit Halbbildern war in Wahrheit 50 – der Fernseher sollte auf 50 Hz, nicht 48.
        val candidates = if (live) LIVE_RATES else FILM_RATES
        val rounded = candidates.minBy { abs(it - fps) }
        return if (abs(rounded - fps) / rounded < (if (live) 0.06f else 0.015f)) rounded else 0f
    }

    /** So viele Bilder reichen für das Tempo, bevor der Ton beginnt. */
    const val EARLY_FRAMES = 20
    private const val REORDER = 8
    private val LIVE_RATES = listOf(25f, 29.97f, 30f, 50f, 59.94f, 60f)
    private val FILM_RATES = listOf(23.976f, 24f, 25f, 29.97f, 30f, 48f, 50f, 59.94f, 60f)
}
