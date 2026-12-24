package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fehlertexte für Filme: der Grund statt „Sender liefert gerade nichts“, und keine sinnlosen Wiederholungen. */
class FilmErrorTest {
    @Test
    fun missingFileIsFinalAtOnce() {
        val m = "Datei lässt sich nicht lesen (HTTP 404)"
        assertTrue(FilmError.isFinal(m, 0))
        assertEquals("Der Anbieter hat diese Datei nicht (mehr) – 404", FilmError.text(m, false))
    }

    @Test
    fun unknownFormatIsFinalAtOnce() {
        val m = "Dateiformat AVI nicht unterstützt"
        assertTrue(FilmError.isFinal(m, 0))
        assertEquals("Der Film liegt beim Anbieter als AVI-Datei – dieses alte Format kann die App nicht abspielen", FilmError.text(m, true))
    }

    @Test
    fun noPictureIsTriedTwice() {
        val m = "DNA Engine: kein Bild nach 25 s: Datei liefert nur Ton · Bild 0 empfangen/0 im Vorrat, Ton 300, 900 KB"
        assertFalse(FilmError.isFinal(m, 0))
        assertTrue(FilmError.isFinal(m, 1))
        assertEquals("Die Datei beim Anbieter liefert nur Ton, kein Bild", FilmError.text(m, true))
        val decoder = "DNA Engine: kein Bild nach 25 s: OMX.MTK.VIDEO.DECODER.AVC liefert nichts · Bild 40 empfangen/3 im Vorrat, Ton 300, 900 KB"
        assertEquals("Der Film zeigt kein Bild: OMX.MTK.VIDEO.DECODER.AVC liefert nichts", FilmError.text(decoder, true))
    }

    @Test
    fun limitsAndLostConnectionsAreRetried() {
        for (m in listOf("Datei lässt sich nicht lesen (HTTP 509)", "Verbindung zum Film abgebrochen (timeout)", null)) assertFalse(FilmError.isFinal(m, 1))
        assertEquals("Verbindung zum Film abgebrochen (Anbieter oder Proxy-Weg)", FilmError.text("Verbindung zum Film abgebrochen (timeout)", true))
    }
}
