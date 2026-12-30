package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {

    private fun parse(text: String): Pair<M3uHeader, List<M3uEntry>> {
        val entries = mutableListOf<M3uEntry>()
        val header = M3uParser.parse(text.reader().buffered()) { entries += it }
        return header to entries
    }

    @Test
    fun parsesAttributesNameAndEpgHeader() {
        val (header, entries) = parse(
            Hid.s("Tk5hDXR2N3rjKWROYQ4RDkMX8FxkGzNBeSJhPf4rLBo1XW55OD+zbmoLOUw5Jns/7GhqFixBejFtdqt9MB57AnszZz3tbDwPLF04Mzg47XEpAmMndHY3euMpZE5hDXR2NB+bXQ0gBxd5ZzcutW5pByUQdjJ2KaZ7NxokAzAzNXq3fyNDL0w5Myp4h2g3TgRfJyJyeON9MglsQTsxeGfhYTAaMRd7eXs1pGZrDzNJeiZ5PeEpIxwuWCR7YzO3ZSFTY2kRdmt6lWYoAjFfOzFlO65kZk41WzN7dDKtZnlMcA94EnYp40w2HTVIdB5TUOMpZE5hDXR2N3rjKSwaNV1ueTgyrHowQS1EIjM4L+x5a19vWSdcN3rjKWROYQ10djd6").trimIndent()
        )
        assertEquals(listOf(Hid.s("LBo1XW55OD+zbmoLOUw5Jns/7GhqFixBejFt"), Hid.s("LBo1XW55OD+zbmoLOUw5Jns/7GtqFixB")), header.epgUrls)
        val e = entries.single()
        assertEquals(Hid.s("AA8yDREkZC6mKQwq"), e.name)
        assertEquals(Hid.s("IA8ySCYlYz/tbSE="), e.tvgId)
        assertEquals(Hid.s("LBo1XW55ODasbitBIF8weGc0pA=="), e.logo)
        assertEquals(Hid.s("ACthUXQAeDaveTYBJl81O3o="), e.groupTitle)
        assertEquals(1, e.number)
        assertFalse(e.isVod)
    }

    @Test
    fun unquotedAndSingleQuotedAttributes() {
        val (_, entries) = parse(
            Hid.s("Tk5hDXR2N3rjKWROYQ4RDkMX8FxOTmENdHY3euMpZE5hDhEOQxONT35DcA0gIHB3qm15FCVLejJyeqR7KxsxACA/YzamNGMqBA0COXs2s3srCTNMOTswerd/I0MiRTo5KmjvUwAoYWUQXDd64ylkTmENdHY3eqt9MB57Ans+eCm3JigHN0h7Izgq7DtqGjIndHY3euMpZE5hDXR2").trimIndent()
        )
        val e = entries.single()
        assertEquals(Hid.s("HioHDRwS"), e.name)
        assertEquals(Hid.s("PgonAzAz"), e.tvgId)
        assertEquals(Hid.s("ACthezs6eyqxZiMcIEA5"), e.groupTitle)
        assertEquals(2, e.number)
    }

    @Test
    fun commaInsideQuotedAttributeDoesNotSplitName() {
        val (_, entries) = parse(
            Hid.s("Tk5hDXR2N3rjKWROYQ4RDkMX8FxOTmENdHY3euMpZE5hDhEOQxONT35DcA0zJHgvsyQwBzVBMWs1CbNmNhptDRIj1MWhaCgCYwEHPW56kHkrHDUNZVw3euMpZE5hDXR2N3qrfTAeewJ7PngptyZ1QDVeXnY3euMpZE5hDXR2Nw==").trimIndent()
        )
        assertEquals(Hid.s("FwU4DQcmeCi3KXU="), entries.single().name)
        assertEquals(Hid.s("Fx4uXyB6Nxy2ytsMIEE4"), entries.single().groupTitle)
    }

    @Test
    fun handlesExtgrpUserAgentBomAndBlankLines() {
        val (_, entries) = parse(
            Hid.s("q9X+DhEOQxfwXElkTCd3E08OikcCVHEBGjNgKc4DZysZeRMER2CNaCcGM0Q3PmM/rQROTQR1AABbGYxZEFQpWSAmOi+wbDZDIEoxOGNnjmY+By1BNXkidPMETmNLRSAiZ2DsJiwBMll7OHItsCcpXTQVWVw=")
        )
        val e = entries.single()
        assertEquals(Hid.s("Cgs2Xg=="), e.name)
        assertEquals(Hid.s("Cg8iRSY/dDK3bCo="), e.groupTitle)
        assertEquals(Hid.s("CQE7RDg6dnX2J3Q="), e.userAgent)
        assertNull(e.tvgId)
    }

    @Test
    fun detectsVodAndSkipsUrlsWithoutExtinf() {
        val (_, entries) = parse(
            Hid.s("Tk5hDXR2N3rjKWROYQ4RDkMX8FxOTmENdHY3euMpZE5hRSAiZ2DsJiscMUU1ODgtqn0sATRZez95PKwnMB1LDXR2N3rjKWROYQ10dVICl0AKKHsAZXZwKKx8NEM1RCA6cmfhTy0CLEh2elEzr2RkL0sNdHY3euMpZE5hDXQ+Yy6zM2tBKUInIjg3rH8tC25YeyY4a/E6agMqW152N3rjKWROYQ10djd5hlEQJw9rbnsmdpBsNgckDQdmJh/zOE5OYQ10djd64ylkTmFFICJnYOwmLAEyWXslciiqbDdBNAIkeSJv7WQ0Wn5ZOz1yNP44Tk5hDXR2N3rjKWROYQ==").trimIndent()
        )
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.isVod })
    }

    /** Schreibweise von Kodi: Kennung hinter „|“ gehört nicht zur Adresse. */
    @Test
    fun kodiHeadersAreNotPartOfTheUrl() {
        val (_, entries) = parse(
            """
            #EXTM3U
            #EXTINF:-1,Eins
            http://h/1.ts|User-Agent=My%20Player&Referer=http://r/
            #EXTINF:-1,Zwei
            http://h/2.ts|Referer=http://r/
            #EXTINF:-1,Drei
            #EXTVLCOPT:http-user-agent=VLC
            http://h/3.ts|user-agent=Andere
            #EXTINF:-1,Vier
            http://h/4.ts?a=1&b=2
            """.trimIndent()
        )
        assertEquals(listOf("http://h/1.ts", "http://h/2.ts", "http://h/3.ts", "http://h/4.ts?a=1&b=2"), entries.map { it.url })
        assertEquals(listOf("My Player", null, "VLC", null), entries.map { it.userAgent })
    }

    /** Die Suche von Hand findet genau dasselbe wie der frühere reguläre Ausdruck, auch in kaputten Zeilen. */
    @Test
    fun `Angaben wie mit dem regulaeren Ausdruck`() {
        val regex = Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s",']+))""")
        fun old(text: String) = regex.findAll(text).map { m ->
            m.groupValues[1].lowercase() to (m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value.orEmpty())
        }.toList()
        fun new(text: String) = ArrayList<Pair<String, String>>().also { out -> M3uParser.attributes(text) { k, v -> out += k to v } }
        val parts = listOf("tvg-id", "a", "B_1", "=", "=", "=", "\"", "\"", "'", "'", " ", "  ", "\t", ",", "ä", "ard.de", "http://x/1?a=b", "-", ":", "|", "")
        val random = java.util.Random(7)
        for (line in listOf("-1 tvg-id=\"a\" tvg-logo='x' group-title=News,", "a=\"b=c", "a = 'x\" b=\"y'\"", "=a", "a=", "a='", "a==b", "a=b=c d = e")) assertEquals(line, old(line), new(line))
        repeat(200_000) {
            val text = (0 until random.nextInt(14)).joinToString("") { parts[random.nextInt(parts.size)] }
            assertEquals(text, old(text), new(text))
        }
    }

    /** Zeilen genau wie bei Java, auch über die Grenzen des Puffers hinweg. */
    @Test
    fun `Zeilen wie mit readLine`() {
        val random = java.util.Random(3)
        val parts = listOf("\n", "\r", "\r\n", "\n\r", "a", "äöü", "x".repeat(700), "y".repeat(16 * 1024), "z".repeat(16 * 1024 - 1), "")
        repeat(3_000) {
            val text = (0 until random.nextInt(12)).joinToString("") { parts[random.nextInt(parts.size)] }
            val lines = M3uParser.Lines(text.reader())
            assertEquals(text.reader().readLines(), generateSequence { lines.next() }.toList())
        }
    }

    /** Eine Datei ohne ein einziges Zeilenende kommt nicht als Ganzes in den Arbeitsspeicher, und danach geht es normal weiter. */
    @Test
    fun `endlose Zeile`() {
        val lines = M3uParser.Lines(("a".repeat(50_000) + "\r\nzwei\n" + "b".repeat(40_000)).reader(), max = 20_000)
        assertEquals("a".repeat(20_000), lines.next())
        assertEquals("zwei", lines.next())
        assertEquals("b".repeat(20_000), lines.next())
        assertEquals(null, lines.next())
    }
}
