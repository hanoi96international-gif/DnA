package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live-Sender liefert nichts: von selbst weiter versuchen, und nicht jeden Sender für defekt halten. */
class LiveRetryTest {
    private val offline = 2_001
    private val refused = 2_004
    private val decoder = 4_003

    /** Leitung, Proxy oder Anbieter weg – auch für eine halbe Stunde: Es geht jede Minute weiter, nie „für immer schwarz“. */
    @Test
    fun networkFailuresNeverEnd() {
        assertEquals(listOf(10, 20, 30, 45, 60, 60), (0..5).map { LiveRetry.waitSeconds(it, offline) })
        assertEquals(60, LiveRetry.waitSeconds(500, offline))
        assertEquals(60, LiveRetry.waitSeconds(500, refused))
    }

    /** Decoder oder Format: nur ein paar Versuche, jeder legt einen neuen Decoder an. */
    @Test
    fun decoderFailuresEnd() {
        assertEquals(45, LiveRetry.waitSeconds(3, decoder))
        assertNull(LiveRetry.waitSeconds(4, decoder))
        assertNull("Daten kommen, aber kein Bild", LiveRetry.waitSeconds(4, 2_000))
    }

    /** Fassung fällt aus, die nächste läuft: Die erste ist gestört. */
    @Test
    fun anotherVariantWorks() {
        val channels = FailedChannels()
        channels.failed("hd", 1_000)
        assertEquals(listOf("hd"), channels.works("sd", 20_000))
        assertTrue(channels.works("sd", 21_000).isEmpty())
    }

    /** Ausfall von zehn Minuten, danach läuft wieder etwas: Kein Sender ist schuld, der so lange davor scheiterte. */
    @Test
    fun outageBlamesNobody() {
        val channels = FailedChannels()
        channels.failed("a", 0)
        channels.failed("b", 60_000)
        channels.failed("c", 120_000)
        assertTrue(channels.works("d", 600_000).isEmpty())
    }

    /** Derselbe Sender kommt wieder: war nur eine Störung der Leitung. */
    @Test
    fun sameChannelRecovers() {
        val channels = FailedChannels()
        channels.failed("a", 1_000)
        assertTrue(channels.works("a", 5_000).isEmpty())
        assertTrue(channels.works("b", 6_000).isEmpty())
    }
}
