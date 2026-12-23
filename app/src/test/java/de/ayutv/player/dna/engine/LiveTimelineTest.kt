package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Springt die Uhr eines Senders zurück, entscheidet der Inhalt: Wiederholtes fällt weg, Neues läuft lückenlos weiter.
 * Kurzbericht 23.12. (RTL UHD): Nach einem Neustart beim Anbieter galt jedes neue Bild als Wiederholung.
 */
class LiveTimelineTest {
    private val picture = Track(1, Codec.HEVC, null)
    private val sound = Track(2, Codec.AAC, null)
    private val out = ArrayList<Sample>()
    private val notes = ArrayList<Pair<String, Boolean>>()
    private var last = 0L
    private val timeline = LiveTimeline({ last }, { text, forApp -> notes += text to forApp }) {
        out += it
        last = maxOf(last, it.timeUs)
    }

    private fun data(run: Int, kind: Int, index: Int) = ByteArray(300) { ((run * 31 + kind * 7 + index * 13) shr (it % 3 * 8)).toByte() } + byteArrayOf(run.toByte(), (index shr 8).toByte(), index.toByte())

    /** Strom ab Uhrzeit 1,4 s wie von ffmpeg: Bild 50/s (Schlüsselbild jede Sekunde), Ton alle 21,3 ms. */
    private fun stream(run: Int, fromMs: Int, toMs: Int, picture: Track? = this.picture, sound: Track? = this.sound): List<Sample> {
        val list = ArrayList<Sample>()
        if (picture != null) for (i in 0 until toMs / 20) if (i * 20 >= fromMs) list += Sample(picture, data(run, 1, i), 1_400_000L + i * 20_000, i % 50 == 0)
        if (sound != null) for (i in 0 until toMs * 3 / 64) if (i * 64 / 3 >= fromMs) list += Sample(sound, data(run, 2, i), 1_400_000L + i * 64_000L / 3, true)
        return list.sortedBy { it.timeUs }
    }

    private fun feed(samples: List<Sample>) = samples.forEach(timeline::accept)
    private fun pictures() = out.filter { it.track.codec.kind == Kind.VIDEO }
    private fun sounds() = out.filter { it.track.codec.kind == Kind.AUDIO }

    private fun assertSeamless(maxGapUs: Long = 45_000) {
        for (list in listOf(pictures(), sounds())) list.zipWithNext().forEach { (a, b) ->
            assertTrue("Lücke ${a.timeUs} → ${b.timeUs}", b.timeUs - a.timeUs in 1..maxGapUs)
        }
    }

    @Test
    fun restartOnTheSameClockWithNewContentIsPlayed() {
        feed(stream(1, 0, 60_000))
        feed(stream(2, 0, 30_000))
        assertEquals(3_000 + 1_500, pictures().size)
        assertTrue(pictures()[3_000].keyframe)
        assertSeamless()
        assertTrue(notes.toString(), notes.any { "Inhalt ist neu" in it.first })
        assertFalse(notes.any { it.second })
    }

    @Test
    fun manyRestartsInARow() {
        for (run in 1..12) feed(stream(run, 0, 3_000 + run * 700))
        assertEquals((1..12).sumOf { (3_000 + it * 700) / 20 }, pictures().size)
        assertSeamless()
    }

    @Test
    fun repeatedSecondsAreSkipped() {
        val whole = stream(1, 0, 60_000)
        feed(whole.filter { it.timeUs < 41_400_000 })
        timeline.interrupted()
        feed(whole.filter { it.timeUs >= 16_400_000 })
        assertEquals(3_000, pictures().size)
        assertEquals(whole.size, out.size)
        assertSeamless()
        // 25 s Wiederholung: Die App erfährt davon (andere Fassung anbieten), und schon der Beginn steht im Protokoll.
        assertTrue(notes.toString(), notes.any { it.second && it.first.startsWith("Anbieter wiederholte 249") })
        assertTrue(notes.any { "noch einmal" in it.first })
    }

    @Test
    fun halfReceivedSamplesAtTheBreakDoNotHideARepetition() {
        val whole = stream(1, 0, 40_000)
        val before = whole.filter { it.timeUs < 31_400_000 }.toMutableList()
        val cut = before.removeAt(before.lastIndex)
        before += Sample(cut.track, cut.data.copyOf(9), cut.timeUs, cut.keyframe)
        feed(before)
        timeline.interrupted()
        val again = whole.filter { it.timeUs >= 21_400_000 }.toMutableList()
        val start = again.removeAt(0)
        again.add(0, Sample(start.track, start.data.copyOf(9), start.timeUs, start.keyframe))
        feed(again)
        assertEquals(2_000, pictures().size)
        assertEquals(whole.size, out.size)
        assertSeamless()
    }

