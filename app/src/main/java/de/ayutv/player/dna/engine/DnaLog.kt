package de.ayutv.player.dna.engine

/**
 * Protokoll der Engine; auf dem Gerät geht es an Logcat (gesetzt von [DnaEnginePlayer]), in Tests nirgendwohin.
 * Die letzten Meldungen stehen zusätzlich im [journal] – für den Fehlerbericht (Decoder, HEVC-Kopf, erstes Bild, Fehler).
 */
internal object DnaLog {
    @Volatile var sink: (tag: String, text: String) -> Unit = { _, _ -> }
    private class Line(val number: Long, val at: Long, val text: String)
    private val lines = ArrayDeque<Line>()
    /** Wiederkehrende Meldungen (alle paar Sekunden): eigener, kleiner Vorrat – sie verdrängen sonst nach 12 Minuten alles andere. */
    private val routineLines = ArrayDeque<Line>()
    private var seq = 0L
    private const val MAX_LINES = 150
    private const val MAX_ROUTINE = 40

    fun i(tag: String, text: String) {
        remember(text)
        runCatching { sink(tag, text) }
    }

    /**
     * Regelmäßige Statuszeile (Bild-Statistik alle 5 s): Im Journal bleiben nur die letzten [MAX_ROUTINE], damit Decoder,
     * Start und Warnungen einer langen Wiedergabe erhalten bleiben (Kurzbericht 15.11.: nur noch Statuszeilen, womit
     * gespielt wurde, war nicht mehr zu sehen).
     */
    fun routine(tag: String, text: String) {
        remember(text, routine = true)
        runCatching { sink(tag, text) }
    }

    /** Warnung: auch ins Journal, im Logcat als Warnung. */
    fun w(tag: String, text: String) {
        remember("⚠ $text")
        runCatching { sink(tag, "⚠ $text") }
    }

    private fun remember(text: String, routine: Boolean = false) {
        val now = System.currentTimeMillis()
        synchronized(lines) {
            val target = if (routine) routineLines else lines
            target.addLast(Line(seq++, now, text))
            while (target.size > (if (routine) MAX_ROUTINE else MAX_LINES)) target.removeFirst()
        }
    }

    /**
     * Die [last] letzten Meldungen (älteste zuerst). Die Uhrzeit wird erst hier zu Text: Beim Merken kostete das je Zeile so viel wie alles
     * andere daran.
     */
    fun journal(last: Int = Int.MAX_VALUE): List<String> {
        val clock = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.GERMAN)
        return synchronized(lines) { (lines + routineLines).sortedBy { it.number } }.takeLast(last).map { "${clock.format(java.util.Date(it.at))} ${it.text}" }
    }

    fun clear() = synchronized(lines) {
        lines.clear()
        routineLines.clear()
    }
}
