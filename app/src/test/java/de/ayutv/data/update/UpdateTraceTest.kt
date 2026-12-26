package de.ayutv.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Zeile „Letztes Update“ im Kurzbericht. */
class UpdateTraceTest {
    private val asked = 1_800_000_000_000L

    @Test fun ohneUpdateKeineZeile() = assertNull(UpdateTrace.describe(null, null, 0, 0, 0, emptyList()))

    @Test fun ablaufMitGruenden() {
        val text = UpdateTrace.describe(
            "0.74.8", "0.74.9", asked, asked + 95_000, asked + 110_000,
            listOf(
                UpdateTrace.Exit(asked + 100_000, "zu wenig Speicher, zu sehen"),
                UpdateTrace.Exit(asked + 60_000, "vom System"),
                UpdateTrace.Exit(asked - 60_000, "Absturz"),
                UpdateTrace.Exit(asked + 3_600_000, "von selbst"),
            ),
        )!!
        assertTrue(text, text.startsWith("0.74.8 → 0.74.9, Installer geöffnet "))
        assertTrue(text, ", installiert nach 95 s, geöffnet 15 s danach; beendet: " in text)
        assertEquals(2, text.substringAfter("beendet: ").split("; ").size)
        assertTrue(text, text.indexOf("vom System") < text.indexOf("zu wenig Speicher, zu sehen"))
    }

    /** Der Zeitpunkt kommt von Android selbst, nicht von der Meldung, die auf dem Stick erst nach dem Öffnen eintrifft. */
    @Test fun jedeInstallationZaehltEinmal() {
        assertFalse("erste Installation ist kein Update", UpdateTrace.isNewInstall(asked, asked, 0, false))
        assertTrue("Update", UpdateTrace.isNewInstall(asked - 1, asked, 0, false))
        assertFalse("steht schon da", UpdateTrace.isNewInstall(asked - 1, asked, asked, true))
        assertTrue("nächstes Update", UpdateTrace.isNewInstall(asked - 1, asked + 5_000, asked, false))
        assertTrue("dieselbe Fassung noch einmal", UpdateTrace.isNewInstall(asked - 1, asked + 5_000, asked, true))
        assertFalse("0.75.0 hat den Zeitpunkt der Meldung eingetragen", UpdateTrace.isNewInstall(asked - 1, asked, asked + 60_000, true))
        assertTrue("dasselbe, aber von einer früheren Fassung", UpdateTrace.isNewInstall(asked - 1, asked, asked + 60_000, false))
    }

    @Test fun nichtInstalliertUndVonAussen() {
        assertTrue(UpdateTrace.describe("0.74.8", "0.74.9", asked, 0, 0, emptyList())!!.endsWith(", nicht installiert"))
        val outside = UpdateTrace.describe(null, "0.74.9", 0, asked, 0, emptyList())!!
        assertTrue(outside, outside.startsWith("auf 0.74.9, nicht aus der App heraus, installiert ") && outside.endsWith(", noch nicht geöffnet"))
    }
}
