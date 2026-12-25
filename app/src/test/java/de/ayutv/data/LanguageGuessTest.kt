package de.ayutv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanguageGuessTest {
    @Test
    fun germanLiveSubtitles() {
        assertEquals("de", Languages.guess(listOf("aber nicht zu stark", "Das ist doch klar, ich weiß es nicht.")))
    }

    @Test
    fun englishSubtitles() {
        assertEquals("en", Languages.guess(listOf("I don't know what you mean.", "Where is my brother? It's not here.")))
    }

    @Test
    fun tooShortOrUnclear() {
        assertNull(Languages.guess(listOf("Hallo")))
        assertNull(Languages.guess(listOf("♪ ♪ ♪")))
    }

    @Test
    fun onlyClearTextDecidesAboutATrack() {
        val german = listOf("Wo ist mein Bruder?", "Er war gestern noch hier, das weiß ich genau.", "Wir müssen los, bevor es dunkel wird.",
            "Das glaube ich dir nicht.", "Setz dich bitte und hör mir zu.")
        assertEquals("de", Languages.recognize(german))
        assertNull("zu wenig", Languages.recognize(german.take(1)))
        assertEquals("zwei eindeutige Zeilen", "de", Languages.recognize(german.takeLast(2)))
        assertNull("nur Namen und Ausrufe", Languages.recognize(listOf("Danke für alles.", "Halt! Stopp! Komm her!", "Otto! Anna! Hier drüben, schnell!", "Polizei! Hände hoch!")))
        val english = listOf("Where is my brother?", "He was here yesterday, I know it.", "We have to go before it gets dark.",
            "I don't believe you.", "Please sit down and listen to me.")
        assertEquals("en", Languages.recognize(english))
        // Verwandte Sprachen, für die es hier keine Wörter gibt: lieber nichts sagen als etwas Falsches.
        assertNull("Niederländisch", Languages.recognize(listOf("Waar is mijn broer?", "Hij was hier gisteren nog, dat weet ik zeker.",
            "We moeten gaan voordat het donker wordt.", "Ik geloof je niet, dat is de waarheid.", "Ga zitten en luister naar mij.")))
        assertNull("Dänisch", Languages.recognize(listOf("Hvor er min bror?", "Han var her i går, det ved jeg.", "Vi må af sted, før det bliver mørkt.",
            "Det tror jeg ikke på, du lyver.", "Sæt dig ned og hør på mig.")))
        assertNull("Portugiesisch", Languages.recognize(listOf("Onde está o meu irmão?", "Ele esteve aqui ontem, eu sei disso.",
            "Temos de ir antes que escureça.", "Não acredito em ti, isso é mentira.", "Senta-te, por favor, e ouve o que digo.")))
        assertNull("Zweisprachig", Languages.recognize(german + english))
    }
}
