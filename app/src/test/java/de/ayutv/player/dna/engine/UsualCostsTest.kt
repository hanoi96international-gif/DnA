package de.ayutv.player.dna.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ein Decoder, der beim Sender davor mitkam, gilt nicht wieder als unbekannt ([UsualCosts]). */
class UsualCostsTest {
    @After
    fun tearDown() = UsualCosts.forget()

    /** Ein Decoder, der für jedes Bild [costUs] braucht und immer vier vor sich hat. */
    private fun LeadKeeper.runs(pictures: Int, costUs: Long, what: String) {
        repeat(4) { feed(it, 0) }
        repeat(pictures) {
            out(it * 20_000L, (it + 1) * costUs, waiting = false, earlyUs = 10_000)
            UsualCosts.after(what, this)
            feed(it + 4, (it + 1) * costUs)
        }
    }

    private fun LeadKeeper.feed(picture: Int, nowUs: Long) {
        offer(picture * 20_000L)
        fed(picture * 20_000L, nowUs)
    }

    @Test
    fun theNextChannelKnowsItsTempo() {
        LeadKeeper().runs(40, 15_000, "a/avc/1280x720")
        val next = LeadKeeper().apply { runs(1, 15_000, "a/avc/1280x720") }
        assertEquals(0, next.costUs)
        assertTrue("${next.usualCostUs}", next.usualCostUs in 14_000..16_000)
    }

    /** Dasselbe Gerät braucht für ein Bild in 4K ein Vielfaches, und ein anderer Decoder ist ein anderer. */
    @Test
    fun anotherSizeOrDecoderIsUnknown() {
        LeadKeeper().runs(40, 15_000, "a/avc/1280x720")
        for (what in listOf("a/avc/3840x2160", "b/avc/1280x720")) assertEquals(0, LeadKeeper().apply { runs(1, 15_000, what) }.usualCostUs)
    }

    /** Wird er langsamer (wärmeres Gerät, schwerere Sender), gilt das beim nächsten Mal. */
    @Test
    fun theLatestTempoCounts() {
        LeadKeeper().runs(40, 15_000, "a")
        LeadKeeper().runs(60, 30_000, "a")
        assertTrue(LeadKeeper().apply { runs(1, 30_000, "a") }.usualCostUs in 28_000..32_000)
    }

    /**
     * Gerätetest `bild1`, 02.01.: der eigene Decoder gleich nach dem Umschalten, bis das Bild sprang. Hinein gingen K (Schlüsselbild), B (ein anderes bezieht sich darauf) und b, mit = kam es
     * heraus; dahinter wann (ms), u = die Uhr, s = so lange noch bis zum Schirm, r = so viele haben Platz, w = er war voll.
     */
    private val start =
            "K0@0 B60@0 B20@65 b40@96 =0@101s24r6 B140@103 =20@121s24r6 B100@122 =40@122s24r6 b80@128 =60@148s24r6 b120@149 =80@154s24r6 B160@155 =100@160s24r6w " +
            "B240@162 =120@162s24r6w B200@191 =140@204s24r6w b180@596u-32 =160@608s65r6w b220@696u66 =180@696s65r12 B300@696u67 =200@855s65r12 B260@855u226 " +
            "=220@855s65r12 b280@855u226 B360@855u226 =240@920s75r14 B320@920u301 =260@920s75r14 b340@920u301 B420@920u301 =300@979s75r14 B380@979u360 " +
            "=320@979s75r14 b400@979u360 B480@979u360 =360@1001s75r14 B440@1001u382"

    /** Spielt [start] ab; das nächste Schlüsselbild steht bei 1000 ms. Ergibt, ab welchem Bild (ms) dorthin gesprungen wurde, null = gar nicht. */
    private fun jumpsAt(usualCostUs: Long): Long? {
        val skip = LateSkip(Codec.H264.mime)
        skip.keeper.parallel = 2
        skip.keeper.usualCostUs = usualCostUs
        var clockMs: Long? = null
        for (event in start.split(' ')) {
            fun number(after: Char): Long? = Regex("$after(-?\\d+)").find(event.drop(1))?.groupValues?.get(1)?.toLong()
            val ptsMs = event.drop(1).substringBefore('@').toLong()
            val nowUs = number('@')!! * 1_000
            number('u')?.let { clockMs = it }
            if (event[0] == '=') {
                skip.keeper.out(ptsMs * 1_000, nowUs, waiting = event.endsWith('w'), screenUs = number('s')!! * 1_000, room = number('r')!!.toInt())
                clockMs?.let { skip.show(ptsMs * 1_000, (it - ptsMs) * 1_000, 100_000, nowUs, fed = true) }
                continue
            }
            val data = byteArrayOf(0, 0, 0, 1, when (event[0]) { 'K' -> 0x65; 'B' -> 0x41; else -> 0x01 }, 0, 0)
            skip.skip(ptsMs * 1_000, data, event[0] == 'K', FieldPairs.Part.WHOLE, possible = number('u') != null, (clockMs ?: 0) * 1_000, nowUs, 1f) { 1_000_000L }
            if (skip.jumping) return ptsMs
        }
        return null
    }

    /**
     * Zwei Hänger beim Umschalten sind nicht sein Tempo, wenn er es sonst doppelt so schnell schafft. Zählten nur die sieben Bilder seit dem Öffnen, sprang das Bild 0,6 s weit, und in der
     * ersten Sekunde waren 7 zu sehen. Braucht er immer so lange, ist der Sprung richtig.
     */
    @Test
    fun aStumbleAfterSwitchingIsNotItsTempo() {
        assertTrue("unbekannt: ${jumpsAt(0)}", jumpsAt(0) != null)
        assertEquals(null, jumpsAt(17_000))
        assertTrue("langsam: ${jumpsAt(47_000)}", jumpsAt(47_000) != null)
    }

    /** Ist der neue Sender wirklich schwerer, gilt nach 24 Bildern allein, was jetzt gemessen ist. */
    @Test
    fun theOldTempoIsForgottenSoon() {
        LeadKeeper().runs(60, 15_000, "a")
        fun after(pictures: Int) = LeadKeeper().apply { runs(pictures, 30_000, "a") }.costUs
        assertTrue("${after(10)}", after(10) in 16_000..25_000)
    }

    @Test
    fun onlyTheNewTempoCountsAfterAWhile() {
        LeadKeeper().runs(60, 15_000, "a")
        assertTrue(LeadKeeper().apply { runs(26, 30_000, "a") }.costUs in 29_000..31_000)
    }
}
