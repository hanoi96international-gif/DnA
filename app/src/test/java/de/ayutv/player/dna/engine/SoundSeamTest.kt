package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Ein Decoder löst den anderen mitten im Ton ab: keine Probe doppelt, keine zu wenig, egal wie die Zeiten der Pakete gerundet sind. */
class SoundSeamTest {
    private val rate = 48_000
    private val frame = 1_024

    private fun bytes(samples: ShortArray, channels: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2 * channels).order(ByteOrder.LITTLE_ENDIAN).apply { for (v in samples) repeat(channels) { putShort(v) } }.array()

    /** MKV nennt die Zeit eines Pakets in ganzen Millisekunden. */
    private fun timeUs(packet: Int) = (packet * frame * 1_000.0 / rate).let { Math.round(it) * 1_000 }

    /**
     * Der alte schrieb die Pakete bis vor [change], der neue beginnt [priming] früher, und sein Ton liegt [lead] Proben neben dem des alten. Liefert, an welcher
     * Probe des Tons er weitermacht.
     */
    private fun continues(sound: ShortArray, change: Int, priming: Int = 3, lead: Int = 0, gain: Double = 1.0, oldChannels: Int = 2, newChannels: Int = 2): Int {
        val seam = SoundSeam()
        for (p in maxOf(0, change - 6) until change) {
            val pcm = ByteBuffer.wrap(bytes(sound.copyOfRange(p * frame, (p + 1) * frame), oldChannels))
            seam.wrote(pcm, oldChannels, rate, timeUs(p) + frame * 1_000_000L / rate)
        }
        seam.begin()
        for (p in change - priming until change + 4) {
            // Der erste Rahmen eines frischen Decoders ist noch nicht eingeschwungen.
            val own = ShortArray(frame) { n -> ((sound.getOrElse(p * frame + n - lead) { 0 }) * gain * if (p == change - priming) n / frame.toDouble() else 1.0).toInt().toShort() }
            val rest = seam.add(bytes(own, newChannels), frame * 2 * newChannels, newChannels, rate, timeUs(p)) ?: continue
            assertFalse(seam.open)
            val left = rest.pcm.remaining() / (2 * newChannels)
            return (p + 1) * frame - left - lead
        }
        error("keine Stelle gefunden")
    }

    private val music = java.util.Random(3).let { random ->
        val parts = List(12) { Triple(80 + random.nextDouble() * 4_000, random.nextDouble() * 2 * PI, 300 + random.nextDouble() * 1_500) }
        ShortArray(rate * 3) { n -> parts.sumOf { (hz, at, loud) -> loud * sin(2 * PI * hz * n / rate + at) }.toInt().toShort() }
    }
    private val sine = ShortArray(rate * 3) { n -> (9_000 * sin(2 * PI * 440 * n / rate)).toInt().toShort() }

    @Test
    fun noSampleIsLostOrDoubled() {
        for ((name, sound) in listOf("Musik" to music, "Sinus" to sine)) for (change in 10 until 40) for (lead in listOf(0, 7, -13, 40))
            assertEquals("$name, Paket $change, Vorlauf $lead", change * frame, continues(sound, change, lead = lead))
    }

    /** Der eine macht leiser, der andere gibt Mono als Stereo aus: Die Stelle bleibt dieselbe. */
    @Test
    fun loudnessAndChannelsDoNotMatter() {
        for (change in 10 until 20) assertEquals(change * frame, continues(music, change, lead = 9, gain = 0.4, oldChannels = 1, newChannels = 2))
    }

    /** In Stille passt es überall: Dann gilt die Zeit, auf die Millisekunde genau. */
    @Test
    fun inSilenceTheTimeDecides() {
        for (change in 10 until 20) assertTrue(kotlin.math.abs(continues(ShortArray(rate * 3), change) - change * frame) <= 48)
    }

    @Test
    fun withoutOldSoundThereIsNoSeam() {
        val seam = SoundSeam()
        seam.begin()
        assertFalse(seam.open)
    }

    /** Was der alte noch hatte, fehlt (Lücke im Strom): gleich mit dem weiter, was kommt. */
    @Test
    fun afterAGapItGoesOnWithWhatComes() {
        val seam = SoundSeam()
        seam.wrote(ByteBuffer.wrap(bytes(music.copyOfRange(0, frame), 2)), 2, rate, 21_333)
        seam.begin()
        assertNull(seam.add(bytes(music.copyOfRange(0, 512), 2), 2_048, 2, rate, 0))
        val rest = seam.add(bytes(music.copyOfRange(30 * frame, 31 * frame), 2), frame * 4, 2, rate, timeUs(30))
        assertNotNull(rest)
        assertEquals(frame, rest!!.pcm.remaining() / 4)
        assertEquals(timeUs(30), rest.atUs)
    }
}
