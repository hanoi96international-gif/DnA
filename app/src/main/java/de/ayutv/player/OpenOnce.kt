package de.ayutv.player

/**
 * Öffnet sich der Player schon, tut ein weiteres OK nichts. Bis sein Fenster da ist, gehen die Tasten noch an die Menüs: Zweimal schnell
 * OK öffnete zwei oder drei Player übereinander (Tastentest 24. und 25.12.) – jeder mit eigener Verbindung zum Anbieter, und „Zurück“
 * landete im nächsten Player statt im Menü. Nur auf dem Hauptthread.
 */
internal class OpenOnce(private val holdMs: Long, private val now: () -> Long) {
    private var since: Long? = null

    /** true = jetzt öffnen; false = es öffnet sich schon einer. Kommt er nicht, gilt nach [holdMs] wieder jede Taste. */
    fun begin(): Boolean {
        val at = now()
        since?.let { if (at - it < holdMs) return false }
        since = at
        return true
    }

    /** Die Menüs sind wieder vorn (oder das Öffnen ging schief): Der nächste Start gilt sofort. */
    fun done() {
        since = null
    }
}
