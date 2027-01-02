package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kommt der Decoder des Geräts dauernd nicht nach, entscheidet der Vergleich mit dem eigenen ([DecoderContest]). */
class DecoderContestTest {
    private val contest = DecoderContest()

    /** Der des Geräts springt alle [everyMs] (oder lässt nur etwas aus) und zeigt dazwischen [rate] Bilder je Sekunde. true = der eigene soll es versuchen. */
    private fun device(everyMs: Long, rate: Double, seconds: Int = 20, jump: Boolean = true): Long? {
        var ms = 1_000L
        while (ms < seconds * 1_000) {
            if (contest.skipped(ms * 1_000, (ms * rate / 1_000).toInt(), 0, 20_000, jump)) return ms
            ms += everyMs
        }
        return null
    }

    /** Der eigene ab [fromMs]: sein erstes Bild nach [firstMs], dann [rate] Bilder je Sekunde. Seine Urteile. */
    private fun own(rate: Double, seconds: Int = 20, fromMs: Long = 10_000, firstMs: Long = 500, gapsPerSecond: Double = 0.0, intervalUs: Long = 20_000): List<Boolean> {
        val said = ArrayList<Boolean>()
        for (ms in fromMs..fromMs + seconds * 1_000L step 10) {
            val ran = ms - fromMs - firstMs
            contest.own(ms * 1_000, 1_000 + (maxOf(0, ran) * rate / 1_000).toInt(), (maxOf(0, ran) * gapsPerSecond / 1_000).toInt(), intervalUs, ran >= 0)?.let { said += it }
        }
        return said
    }

    /** `bild3`: ein Sprung je Sekunde, 15 von 50 Bildern zu sehen. */
    @Test
    fun aDecoderThatJumpsAllTheTimeIsReplacedByABetterOne() {
        val at = device(1_000, 15.0)
        assertTrue("erst nach $at ms", at != null && at <= 4_000)
        assertEquals(15.0, contest.deviceRate, 0.5)
        assertNull("noch nichts gemessen", contest.own(5_000_000, 0, 0, 20_000, showing = false))
        contest.interrupt()
        val said = own(40.0)
        assertTrue("$said", said.size >= 3 && said.all { it })
        assertEquals(40.0, contest.ownRate, 1.0)
    }

    /** Er springt nicht, aber jedes zweite Bild fehlt, und das bleibt so. */
    @Test
    fun aDecoderThatAlwaysDropsHalfIsReplacedToo() {
        val at = device(40, 25.0, jump = false)
        assertTrue("erst nach $at ms", at != null && at in 7_000..7_500)
        assertEquals(25.0, contest.deviceRate, 0.5)
    }

    @Test
    fun theOwnOneStaysOnlyIfItShowsMore() {
        device(1_000, 15.0)
        assertFalse("kaum besser", own(16.0).first())
    }

    /** Ein Film mit 25 Bildern: 22 von 25 zeigte der eine, alle der andere. Mehr gibt es nicht. */
    @Test
    fun allOfThemIsAlwaysEnough() {
        device(1_500, 22.0)
        assertTrue(own(25.0, intervalUs = 40_000).first())
    }

    @Test
    fun aDecoderWithoutAPictureLoses() {
        device(1_000, 15.0)
        assertEquals(false, own(0.0, firstMs = 60_000).firstOrNull())
    }

    /** Mehr Bilder, aber der Ton setzt aus: dann lieber nicht. */
    @Test
    fun soundComesFirst() {
        device(1_000, 15.0)
        assertFalse(own(45.0, gapsPerSecond = 1.0).first())
        contest.reset()
        device(1_000, 15.0)
        assertTrue("einmal ist Zufall", own(45.0, gapsPerSecond = 0.2).first())
    }

    /** Einmal kurz gestockt, oder alle paar Sekunden: Der Decoder des Geräts bleibt. */
    @Test
    fun aStumbleIsNoReason() {
        assertNull(device(3_000, 48.0, seconds = 120))
        contest.reset()
        assertNull(device(40, 45.0, seconds = 120, jump = false))
        contest.reset()
        var ms = 0L
        repeat(6) { assertFalse("derselbe Hänger", contest.skipped(5_000_000 + 40_000 * ms++, 100, 0, 20_000, jump = true)) }
    }

    /** Gespult: Die Zeit des Films macht einen Satz, das zählt nicht als langsam. */
    @Test
    fun afterASeekTheCountStartsAnew() {
        for (i in 0 until 3) assertFalse(contest.skipped(60_000_000L + i * 1_000_000, i * 15, 0, 20_000, jump = true))
        for (i in 0 until 3) assertFalse("zurückgespult", contest.skipped(10_000_000L + i * 1_000_000, 45 + i * 15, 0, 20_000, jump = true))
        assertTrue(contest.skipped(13_000_000, 90, 0, 20_000, jump = true))
        assertEquals(15.0, contest.deviceRate, 0.5)
    }

    /** Beim nächsten Sender derselben Art fängt gleich der eigene an. Schafft er dort weniger als der des Geräts zuvor, kommt der zurück. */
    @Test
    fun aKnownResultIsCheckedAgain() {
        contest.reset(deviceRate = 15.0)
        assertTrue(own(40.0).all { it })
        contest.reset(deviceRate = 15.0)
        assertFalse(own(10.0).first())
        contest.reset()
        assertTrue("ohne Vergleich kein Urteil", own(10.0).isEmpty())
    }

    /** Gemerkt wird über das Ende der App hinaus, aber nicht für immer: Vielleicht war das Gerät damals nur beschäftigt. */
    @Test
    fun resultsAreKeptForAWeek() {
        var kept: Set<String> = emptySet()
        var now = 1_000_000L
        fun open() = ContestResults({ kept }, { kept = it }, { now })
        open()["video/avc/1920x1080i/normal"] = 31.5
        assertEquals(31.5, open()["video/avc/1920x1080i/normal"]!!, 0.0)
        assertNull(open()["video/avc/1920x1080/normal"])
        open().let { it["b"] = 0.0 }
        assertEquals(0.0, open()["b"]!!, 0.0)
        assertEquals(31.5, open()["video/avc/1920x1080i/normal"]!!, 0.0)
        now += ContestResults.VALID_MS
        assertNull(open()["b"])
        // Die Uhr ging damals vor.
        now = 5
        assertNull(open()["b"])
        now = 1_000_000L
        open().clear()
        assertNull(open()["b"])
        kept = setOf("kaputt", "a@b@c")
        assertNull(open()["a"])
    }

    /** Dieselbe Größe mit 50 statt 25 Bildern ist eine andere Aufgabe. Die Bilder stehen im Strom nicht der Reihe nach. */
    @Test
    fun kindsOfPictureAreToldApart() {
        val hd = VideoConfig(Codec.H264.mime, 1920, 1080, null, null)
        assertEquals("${Codec.H264.mime}/1920x1080/normal", ContestResults.kind(hd, listOf(0, 120_000, 40_000, 80_000)))
        assertEquals("${Codec.H264.mime}/1920x1080/schnell", ContestResults.kind(hd, listOf(0, 60_000, 20_000, 40_000)))
        assertEquals("${Codec.H264.mime}/1920x1080i/normal", ContestResults.kind(hd.copy(interlaced = true), emptyList()))
    }
}
