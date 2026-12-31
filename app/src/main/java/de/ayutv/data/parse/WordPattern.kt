package de.ayutv.data.parse

/**
 * Suchmuster aus vielen Wörtern („fußball|sport|…“), das zuerst nachsieht, ob eines davon überhaupt im Text steht. Auf Android führt jede
 * Suche mit einem Muster in die Systembibliothek und kostet auf dem Stick rund eine Zehntel Millisekunde. Sport-Seite, TV-Guide und Listen
 * fragen zehntausendfach, und fast immer ist die Antwort nein.
 *
 * Die Wörter liest es selbst aus dem Muster; das Ergebnis ist immer dasselbe wie mit [regex].
 */
class WordPattern(val regex: Regex) {
    /** „(?i)“ am Anfang gilt auch für Umlaute: Android liest es so, Windows nur mit der Option („RÜCKBLICK“ wie „Rückblick“). */
    constructor(pattern: String) : this(if (pattern.startsWith("(?i)")) Regex(pattern.substring(4), RegexOption.IGNORE_CASE) else Regex(pattern))

    /** Klein geschrieben; [start], [end]: Davor oder dahinter steht im Muster eine Wortgrenze. */
    internal data class Word(val text: String, val start: Boolean = false, val end: Boolean = false)

    /** Jeder Treffer enthält mindestens eines dieser Wörter; null = nicht vorherzusagen, dann entscheidet nur [regex]. */
    internal val words: List<Word>? = Words(regex.pattern).all()?.distinct()?.let { all ->
        // „motorsport“ ist überflüssig, wenn auch „sport“ genügt.
        all.filter { w -> all.none { it != w && !it.start && !it.end && it.text in w.text } }
    }
    private val finder = Finder(words)

    fun containsMatchIn(text: String): Boolean = mayMatch(text) && regex.containsMatchIn(text)

    /** Der erste Treffer. */
    fun find(text: String): MatchResult? = if (mayMatch(text)) regex.find(text) else null

    /** Alle Treffer ersetzen. */
    fun replace(text: String, replacement: String): String = if (mayMatch(text)) regex.replace(text, replacement) else text

    /** false = sicher kein Treffer. */
    internal fun mayMatch(text: String): Boolean = finder.mayMatch(text)

    /**
     * Mehrere Muster auf einmal: Kann überhaupt eines passen? Der Text wird dafür nur einmal gelesen. Die Frage „Ist das ein Sport-Sender?“
     * ging ihn vorher für jedes ihrer 17 Muster durch, bei einer Playlist mit 18.000 Sendern sekundenlang (31.12.2026).
     */
    class AnyOf(patterns: List<WordPattern>) {
        private val finder = Finder(if (patterns.any { it.words == null }) null else patterns.flatMap { it.words.orEmpty() }.distinct())

        /** false = sicher passt keines. */
        fun mayMatch(text: String): Boolean = finder.mayMatch(text)
    }

    /** Ein Wort, wie es [Finder] braucht: fertig ausgepackt, denn verglichen wird es an jeder Stelle jedes Namens. */
    private class Needle(word: Word) {
        @JvmField val text: CharArray = word.text.toCharArray()
        @JvmField val start: Boolean = word.start
        @JvmField val end: Boolean = word.end
    }

    /** Sucht viele Wörter in einem Durchgang; [words] null = immer „vielleicht“. */
    private class Finder(words: List<Word>?) {
        private val any = words == null
        private val byFirst: Array<Array<Needle>?> = Array(ASCII) { c -> words?.filter { it.text[0].code == c }?.takeIf { it.isNotEmpty() }?.map(::Needle)?.toTypedArray() }
        private val others: Array<Needle> = words.orEmpty().filter { it.text[0].code >= ASCII }.map(::Needle).toTypedArray()
        private val lower = CharArray(ASCII) { simple(it.toChar()) }

        fun mayMatch(text: String): Boolean {
            if (any) return true
            val lower = lower
            val byFirst = byFirst
            val length = text.length
            var i = 0
            while (i < length) {
                val raw = text[i]
                val here: Array<Needle>? = if (raw.code < ASCII) byFirst[lower[raw.code].code] else {
                    if (raw in LIGATURES) return true
                    val c = simple(raw)
                    if (c.code < ASCII) byFirst[c.code] else others
                }
                if (here != null) for (needle in here) if (isAt(text, i, length, needle, lower)) return true
                i++
            }
            return false
        }

        private fun isAt(text: String, at: Int, length: Int, needle: Needle, lower: CharArray): Boolean {
            val wanted = needle.text
            val end = at + wanted.size
            if (end > length) return false
            // Das erste Zeichen stimmt schon.
            var k = 1
            while (k < wanted.size) {
                val c = text[at + k]
                if ((if (c.code < ASCII) lower[c.code] else simple(c)) != wanted[k]) return false
                k++
            }
            return !(needle.start && at > 0 && joined(text[at - 1], text[at])) && !(needle.end && end < length && joined(text[end - 1], text[end]))
        }
    }

