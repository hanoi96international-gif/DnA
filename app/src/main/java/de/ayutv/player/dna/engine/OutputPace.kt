package de.ayutv.player.dna.engine

import kotlin.math.abs

/**
 * Läuft die Tonausgabe gerade im Takt? Nach ihr richtet sich die Uhr, und solange sie mal zu langsam und mal zu schnell spielt, kommt das Bild nicht mit, und der Ton
 * ist auch nicht heil.
 *
 * Auf einem überlasteten Gerät begann sie mit 30 bis 60 % der echten Zeit und holte danach mit 130 bis 180 % auf, wobei Android den Ton zum Teil wegwarf („pcm_write was late,
 * dropping 22131 us of audio“). Lief in dieser Zeit schon der erste Ton, musste der Decoder fast doppelt so schnell sein wie sonst: 10 statt 21 Bilder in der ersten Sekunde
 * (Gerätetest `bild2`, 02.01.). Jetzt bleibt es so lange still. Läuft sie von Anfang an im Takt, wartet niemand.
 *
 * Reine Logik, nicht synchronisiert.
 */
internal class OutputPace {
    private val readings = ArrayDeque<Pair<Long, Long>>()
    private var firstUs = NONE
    private var firstPlayedUs = 0L
    private var unevenUs = NONE

    /** Angehalten, oder die Uhr wurde neu gestellt: von vorn. */
    fun reset() {
        readings.clear()
        firstUs = NONE
        unevenUs = NONE
    }

    /** Um [nowUs] sind [playedUs] zu hören gewesen, seit sie läuft. false = sie ist noch nicht im Takt. */
    fun steady(nowUs: Long, playedUs: Long): Boolean {
        if (firstUs == NONE) {
            firstUs = nowUs
            firstPlayedUs = playedUs
        }
        readings.addLast(nowUs to playedUs)
        while (readings.size > 2 && nowUs - readings[1].first >= WINDOW_US) readings.removeFirst()
        val (fromUs, fromPlayedUs) = readings.first()
        val tookUs = nowUs - fromUs
        if (tookUs >= WINDOW_US && abs(playedUs - fromPlayedUs - tookUs) > tookUs * OFF) unevenUs = nowUs
        if (unevenUs == NONE) return true
        // Fehlt noch etwas, holt sie es meist noch auf.
        val behindUs = (nowUs - firstUs) - (playedUs - firstPlayedUs)
        return nowUs - unevenUs >= if (behindUs > BEHIND_US) CALM_BEHIND_US else CALM_US
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** Gemeldet wird in Stücken von gut 20 ms: Kürzer wäre das Ergebnis Zufall. */
        const val WINDOW_US = 200_000L
        /** So weit neben dem Takt zählt. */
        const val OFF = 0.35
        /** So lange muss es danach gut gehen. */
        const val CALM_US = 300_000L
        const val CALM_BEHIND_US = 600_000L
        const val BEHIND_US = 120_000L
    }
}
