package de.ayutv.data

import de.ayutv.data.parse.Hid

/** Untertitelsprachen. [code] ist ISO 639-1 (OpenSubtitles, Media3, Übersetzer). */
data class Language(val code: String, val label: String)

object Languages {
    val all: List<Language> = listOf(
        Language("de", "Deutsch"),
        Language("en", "Englisch"),
        Language("fr", "Französisch"),
        Language("es", "Spanisch"),
        Language("it", "Italienisch"),
        Language("pt", "Portugiesisch"),
        Language("nl", "Niederländisch"),
        Language("pl", "Polnisch"),
        Language("tr", "Türkisch"),
        Language("ru", "Russisch"),
        Language("uk", "Ukrainisch"),
        Language("ar", "Arabisch"),
        Language("el", "Griechisch"),
        Language("cs", "Tschechisch"),
        Language("sk", "Slowakisch"),
        Language("sl", "Slowenisch"),
        Language("hu", "Ungarisch"),
        Language("ro", "Rumänisch"),
        Language("bg", "Bulgarisch"),
        Language(Hid.s("LBw="), "Kroatisch"),
        Language(Hid.s("Nxw="), "Serbisch"),
        Language("bs", "Bosnisch"),
        Language("sq", "Albanisch"),
        Language("sv", "Schwedisch"),
        Language("da", "Dänisch"),
        Language("no", "Norwegisch"),
        Language("fi", "Finnisch"),
        Language("et", "Estnisch"),
        Language("lv", "Lettisch"),
        Language("lt", "Litauisch"),
        Language("he", "Hebräisch"),
        Language("fa", "Persisch"),
        Language("ku", "Kurdisch"),
        Language("hi", "Hindi"),
        Language("ur", "Urdu"),
        Language("th", "Thailändisch"),
        Language("vi", "Vietnamesisch"),
        Language("id", "Indonesisch"),
        Language("ja", "Japanisch"),
        Language("ko", "Koreanisch"),
        Language("zh", "Chinesisch"),
    )

    private val byCode = all.associateBy { it.code }

    /** Dreibuchstabige Kennungen (ISO 639-2, wie in MKV/TS) auf zwei Buchstaben. */
    private val THREE_LETTER: Map<String, String> = all.associate { language ->
        runCatching { java.util.Locale.forLanguageTag(language.code).isO3Language }.getOrDefault("") to language.code
    } + mapOf(
        // Bibliografische Varianten, die Locale nicht kennt.
        "ger" to "de", "fre" to "fr", "dut" to "nl", "gre" to "el", "cze" to "cs", "slo" to "sk",
        "rum" to "ro", "alb" to "sq", "per" to "fa", "chi" to "zh", "nob" to "no", "nno" to "no",
    )

    /** Veraltete Zwei-Buchstaben-Kennungen (ältere Java-Versionen, manche Dateien). */
    private val LEGACY = mapOf("in" to "id", "iw" to "he", "ji" to "yi")

    /** "ger", "deu", "de-DE", "DE", "ms-ind" → "de" bzw. "id"; null, wenn unbekannt. */
    fun normalize(code: String?): String? {
        val parts = code?.trim()?.lowercase()?.replace('_', '-')?.split('-') ?: return null
        // Media3 schreibt Einzelsprachen als „Makrosprache-Einzelsprache“: „ms-ind“ ist Indonesisch (nicht Malaiisch),
        // „no-nob“ Norwegisch. Die Einzelsprache zählt.
        parts.getOrNull(1)?.takeIf { it.length == 3 }?.let { THREE_LETTER[it] }?.let { return it }
        val raw = parts.first().takeIf { it.isNotEmpty() }?.let { LEGACY[it] ?: it } ?: return null
        return when (raw.length) {
            2 -> raw.takeIf { it in byCode }
            3 -> THREE_LETTER[raw]
            else -> null
        }
    }

    fun of(code: String?): Language? = normalize(code)?.let(byCode::get)

    fun label(code: String?): String = of(code)?.label ?: code.orEmpty()

    private val HINTS = mapOf(
        "de" to setOf("der", "die", "das", "und", "nicht", "ist", "ich", "du", "sie", "wir", "ein", "eine", "zu", "mit", "auf", "was", "ja", "nein", "auch", "noch", "aber", "doch", "mir", "dich", "hast", "bin"),
        "en" to setOf("the", "and", "is", "you", "not", "it", "that", "to", "of", "what", "are", "was", "this", "have", "do", "don't", "i'm", "we", "my", "your", "be", "with", "just", "no", "yes", "can"),
        "fr" to setOf("le", "la", "les", "et", "est", "je", "tu", "vous", "pas", "une", "un", "que", "qui", "c'est", "nous", "avec", "pour", "mais"),
        "es" to setOf("el", "los", "las", "y", "es", "yo", "tú", "usted", "no", "una", "que", "qué", "con", "para", "pero", "está", "por"),
        "it" to setOf("il", "lo", "gli", "e", "è", "io", "tu", "non", "una", "che", "con", "per", "ma", "sono", "questo"),
        "tr" to setOf("ve", "bir", "bu", "ne", "değil", "ben", "sen", "için", "çok", "var", "yok", "mi", "da", "de"),
    )