    /** Liest aus einem Muster die Wörter, von denen jeder Treffer mindestens eines enthält. */
    private class Words(private val p: String) {
        fun all(): List<Word>? = of(0, p.length)

        /** Alle Zweige des Abschnitts [from] bis [to]; null, wenn einer ohne festes Wort auskommt. */
        private fun of(from: Int, to: Int): List<Word>? {
            val out = ArrayList<Word>()
            var begin = from
            var i = from
            while (i <= to) {
                if (i == to || p[i] == '|') {
                    out += branch(begin, i) ?: return null
                    begin = i + 1
                    i++
                } else i = endOf(i)
            }
            return out
        }

        /** Ein Zweig ohne „|“ auf oberster Ebene: das längste Wort darin, sonst die Wörter einer Gruppe, die vorkommen muss. */
        private fun branch(from: Int, to: Int): List<Word>? {
            var longest: Word? = null
            var group: List<Word>? = null
            val run = StringBuilder()
            var limitBefore = false
            fun close(limit: Boolean) {
                // „ß“ und „ss“ gelten beim Vergleich ohne Groß-/Kleinschreibung als gleich: dort trennen.
                val parts = run.toString().split("ss", "ß")
                for ((k, part) in parts.withIndex()) if (part.length > (longest?.text?.length ?: 0))
                    longest = Word(part, start = k == 0 && limitBefore && isPlain(part.first()), end = k == parts.lastIndex && limit && isPlain(part.last()))
                run.clear()
                limitBefore = limit
            }
            var i = from
            while (i < to) {
                val end = endOf(i)
                val literal = when {
                    p[i] == '\\' -> p[i + 1].takeIf { !it.isLetterOrDigit() }
                    p[i] in "([.^$" -> null
                    else -> p[i]
                }
                val optional = end < to && (p[end] in "?*" || p.startsWith("{0", end) || p.startsWith("{,", end))
                val repeated = end < to && (p[end] == '+' || p[end] == '{')
                if (literal != null && !optional) run.append(simple(literal))
                if (literal == null || optional || repeated) close(limit = p.startsWith("\\b", i))
                if (p[i] == '(' && !optional) body(i, end)?.let { (a, b) -> of(a, b) }?.let { if (group == null) group = it }
                i = if (optional || repeated) afterQuantifier(end, to) else end
            }
            close(limit = false)
            val word = longest
            return if (word != null && word.text.length >= 2) listOf(word) else group ?: word?.let(::listOf)
        }

        /** Inhalt der Gruppe von [open] bis [end] (dahinter); null bei „(?i)“ und bei Blicken voraus oder zurück: Die gehören nicht zum Treffer. */
        private fun body(open: Int, end: Int): Pair<Int, Int>? {
            if (p[open + 1] != '?') return open + 1 to end - 1
            if (p[open + 2] in "=!<>") return null
            val colon = (open + 2 until end).firstOrNull { !p[it].isLetter() && p[it] != '-' } ?: return null
            return if (p[colon] == ':') colon + 1 to end - 1 else null
        }

        /** Stelle hinter dem Zeichen, der Klasse oder der Gruppe, die bei [i] beginnt (ohne Wiederholungszeichen). */
        private fun endOf(i: Int): Int = when (p[i]) {
            '\\' -> if (p[i + 1] in "pP" && p.getOrNull(i + 2) == '{') p.indexOf('}', i) + 1 else i + 2
            '[' -> {
                var j = i + 1
                if (p[j] == '^') j++
                if (p[j] == ']') j++
                while (p[j] != ']') j += if (p[j] == '\\') 2 else 1
                j + 1
            }
            '(' -> {
                var j = i + 1
                while (p[j] != ')') j = endOf(j)
                j + 1
            }
            else -> i + 1
        }

        private fun afterQuantifier(at: Int, to: Int): Int {
            var j = if (p[at] == '{') p.indexOf('}', at) + 1 else at + 1
            if (j < to && p[j] in "?+") j++
            return j
        }
    }

    private companion object {
        const val ASCII = 128
        /** „ﬁ“, „ﬂ“ & Co. gelten beim Vergleich als zwei Buchstaben. */
        val LIGATURES = '\uFB00'..'\uFB06'

        /** Klein, wie das Muster beim Vergleich ohne Groß-/Kleinschreibung („ſ“ ist ein „s“). */
        fun simple(c: Char): Char = when {
            c in 'A'..'Z' -> c + 32
            c.code < ASCII -> c
            c == 'ſ' -> 's'
            else -> c.lowercaseChar()
        }

        fun isPlain(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

        /** Sicher keine Wortgrenze dazwischen. Bei anderen Zeichen sind sich die Suchmuster von Android und Windows nicht einig. */
        fun joined(a: Char, b: Char) = isPlain(a) && isPlain(b)
    }
}
