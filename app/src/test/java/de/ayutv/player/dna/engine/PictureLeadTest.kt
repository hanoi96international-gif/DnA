package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.PictureLead.Start
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureLeadTest {
    private val ms = 1_000L
    /** Vom Sender kam schon viel mehr, als der Decoder fertig hat. */
    private val plenty = 9_000 * ms

    /** Er arbeitet vor: Sobald vier Bilder da sind, beginnt der Ton, und zwar ohne Stille. */
    @Test
    fun aDecoderThatWorksAheadNeedsNoSilence() {
        val lead = PictureLead(fromUs = 1_000 * ms, sinceMs = 0)
        assertEquals(Start.WAIT, lead.start(1_020 * ms, 10, 10, plenty))
        assertEquals(Start.WAIT, lead.start(1_060 * ms, 30, 40, plenty))
        assertEquals(Start.SOUND, lead.start(1_080 * ms, 45, 45, plenty))
    }

    /** Er steht, bis ihm die App das zweite Bild abnimmt: Warten bringt nichts, dann beginnt der Ton mit Stille. */
    @Test
    fun aDecoderThatStandsGetsSilence() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        assertEquals(Start.WAIT, lead.start(20 * ms, 40, 40 + PictureLead.IDLE_MS, plenty))
        assertEquals(Start.SILENCE, lead.start(20 * ms, 40, 41 + PictureLead.IDLE_MS, plenty))
    }

    /** Es kommt immer wieder eins, aber viel zu langsam: nicht ewig warten, auch er bekommt den Anlauf. */
    @Test
    fun aSlowDecoderIsNotWaitedForForLong() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        for (n in 1L..3L) assertEquals(Start.WAIT, lead.start(n * 20 * ms, n * 80, n * 80, plenty))
        assertEquals(Start.SILENCE, lead.start(60 * ms, 240, PictureLead.WAIT_MS + 1, plenty))
    }

    /** Der Ton-Decoder ging erst auf, als das Bild längst stand: Dann wird nicht noch einmal gewartet. */
    @Test
    fun theTimeItTookToOpenTheSoundCounts() {
        assertEquals(Start.SILENCE, PictureLead(fromUs = 0, sinceMs = 100).start(20 * ms, 130, 600, plenty))
        assertEquals(Start.SOUND, PictureLead(fromUs = 0, sinceMs = 100).start(80 * ms, 130, 600, plenty))
    }

    /** Ein Film mit 25 Bildern je Sekunde: Zwei Bilder Vorlauf genügen. */
    @Test
    fun twoPicturesOfAFilmAreEnough() {
        assertEquals(Start.SOUND, PictureLead(fromUs = 0, sinceMs = 0).start(80 * ms, 0, 0, plenty))
    }

    /** Langsamer als der Strom: Mit vier Bildern ist er gleich wieder im Rückstand, er soll neun haben. */
    @Test
    fun aSlowDecoderNeedsMore() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        fun more(newest: Long, atMs: Long) = lead.moreUs(newest * ms, atMs, leftUs = 150 * ms, silentUs = 300 * ms, plenty)
        assertEquals(0L, more(20, 0))
        for (n in 2L..8L) assertEquals("Bild $n", 0L, more(n * 20, 100 + n * 30))
        assertNull(more(180, 370))
    }

    /** Der Anfang fiel ihm schwer, oder er stand, bis die App ein Bild abnahm: Das sagt nichts über sein Tempo. */
    @Test
    fun aFastDecoderIsNotHeldUpByItsSlowStart() {
        val stood = PictureLead(fromUs = 0, sinceMs = 0)
        assertEquals(Start.SILENCE, stood.start(20 * ms, 10, 300, plenty))
        fun more(lead: PictureLead, newest: Long, atMs: Long) = lead.moreUs(newest * ms, atMs, leftUs = 150 * ms, silentUs = 300 * ms, plenty)
        assertEquals(0L, more(stood, 20, 10))
        assertEquals(0L, more(stood, 40, 320))
        assertEquals(0L, more(stood, 60, 332))
        assertNull(more(stood, 80, 344))
        // Zwei schwere Bilder, dann läuft er: ein, zwei Bilder später als sonst.
        val cold = PictureLead(fromUs = 0, sinceMs = 0)
        for ((newest, at) in listOf(20L to 10L, 40L to 200L, 60L to 330L, 80L to 342L, 100L to 354L)) assertEquals("Bild bei $newest", 0L, more(cold, newest, at))
        assertNull(more(cold, 120, 366))
    }

    /** Die Stille dauert, bis er vorausliegt: vorher wird nachgelegt, bevor sie ausgeht, danach kommt der Ton. */
    @Test
    fun theSilenceLastsUntilTheDecoderLeads() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        assertEquals(0L, lead.moreUs(20 * ms, 0, leftUs = 150 * ms, silentUs = 150 * ms, plenty))
        var silent = 150 * ms
        var now = 0L
        // Bild2, Runde 1: Die ersten drei Bilder nach dem Loslassen dauerten 130, 136 und 20 ms. Danach ist er schneller als der Strom.
        val readyMs = listOf(0L, 130L, 266L, 286L, 298L, 310L, 322L, 334L)
        fun count() = readyMs.count { it * ms <= now }
        while (true) {
            val more = lead.moreUs(count() * 20 * ms, readyMs[count() - 1], silent - now, silent, plenty) ?: break
            silent += more
            assertEquals("Nie geht sie aus", true, silent - now >= 95 * ms)
            now += 5 * ms
        }
        assertEquals("Der Ton beginnt, sobald er vorausliegt", 310 * ms, now)
        assertEquals("und die Stille davor reicht genau bis dahin", true, silent in 405 * ms..430 * ms)
    }

    /** Radio mit einem Standbild je Sekunde: Das nächste ist noch nicht einmal gesendet, darauf wartet der Ton nicht. */
    @Test
    fun nobodyWaitsForPicturesThatAreNotThereYet() {
        val lead = PictureLead(fromUs = 500 * ms, sinceMs = 0)
        assertEquals(Start.SOUND, lead.start(500 * ms, 0, 0, receivedUs = 500 * ms))
        assertNull(lead.moreUs(500 * ms, 0, leftUs = 50 * ms, silentUs = 150 * ms, receivedUs = 500 * ms))
        // Zwei sind da, 40 ms auseinander: auf das zweite.
        assertEquals(Start.WAIT, lead.start(500 * ms, 0, 0, receivedUs = 540 * ms))
        assertEquals(Start.SOUND, lead.start(540 * ms, 0, 0, receivedUs = 540 * ms))
    }

    /** Ein Decoder, der stehen bleibt, hält den Ton nicht auf, und einer, der nie vorausliegt, auch nicht ewig. */
    @Test
    fun theSilenceEnds() {
        assertNull(PictureLead(fromUs = 0, sinceMs = 0).moreUs(20 * ms, 0, leftUs = 50 * ms, silentUs = PictureLead.MOST_US, plenty))
        val stands = PictureLead(fromUs = 0, sinceMs = 0)
        var silentMs = 150L
        while (stands.moreUs(20 * ms, 0, leftUs = 100 * ms, silentUs = silentMs * ms, plenty) != null) silentMs += 20
        assertEquals("Es kommt gar keins mehr", true, silentMs in 740L..780L)
        val slow = PictureLead(fromUs = 0, sinceMs = 0)
        silentMs = 150
        // Alle 400 ms eins: Das sind die ersten eines sehr langsamen, darauf lohnt es sich zu warten.
        while (slow.moreUs(20 * ms + (silentMs - 150) / 400 * 20 * ms, (silentMs - 150) / 400 * 400, leftUs = 100 * ms, silentUs = silentMs * ms, plenty) != null) silentMs += 20
        assertEquals("aber höchstens so lange", true, silentMs in 1_480L..1_520L)
    }

    /** Das Bild liegt weit genug voraus, aber die Tonausgabe läuft noch nicht im Takt: Es bleibt still, nur nicht ewig. */
    @Test
    fun aSoundOutputOutOfPaceKeepsItSilent() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        fun more(silentMs: Long, steady: Boolean) = lead.moreUs(400 * ms, 0, leftUs = 50 * ms, silentUs = silentMs * ms, plenty, steady)
        assertTrue((more(300, steady = false) ?: 0) > 0)
        assertTrue((more(1_600, steady = false) ?: 0) > 0)
        assertTrue((more(2_900, steady = false) ?: 0) > 0)
        assertNull(more(1_620, steady = true))
        assertNull(more(3_000, steady = false))
    }

    /**
     * Gerätetest `bild3`, 02.01.: Der Ton-Faden kam 188, 200 und 160 ms nicht dran. Mit 100 ms in Reserve, nachgelegt in Stücken zu 20 ms, war die Ausgabe dabei leer. Läuft sie nicht
     * im Takt, liegt so viel bereit, dass sie das übersteht, und aufgefüllt wird auf einmal.
     */
    @Test
    fun anUnevenOutputNeverRunsDry() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        var silent = 150 * ms
        var now = 0L
        for (pause in listOf(10L, 10, 200, 15, 160, 12, 188, 10, 200, 200)) {
            silent += lead.moreUs(20 * ms, 0, silent - now, silent, plenty, steady = false)!!
            now += pause * ms
            assertTrue("leer nach ${now / ms} ms", silent > now)
        }
        // Im Takt genügt wenig: Um so viel käme der erste Ton sonst später.
        assertEquals(0L, PictureLead(fromUs = 0, sinceMs = 0).moreUs(20 * ms, 0, leftUs = 100 * ms, silentUs = 300 * ms, plenty, steady = true))
    }
}
