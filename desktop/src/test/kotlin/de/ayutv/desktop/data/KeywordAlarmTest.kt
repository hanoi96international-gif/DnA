package de.ayutv.desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeywordAlarmTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private fun channel(id: Int, name: String) = Channel("1:c:$id", 1, name, "Alle", url = "http://x.invalid/$id", number = id)
    private fun show(inHours: Int, title: String, subtitle: String? = null, flags: Int = 0) =
        Programme(now + inHours * hour, now + (inHours + 1) * hour, title, subtitle, flags = flags)

    @Test
    fun wordsFromTheField() {
        assertEquals(setOf("Krimi", "Finale"), KeywordAlarm.words(" Krimi, Finale ,,ab, krimi"))
        assertTrue(KeywordAlarm.words(" , ").isEmpty())
    }

    @Test
    fun findsWhatIsNewAndStillToCome() {
        val hd = channel(1, "Eins HD")
        val sd = channel(2, "Eins SD")
        val guide = mapOf(
            hd.key to listOf(show(-1, "Krimi von gestern"), show(2, "Ein KRIMI aus dem Norden"), show(5, "Kochen", "mit dem Krimiautor"), show(9 * 24, "Krimi in neun Tagen")),
            sd.key to listOf(show(2, "Ein Krimi aus dem Norden"), show(8, "Krimi, alt", flags = 1)),
        )
        val found = KeywordAlarm.find(setOf("krimi"), listOf(sd, hd), guide, now)
        assertEquals("keine Wiederholung, nichts Vergangenes, je einmal", listOf(now + 2 * hour, now + 5 * hour), found.map { it.start })
        assertTrue("auf dem besseren Sender", found.all { it.channelKey == hd.key })
        assertTrue("zu kurz", KeywordAlarm.find(setOf("er"), listOf(hd), guide, now).isEmpty())
        assertEquals(1, KeywordAlarm.find(setOf("krimi"), listOf(hd), guide, now, perWord = 1).size)
    }
}
