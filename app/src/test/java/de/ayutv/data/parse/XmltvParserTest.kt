package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.kxml2.io.KXmlParser

class XmltvParserTest {

    private val xml = Hid.s("Tk5hDXR2N3rjNXsWLEF0IHIosGArAHwPZXgneONsKg0uST04cGfhXBAobBV2aSlQ4ylkTmENdHYrLrU3Tk5hDXR2N3rjKWRSIkU1OHk/ryktCnwPMDdkP7F6MAtvSTF0KWanYDceLUwte3k7rmx6KiBedBNlKbdsZCYFEXsyfimzZSUXbEM1O3Jk/2AnAS8NJyR0Z+FxZkF/EXs1fzutZyECfyd0djd64ylkTmENaDV/O61nIQJhRDBrNSCnb2oKJA9qanMzsHkoDzgAOjd6P/1TACh9AjA/ZCqvaD1DL0w5MylmqmorAGFeJjUqeKt9MB4yF3t5ezWkZjdAJFU1O2c2piY+CicDJDhweOw3eEEiRTU4eT+vN05OYQ10djd64ylkUjFfOzFlO65kIU4yWTUkY2fhO3RcdR1lZiZo8zl0XnENf2YmavMrZB01QiRrNWjzO3BecB1lZCdr9jl0TmodZWYneONqLA8vQzE6KninaDcLM14gMzk+pit6ZGENdHY3euMpZE5hDWgifi6vbGQCIEMzazU+pit6OiBKMSVkOatoMVJuWT0iez/9A2ROYQ10djd64ylkTn1JMSV0eq9oKgl8DzAzNWSNaCcGM0Q3PmM/rSliDyxdb3ZAP7d9IRx9AjAzZDn9A2ROYQ10djd64ylkTn1ONSJyPax7PVAPSCMlK3WgaDALJkImLylQ4ylkTmENdHY3euMpeA0zSDA/Yyn9NSAHM0g3Ingo/UMhAyBDMGo4Pqp7IQ01QiZoK3WgeyEKKFknaB164ylkTmENdHY3Zux5NgEmXzU7ej/9A2ROYQ10djd64yl4HjNCMyR2N65sZB01TCYiKnjxOXZacRxkZyVq8jx0XmEGZGcnauEpNxouXWl0JWrxPXRfcRxmZyNv8zlkRXEcZGY1eqBhJQAvSDhrNT6ieiEcMlkxeHM/4TdOTmENdHY3euMpZE5hEScjdXe3YDACJBM7Pnk/410tGiRBaHlkL6EkMAc1QTFoHXrjKWROYQ10djdm7Hk2ASZfNTt6P/0DZE5hDXR2N3rjKXgeM0IzJHY3rmxkHTVMJiIqePE5dlpxHGRnJWrzOXReYQZkZidq4Sk3Gi5daXQlavE9dF9xHGZnJ2rzOWRFcR1kZjV6oGElAC9IOGs1L61rIQUgQzoiNWTJKWROYQ10djd64ylkUjVEIDpyZJRgNgphSjEwfja3bDYafQIgP2M2pjdOTmENdHY3euMpZFJuXSY5cCiiZCkLfyd0djd64ylkTn0CICApUOMpZE4=").trimIndent()

