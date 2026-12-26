package de.ayutv.data.parse

import java.text.Normalizer

/**
 * Vereine in Paarungen erkennen („Borussia Dortmund – Eintracht Frankfurt“). Wer einem Verein folgt,
 * soll seine Spiele finden, auch wenn das EPG ihn anders schreibt („BVB“ bleibt außen vor, aber
 * „Dortmund“, „Borussia Dortmund“ und „Bor. Dortmund“ passen). Frauen- und Jugendmannschaften zählen
 * nur, wenn man genau ihnen folgt.
 */
object Teams {
    private val SPLIT = Regex("""\s+(?:[–—-]|(?i:vs)\.?|v\.?|(?i:gegen)|@)\s+""")
    private val MARKS = Regex("""\p{M}+""")
    /** Vereinskürzel und Allerweltswörter: Allein sagen sie nichts über den Verein. */
    private val GENERIC = setOf(
        "fc", "sv", "sc", "vfl", "vfb", "tsg", "fsv", "tsv", "spvgg", "ssv", "sg", "rb", "bor", "borussia", "eintracht",
        "fortuna", "union", "hertha", "bsc", "werder", "bayer", "1899", "04", "05", "1860", "1846", "kv", "ac", "as", "ss",
        "real", "atletico", "sporting", "olympique", "afc", "cf", "cd", "ud", "rc", "club", "de", "der", "die", "1",
    )
    private val YOUTH = WordPattern("""(?i)\b(u\s?1[0-9]|u\s?2[0-3]|frauen|women|damen|junioren|ii)\b""")

    /** Kann darin eine Paarung stehen? Sucht nach einem einzelnen „–“, „@“, „v“, „vs“ oder „gegen“; das Muster dafür ist auf dem Stick teuer. */
    internal fun maySplit(text: String): Boolean {
        for (i in 1 until text.length - 1) {
            if (!text[i - 1].isSpace()) continue
            val next = text[i + 1]
            when (text[i]) {
                '–', '—', '-', '@' -> if (next.isSpace()) return true
                'v' -> if (next.isSpace() || next in ".sSſ") return true
                'V' -> if (next in "sSſ") return true
                'g', 'G' -> if (next == 'e' || next == 'E') return true
            }
        }
        return false
    }

    /** Die beiden Mannschaften einer Paarung, ohne Spieltag und Zusätze. */
    fun ofPairing(pairing: String): List<String> {
        val text = pairing.substringBefore(',').substringAfter(": ")
        if (!maySplit(text)) return emptyList()
        val parts = text.split(SPLIT)
        if (parts.size != 2) return emptyList()
        return parts.map { it.trim().trimEnd('.') }.filter { it.length >= 2 }
    }

    /**
     * Folgt man [team], ist dieses Spiel eins seiner Spiele? [pairing]: „A – B“ (evtl. mit Zusätzen),
     * [context]: Titel/Wettbewerb, um Frauen- und Jugendspiele zu erkennen.
     */
    fun plays(team: String, pairing: String, context: String = ""): Boolean {
        val wanted = words(team)
        if (wanted.isEmpty()) return false
        val core = wanted.filter { it !in GENERIC && it.length >= 3 }
        val found = sideWords(pairing).any { have ->
            if (core.isEmpty()) have.containsAll(wanted) else core.all { it in have || have.any { h -> h.length >= 4 && h.startsWith(it.take(4)) && it.startsWith(h.take(4)) } }
        }
        // Frauen/Jugend nur, wenn genau danach gefolgt wird. Zuletzt geprüft: Die meisten Paarungen scheiden schon vorher aus.
        return found && (YOUTH.containsMatchIn(team) || !YOUTH.containsMatchIn(pairing) && !YOUTH.containsMatchIn(context))
    }

    /** Aussagekräftige Wörter eines Vereinsnamens (ohne Kürzel und Allerweltswörter), klein und ohne Akzente. */
    fun keywords(text: String): Set<String> = words(text).filterTo(LinkedHashSet()) { it !in GENERIC && it.length >= 4 }

    /** Text als Wortmenge, klein, ohne Akzente; „Schüco-Arena“ ergibt zusätzlich „schucoarena“ (Wörter verbunden). */
    fun textWords(text: String): Set<String> = remembered(joinedWords, text) {
        val plain = plain(text)
        LinkedHashSet<String>().also { out ->
            plain.pieces(out) { !it.isWord() }
            plain.pieces(out) { it.isSpace() }
        }
    }

    private fun words(text: String): Set<String> = remembered(singleWords, text) { LinkedHashSet<String>().also { out -> plain(text).pieces(out) { !it.isWord() } } }

    /** Die Wörter beider Seiten einer Paarung. */
    private fun sideWords(pairing: String): List<Set<String>> =
        remembered(sides, pairing) { ofPairing(pairing).ifEmpty { pairing.split(SPLIT) }.map(::words) }

    // Von Hand statt mit Suchmustern: Der Vergleich aller Sport-Sendungen mit dem Spielplan zerlegt zehntausende Namen, und jedes Muster
    // kostet auf dem Stick eine Zehntel Millisekunde.

    private fun Char.isWord() = this in 'a'..'z' || this in '0'..'9'

    /** Zerlegt an [separator]; von jedem Stück bleiben Buchstaben und Ziffern. */
    private inline fun String.pieces(into: MutableSet<String>, separator: (Char) -> Boolean) {
        val piece = StringBuilder()
        for (i in 0..length) {
            if (i < length && !separator(this[i])) { if (this[i].isWord()) piece.append(this[i]) }
            else if (piece.isNotEmpty()) { into += piece.toString(); piece.clear() }
        }
    }

    /** Klein, ohne Akzente, „ß“ als „ss“. */
    private fun plain(text: String): String {
        val out = StringBuilder(text.length + 4)
        for (c in text) when {
            c in 'A'..'Z' -> out.append(c + 32)
            c.code < 0x80 -> out.append(c)
            c.code < 0x250 -> out.append(LATIN[c.code - 0x80] ?: decomposed(c.toString()).also { LATIN[c.code - 0x80] = it })
            c in '\u2018'..'\u2027' || c in '\u2010'..'\u2016' -> out.append('-') // Striche und Anführungszeichen: gehören zu keinem Wort
            else -> return decomposed(text)
        }
        return out.toString()
    }
    private val LATIN = arrayOfNulls<String>(0x250 - 0x80)

    private fun decomposed(text: String): String = Normalizer.normalize(text.lowercase().replace("ß", "ss"), Normalizer.Form.NFKD).replace(MARKS, "")

    /**
     * Wörter kurzer Texte (Vereins-, Stadion- und Städtenamen) gemerkt: Jede Sport-Sendung wird mit dem ganzen Spielplan verglichen,
     * dabei kommen dieselben Namen immer wieder (Kurzbericht 24.12., 11:53: über 0,2 s je Sendung).
     */
    private val singleWords = Cache<Set<String>>()
    private val joinedWords = Cache<Set<String>>()
    private val sides = Cache<List<Set<String>>>()

    private class Cache<T> : LinkedHashMap<String, T>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, T>) = size > 1_500
    }

    private inline fun <T : Any> remembered(cache: Cache<T>, text: String, compute: () -> T): T {
        if (text.length > 80) return compute()
        synchronized(cache) { cache[text] }?.let { return it }
        return compute().also { synchronized(cache) { cache[text] = it } }
    }
}

/** Leerraum wie „\s“ auf Android: auch geschützte und schmale Leerzeichen. */
internal fun Char.isSpace(): Boolean = this == ' ' || this in "\t\n\u000C\r" || code >= 0x80 && Character.isSpaceChar(this)
