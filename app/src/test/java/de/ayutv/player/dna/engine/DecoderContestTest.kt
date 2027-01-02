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
        // Er zeigt schon länger etwas.
        opened()
        var ms = 1_000L
        while (ms < seconds * 1_000) {
            contest.keepsUp(ms * 1_000)
            if (contest.skipped(ms * 1_000, (ms * rate / 1_000).toInt(), 0, 20_000, jump)) return ms
            ms += everyMs
        }
        return null
    }

    private fun opened(atUs: Long = 0) {
        contest.keepsUp(atUs)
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
        opened()
        var ms = 0L
        repeat(6) { assertFalse("derselbe Hänger", contest.skipped(5_000_000 + 40_000 * ms++, 100, 0, 20_000, jump = true)) }
    }

    /** Gespult: Die Zeit des Films macht einen Satz, das zählt nicht als langsam. */
    @Test
    fun afterASeekTheCountStartsAnew() {
        opened()
        for (i in 0 until 3) assertFalse(contest.skipped(60_000_000L + i * 1_000_000, i * 15, 0, 20_000, jump = true))
        for (i in 0 until 3) assertFalse("zurückgespult", contest.skipped(10_000_000L + i * 1_000_000, 45 + i * 15, 0, 20_000, jump = true))
        assertTrue(contest.skipped(13_000_000, 90, 0, 20_000, jump = true))
        assertEquals(15.0, contest.deviceRate, 0.5)
    }

    /**
     * Rundgang 02.01. (`tour`, c2be843): In der ersten Sekunde nach dem Öffnen kam der Decoder des Geräts kaum zum Zug, danach zeigte er 20 Bilder je Sekunde. Gezählt wurde ab dem ersten
     * Bild: abgelöst nach 3,3 s, mit „11 Bildern je Sekunde“.
     */
    @Test
    fun theFirstSecondSaysNothing() {
        opened(0)
        for (ms in listOf(100L, 400, 700, 999)) assertFalse("$ms ms", contest.skipped(ms * 1_000, 1, 0, 20_000, jump = true))
        // Ab jetzt zählt es: vier Sprünge und sein wirkliches Tempo.
        for (i in 0 until 3) {
            contest.keepsUp(1_200_000L + i * 900_000)
            assertFalse(contest.skipped(1_200_000L + i * 900_000, 3 + i * 18, 0, 20_000, jump = true))
        }
        assertTrue(contest.skipped(3_900_000, 57, 0, 20_000, jump = true))
        assertEquals(20.0, contest.deviceRate, 0.5)
    }

    /** Steht das Bild zwischendurch drei Sekunden, ist er deshalb nicht frisch geöffnet: Gerade der soll abgelöst werden. */
    @Test
    fun aStandstillIsNoNewStart() {
        opened(0)
        for (i in 1..3) {
            assertFalse(contest.skipped(i * 2_600_000L, i * 10, 0, 20_000, jump = true))
            contest.keepsUp(i * 2_600_000L + 2_500_000)
        }
        assertTrue("nie abgelöst", contest.skipped(4 * 2_600_000L - 100_000, 40, 0, 20_000, jump = true))
        // Ein neuer Decoder beginnt von vorn.
        contest.interrupt()
        assertFalse(contest.skipped(20_000_000, 50, 0, 20_000, jump = true))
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

    /** `bild3` 02.01.: Der eigene zeigte 17 statt 15 Bilder je Sekunde und wurde abgelöst, „schafft nicht mehr“. Danach waren es 13. */
    @Test
    fun theWinnerStaysWhileItShowsMore() {
        contest.reset(deviceRate = 15.0)
        assertTrue(own(17.0).all { it })
        // Genauso, wenn er eben erst gewonnen hat.
        contest.reset()
        device(1_000, 15.0)
        assertTrue(own(19.0, seconds = 6).single())
        contest.interrupt()
        assertTrue(own(16.0, fromMs = 20_000).let { it.size >= 3 && it.all { said -> said } })
    }

    /** Eine schwere Szene ist kein Grund, zwei hintereinander schon. */
    @Test
    fun oneWeakMeasurementIsNotEnough() {
        contest.reset(deviceRate = 15.0)
        var shown = 0
        val said = ArrayList<Boolean>()
        // Je 4 s: gut, schwach, gut, schwach, schwach.
        val rates = listOf(20, 20, 12, 20, 12, 12)
        for (ms in 0..(1_000 + rates.size * 4_000) step 10) {
            if (ms > 1_000) shown += if (ms % (1_000 / rates[((ms - 1_001) / 4_000).coerceAtMost(rates.lastIndex)]) < 10) 1 else 0
            contest.own(ms * 1_000L, shown, 0, 20_000, showing = true)?.let { said += it }
        }
        assertEquals(listOf(true, true, true, false), said)
    }

    /** Gemerkt wird über das Ende der App hinaus, aber nicht für immer: Vielleicht war das Gerät damals nur beschäftigt. */
    @Test
    fun resultsAreKeptForAWeek() {
        var kept: Set<String> = emptySet()
        var now = 1_000_000L
        fun open() = ContestResults({ kept }, { kept = it }, { now })
        open().note("video/avc/1920x1080i/normal", 31.5, nearlyAll = true)
        assertEquals(31.5, open()["video/avc/1920x1080i/normal"]!!, 0.0)
        assertNull(open()["video/avc/1920x1080/normal"])
        open().note("b", 0.0, nearlyAll = false)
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
        kept = setOf("kaputt", "a@b@c", "a@b@c@!", "a@1.0@2")
        assertNull(open()["a"])
    }

    /**
     * Rundgang 02.01.: Das Gerät war beschäftigt, sein Decoder zeigte 16 Bilder je Sekunde, der eigene gleich danach 23. Damit fing eine Woche lang der eigene an, mit 21 statt
     * der 30, die der des Geräts sonst schaffte. Zeigt auch der eigene nicht alle, zählt erst der zweite Sieg hintereinander.
     */
    @Test
    fun aNarrowWinHasToBeConfirmed() {
        var kept: Set<String> = emptySet()
        var now = 1_000_000L
        fun open() = ContestResults({ kept }, { kept = it }, { now })
        open().note("hd", 16.0, nearlyAll = false)
        assertNull("der des Geräts fängt noch einmal an", open()["hd"])
        assertTrue(open().inDoubt("hd"))
        // Diesmal kam er ohne Vergleich nach: Es war Zufall, und der nächste Sieg ist wieder der erste.
        open().forget("hd")
        assertFalse(open().inDoubt("hd"))
        open().note("hd", 16.0, nearlyAll = false)
        assertNull(open()["hd"])
        // Diesmal verlor der eigene.
        open().note("hd", 0.0, nearlyAll = false)
        assertEquals(0.0, open()["hd"]!!, 0.0)
        open().forget("hd")
        // Zweimal hintereinander: So viel wie der des Geräts im besseren Fall muss der eigene auch weiterhin schaffen.
        open().note("hd", 19.0, nearlyAll = false)
        open().note("hd", 16.0, nearlyAll = false)
        assertEquals(19.0, open()["hd"]!!, 0.0)
        assertFalse(open().inDoubt("hd"))
        // Der erste Sieg ist zu lange her.
        open().clear()
        open().note("hd", 16.0, nearlyAll = false)
        now += ContestResults.VALID_MS
        open().note("hd", 16.0, nearlyAll = false)
        assertNull(open()["hd"])
    }

    /** Zeigt der eigene so gut wie alle, gibt es nichts zu bestätigen. */
    @Test
    fun aClearWinCountsAtOnce() {
        contest.reset(deviceRate = 16.0)
        assertTrue(own(23.0).all { it })
        assertFalse(contest.nearlyAll)
        contest.reset(deviceRate = 16.0)
        assertTrue(own(49.0).all { it })
        assertTrue(contest.nearlyAll)
        contest.reset()
        assertFalse(contest.nearlyAll)
    }

    /** Der des Geräts läuft 20 s ohne Anlass für einen Vergleich: Diesmal kommt er nach. Spulen und Umschalten zählen dabei nicht als Zeit. */
    @Test
    fun theDeviceKeepsUpThisTime() {
        fun run(fromMs: Long, ms: Long) = (fromMs until fromMs + ms step 40).any { contest.keepsUp(it * 1_000) }
        assertFalse(run(5_000, 19_000))
        assertFalse("nach vorn gespult", run(90_000, 19_000))
        assertFalse("zurückgespult", run(10_000, 19_000))
        contest.interrupt()
        assertFalse("neu angefangen", run(29_000, 19_000))
        assertTrue(run(48_000, 2_000))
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