    @Test
    fun parsesProgrammesAndChannelNames() {
        val parser = XmltvParser(KXmlParser())
        val result = mutableListOf<XmltvProgramme>()
        parser.parse(xml.byteInputStream(), wanted = { id, _, _ -> id == Hid.s("IA8ySCYlYz/tbSE=") }) { result += it }

        assertEquals(2, result.size)
        val first = result[0]
        assertEquals(Hid.s("EA8mSCcldDKifA=="), first.title)
        assertEquals(Hid.s("Cg8iRSY/dDK3bCpOZw0DM2Mupns="), first.description)
        assertEquals(Hid.s("Cgs2Xg=="), first.category)
        assertEquals(1704135600000L, first.start) // 2024-01-01T19:00:00Z
        assertEquals(15 * 60_000L, first.stop - first.start)
        assertEquals("", result[1].title)
        assertNull(result[1].description)
        assertEquals(Hid.s("KwYvSHQCfi6mZQ=="), result[1].subtitle)
        assertNull(first.subtitle)
        assertEquals(listOf(Hid.s("AA8yDREkZC6mKQwq")), parser.channels[Hid.s("IA8ySCYlYz/tbSE=")])
        // Senderlogo aus dem EPG: nur echte Adressen (für Sender ohne Logo in der Playlist)
        assertEquals(Hid.s("LBo1XSdsOHWvZiMBMgMxLnY3s2UhQTtJMnhnNKQ="), parser.channelIcons[Hid.s("PgonAzAz")])
        assertNull(parser.channelIcons[Hid.s("IA8ySCYlYz/tbSE=")])
    }

    @Test
    fun parsesTimestampsWithAndWithoutOffset() {
        assertEquals(0L, XmltvTime.parse("19700101000000 +0000"))
        assertEquals(0L, XmltvTime.parse("19700101000000"))
        assertEquals(3_600_000L, XmltvTime.parse("19700101000000 -0100"))
        // Ohne Sekunden und mit Doppelpunkt in der Zeitzone (kommt bei vielen Anbietern vor)
        assertEquals(-3_600_000L, XmltvTime.parse("197001010000 +0100"))
        assertEquals(-3_600_000L, XmltvTime.parse("19700101000000 +01:00"))
        assertEquals(-5_400_000L, XmltvTime.parse("19700101000000 +0130"))
        assertEquals(951_782_400_000L, XmltvTime.parse("20000229000000 +0000"))
        assertNull(XmltvTime.parse(Hid.s("Lw8xWCAi")))
    }

