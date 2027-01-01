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
}
