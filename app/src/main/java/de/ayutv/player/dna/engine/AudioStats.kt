package de.ayutv.player.dna.engine

import kotlin.math.abs

/**
 * Messwerte des Tonwegs, fortlaufend gezählt (aussagekräftig ist der Unterschied zweier Stände, siehe [since]). Damit lässt
 * sich trennen, ob die Tonausgabe selbst langsamer als die echte Zeit spielt – sie ist voll und läuft nie leer, die Uhr
 * folgt ihr zu Recht – oder ob die Engine zu wenig Ton liefert bzw. die Uhr anhält.
 *
 * Anlass: Rundgänge 22.11.–02.12. – im Emulator unter Last lief die Ton-Uhr oft nur mit 54–75 % der echten Zeit. Lag sie
 * unter 0,6, nahm die Engine die Uhr ohne Ton (grün), sonst folgte sie dem Ton („Uhr läuft nicht: 3319 ms in 5 s“, rot).
 * Woran es lag (Tonausgabe oder Engine), ließ sich aus dem Protokoll nicht sagen.
 */
class AudioStats(
    /** Abtastrate der PCM-Tonausgabe. */
    val rate: Int,
    /** In die Tonausgabe geschriebene Proben (Frames). */
    val writtenFrames: Long,
    /** Laut Zeitstempel der Tonausgabe gespielte Proben (-1 = kein Zeitstempel) und wann ([System.nanoTime]). */
    val stampFrames: Long,
    val stampNanos: Long,
    /** Wie oft die Tonausgabe leerlief (-1 = unbekannt, vor Android 7). */
    val underruns: Int,
    /** So lange wartete der Ton-Thread, weil die laufende Tonausgabe voll war (ms). */
    val sinkFullMs: Long,
    /** So lange wartete der Ton-Thread auf einen freien Eingang des Ton-Decoders (ms). */
    val decoderWaitMs: Long,
    /** Uhr von der Engine selbst angehalten (Puffern, Halt zum Aufholen), ms. */
    val heldMs: Long,
    /** Die Uhr richtet sich nach dem Ton (nicht verworfen, nicht ohne Ton). */
    val followsAudio: Boolean,
    /** Tatsächliches Tempo (gewählt × Live-Ausgleich). */
    val speed: Float,
    /** Ton-Vorrat (Eingang) über die Uhr hinaus, ms. */
    val inputAheadMs: Long,
) {
    /** Was zwischen [earlier] und diesem Stand geschah; [wallMs] = echte Zeit dazwischen. Null, wenn nicht vergleichbar. */
    fun since(earlier: AudioStats, wallMs: Long): AudioWindow? {
        if (rate <= 0 || earlier.rate != rate || wallMs <= 0) return null
        val played = if (earlier.stampFrames >= 0 && stampFrames >= earlier.stampFrames && stampNanos > earlier.stampNanos) {
            (stampFrames - earlier.stampFrames).toDouble() / rate * 1e9 / (stampNanos - earlier.stampNanos)
        } else null
        return AudioWindow(
            played = played,
            written = (writtenFrames - earlier.writtenFrames).toDouble() / rate * 1000 / wallMs,
            underruns = if (underruns >= 0 && earlier.underruns >= 0) underruns - earlier.underruns else null,
            sinkFullMs = sinkFullMs - earlier.sinkFullMs,
            decoderWaitMs = decoderWaitMs - earlier.decoderWaitMs,
            heldMs = heldMs - earlier.heldMs,
            followsAudio = earlier.followsAudio && followsAudio,
            normalSpeed = earlier.speed == 1f && speed == 1f,
            inputAheadMs = inputAheadMs,
            wallMs = wallMs,
        )
    }
}

/** Tonweg in einem Messfenster (siehe [AudioStats.since]); Tempi als Anteil der echten Zeit (1.0 = Echtzeit). */
class AudioWindow(
    /** Tempo der Tonausgabe laut ihren Zeitstempeln; null = nicht messbar. */
    val played: Double?,
    /** So viel Ton schrieb die Engine in die Tonausgabe. */
    val written: Double,
    /** So oft lief die Tonausgabe leer; null = unbekannt. */
    val underruns: Int?,
    val sinkFullMs: Long,
    val decoderWaitMs: Long,
    val heldMs: Long,
    /** Die Uhr folgte durchgehend dem Ton. */
    val followsAudio: Boolean,
    val normalSpeed: Boolean,
    val inputAheadMs: Long,
    val wallMs: Long,
) {
    /** Die Engine bremste die Uhr nicht: folgte durchgehend dem Ton, lief nie leer, hielt nicht an, normales Tempo. */
    val engineClean: Boolean get() = followsAudio && underruns == 0 && heldMs == 0L && normalSpeed

    /**
     * Tempo einer Tonausgabe, die selbst langsamer als die echte Zeit spielt (0,5–0,9), während die Engine nicht bremste
     * ([engineClean]); sonst null. Dann folgt die Uhr ihr zu Recht: Bild und Ton bleiben zusammen.
     */
    val slowOutput: Double? get() = played?.takeIf { engineClean && it in SLOW_MIN..SLOW_MAX }

    /** Lief die Uhr ([advancedMs] in [windowMs]) genau im Takt einer langsamen Tonausgabe ([slowOutput])? */
    fun clockFollowsSlowOutput(advancedMs: Long, windowMs: Long): Boolean =
        slowOutput?.let { abs(advancedMs - it * windowMs) <= FOLLOW_TOLERANCE_MS } == true

    override fun toString(): String =
        "played=${played?.let { "${(it * 100).toInt()}%" } ?: "?"} written=${(written * 100).toInt()}% " +
            "underruns=${underruns?.let { "+$it" } ?: "?"} sink_full=${sinkFullMs}ms decoder_wait=${decoderWaitMs}ms " +
            "held=${heldMs}ms follows_audio=$followsAudio normal_speed=$normalSpeed input_ahead=${inputAheadMs}ms window=${wallMs}ms"

    companion object {
        private const val SLOW_MIN = 0.5
        private const val SLOW_MAX = 0.9
        private const val FOLLOW_TOLERANCE_MS = 400.0
    }
}
