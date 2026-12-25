package de.ayutv.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wann der Hauptschlüssel als verloren gelten darf: Danach ist alles Gespeicherte unlesbar. */
class DatabaseKeyTest {
    /** [answers]: Was der Schlüsselspeicher bei jedem Versuch sagt ("ja", "nein" = verweigert, "stumm"); der letzte Eintrag gilt weiter. */
    private class Keystore(private vararg val answers: String) {
        var tries = 0
        var waited = 0L
        private fun now() = answers[(tries - 1).coerceIn(0, answers.lastIndex)]
        fun open(): String? = DatabaseKey.open({ tries++; if (now() == "ja") "Schlüssel" else null }, { now() != "stumm" }, { waited += it })
    }

    @Test
    fun aWorkingKeystoreIsAskedOnce() {
        val store = Keystore("ja")
        assertEquals("Schlüssel", store.open())
        assertEquals(1, store.tries)
        assertEquals(0L, store.waited)
    }

    /** So ging bis 0.75.0 alles verloren: Der Dienst antwortete beim Start ein paar Sekunden nicht. */
    @Test
    fun aSilentKeystoreLosesNothing() {
        val store = Keystore("stumm")
        assertThrows(DatabaseKey.Silent::class.java) { store.open() }
        assertTrue("Wartezeit beim Start: ${store.waited} ms", store.waited in 1_000..4_000)
        assertEquals("Schlüssel", Keystore("stumm", "stumm", "stumm", "ja").open())
    }

    /** Einmal verweigert heißt noch nichts, auch nicht im Wechsel mit Ausfällen. */
    @Test
    fun oneRefusalIsNotALoss() {
        assertEquals("Schlüssel", Keystore("nein", "nein", "ja").open())
        assertEquals("Schlüssel", Keystore("nein", "nein", "nein", "stumm", "nein", "nein", "nein", "nein", "ja").open())
        assertThrows(DatabaseKey.Silent::class.java) { Keystore("nein", "nein", "nein", "nein", "stumm").open() }
    }

    /** Der Dienst arbeitet und kennt den Schlüssel nicht mehr: Dann hilft Warten nicht, die App muss trotzdem aufgehen. */
    @Test
    fun aRefusingKeystoreMeansLost() {
        val store = Keystore("nein")
        assertNull(store.open())
        assertEquals(DatabaseKey.REFUSALS, store.tries)
    }
}
