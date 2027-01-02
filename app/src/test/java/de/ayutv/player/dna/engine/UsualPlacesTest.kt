package de.ayutv.player.dna.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Wie viele fertige Bilder warten können, zeigt sich erst, wenn der Decoder einmal stillstand. Danach weiß es der nächste Sender ([UsualPlaces]). */
class UsualPlacesTest {
    @After
    fun tearDown() = UsualPlaces.forget()

    @Test
    fun theNextChannelKnowsThem() {
        val handover = EarlyHandover()
        UsualPlaces.after("a", handover)
        assertNull(UsualPlaces["a"])
        for (i in 0 until 3) handover.given(500_000L + i * 20_000, 0)
        handover.out(530_000, 50_000)
        UsualPlaces.after("a", handover)
        assertEquals(EarlyHandover.Places(3, worksOn = false), UsualPlaces["a"])
        assertNull(UsualPlaces["b"])
        // Gleich nach dem Öffnen steht noch nichts fest. Das löscht nicht, was bekannt war.
        UsualPlaces.after("a", EarlyHandover())
        assertEquals(3, EarlyHandover(UsualPlaces["a"]).most)
    }
}
