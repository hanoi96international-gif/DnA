package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Die schnelle Vorprüfung darf nie etwas übersehen, was das Muster fände. */
class WordPatternTest {
    private fun words(pattern: String) = WordPattern(pattern).words?.map { (if (it.start) "|" else "") + it.text + (if (it.end) "|" else "") }?.toSet()

    @Test
    fun readsItsWordsFromThePattern() {
        assertEquals(setOf("sport", "ball"), words("(?i)fu(ß|ss)ball|Sport|motorsport"))
        assertEquals(setOf("|bl|", "|cup|", "ski "), words("(?i)\\bBL\\b|ski |\\bcup\\b"))
        assertEquals(setOf("runde|", "multi", "live"), words("(?i)\\b(hin|rück)runde\\b|multi-?view|re-?live"))
        assertEquals(setOf("|folge ", "|ep.", "|top "), words("\\bfolge \\d|\\bep\\.\\s*\\d|\\btop \\d+"))
        assertEquals(setOf("spieltag"), words("\\d+\\.\\s*Spieltag"))
        assertEquals(setOf("(info)"), words("\\s*\\(Info\\)\\.?\\s*$"))
        assertEquals(setOf("konferenz"), words("(?<!presse)konferenz"))
        assertEquals(setOf("cla", "ics|"), setOf("cla", "ics|").intersect(words("Classics\\b|clab")!! + words("ics\\b")!!))
        // Nichts Festes im Muster: nur das Muster selbst weiß es.
        assertNull(words("\\d+"))
        assertNull(words("sport|a?"))
        assertNull(words("(x|\\d)*"))
    }

    @Test
    fun findsWhatThePatternFinds() {
        val pattern = WordPattern("(?i)fu(ß|ss)ball|\\bBL\\b|classics?\\b|\\bpur\\b|(?<!presse)konferenz")
        for (yes in listOf("Fußball", "FUSSBALL", "Live: BL", "bl 2", "Classic Match", "classics", "Pur!", "Die Konferenz", "\u017Fu FUSSBALL", "BL_ BL"))
            assertTrue(yes, pattern.containsMatchIn(yes))
        for (no in listOf("Problem", "Fuß ball", "Hotspur", "Pressekonferenz", "", "B L", "BLA", "classicsx"))
            assertFalse(no, pattern.containsMatchIn(no))
        assertEquals("–", WordPattern("(?i)\\bdoku\\b").replace("Doku", "–"))
        assertEquals("Ruf (Info", WordPattern("\\(info\\)").replace("Ruf (Info", ""))
        assertEquals("BL", pattern.find("Heute: BL und pur")?.value)
    }

    @Test
    fun sameAsThePatternForAnyText() {
        val patterns = listOf(
            "(?i)fu(ß|ss)ball|sport|\\bBL\\b|ski |konferenz|\\bcup\\b", "(?i)highlights?|re-?live|classics?\\b|\\bdoku|\\b(hin|rück)runde\\b|\\bep\\.\\s*\\d|\\btop \\d+",
            "\\b(Live|LIVE|live)\\b|🔴", "(?i)(?<!presse)konferenz|multi-?view|einzelspiel(e)? live", "(?i)alle spiele|\\balle tore\\b", "\\d+\\.\\s*Spieltag",
            "(?i)\\b(u\\s?1[0-9]|u\\s?2[0-3]|frauen|ii)\\b", "(?i)\\bsv\\b|\\bfk\\b|\\bk1", "(?i)n-tv|\\bntv\\b|welt\\b|formel ?1", "(?i)x{2}y|z{0,2}ab+c|[ab]\\]c|(?:q|w)e",
        ).map { it to WordPattern(it) }
        val pieces = listOf("fu", "ß", "ss", "SS", "ẞ", "ball", "BL", "bl", "ski", " ", "-", ".", "_", "1", "2", "ep", "Ep.", "Top", "live", "Live", "LIVE", "re", "highlight", "s", "ſ", "classic", "doku", "hin", "rück", "RÜCK",
            "runde", "🔴", "presse", "konferenz", "multi", "view", "einzelspiel", "e", "alle", "tore", "spiele", "Spieltag", "7", "u", "U", "ii", "frauen", "n", "tv", "v", "k", "K", "f", "sv", "welt", "é", "\u0301", "\u00A0", "xx", "y", "ab", "bb", "c", "]", "q", "w", "ﬁ", "ﬂ", "İ", "ä")
        val random = Random(7)
        repeat(60_000) {
            val text = buildString { repeat(1 + random.nextInt(7)) { append(pieces[random.nextInt(pieces.size)]) } }
            for ((source, pattern) in patterns) assertEquals("$source in »$text«", pattern.regex.containsMatchIn(text), pattern.containsMatchIn(text))
        }
    }

    /** Alle Muster in einem Durchgang: genau dann „vielleicht“, wenn es auch eines der Muster für sich sagt. */
    @Test
    fun manyPatternsAtOnce() {
        val patterns = listOf("(?i)fu(ß|ss)ball|\\bBL\\b", "(?i)hand\\s?ball|ski ", "(?i)\\bcup\\b|konferenz").map(::WordPattern)
        val any = WordPattern.AnyOf(patterns)
        val pieces = listOf("fu", "ß", "ss", "ball", "BL", "hand", " ", "ski", "cup", "CUP", "s", "konferenz", "|", ":", "DE", "1", "ä", "ﬁ")
        val random = Random(11)
        var yes = 0
        repeat(40_000) {
            val text = buildString { repeat(1 + random.nextInt(6)) { append(pieces[random.nextInt(pieces.size)]) } }
            assertEquals(text, patterns.any { it.mayMatch(text) }, any.mayMatch(text))
            if (any.mayMatch(text)) yes++
        }
        assertTrue("$yes", yes in 5_000..35_000)
        // Eines sagt nichts voraus: dann auch alle zusammen nicht.
        assertTrue(WordPattern.AnyOf(patterns + WordPattern("\\d+")).mayMatch("nichts"))
    }
}