    @Test
    fun silenceAndStillPictureDoNotLookLikeARepetition() {
        fun quiet(run: Int, toMs: Int) = stream(run, 0, toMs).map { s ->
            if (s.track === sound) Sample(sound, ByteArray(6), s.timeUs, true) else s
        }
        feed(quiet(1, 40_000))
        feed(quiet(2, 20_000))
        assertEquals(2_000 + 1_000, pictures().size)
        assertSeamless()
    }

    /** Echter Fall (x265 mit ruhigem Bild): Die winzigen Zwischenbilder sind nach dem Neustart bitgleich, Schlüsselbild nicht. */
    @Test
    fun identicalTinyPicturesDoNotHideTheNewKeyframe() {
        fun calm(run: Int, toMs: Int) = stream(run, 0, toMs).mapIndexed { i, s ->
            if (s.track === picture && !s.keyframe && i % 3 != 0) Sample(picture, ByteArray(50) { (s.timeUs shr (it % 6 * 8)).toByte() }, s.timeUs, false) else s
        }
        feed(calm(1, 20_000))
        feed(calm(2, 20_000))
        assertEquals(2_000, pictures().size)
        assertTrue(pictures()[1_000].keyframe)
        assertSeamless()
    }

    @Test
    fun singleBrokenTimestampIsDropped() {
        val samples = stream(1, 0, 20_000).toMutableList()
        val at = samples.indexOfFirst { it.track === picture && it.timeUs > 10_000_000 }
        val s = samples[at]
        samples[at] = Sample(s.track, s.data, 90_000_000_000, s.keyframe)
        feed(samples)
        assertEquals(999, pictures().size)
        assertSeamless(maxGapUs = 45_000)
        assertTrue(notes.toString(), notes.isEmpty())
    }

    @Test
    fun farForwardJumpContinuesWithoutAGap() {
        feed(stream(1, 0, 20_000))
        feed(stream(1, 0, 10_000).map { Sample(it.track, it.data + 1, it.timeUs + 5_000_000_000, it.keyframe) })
        assertEquals(1_000 + 500, pictures().size)
        assertSeamless()
    }

    @Test
    fun restartInTheMiddleOfAPictureGroupWaitsForAKeyframe() {
        feed(stream(1, 0, 30_000))
        feed(stream(2, 5_300, 15_000))
        assertEquals(1_500 + 450, pictures().size)
        assertTrue(pictures()[1_500].keyframe)
        assertSeamless()
    }

    @Test
    fun picturesInDecodingOrderStayUntouched() {
        val samples = stream(1, 0, 10_000, sound = null).chunked(4).flatMap { if (it.size == 4) listOf(it[3], it[1], it[0], it[2]) else it }
        feed(samples)
        assertEquals(500, out.size)
        assertEquals(samples.map { it.data.toList() }, out.map { it.data.toList() })
    }

    @Test
    fun radioRestart() {
        feed(stream(1, 0, 30_000, picture = null))
        feed(stream(2, 0, 10_000, picture = null))
        assertEquals(1_406 + 468, out.size)
        assertSeamless()
    }

    @Test
    fun restartWithOtherTrackNumbers() {
        val picture2 = Track(11, Codec.HEVC, null)
        val sound2 = Track(12, Codec.AAC, null)
        feed(stream(1, 0, 30_000))
        feed(stream(2, 0, 10_000, picture2, sound2))
        assertEquals(1_500 + 500, pictures().size)
        assertSeamless()
    }

    @Test
    fun soundReturningAfterAPauseKeepsItsPlace() {
        feed(stream(1, 0, 60_000).filter { it.track === picture || it.timeUs !in 11_400_000..41_400_000 })
        assertEquals(3_000, pictures().size)
        val times = sounds().map { it.timeUs }
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
        assertEquals(1, times.zipWithNext().count { (a, b) -> b - a > 25_000_000 })
    }

    @Test
    fun announcedNewClockContinues() {
        feed(stream(1, 0, 10_000))
        timeline.newClock()
        feed(stream(2, 0, 10_000).map { Sample(it.track, it.data, it.timeUs + 3_000_000, it.keyframe) })
        assertEquals(1_000, pictures().size)
        assertTrue(pictures().zipWithNext().all { (a, b) -> b.timeUs - a.timeUs in 0..45_000 })
    }
}
