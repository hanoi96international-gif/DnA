package de.ayutv.player.dna.engine

/**
 * Ein fertiges Bild liegt Sekunden neben der Uhr (Live): Springt der Sender in der Zeit (Neuverbinden, Werbeeinblendung), oder kommt nur
 * der Decoder nicht nach? Nur beim Sprung beginnt die Uhr neu ab diesem Bild.
 *
 * Bis 0.75.1 galt jeder Rückstand über drei Sekunden als Sprung. Auf einem langsamen Gerät (gebremster Rundgang 26.12., dna_engine) stellte
 * das Bild die Uhr zurück, der Ton warf deshalb seine Ausgabe weg, fing mit den nächsten Proben neu an und stellte die Uhr wieder vor – das
 * Bild lag sofort erneut drei Sekunden zurück. So ging es im Kreis: in 5 s 22 s Ton verbraucht und fast nichts davon gespielt, kein
 * einziges Bild gezeigt, die Stelle bis an Live vorgelaufen.
 */
internal class TimelineJump(private val jumpUs: Long = JUMP_US) {
    private var lastUs = Long.MIN_VALUE

    /**
     * [ptsUs] = Zeit des Bildes, [earlyUs] = so weit liegt es vor der Uhr (negativ: dahinter), [newestUs] = Zeit des neuesten empfangenen
     * Bildes ([Long.MIN_VALUE] = keins), [followsSound] = die Uhr richtet sich nach dem Ton. Für jedes Bild in der Reihenfolge der Ausgabe
     * fragen; dasselbe Bild noch einmal ist erlaubt.
     */
    fun check(ptsUs: Long, earlyUs: Long, newestUs: Long, followsSound: Boolean): Boolean {
        val backwards = lastUs != Long.MIN_VALUE && ptsUs < lastUs - BACK_US
        lastUs = ptsUs
        if (earlyUs in -jumpUs..jumpUs) return false
        if (earlyUs > 0) return true
        // Zu spät: Reicht das Empfangene bis an die Uhr heran und laufen die Bilder weiter vorwärts, ist nur der Decoder zurück.
        // Ohne Ton lief die Uhr sonst nur den Daten davon (Aussetzer im Netz); sie zurückzustellen kostet dann nichts.
        val clockUs = ptsUs - earlyUs
        return backwards || newestUs == Long.MIN_VALUE || newestUs < clockUs - (if (followsSound) jumpUs else 0)
    }

    companion object {
        const val JUMP_US = 3_000_000L
        /** Bilder kommen nach Zeit geordnet aus dem Decoder; so weit zurück geht es nur nach einem Sprung. */
        private const val BACK_US = 500_000L
    }
}
