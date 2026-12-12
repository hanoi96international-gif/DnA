package de.ayutv.data.parse

import java.text.Normalizer

/**
 * Abgleich TV-Guide ↔ Sender-Strom. SAT-Sender schicken im Strom mit, was gerade läuft (DVB-EIT). Passt der TV-Guide
 * eines Senders nicht dazu, zeigt aber genau ein anderer Eintrag derselben Senderfamilie (andere Nummer oder Fassung)
 * diese Sendung, gehört der Sender dorthin. Kurzbericht 12.12.2026: „Sendername“ 1–10 und die UHD-Fassung mit
 * vertauschtem Programm („falsche Sendung, Fassungen verschieden“).
 *
 * Vorsichtig: Allgemeine Titel (Sendername, „Live“), mehrere Treffer oder Treffer anderer Sender ändern nichts.
 */
object StreamGuideCheck {
    sealed interface Result
    /** Der TV-Guide des Senders zeigt die Sendung aus dem Strom. */
    data object Fits : Result
    /** Nichts Sicheres zu sagen (allgemeiner Titel, kein oder mehrere Treffer). */
    data object Unclear : Result
    /** Unter [storage] (Kennung im TV-Guide) läuft die Sendung aus dem Strom: Der Sender gehört dorthin. */
    data class Move(val storage: String) : Result

    /** Eine Sendung im TV-Guide: Kennung, unter der sie gespeichert ist, Titel und Untertitel. */
    class Entry(val storage: String, val title: String, val subtitle: String? = null)

    /**
     * [own]: Sendungen des Senders rund um die Sendung aus dem Strom (Zeitfenster großzügig, die Sender wechseln nicht auf
     * die Sekunde). [airing]: was gerade überall läuft. [namesOf]: Sendernamen zu einer Kennung (Playlist und TV-Guide).
     */
    fun check(channelName: String, streamTitle: String, own: List<Entry>, airing: List<Entry>, ownStorage: String?, namesOf: (String) -> List<String>): Result {
        val family = EpgMatcher.familyOf(EpgMatcher.coreOf(channelName))
        val wanted = tokens(streamTitle) - tokens(channelName)
        // Allgemeiner Titel („Sendername“, „Live“, „HD“): sagt nichts über die Sendung.
        if (wanted.isEmpty() || generic(streamTitle, channelName)) return Unclear
        if (own.any { fits(wanted, it) }) return Fits
        if (family.length < 3) return Unclear
        val hits = airing.asSequence()
            .filter { it.storage != ownStorage && fits(wanted, it, strict = true) }
            .map { it.storage }
            .distinct()
            .filter { storage -> namesOf(storage).any { EpgMatcher.familyOf(EpgMatcher.coreOf(it)) == family } }
            .take(2)
            .toList()
        return hits.singleOrNull()?.let { Move(it) } ?: Unclear
    }

    /**
     * Gleiche Sendung? Genug gemeinsame Wörter (Mannschaften, Titel), Schreibweisen der Sender verschieden. [strict] für
     * einen fremden Eintrag (Umziehen): drei Viertel der Wörter, ein einzelnes Wort nur, wenn es lang genug ist –
     * „Dortmund – Die Doku“ ist nicht „Dortmund – Leipzig“.
     */
    fun fits(wanted: Set<String>, entry: Entry, strict: Boolean = false): Boolean {
        val have = tokens(entry.title) + tokens(entry.subtitle.orEmpty())
        if (have.isEmpty() || wanted.isEmpty()) return false
        val common = wanted.count { w -> have.any { h -> same(w, h) } }
        val smaller = minOf(wanted.size, have.size)
        if (common == 0) return false
        if (!strict) return common * 5 >= smaller * 3 && (common >= 2 || smaller == 1)
        if (common >= 2) return common * 4 >= smaller * 3
        return wanted.size == 1 && wanted.first().length >= 6
    }

    /** Wort gleich oder abgekürzt („Bor.“ = „Borussia“, „Gladbach“ in „Mönchengladbach“). */
    private fun same(a: String, b: String): Boolean =
        a == b || (a.length >= 3 && b.length >= 3 && (b.startsWith(a) || a.startsWith(b) || (a.length >= 6 && b.endsWith(a)) || (b.length >= 6 && a.endsWith(b))))

    private fun generic(title: String, channelName: String): Boolean {
        val t = squash(title)
        if (t.length < 3) return true
        val core = EpgMatcher.coreOf(channelName)
        return t == core || t == EpgMatcher.familyOf(core) || t in GENERIC
    }

    /** Wörter eines Titels: ohne Akzente und Zeichen, kleingeschrieben, ohne Füllwörter. */
    fun tokens(text: String): Set<String> =
        squashKeepSpaces(text).split(' ').filter { (it.length >= 3 || it.any(Char::isDigit)) && it !in STOP }.toSet()

    private fun squash(text: String) = squashKeepSpaces(text).replace(" ", "")

    private fun squashKeepSpaces(text: String): String =
        Normalizer.normalize(text.lowercase().replace("ß", "ss"), Normalizer.Form.NFD)
            .replace(MARKS, "")
            .replace(NON_WORD, " ")
            .trim()

    private val MARKS = Regex("""\p{M}+""")
    private val NON_WORD = Regex("""[^a-z0-9]+""")
    private val STOP = setOf(
        "der", "die", "das", "den", "dem", "des", "und", "the", "and", "von", "vom", "mit", "fur", "fuer", "bei", "zum", "zur",
        "live", "hd", "uhd", "fhd", "neu", "new", "tag", "vs", "gegen",
    )
    private val GENERIC = setOf("live", "sendepause", "programmhinweis", "tba", "tbd", "keineinformation", "noinformation", "pause")
}
