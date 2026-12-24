package de.ayutv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wann eine Liste auf einem schwachen Gerät lieber springt, statt ruckelnd zu gleiten. */
class GlideJudgeTest {
    private fun GlideJudge.play(vararg skipped: Int, times: Int): Boolean {
        var given = false
        repeat(times) { for (n in skipped) given = frame(n) || given }
        return given
    }

    /** Ab und zu ein ausgelassenes Bild: Die Liste gleitet weiter. */
    @Test
    fun smoothDeviceKeepsGliding() {
        assertFalse(GlideJudge().play(0, 0, 0, 0, 0, 0, 0, 1, times = 50))
    }

    /** Jedes zweite Bild fehlt: springen. Aber erst nach genug Bildern, nicht schon beim ersten Tastendruck. */
    @Test
    fun slowDeviceStopsGliding() {
        val judge = GlideJudge()
        assertFalse(judge.play(1, times = 89))
        assertTrue(judge.play(1, times = 1))
    }

    /** Einzelne lange Pausen (Speicherbereinigung, Seite lädt) beenden das Gleiten nicht. */
    @Test
    fun singleLongPausesDoNotCount() {
        val judge = GlideJudge()
        assertFalse(judge.play(0, times = 60))
        assertFalse(judge.play(80, times = 3))
        assertFalse(judge.play(0, times = 200))
    }

    /** Alte Bilder fallen heraus: Lief es anfangs schlecht, zählt nur, wie es jetzt läuft. */
    @Test
    fun onlyTheLastPicturesCount() {
        val judge = GlideJudge(window = 10)
        judge.play(2, times = 9)
        judge.play(0, times = 10)
        assertFalse(judge.play(0, 0, 0, 0, 1, times = 20))
    }
}
