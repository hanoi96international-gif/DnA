package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Löst ein Decoder den anderen ab, geht kein Schlüsselbild verloren, das noch nicht dran war ([TakenPictures]). */
class TakenPicturesTest {
    private val track = Track(0, Codec.H264, null)
    private val taken = TakenPictures()

    private fun sample(ms: Long, bytes: Int = 10) = Sample(track, ByteArray(bytes), ms * 1_000, keyframe = ms % 1_000 == 0L)
    private fun back(clockMs: Long) = taken.giveBack(clockMs * 1_000).map { it.timeUs / 1_000 }

    /** Rundgang 02.01.: bei 3338 ms zum nächsten Schlüsselbild gesprungen, 4000 ms angenommen und abgelöst. Der nächste fing bei 5000 an. */
    @Test
    fun theKeyPictureOfTheJumpIsNotLost() {
        for (ms in 3_000L..3_900 step 20) taken.took(sample(ms), 3_338_000)
        for (ms in listOf(4_000L, 4_060, 4_020)) taken.took(sample(ms), 3_338_000)
        assertEquals(listOf(4_000L, 4_060, 4_020), back(3_400))
        assertEquals("nur einmal", emptyList<Long>(), back(3_400))
    }

    /** `keys` 02.01.: Der alte nahm 5000 und sprang gleich weiter zu 6000. Der neue fing nach 1133 ms bei 6000 an, obwohl 5000 erst in 133 ms dran war. */
    @Test
    fun aSecondJumpKeepsTheNearerKeyPicture() {
        for (ms in listOf(5_000L, 5_060, 5_020, 6_000, 6_060)) taken.took(sample(ms), 4_800_000)
        assertEquals(listOf(5_000L, 5_060, 5_020, 6_000, 6_060), back(4_867))
        // Ist das erste vorbei, bleibt das zweite.
        for (ms in listOf(5_000L, 5_060, 6_000)) taken.took(sample(ms), 4_800_000)
        taken.took(sample(6_060), 5_010_000)
        assertEquals(listOf(6_000L, 6_060), back(5_100))
        for (ms in listOf(5_000L, 5_060, 6_000)) taken.took(sample(ms), 4_800_000)
        assertEquals(listOf(6_000L), back(5_000))
        // Wird es zu viel, geht zuerst die ältere Gruppe.
        taken.took(sample(5_000, bytes = 5 * 1024 * 1024), 0)
        taken.took(sample(5_020), 0)
        taken.took(sample(6_000, bytes = 5 * 1024 * 1024), 0)
        taken.took(sample(6_020), 0)
        assertEquals(listOf(6_000L, 6_020), back(0))
    }

    /** Es war schon dran: Bis zum nächsten ist es dann kürzer, als von dort alles nachzurechnen. */
    @Test
    fun whatIsOverStaysAway() {
        taken.took(sample(4_000), 3_900_000)
        taken.took(sample(4_020), 3_920_000)
        assertEquals(emptyList<Long>(), back(4_010))
        // Und wird auch nicht aufgehoben.
        taken.took(sample(5_000), 4_900_000)
        taken.took(sample(5_020), 5_000_000)
        taken.took(sample(5_040), 4_900_000)
        assertEquals(emptyList<Long>(), back(4_900))
    }

    /** Die Uhr steht noch: Alles kommt zurück, auch was vor der Zielstelle liegt. */
    @Test
    fun beforeTheStartEverythingComesBack() {
        for (ms in listOf(4_000L, 4_060)) taken.took(sample(ms), TakenPictures.ALL)
        assertEquals(listOf(4_000_000L, 4_060_000), taken.giveBack(TakenPictures.ALL).map { it.timeUs })
    }

    /** Ohne Schlüsselbild ist der Rest wertlos, zurückgegebene zählen nur einmal, und der Speicher bleibt begrenzt. */
    @Test
    fun onlyWholeGroups() {
        taken.took(sample(3_980), 0)
        assertEquals(emptyList<Long>(), back(0))
        val large = sample(4_020)
        taken.took(sample(4_000), 0)
        taken.took(large, 0)
        taken.took(large, 0)
        assertEquals(listOf(4_000L, 4_020), back(0))
        for (ms in 4_000L..4_900 step 20) taken.took(sample(ms, bytes = 1024 * 1024), 0)
        assertTrue(taken.giveBack(0).isEmpty())
        taken.took(sample(4_000), 0)
        taken.forget()
        assertTrue(taken.giveBack(0).isEmpty())
    }
}