    /**
     * Sprache eines Untertitels erraten, wenn die Spur keine nennt (häufig bei Live-TV: „Spur 1“).
     * Zählt typische kurze Wörter; null, wenn der Text zu kurz oder nicht eindeutig ist.
     */
    fun guess(texts: List<String>): String? {
        val words = words(texts)
        if (words.size < 3) return null
        val scores = HINTS.mapValues { (_, hints) -> words.count { it in hints } }
        val best = scores.maxByOrNull { it.value } ?: return null
        val second = scores.values.sortedDescending().getOrElse(1) { 0 }
        return best.key.takeIf { best.value >= 2 && best.value > second }
    }

    /**
     * Wie [guess], aber nur, wenn es sicher ist: Danach wird eine Spur ohne Angabe gleich angezeigt. Verwandte Sprachen, die hier
     * fehlen (Niederländisch, Dänisch, Portugiesisch), treffen nur einzelne der Wörter und bleiben unerkannt. Ist fast jedes dritte
     * Wort eins davon, genügen zwei Zeilen, sonst fünf.
     */
    fun recognize(texts: List<String>): String? {
        val words = words(texts)
        if (texts.size < 2 || words.size < 12) return null
        val scores = HINTS.mapValues { (_, hints) -> words.count { it in hints } }
        val best = scores.maxByOrNull { it.value } ?: return null
        val second = scores.values.sortedDescending()[1]
        val obvious = best.value * 100 >= words.size * 30 && best.value >= second * 3 && words.toSet().count { it in HINTS.getValue(best.key) } >= 4
        val enough = texts.size >= 5 && words.size >= 20 && best.value * 100 >= words.size * 15 && best.value * 2 >= second * 3
        return best.key.takeIf { obvious || enough }
    }

    /** So viele von hundert Wörtern eines gewöhnlichen Textes stehen in [HINTS] (gemessen an Worthäufigkeiten). */
    private val USUAL = mapOf("de" to 22, "en" to 24, "fr" to 19, "es" to 19, "it" to 16, "tr" to 12)

    /** Diese Sprachen haben eine eigene Schrift. Serbisch und Kurdisch gibt es in beiden. */
    private val OWN_SCRIPT = setOf("ru", "uk", "ar", "el", "bg", "he", "fa", "hi", "ur", "th", "ja", "ko", "zh")
    private val BOTH_SCRIPTS = setOf(Hid.s("Nxw="), "ku")

    /** Sprache eines Textes, der nicht in der versprochenen ist; [code] = null: nur an der Schrift erkannt. */
    data class Other(val code: String?, val label: String)

    /**
     * Steht in einer Untertitel-Datei, die [wanted] sein soll, in Wirklichkeit eine andere Sprache? Bei OpenSubtitles kommt das vor: Unter
     * „Indonesisch“ lagen englische Dateien (Meldung vom 25.12.). null: nein, oder nicht sicher. Verglichen wird, wie oft typische kurze
     * Wörter einer Sprache vorkommen: In fremden Sprachen erreichen sie höchstens die Hälfte des Üblichen (Katalanisch bei Französisch),
     * meist weit unter einem Fünftel. Und in den meisten Zeilen muss eins stehen, sonst ist die Datei zweisprachig und bleibt.
     */
    fun otherThan(wanted: String, texts: List<String>): Other? {
        val target = normalize(wanted) ?: return null
        val letters = texts.sumOf { line -> line.count(Char::isLetter) }
        if (letters >= 300 && target !in BOTH_SCRIPTS) {
            val latin = texts.sumOf { line -> line.count { it.isLetter() && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN } }
            if (target !in OWN_SCRIPT && latin * 100 < letters * 20) return Other(null, "eine Sprache mit anderer Schrift")
            if (target in OWN_SCRIPT && latin * 100 > letters * 95) return Other(guess(texts), "eine Sprache mit lateinischer Schrift")
        }
        val words = words(texts)
        if (words.size < 150) return null
        fun percentOfUsual(code: String) = HINTS.getValue(code).let { hints -> words.count { it in hints } } * 10_000 / words.size / USUAL.getValue(code)
        val best = HINTS.keys.associateWith(::percentOfUsual).maxBy { it.value }
        val own = if (target in HINTS) percentOfUsual(target) else 0
        if (best.key == target || best.value < 70 || own * 2 >= best.value) return null
        val long = texts.map { words(listOf(it)) }.filter { it.size >= 4 }
        val with = long.count { line -> line.any { it in HINTS.getValue(best.key) } }
        return Other(best.key, label(best.key)).takeIf { with * 100 >= long.size * 65 }
    }

    private val BETWEEN_WORDS = Regex("[^\\p{L}']+")

    private fun words(texts: List<String>): List<String> =
        texts.joinToString(" ").lowercase().split(BETWEEN_WORDS).filter { it.isNotEmpty() }
}
