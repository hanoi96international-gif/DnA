package de.ayutv

import android.util.Log
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.parse.XmltvParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Kaputte Stellen im TV-Guide mit dem XML-Leser von Android (der Test auf dem PC nimmt einen anderen). */
@RunWith(AndroidJUnit4::class)
class GuideDamageTest {
    private fun guide(bad: String?) = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv><channel id=\"a\"><display-name>A</display-name></channel>")
        repeat(1_000) {
            val title = if (bad != null && (it == 300 || it == 700)) bad else "Sendung ü $it"
            append("<programme start=\"20240101190000 +0000\" stop=\"20240101200000 +0000\" channel=\"a\"><title>$title</title><desc>Größe ${"x".repeat(300)}</desc></programme>\n")
        }
        append("</tv>")
    }.toByteArray()

    @Test
    fun onlyTheDamagedSpotIsMissing() {
        for (bad in listOf(null, "A < B", "A <3 B", "A & B", "A <\"> B", "<title", "&#xZZ;<", "&#0;")) {
            val parser = XmltvParser(Xml.newPullParser())
            val titles = ArrayList<String>()
            parser.parse(guide(bad).inputStream(), wanted = { _, _, _ -> true }) { titles += it.title }
            Log.i("AyuSchaden", "TV-Guide mit ${bad ?: "nichts"}: ${titles.size} Sendungen, ${parser.skipped} Stellen übersprungen")
            assertTrue("$bad: ${titles.size}", titles.size >= if (bad == null) 1_000 else 970)
            assertEquals("$bad", "Sendung ü 999", titles.last())
        }
    }
}
