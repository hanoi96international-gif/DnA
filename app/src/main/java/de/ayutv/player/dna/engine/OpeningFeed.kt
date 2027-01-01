package de.ayutv.player.dna.engine

/**
 * Gerade geöffnet: Wie viele Bilder bekommt der Decoder des Geräts, solange noch niemand sein Tempo kennt?
 *
 * Er nimmt sofort 11, mancher 16 auf Vorrat an. Dass er zu langsam ist, zeigen erst die fertigen, und bis dahin stecken die entbehrlichen der ersten Viertelsekunde schon in
 * ihm. Auf dem gebremsten Testgerät kostet jedes der ersten 100 bis 200 ms (01.01.): Mit ihnen war die erste Sekunde verloren, bevor das Weglassen ([LeadKeeper]) begann.
 *
 * Deshalb liegen höchstens [MOST] ungelesen vor ihm, bis [OUTPUTS] Bilder heraus sind. Gezählt wird, was er noch nicht zurückgab, und nicht, was noch nicht herauskam: Mancher
 * braucht für die Reihenfolge zehn Bilder, bevor er das erste hergibt. Gelesen hat er sie dann längst, und er bekommt sie so schnell, wie er sie nimmt. Gibt einer sie gar
 * nicht zurück, bekommt er alle [PATIENCE_MS] eins mehr, und beim nächsten Öffnen von Anfang an so viele ([learned]).
 *
 * Reine Logik ohne Android. [parts] = so viele Eingaben hat ein Bild (2 = Halbbilder einzeln). Nicht synchronisiert: alles auf einem Thread.
 */
internal class OpeningFeed(known: Int? = null, private val parts: Int = 1) {
    private val unread = HashSet<Int>()
    private var allowed = maxOf(known ?: 0, MOST * parts)
    private var lastMs = 0L
    private var outputs = 0

    /** So viele Eingaben brauchte er, bis er voranging. null = er kam mit [MOST] Bildern aus. */
    val learned: Int? get() = allowed.takeIf { it > MOST * parts }

    /** Der Eingabepuffer [index] ging hinein. */
    fun queued(index: Int, nowMs: Long) {
        unread += index
        lastMs = nowMs
    }

    /** Er gab ihn zurück: Was darin war, hat er gelesen. */
    fun returned(index: Int, nowMs: Long) {
        if (unread.remove(index)) lastMs = nowMs
    }

    /** Ein Bild ist fertig. */
    fun out(nowMs: Long) {
        outputs++
        lastMs = nowMs
    }

    /** Er wurde geleert: Die Nummern gelten nicht mehr, und in Gang ist er längst. */
    fun emptied() {
        unread.clear()
        outputs = OUTPUTS
    }

    /** Hat er fürs Erste genug? Dann bekommt er das nächste, sobald er eins gelesen hat. */
    fun enough(nowMs: Long): Boolean {
        if (outputs >= OUTPUTS || unread.size < allowed) return false
        if (nowMs - lastMs <= PATIENCE_MS) return true
        allowed = unread.size + 1
        return false
    }

    companion object {
        /** Eins in Arbeit, zwei für die Reihenfolge, und zwei, damit ihm nie etwas fehlt. */
        const val MOST = 5
        /** Die Abstände dazwischen zeigen, ob er langsam ist ([LeadKeeper]). */
        const val OUTPUTS = 3
        const val PATIENCE_MS = 100L
    }
}
