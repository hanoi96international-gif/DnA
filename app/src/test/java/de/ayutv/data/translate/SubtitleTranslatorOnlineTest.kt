package de.ayutv.data.translate

import de.ayutv.data.repo.Translator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleTranslatorOnlineTest {
    /** Wie DeepL: übersetzt online und nimmt einen Zusammenhang an. */
    private class Online : Translator {
        val calls = mutableListOf<Pair<List<String>, String?>>()
        override val name = "online"
        override fun supports(language: String) = true
        override fun online(target: String) = true
        override suspend fun translate(texts: List<String>, target: String) = translate(texts, target, null, null)
        override suspend fun translate(texts: List<String>, target: String, source: String?, context: String?): List<String> {
            calls += texts to context
            return texts.map { "T:$it" }
        }
    }

    @Test
    fun onlineTranslatorGetsContextInsteadOfASecondPaidPass() = runBlocking {
        val online = Online()
        val smart = SubtitleTranslator(online, emptySet())
        val out = smart.translate(listOf("Do you love him?", "Yes."), "id", "en", before = "We met in Paris." to "Kami bertemu di Paris.")
        assertEquals(listOf("T:Do you love him?", "T:Yes."), out)
        // Ein einziger Aufruf: Die kurze Zeile „Yes.“ wird nicht noch einmal mit dem Satz davor (bezahlt) übersetzt.
        assertEquals(1, online.calls.size)
        assertEquals("We met in Paris. Do you love him? Yes.", online.calls.single().second)
    }
}