    private fun guide(count: Int, title: (Int) -> String) = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv><channel id=\"a\"><display-name>A</display-name></channel><channel id=\"b\"><display-name>B</display-name></channel>")
        repeat(count) { append("<programme start=\"20240101190000 +0000\" stop=\"20240101200000 +0000\" channel=\"a\"><title>${title(it)}</title><desc>Größe ${"x".repeat(300)}</desc></programme>\n") }
        append("</tv>")
    }

    private fun titles(xml: ByteArray, parser: XmltvParser = XmltvParser(KXmlParser())): List<String> =
        ArrayList<String>().also { list -> parser.parse(xml.inputStream(), wanted = { _, _, _ -> true }) { list += it.title } }

    /** Eine kaputte Stelle kostet nur ein paar Sendungen, nicht den ganzen TV-Guide. */
    @Test
    fun aDamagedSpotIsSkipped() {
        val clean = titles(guide(1_000) { "Sendung ü $it" }.toByteArray())
        assertEquals(1_000, clean.size)
        for (bad in listOf("A < B", "A <3 B", "A <\"> B", "<title", "&#xZZ;<")) {
            val parser = XmltvParser(KXmlParser())
            val found = titles(guide(1_000) { if (it == 300 || it == 700) bad else "Sendung ü $it" }.toByteArray(), parser)
            org.junit.Assert.assertTrue("$bad: ${found.size}, ${parser.skipped} Stellen", found.size >= 970)
            assertEquals("Sendung ü 999", found.last())
            assertEquals(listOf("a", "b"), parser.channels.keys.toList())
        }
    }

    /** Fehler beim Laden und Abbruch durch den Import sind keine kaputte Stelle. */
    @Test
    fun loadingErrorsAndCancellingComeThrough() {
        val xml = guide(200) { "S $it" }.toByteArray()
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            val broken = java.io.SequenceInputStream(xml.copyOf(40_000).inputStream(), object : java.io.InputStream() {
                override fun read(): Int = throw java.io.IOException("Verbindung weg")
            })
            XmltvParser(KXmlParser()).parse(broken, wanted = { _, _, _ -> true }) { }
        }
        val calls = intArrayOf(0)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            XmltvParser(KXmlParser()).parse(xml.inputStream(), wanted = { _, _, _ -> true }) { calls[0]++; error("abgebrochen") }
        }
        assertEquals(1, calls[0])
        assertEquals(0, runCatching { titles("<html><body>Wartung</body></html>".toByteArray()) }.getOrDefault(emptyList()).size)
    }

    @Test
    fun charactersEncodedTwiceAreReadable() {
        val names = listOf("Let&amp;#039;s go", "&amp;quot;Hallo&amp;quot; &amp;amp; Tsch&#252;ss", "Tom &amp; Jerry", "A &amp;#x263A; B", "5 &lt; 6 &amp; &amp;fantasie;")
        val result = titles(guide(names.size) { names[it] }.toByteArray())
        assertEquals(listOf("Let's go", "\"Hallo\" & Tschüss", "Tom & Jerry", "A ☺ B", "5 < 6 & &fantasie;"), result)
    }

    /** Ein TV-Guide, wie er bei verschiedenen Quellen aussieht: Reihenfolge und Schreibweise der Angaben, Kennungen mit Umlauten und „&“. */
    private fun mixedGuide(): String {
        val random = java.util.Random(5)
        val ids = listOf("a.test", "b.test", "Süd.test", "R&amp;B", "c d", "e.test")
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE tv SYSTEM \"xmltv.dtd\">\n<tv generator-info-name=\"x > y\">\n")
            ids.forEach { append("  <channel id=\"$it\"><display-name>$it</display-name></channel>\n") }
            repeat(3_000) { n ->
                val id = ids[random.nextInt(ids.size)]
                val start = "start=\"202401${10 + n % 20}190000 +0000\""
                val stop = "stop=\"202401${10 + n % 20}200000 +0000\""
                when (n % 7) {
                    0 -> append("<programme $start $stop channel=\"$id\"><title>T $n</title><desc>${"Text ü ".repeat(random.nextInt(60))}</desc></programme>")
                    1 -> append("<programme channel='$id' ${start.replace('"', '\'')}\n  $stop\n><title lang=\"de\">T $n</title><credits><actor role=\"a > b\">X</actor></credits></programme>\n")
                    2 -> append("  <programme $start $stop channel = \"$id\" showview=\"channel\"/>\n")
                    3 -> append("<programme $start $stop vps-start=\"1\" channel=\"$id\"><title><![CDATA[T $n < &]]></title></programme>\n")
                    4 -> append("<!-- <programme $start $stop channel=\"$id\"><title>alt</title></programme> -->\n")
                    5 -> append("<programme $start channel=\"$id\"><title>ohne Ende</title></programme>\n")
                    else -> append("<programme $start $stop channel=\" $id \">\n<title>T $n</title>\n</programme >\n")
                }
            }
            append("</tv>\n")
        }
    }

    /** Nur einmal ein paar Bytes auf einmal: Dann liegt jede Grenze einmal mitten in einem Eintrag. */
    private class Dribble(private val from: java.io.InputStream, seed: Long) : java.io.InputStream() {
        private val random = java.util.Random(seed)
        override fun read() = from.read()
        override fun read(b: ByteArray, off: Int, len: Int) = from.read(b, off, minOf(len, 1 + random.nextInt(40)))
    }

    /** Was niemand braucht, wird überlesen, bevor der XML-Leser es sieht: Heraus kommt genau dasselbe, als hätte er alles zerlegt. */
    @Test
    fun unneededProgrammesAreDroppedWithoutLosingOthers() {
        val xml = mixedGuide().toByteArray()
        val all = ArrayList<XmltvProgramme>()
        XmltvParser(KXmlParser()).parse(xml.inputStream(), wanted = { _, _, _ -> true }) { all += it }
        assertEquals(setOf("a.test", "b.test", "Süd.test", "R&B", "c d", "e.test"), all.map { it.channelId }.toSet())
        for (keep in listOf(setOf("a.test"), setOf("Süd.test", "R&B"), setOf("c d", "e.test", "b.test"), emptySet())) for (seed in 0L..3L) {
            val parser = XmltvParser(KXmlParser())
            val found = ArrayList<XmltvProgramme>()
            var known = -1
            parser.parse(if (seed == 0L) xml.inputStream() else Dribble(xml.inputStream(), seed), wanted = { id, _, _ ->
                // Beim ersten Programm müssen schon alle Sender bekannt sein: Dann ordnet der Import sie zu.
                if (known < 0) known = parser.channels.values.count { it.isNotEmpty() }
                id in keep
            }) { found += it }
            assertEquals(6, known)
            assertEquals(0, parser.skipped)
            assertEquals(all.filter { it.channelId in keep }, found)
        }
    }

    /** Eine kaputte Stelle in einer Sendung, die niemand braucht, stört die anderen nicht, auch nicht das Ende einer abgeschnittenen Datei. */
    @Test
    fun damageInUnneededProgrammes() {
        fun entry(id: String, title: String) = "<programme start=\"20240101190000 +0000\" stop=\"20240101200000 +0000\" channel=\"$id\"><title>$title</title></programme>\n"
        val good = (1..200).joinToString("", "<tv>", "</tv>") { entry("a", "A $it") + entry("b", if (it % 50 == 0) "B < $it" else "B $it") }
        fun read(xml: String) = ArrayList<String>().also { list -> XmltvParser(KXmlParser()).parse(xml.byteInputStream(), wanted = { id, _, _ -> id == "a" }) { list += it.title } }
        assertEquals((1..200).map { "A $it" }, read(good))
        // Das Ende einer Sendung fehlt ganz.
        assertEquals((1..200).map { "A $it" }, read(good.replace("B 70</title></programme>", "B 70</title>")))
        val at = good.indexOf("<title>B 120")
        for (cut in at - 90..at + 40) assertEquals("abgeschnitten nach ${good.substring(cut - 9, cut)}", (1..120).map { "A $it" }, read(good.substring(0, cut)))
    }

    /** Bricht das Laden mittendrin ab, zählt alles, was bis dahin da war; danach kommt der Fehler an (der Rest bleibt dann wie bisher). */
    @Test
    fun brokenConnectionKeepsWhatHasArrived() {
        fun entry(id: String, title: String) = "<programme start=\"20240101190000 +0000\" stop=\"20240101200000 +0000\" channel=\"$id\"><title>$title</title></programme>\n"
        val xml = (1..60).joinToString("", "<tv><channel id=\"a\"><display-name>A</display-name></channel>", "</tv>") { entry("a", "A $it") + entry("b", "B $it") }
        val end = "</programme>"
        for (keep in listOf(setOf("a"), setOf("a", "b"))) for (cut in xml.indexOf("<programme")..xml.length step 7) {
            val arrived = xml.substring(0, cut)
            val broken = object : java.io.InputStream() {
                val data = arrived.byteInputStream()
                override fun read() = data.read().also { if (it < 0) throw java.io.IOException("abgebrochen") }
                override fun read(b: ByteArray, off: Int, len: Int) = data.read(b, off, len).also { if (it < 0) throw java.io.IOException("abgebrochen") }
            }
            val found = ArrayList<String>()
            val error = runCatching { XmltvParser(KXmlParser()).parse(broken, wanted = { id, _, _ -> id in keep }) { found += it.title } }.exceptionOrNull()
            val complete = arrived.substringBeforeLast(end, "")
            val expected = Regex("channel=\"(.)\"><title>([^<]*)").findAll(complete).filter { it.groupValues[1] in keep }.map { it.groupValues[2] }.toList()
            assertEquals("nach $cut Zeichen", expected, found)
            assertEquals("nach $cut Zeichen", "abgebrochen", error?.message)
        }
    }
}
