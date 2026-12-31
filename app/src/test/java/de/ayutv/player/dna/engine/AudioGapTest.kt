package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioGapTest {
    private val s = 1_000_000L

    /** Kurzbericht 24.12., 02:33: 22 s Bild im Vorrat, kein Ton, das Bild stand. */
    @Test
    fun liveVideoFarAheadMeansTheAudioIsGone() {
        assertTrue(AudioGap.missing(live = true, videoLeadUs = 22 * s, limitUs = 30 * s, bufferingMs = 0, full = false))
        assertFalse("nur etwas später", AudioGap.missing(live = true, videoLeadUs = 2 * s, limitUs = 30 * s, bufferingMs = 5_000, full = false))
        // Kleiner Vorrat: Vier Sekunden erreicht er nie.
        assertTrue(AudioGap.missing(live = true, videoLeadUs = 3 * s, limitUs = 4 * s, bufferingMs = 0, full = false))
        assertFalse("beides leer: puffern", AudioGap.missing(live = true, videoLeadUs = 0, limitUs = 30 * s, bufferingMs = 5_000, full = false))
    }

    @Test
    fun filmsWaitLonger() {
        assertFalse(AudioGap.missing(live = false, videoLeadUs = 20 * s, limitUs = 60 * s, bufferingMs = 1_000, full = false))
        assertTrue(AudioGap.missing(live = false, videoLeadUs = 20 * s, limitUs = 60 * s, bufferingMs = 6_000, full = false))
        assertFalse(AudioGap.missing(live = false, videoLeadUs = 6 * s, limitUs = 60 * s, bufferingMs = 20_000, full = false))
        assertTrue("Speicher voll: es kommt nichts mehr nach", AudioGap.missing(live = false, videoLeadUs = 6 * s, limitUs = 60 * s, bufferingMs = 2_000, full = true))
    }

    @Test
    fun gapOrTimeJump() {
        fun video(from: Long, to: Long) = generateSequence(from) { it + 40_000 }.takeWhile { it <= to }
        assertTrue("Bild läuft durch", AudioGap.coveredByVideo(video(10 * s, 20 * s), endUs = 10 * s, timeUs = 18 * s))
        assertFalse("auch das Bild springt", AudioGap.coveredByVideo(video(9 * s, 10 * s) + video(18 * s, 20 * s), endUs = 10 * s, timeUs = 18 * s))
        assertFalse("Bild beginnt erst nach der Lücke", AudioGap.coveredByVideo(video(18 * s, 20 * s), endUs = 10 * s, timeUs = 18 * s))
        assertFalse("kein Bild", AudioGap.coveredByVideo(emptySequence(), endUs = 10 * s, timeUs = 18 * s))
        assertFalse("Bild reicht nicht so weit", AudioGap.coveredByVideo(video(10 * s, 12 * s), endUs = 10 * s, timeUs = 18 * s))
    }

    // ---------------------------------------------------------------- Ton und seine Zeiten

    /** Blöcke zu 20 ms spielen; zurück kommt, wie weit der gespielte Ton zuletzt neben seiner Zeit lag (µs) und was gefüllt wurde. */
    private fun play(drift: AudioDrift, times: List<Long>): Pair<Long, Long> {
        var clockUs = times.first()
        var filled = 0L
        var errorUs = 0L
        drift.start(times.first(), 48_000)
        times.forEachIndexed { i, t ->
            val fix = drift.check(t, nowMs = i * 20L)
            if (fix <= -20_000) return@forEachIndexed
            val cut = if (fix < 0) -fix else 0L
            if (fix > 0) {
                drift.wrote((fix * 48 / 1_000).toInt())
                clockUs += fix
                filled += fix
            }
            errorUs = t + cut - clockUs
            drift.wrote((960 - cut * 48 / 1_000).toInt())
            clockUs += 20_000 - cut
        }
        return errorUs to filled
    }

    @Test
    fun missingAudioIsFilledWithSilence() {
        val (error, filled) = play(AudioDrift(), (0 until 100L).map { it * 20_000 } + (0 until 100L).map { 3_200_000 + it * 20_000 })
        assertTrue("Ton liegt $error µs neben dem Bild", kotlin.math.abs(error) < 25_000)
        assertEquals(1_200_000L, filled)
    }

    @Test
    fun manySmallHolesAddUp() {
        // Alle 10 Blöcke fehlen 40 ms.
        val times = (0 until 500L).map { it * 20_000 + it / 10 * 40_000 }
        val (error, _) = play(AudioDrift(), times)
        assertTrue("$error", kotlin.math.abs(error) <= AudioDrift.LIMIT_US + 60_000)
    }

    @Test
    fun repeatedAudioIsSkipped() {
        val (error, filled) = play(AudioDrift(), (0 until 100L).map { it * 20_000 } + (0 until 200L).map { 1_000_000 + it * 20_000 })
        assertTrue("$error", kotlin.math.abs(error) < 25_000)
        assertEquals(0L, filled)
    }

    @Test
    fun singleWrongTimesAndJitterAreIgnored() {
        val times = (0 until 200L).map { it * 20_000 + if (it == 50L) 900_000 else if (it % 2 == 0L) 8_000 else 0 }
        assertEquals(0L, play(AudioDrift(), times).second)
    }

    /** Ton mit unbrauchbaren Zeiten (laufen doppelt so schnell): nicht endlos Stille einfügen. */
    @Test
    fun uselessTimesAreGivenUp() {
        val drift = AudioDrift()
        play(drift, (0 until 2_000L).map { it * 40_000 })
        assertTrue(drift.givenUp)
    }

    // ---------------------------------------------------------------- andere Tonspuren

    private val dolby = Track(257, Codec.EAC3, "deu")
    private val stereo = Track(258, Codec.MPEG_AUDIO, "deu")
    private fun sample(track: Track, ms: Long, bytes: Int = 500) = Sample(track, ByteArray(bytes), ms * 1_000, keyframe = true, durationUs = 32_000)

    @Test
    fun switchingTracksKeepsTheBufferedAudio() {
        val spare = SpareAudio()
        for (ms in 0L..10_000L step 32) spare.add(sample(stereo, ms), fromUs = ms * 1_000 - 6 * s)
        val taken = spare.take(stereo, fromUs = 7 * s)
        assertTrue(taken.first().timeUs in 7 * s..7 * s + 32_000)
        assertTrue(taken.last().timeUs >= 9_900_000L)
        assertEquals("nichts doppelt", 0, spare.size)
    }

    @Test
    fun otherTrackTakesOverAndGivesBack() {
        val spare = SpareAudio()
        // Dolby endet bei 5 s, Stereo läuft weiter.
        for (ms in 0L..7_900L step 32) spare.add(sample(stereo, ms), fromUs = 0)
        assertFalse("erst knapp 3 s Stille", spare.takeOverDue(stereo, chosenEndUs = 5 * s))
        for (ms in 7_932L..8_100L step 32) spare.add(sample(stereo, ms), fromUs = 0)
        assertTrue(spare.takeOverDue(stereo, chosenEndUs = 5 * s))
        assertFalse("läuft noch", spare.takeOverDue(stereo, chosenEndUs = 8 * s))
        // Dolby kommt wieder: ein einzelnes Stück genügt nicht, eine Sekunde schon.
        spare.clear()
        spare.add(sample(dolby, 20_000), fromUs = 0)
        assertFalse(spare.backDue(dolby))
        for (ms in 30_000L..30_900L step 32) spare.add(sample(dolby, ms), fromUs = 0)
        assertFalse(spare.backDue(dolby))
        for (ms in 30_932L..31_100L step 32) spare.add(sample(dolby, ms), fromUs = 0)
        assertTrue(spare.backDue(dolby))
    }

    @Test
    fun spareAudioStaysSmall() {
        val spare = SpareAudio(maxBytes = 100_000)
        for (ms in 0L..60_000L step 32) spare.add(sample(stereo, ms, bytes = 1_000), fromUs = 0)
        assertTrue("${spare.size}", spare.size <= 100)
        assertTrue(spare.lastUs(stereo)!! >= 59_900_000L)
        // Zeitsprung rückwärts: Die alten Stücke von „später“ bleiben nicht liegen.
        spare.add(sample(stereo, 100, bytes = 1_000).let { Sample(it.track, it.data, -100 * s, true, durationUs = 32_000) }, fromUs = -200 * s)
        assertEquals(1, spare.size)
    }
}
