package de.ayutv.player.dna.engine

/**
 * Stimmt die Stelle, die die Tonausgabe meldet? Verglichen wird, wie weit sie in einigen Sekunden gegenüber der echten Zeit vorankam.
 *
 * Beim Durchreichen von Dolby melden manche Geräte grundfalsche Einheiten (doppelt, halb): Dann läuft die Uhr besser ohne den Ton. Auf einem
 * überlasteten Gerät spielt der Ton aber wirklich nur so langsam, weil die Ausgabe immer wieder leerläuft. Bis 0.75.2 galt auch das als
 * falsch gemeldet: Die Uhr sprang dem Ton davon (gebremster Rundgang 26.12.: 1,6 s in einem Film mit TrueHD), und Bild und Ton blieben um
 * dieses Stück auseinander.
 */
internal object AudioClockCheck {
    /**
     * [ratio] = Fortschritt der Tonausgabe je echter Zeit, [unplayedUs] = geschriebener Ton, der an der gemeldeten Stelle noch nicht gespielt
     * ist (null = unbekannt, beim Durchreichen), [bufferUs] = so viel fasst die Tonausgabe.
     */
    fun believable(ratio: Double, unplayedUs: Long?, bufferUs: Long): Boolean {
        // Weit gefasst: kurze Aussetzer im Ton sollen nicht zählen, nur grundfalsche Einheiten (doppelt, vierfach …).
        if (ratio in NORMAL) return true
        // Zu langsam, aber alles Ausstehende passt in die Ausgabe: Mehr als das hat sie nicht bekommen oder nicht angenommen, sie spielt also
        // wirklich so langsam. Bei falschen Einheiten wüchse der Abstand immer weiter. Steht sie ganz, läuft das Bild ohne sie weiter.
        return ratio >= STANDS && ratio < NORMAL.start && unplayedUs != null && unplayedUs in -SLACK_US..bufferUs + SLACK_US
    }

    private val NORMAL = 0.6..1.6
    private const val STANDS = 0.05
    /** Laufzeit bis zum Lautsprecher und Ungenauigkeit der Meldung. */
    private const val SLACK_US = 500_000L
}
