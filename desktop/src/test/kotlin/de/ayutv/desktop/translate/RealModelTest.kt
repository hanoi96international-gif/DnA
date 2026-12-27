package de.ayutv.desktop.translate

import de.ayutv.player.dna.engine.SubtitleImage
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import kotlin.system.measureTimeMillis

/**
 * Übersetzer und Texterkennung der Windows-App mit den echten Modellen aus dem Internet (rund 120 MB). Läuft in der CI in einem
 * eigenen Schritt (desktop.yml, DNA_MODELLE = Ordner für die Modelle), sonst nicht.
 */
class RealModelTest {
    private val dir = System.getenv("DNA_MODELLE")?.let(::File)

    @Before fun onlyWithModels() = assumeTrue("DNA_MODELLE fehlt", dir != null)

    @Test
    fun translatesOnThePc() = runBlocking {
        val translator = PcTranslator(File(dir, "uebersetzer"), OkHttpClient())
        val lines = listOf("Where have you been all night?", "I don't want to talk about it.", "Close the door, please.")
        val german = translator.translate(lines, "de", "en")
        println("Übersetzt: $german")
        assertTrue("$german", "Nacht" in german[0] && "Tür" in german[2] && german.none { it in lines })
        val ms = measureTimeMillis { translator.translate(List(10) { "He came home at $it o'clock in the morning." }, "de", "en") } / 10
        println("$ms ms je Zeile")
        assertTrue("$ms ms je Zeile", ms < 2_000)
        translator.release()
    }

    @Test
    fun readsAndTranslatesImageSubtitles() = runBlocking {
        val ocr = PcOcr(File(dir, "texterkennung"), OkHttpClient())
        val text = ocr.recognize(LiveTranslation.gray(listOf(image("Where have you been", 860), image("all night, my friend?", 940))))
        println("Gelesen: $text")
        assertTrue(text, "Where have you been" in text && "my friend" in text)
        val translator = PcTranslator(File(dir, "uebersetzer"), OkHttpClient())
        val german = translator.translate(listOf(text), "de", "en").single()
        println("Übersetzt: $german")
        assertTrue(german, "Nacht" in german && "Freund" in german)
        translator.release()
        ocr.release()
    }

    /** Eine Zeile, wie sie auf Blu-rays steht: weiß mit schwarzem Rand, ringsum durchsichtig. */
    private fun image(text: String, y: Int): SubtitleImage {
        val image = BufferedImage(900, 72, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val shape = Font(Font.SANS_SERIF, Font.PLAIN, 52).createGlyphVector(g.fontRenderContext, text).getOutline(20f, 54f)
        g.color = Color.BLACK
        g.stroke = BasicStroke(6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(shape)
        g.color = Color.WHITE
        g.fill(shape)
        g.dispose()
        return SubtitleImage(500, y, 900, 72, image.getRGB(0, 0, 900, 72, null, 0, 900), 1920, 1080)
    }
}
