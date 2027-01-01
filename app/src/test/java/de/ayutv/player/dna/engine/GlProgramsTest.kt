package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Der Prozessor rechnet beim Zeichnen beide Zweige jeder Abfrage aus (siehe [GlPrograms]). Deshalb darf im Programm für eine Art von Bild nichts stehen, was nur
 * eine andere braucht. Auf dem gebremsten Testgerät dauerte ein gewöhnliches Bild sonst dreimal so lange, und nach dem Spulen kam es 15 s lang nicht nach.
 */
class GlProgramsTest {
    private fun count(source: String, what: String) = source.split(what).size - 1

    private fun assertOnlyWhatIsNeeded(what: String, source: String, half: Boolean, curves: Boolean) {
        assertEquals("$what: genau ein Hauptteil", 1, count(source, "void main()"))
        assertFalse("$what: Abfrage", "if (" in source || " ? " in source)
        assertEquals("$what: Halbbild", half, "floor(" in source)
        assertEquals("$what: Farbkurve", curves, "pow(" in source)
    }

    @Test
    fun ownDecoderPaysOnlyForWhatThePictureNeeds() {
        for (half in listOf(false, true)) for (colors in GlYuvRenderer.Colors.entries) {
            val source = GlYuvRenderer.fragment(GlYuvRenderer.Kind(colors, half))
            assertOnlyWhatIsNeeded("$colors, halb $half", source, half, curves = colors != GlYuvRenderer.Colors.SDR && colors != GlYuvRenderer.Colors.AS_IS)
        }
        assertEquals("ein Lesevorgang je Ebene", 3, count(GlYuvRenderer.fragment(GlYuvRenderer.Kind()), "texture2D("))
    }

    @Test
    fun deviceDecoderPaysOnlyForWhatThePictureNeeds() {
        for (half in listOf(false, true)) for (pq in listOf(false, true)) {
            assertOnlyWhatIsNeeded("PQ $pq, halb $half", GlDeinterlacer.fragment(GlDeinterlacer.Kind(half, pq)), half, curves = pq)
        }
        assertEquals("ein Lesevorgang", 1, count(GlDeinterlacer.fragment(GlDeinterlacer.Kind()), "texture2D("))
    }

    @Test
    fun everythingUsedIsDeclared() {
        val sources = GlYuvRenderer.Colors.entries.flatMap { c -> listOf(false, true).map { GlYuvRenderer.fragment(GlYuvRenderer.Kind(c, it)) } } +
            listOf(false, true).flatMap { h -> listOf(false, true).map { GlDeinterlacer.fragment(GlDeinterlacer.Kind(h, it)) } }
        for (source in sources) for (name in Regex("\\b(u[A-Z]\\w*|TO709|pqToLight|pqToSdr|picture|shown|plane|row)\\b").findAll(source).map { it.value }.toSet()) {
            val declared = Regex("(uniform|const|vec3|vec4|float) (\\w+ )?$name\\b").find(source)
            assertTrue("$name fehlt in:\n$source", declared != null && declared.range.first <= source.indexOf(name))
        }
    }
}
