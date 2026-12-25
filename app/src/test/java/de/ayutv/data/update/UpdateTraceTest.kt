package de.ayutv.data.update

import org.junit.Assert.assertEquals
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

    @Test fun nichtInstalliertUndVonAussen() {
        assertTrue(UpdateTrace.describe("0.74.8", "0.74.9", asked, 0, 0, emptyList())!!.endsWith(", nicht installiert"))
        val outside = UpdateTrace.describe(null, "0.74.9", 0, asked, 0, emptyList())!!
        assertTrue(outside, outside.startsWith("auf 0.74.9, nicht aus der App heraus, installiert ") && outside.endsWith(", noch nicht geöffnet"))
    }
}
