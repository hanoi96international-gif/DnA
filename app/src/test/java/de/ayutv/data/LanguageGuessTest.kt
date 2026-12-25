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

    private val englishTalk = """
        Where have you been? I was waiting for you all night. | You said you would be home before dark. | I know, and I'm sorry. The car broke down.
        Did you call the police? | No, I didn't think it was that bad. | Listen to me, we have to leave this house now. | What are you talking about?
        They know where we are, and they are coming for us. | I can't just leave, my brother is still upstairs. | Then go and get him, but be quick.
        Do you have the keys? | They are on the table next to the door. | Is there anything to eat in the kitchen? | Just bread and some cheese.
        Take it with you, it's a long way to the border. | Who is that man at the window? | Don't look at him. Keep walking. | He was in the train this morning.
        That's not possible, nobody knew that we were on it. | I told my sister. She is the only one. | You did what? | I thought we could trust her.
        We can't trust anyone, not even your family. | So what do we do? | We wait until it's quiet and then we take the boat. | And if they find us?
        Then we tell them the truth. | You think they will believe us? | No, but it is all we have. | Be careful, the stairs are wet. | Thank you for this.
    """
    private val indonesianTalk = """
        Dari mana saja kamu? Aku menunggumu semalaman. | Katamu kamu akan pulang sebelum gelap. | Aku tahu, maaf. Mobilnya mogok di jalan.
        Apa kamu menelepon polisi? | Tidak, kupikir tidak separah itu. | Dengarkan aku, kita harus pergi dari rumah ini sekarang. | Kamu bicara apa?
        Mereka tahu kita ada di mana, dan mereka sedang menuju ke sini. | Aku tidak bisa pergi begitu saja, adikku masih di atas. | Jemput dia, tapi cepat.
        Kamu bawa kuncinya? | Ada di atas meja di dekat pintu. | Apa ada makanan di dapur? | Cuma roti dan sedikit keju. | Siapa laki-laki di dekat jendela itu?
        Bawa saja, perjalanan ke perbatasan masih jauh. | Jangan lihat dia. Terus berjalan. | Dia ada di kereta tadi pagi. | Itu tidak mungkin, tidak ada yang tahu.
        Aku memberi tahu kakakku. Hanya dia. | Kamu melakukan apa? | Kupikir kita bisa percaya padanya. | Kita tidak bisa percaya siapa pun, bahkan keluargamu.
        Jadi kita harus bagaimana? | Kita tunggu sampai sepi, lalu naik perahu. | Dan kalau mereka menemukan kita? | Kita katakan yang sebenarnya.
        Menurutmu mereka akan percaya? | Tidak, tapi hanya itu yang kita punya. | Hati-hati, tangganya basah. | Terima kasih untuk semua ini. | Ayo, kita berangkat.
    """

    private fun lines(talk: String) = talk.split('|', '\n').map(String::trim).filter(String::isNotEmpty)

    /** Bei OpenSubtitles lagen englische Dateien unter „Indonesisch“ (Meldung vom 25.12.). Eine richtige darf nie verworfen werden. */
    @Test
    fun fileInAnotherLanguageThanPromised() {
        val english = lines(englishTalk)
        val indonesian = lines(indonesianTalk)
        assertEquals("en", Languages.otherThan("id", english)?.code)
        assertEquals("Englisch", Languages.otherThan("de", english)?.label)
        assertEquals("en", Languages.otherThan("ru", english)?.code)
        assertNull("richtig", Languages.otherThan("en", english))
        assertNull("richtig", Languages.otherThan("id", indonesian))
        assertNull("ohne eigene Wörter: nicht sicher", Languages.otherThan("ms", english))
        assertNull("zweisprachig: Indonesisch steht dabei", Languages.otherThan("id", english.zip(indonesian).flatMap { (a, b) -> listOf(b, a) }))
        assertNull("zu wenig Text", Languages.otherThan("id", english.take(8)))
        // Verwandte Sprache mit vielen gleichen Wörtern (Portugiesisch und Spanisch): nicht verwerfen.
        val portuguese = lines("""
            Onde é que estiveste? Esperei por ti a noite toda. | Disseste que voltavas antes de escurecer. | Eu sei, desculpa. O carro avariou no caminho para casa.
            Ligaste para a polícia? | Não, não pensei que fosse tão grave. | Ouve, temos de sair desta casa agora. | De que é que estás a falar? | Eles sabem onde estamos.
            Não posso ir embora assim, o meu irmão ainda está lá em cima. | Então vai buscá-lo, mas depressa. | Tens as chaves? | Estão na mesa ao lado da porta.
            Há alguma coisa para comer na cozinha? | Só pão e um pouco de queijo. | Leva-o contigo, o caminho até à fronteira é longo. | Quem é aquele homem à janela?
            Não olhes para ele, continua a andar. | Ele estava no comboio esta manhã. | Isso não é possível, ninguém sabia. | Contei à minha irmã, só a ela.
            O que é que fizeste? | Pensei que podíamos confiar nela. | Não podemos confiar em ninguém, nem na tua família. | E agora o que fazemos? | Esperamos e depois apanhamos o barco.
            E se nos encontrarem? | Então dizemos a verdade. | Achas que vão acreditar em nós? | Não, mas é tudo o que temos. | Cuidado, as escadas estão molhadas. | Obrigado por tudo.
        """)
        assertNull("Portugiesisch", Languages.otherThan("pt", portuguese))
        val russian = List(20) { "Где ты был? Я ждал тебя всю ночь. Ты сказал, что вернёшься до темноты." }
        assertNull("eigene Schrift", Languages.otherThan("ru", russian))
        assertEquals("eine Sprache mit anderer Schrift", Languages.otherThan("id", russian)?.label)
        assertNull("beide Schriften", Languages.otherThan("ku", russian))
    }
}
