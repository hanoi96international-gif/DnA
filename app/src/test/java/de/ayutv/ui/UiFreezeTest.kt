package de.ayutv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unterscheidet „eine Stelle im Hauptthread war langsam“ von „die ganze App stand“. */
class UiFreezeTest {
    private fun ms(v: Long) = v * 1_000_000L

    @Test
    fun lateSamplerMeansTheWholeAppStood() {
        UiPerformance.noteFreeze(ms(1_000), ms(1_030), seen = true)
        assertEquals("pünktlich aufgewacht", null, UiPerformance.freezeText())
        UiPerformance.noteFreeze(ms(1_000), ms(9_000), seen = false)
        assertEquals("im Hintergrund hält Android die App an", null, UiPerformance.freezeText())
        UiPerformance.noteFreeze(ms(10_000), ms(10_520), seen = true)
        assertTrue(UiPerformance.freezeText()!!, "1× (zusammen 500 ms, längstens 500 ms)" in UiPerformance.freezeText()!!)
        assertTrue("Aufgabe im selben Zeitraum", UiPerformance.frozenDuring(ms(9_980), ms(10_540)))
        assertFalse("lange Aufgabe, in der die App nur kurz stand", UiPerformance.frozenDuring(ms(9_000), ms(10_600)))
        assertFalse("anderer Zeitraum", UiPerformance.frozenDuring(ms(12_000), ms(12_100)))
    }
}
