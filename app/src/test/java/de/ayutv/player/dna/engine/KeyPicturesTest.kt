package de.ayutv.player.dna.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Wo ein Player in die Aufzeichnung einsteigen kann: an jedem Schlüsselbild, das auch der [TsDemuxer] als solches erkennt. */
class KeyPicturesTest {
    private val streams = listOf("sender_sd.ts", "h264_aac.ts", "h264_dvbsub.ts", "hevc10_ac3.ts", "mpeg2_mp2.ts", "two_audio.ts")

    private fun file(name: String) = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    /** Alle Schlüsselbilder ab [from], wie sie der Player bekommt. */
    private fun keys(data: ByteArray, from: Int = 0): List<ByteArray> {
        val keys = ArrayList<ByteArray>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { if (sample.track.codec.kind == Kind.VIDEO && sample.keyframe) keys += sample.data }
        }, quiet = true).run { feed(data, from, data.size - from); flush() }
        return keys
    }

    /** Einstieg und Schlüsselbild, in Stücken beliebiger Länge gelesen. */
    private fun found(data: ByteArray, seed: Int): List<Pair<Int, Int>> {
        val finder = KeyPictures()
        val random = Random(seed)
        val found = ArrayList<Pair<Int, Int>>()
        var at = 0
        finder.connected()
        while (at < data.size) {
            // Kleiner als ein Bild: So kommt jedes einzeln heraus.
            val n = minOf(random.nextInt(1, 900), data.size - at)
            if (finder.feed(data.copyOfRange(at, at + n), n, at.toLong())) found += finder.entry.toInt() to finder.picture.toInt()
            at += n
        }
        return found
    }

    private fun check(name: String, data: ByteArray) {
        val all = keys(data)
        assertTrue("$name: kaum Schlüsselbilder", all.isNotEmpty())
        for (seed in 1..5) {
            val found = found(data, seed)
            assertEquals("$name, Lauf $seed", all.size, found.size)
            found.forEachIndexed { n, (entry, picture) ->
                assertEquals("$name: mitten im Paket", 0, entry % 188)
                assertTrue("$name: Einstieg $entry hinter dem Bild $picture", entry <= picture)
                // Ab dort ist genau dieses Bild das erste, mit dem der Player anfangen kann.
                val seen = keys(data, entry)
                assertEquals("$name: ab Einstieg $n", all.size - n, seen.size)
                assertArrayEquals("$name: ab Einstieg $n", all[n], seen.first())
            }
        }
    }

    @Test
    fun everyKeyPictureIsAnEntry() = streams.forEach { check(it, file(it)) }

    /** Nicht jeder Anbieter kennzeichnet die Schlüsselbilder in den Paketen. */
    @Test
    fun withoutMarksToo() = streams.forEach { name ->
        val data = file(name)
        for (o in data.indices step 188) if (data[o + 3].toInt() and 0x20 != 0 && data[o + 4] > 0) data[o + 5] = (data[o + 5].toInt() and 0x40.inv()).toByte()
        check("$name ohne Kennzeichen", data)
    }

    /** Die Leitung riss mitten im Paket ab: Danach liegen alle Pakete verschoben. */
    @Test
    fun aBrokenLineDoesNotHideTheNextOnes() {
        val data = file("sender_sd.ts")
        val cut = 300 * 188 + 77
        val finder = KeyPictures()
        finder.connected()
        finder.feed(data, cut, 0)
        finder.connected()
        val pictures = ArrayList<Long>()
        for (at in data.indices step 400) {
            val n = minOf(400, data.size - at)
            if (finder.feed(data.copyOfRange(at, at + n), n, cut.toLong() + at)) pictures += finder.picture - cut
        }
        assertEquals(found(data, 1).map { it.second.toLong() }, pictures)
        // Und ohne zu wissen, dass es eine neue Leitung ist.
        val torn = data.copyOf(cut) + data
        assertEquals(keys(data).size, found(torn, 2).count { it.second >= cut })
    }
}
