package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Test

class EpgSourcesTest {
    /** Lohnt die Quelle für Sender mit diesen Namen? */
    private fun relevant(url: String, names: List<String>) =
        EpgSources.relevant(url, names.asSequence().map { EpgMatcher.analyse(it, isId = false).country })

    @Test
    fun sourcesByCountry() {
        val gr = EpgSources.SOURCES.first { Hid.s("Azxw") in it.url }.url
        assertEquals(false, relevant(gr, listOf(Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("FwU4DQcmeCi3KXU="))))
        assertEquals(true, relevant(gr, listOf(Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("Azx7DRkXUB+NXQVOEmgGH1IJ40EA"))))
        assertEquals(true, relevant(EpgSources.PUBLIC.first(), listOf(Hid.s("FwU4DQcmeCi3KXU="))))
        assertEquals(true, relevant(Hid.s("LBo1XW55ODutay0LNUgmeHIiomQ0AiQCLDt7LrUnNAYx"), emptyList()))
        assertEquals(Hid.s("NAI0WTsiYXenbGoWLEF6MW0="), EpgSources.cacheName(Hid.s("LBo1XSdsOHWqJykEKQM6LDgKr3wwARV7ezJydLtkKEAmVw==")))
        assertEquals(Hid.s("Nw8sXiE4cC61eSgbMgAwMzkirmVqCTs="), EpgSources.cacheName(Hid.s("LBo1XSdsOHWqJykEKQM6LDgJomQ3Gy9KAABHNrZ6awokAyw7e3Skcw==")))
        assertEquals(Hid.s("IR4mciY/ZyqmexsqBBx6Lno27W4+"), EpgSources.cacheName(EpgSources.PUBLIC.first()))
        // Zweite deutsche Liste: eigener Name im Bericht, für deutschsprachige Sender
        val second = EpgSources.PUBLIC.first { it.endsWith(Hid.s("IwszQDU4bnS7ZChAJlc=")) }
        assertEquals(true, EpgSources.label(second).endsWith(Hid.s("IwszQDU4bg==")))
        assertEquals(true, relevant(second, listOf(Hid.s("ACt7DRwRQwzjQQA="))))
        // Jede Quelle hat ihre eigene Datei im Zwischenspeicher.
        assertEquals(EpgSources.PUBLIC.size, EpgSources.PUBLIC.map(EpgSources::cacheName).toSet().size)
    }

    @Test
    fun noOldProviderGuidesAnymore() {
        assertEquals(false, EpgSources.PUBLIC.any { Hid.s("KQ8mSDoidi61") in it || Hid.s("IBcvAycmeCi3") in it })
    }
}
