package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelVariantsTest {
    private data class Ch(val name: String, val playlist: Long = 1)

    private fun merge(vararg names: String) = ChannelVariants.merge(names.map { Ch(it) }, { it.name }, { it.playlist }).map { it.name }

    @Test
    fun variantsBecomeOneEntryInBestQuality() {
        assertEquals(
            listOf(Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("ACt7DQIZT3qFQQA="), Hid.s("ACt7DQ4SUQ==")),
            merge(Hid.s("ACt7DQYCW3qQTQ=="), Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("ACt7DQIZT3r3Qg=="), Hid.s("ACt7DQIZT3qFQQA="), Hid.s("ACt7DQYCW3r3Qg=="), Hid.s("FDwIYBFsNwiXRWSP9ZK14ru7dos="), Hid.s("ACt7DQ4SUQ=="), Hid.s("ACt7DQYCW3rrSyUNKlgkfw==")),
        )
        assertEquals(listOf(Hid.s("FDwIYBFsN2mQSBBOoJnrt6P2IrzG")), merge(Hid.s("ACt7DWcFVg7jPQ8="), Hid.s("FDwIYBFsN2mQSBBOoJnrt6P2IrzG")))
        assertEquals(listOf(Hid.s("BTwVaHS3o+4ivfQ=")), merge(Hid.s("BTwVaHS3otsivfCP9Z0="), Hid.s("BTwVaA=="), Hid.s("BTwVaHS3o+4ivfQ=")))
    }

    @Test
    fun differentChannelsStaySeparate() {
        assertEquals(listOf(Hid.s("FjoN"), Hid.s("FjoNDX9n"), Hid.s("FjoNDWA="), Hid.s("FjoNDRckfjem")), merge(Hid.s("FjoN"), Hid.s("FjoNDX9n"), Hid.s("FjoNDWA="), Hid.s("FjoNDRckfjem")))
        assertEquals(listOf(Hid.s("FwU4DQcmeCi3KQYbL0kxJXszpGhkXw=="), Hid.s("FwU4DQcmeCi3KQYbL0kxJXszpGhkXA=="), Hid.s("AC8bYw=="), Hid.s("AC8bY3Rn")), merge(Hid.s("FwU4DQcmeCi3KQYbL0kxJXszpGhkXw=="), Hid.s("FwU4DQcmeCi3KQYbL0kxJXszpGhkXA=="), Hid.s("AC8bYw=="), Hid.s("AC8bY3Rn")))
        // Verschiedene Playlists bleiben getrennt, Namen ohne Inhalt werden nicht zusammengefasst
        assertEquals(2, ChannelVariants.merge(listOf(Ch(Hid.s("FjoN"), 1), Ch(Hid.s("FjoN"), 2)), { it.name }, { it.playlist }).size)
        assertEquals(listOf(Hid.s("DCo="), "4K"), merge(Hid.s("DCo="), "4K"))
    }

    /** Beim Einlesen des TV-Guides sind alle Namen schon zerlegt: Mit ihnen kommt dasselbe heraus wie ohne. */
    @Test
    fun namesAnalysedBeforeGiveTheSameKey() {
        val names = EpgMatcher.Names()
        // Jeder Name kommt nur hier vor (key merkt sich Ergebnisse); rechts derselbe Sender in anderer Schreibweise, ohne schon Zerlegtes gefragt.
        val pairs = listOf("DE: KANAL OMEGA FHD" to "KANAL OMEGA RAW", "TR: KANAL OMEGA 4K" to "TR: KANAL OMEGA HD", "KANAL OMEGA 7 HD" to "DE: KANAL OMEGA 7", "4K" to "UHD")
        for ((left, right) in pairs) {
            names[left].key
            assertEquals("$left / $right", ChannelVariants.key(right), ChannelVariants.key(left, names))
        }
        assertEquals(4, pairs.map { ChannelVariants.key(it.first) }.distinct().size)
    }

    @Test
    fun otherLanguagesStaySeparate() {
        assertEquals(
            listOf("DE: KANAL ALPHA FHD", "TR: KANAL ALPHA HD", "NL: KANAL ALPHA"),
            merge("DE: KANAL ALPHA", "TR: KANAL ALPHA 4K", "TR: KANAL ALPHA HD", "AT: KANAL ALPHA 4K", "NL: KANAL ALPHA", "KANAL ALPHA RAW", "DE: KANAL ALPHA FHD"),
        )
        assertEquals("DE: KANAL ALPHA 4K", SpokenQuery.channel("Kanal alpha", listOf("TR: KANAL ALPHA HD", "DE: KANAL ALPHA 4K")) { it })
        assertEquals("TR: KANAL ALPHA HD", SpokenQuery.channel("Kanal alpha", listOf("TR: KANAL ALPHA HD", "DE: KANAL BETA")) { it })
    }

    @Test
    fun alternativesBestFirst() {
        val all = listOf(Ch(Hid.s("ACt7DQYCW3r3Qg==")), Ch(Hid.s("ACt7DQYCW3qLTQ==")), Ch(Hid.s("ACt7DQYCW3qQTQ==")), Ch(Hid.s("ACt7DQIZT3qLTQ==")), Ch(Hid.s("FjoNDXwUdjmofDRH")))
        val alt = ChannelVariants.alternatives(all[1], all, { it.name }, { it.playlist }, { a, b -> a == b }).map { it.name }
        assertEquals(listOf(Hid.s("ACt7DQYCW3r3Qg=="), Hid.s("ACt7DQYCW3qQTQ=="), Hid.s("FjoNDXwUdjmofDRH")), alt)
    }
}
