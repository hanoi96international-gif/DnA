package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DvbSiTest {

    // ---------------------------------------------------------------- Hilfen: Sektionen und TS-Pakete bauen

    private fun crc(d: ByteArray): Int {
        var c = -1
        for (b in d) {
            c = c xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) { c = if (c and Int.MIN_VALUE != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        }
        return c
    }

    /** Sektion mit Länge und CRC: [table], dann [body] (ab Byte 3, ohne CRC). */
    private fun section(table: Int, body: ByteArray, syntax: Boolean = true): ByteArray {
        val len = body.size + 4
        val head = byteArrayOf(table.toByte(), ((if (syntax) 0xB0 else 0x30) or (len shr 8)).toByte(), (len and 0xFF).toByte())
        val noCrc = head + body
        val c = crc(noCrc)
        return noCrc + byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte())
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun serviceDescriptor(provider: ByteArray, name: ByteArray): ByteArray =
        bytes(0x48, 3 + provider.size + name.size, 0x01, provider.size) + provider + bytes(name.size) + name

    private fun sdt(services: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(bytes(0x00, 0x01, 0xC1, 0x00, 0x00, 0x00, 0x85, 0xFF)) // TS-ID, Version, Nummern, Netz-ID, reserviert
        for ((id, descriptors) in services) {
            out.write(bytes(id shr 8, id and 0xFF, 0xFC, 0x80 or (descriptors.size shr 8), descriptors.size and 0xFF))
            out.write(descriptors)
        }
        return section(0x42, out.toByteArray())
    }

    private fun eit(serviceId: Int, sectionNumber: Int, mjd: Int, hms: IntArray, dur: IntArray, descriptors: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(bytes(serviceId shr 8, serviceId and 0xFF, 0xC1, sectionNumber, 0x01, 0x00, 0x01, 0x00, 0x85, 0x01, 0x4E))
        out.write(bytes(0x12, 0x34, mjd shr 8, mjd and 0xFF, hms[0], hms[1], hms[2], dur[0], dur[1], dur[2]))
        out.write(bytes(0x80 or (descriptors.size shr 8), descriptors.size and 0xFF))
        out.write(descriptors)
        return section(0x4E, out.toByteArray())
    }

    private fun shortEvent(title: ByteArray) = bytes(0x4D, 5 + title.size, 'd'.code, 'e'.code, 'u'.code, title.size) + title + bytes(0)

    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    /** Sektionen hintereinander in TS-Pakete einer PID (Zeiger 0, Rest mit 0xFF gefüllt). */
    private fun packets(pid: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        var cc = 0
        var first = true
        while (pos < payload.size || first) {
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47
            p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            p[2] = (pid and 0xFF).toByte()
            p[3] = (0x10 or (cc and 0x0F)).toByte()
            var at = 4
            if (first) { p[at++] = 0; first = false }
            val n = minOf(188 - at, payload.size - pos)
            System.arraycopy(payload, pos, p, at, n)
            pos += n
            cc++
            out.write(p)
        }
        return out.toByteArray()
    }

    private fun pat(program: Int, pmtPid: Int) =
        section(0x00, bytes(0x00, 0x01, 0xC1, 0x00, 0x00, program shr 8, program and 0xFF, 0xE0 or (pmtPid shr 8), pmtPid and 0xFF))

    private fun pmt(program: Int) =
        section(0x02, bytes(program shr 8, program and 0xFF, 0xC1, 0x00, 0x00, 0xE1, 0x00, 0xF0, 0x00, 0x1B, 0xE1, 0x00, 0xF0, 0x00))

    // ---------------------------------------------------------------- Tests

    @Test fun sdtLiestNamenUndAnbieter() {
        val s = sdt(listOf(
            17 to serviceDescriptor(latin("Anbieter"), latin("Fussball Kanal 1")),
            18 to serviceDescriptor(latin("Anbieter"), latin("Fussball Kanal 2")),
        ))
        val len = ((s[1].toInt() and 0x0F) shl 8) or (s[2].toInt() and 0xFF)
        val map = DvbSi.parseSdt(s, len)
        assertEquals(StreamService("Fussball Kanal 1", "Anbieter"), map[17])
        assertEquals("Fussball Kanal 2", map[18]?.name)
        assertTrue(DvbSi.crcOk(s, 0, s.size))
        s[20] = (s[20] + 1).toByte()
        assertFalse(DvbSi.crcOk(s, 0, s.size))
    }

    @Test fun eitLiestTitelZeitUndSport() {
        // MJD 61386 = 2026-12-12; 18:30:00 UTC, 2 h 15 min; ISO 6937: 0xC8 + "u" = ü
        val title = latin("Borussia M") + bytes(0xC8) + latin("onchengladbach - FC Bayern M") + bytes(0xC8) + latin("unchen")
        val e = eit(17, 0, 61386, intArrayOf(0x18, 0x30, 0x00), intArrayOf(0x02, 0x15, 0x00), shortEvent(title) + bytes(0x54, 2, 0x43, 0x00))
        val len = ((e[1].toInt() and 0x0F) shl 8) or (e[2].toInt() and 0xFF)
        val (id, event) = DvbSi.parseEit(e, len)
        assertEquals(17, id)
        assertEquals("Borussia Mönchengladbach - FC Bayern München", event!!.title)
        assertTrue(event.present)
        assertTrue(event.sport)
        assertEquals(java.time.Instant.parse("2026-12-12T18:30:00Z").toEpochMilli(), event.startMs)
        assertEquals((2 * 60 + 15) * 60_000L, event.durationMs)
    }

    @Test fun eitOhneSendungIstLeer() {
        val e = eit(17, 1, 61386, intArrayOf(0x18, 0, 0), intArrayOf(0, 0, 0), ByteArray(0))
        val len = ((e[1].toInt() and 0x0F) shl 8) or (e[2].toInt() and 0xFF)
        assertNull(DvbSi.parseEit(e, len).second)
    }

    @Test fun textZeichentabellen() {
        val utf8 = bytes(0x15) + "Sportschau – Bundesliga".toByteArray(Charsets.UTF_8)
        assertEquals("Sportschau – Bundesliga", DvbSi.text(utf8, 0, utf8.size))
        val l9 = bytes(0x05) + latin("Fußball Spätausgabe")
        assertEquals("Fußball Spätausgabe", DvbSi.text(l9, 0, l9.size))
        val l15 = bytes(0x10, 0x00, 0x0F) + latin("Grüße")
        assertEquals("Grüße", DvbSi.text(l15, 0, l15.size))
        val iso = latin("Stra") + bytes(0xFB) + latin("e") + bytes(0x8A) + latin("Teil 2")
        assertEquals("Straße Teil 2", DvbSi.text(iso, 0, iso.size))
        val emph = bytes(0x86) + latin("LIVE") + bytes(0x87) + latin(" Bundesliga")
        assertEquals("LIVE Bundesliga", DvbSi.text(emph, 0, emph.size))
    }

    @Test fun demuxerMeldetSenderUndSendungJeAenderung() {
        val services = ArrayList<StreamService>()
        val events = ArrayList<StreamEvent>()
        val demux = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) = Unit
            override fun onService(service: StreamService) { services += service }
            override fun onEvent(event: StreamEvent) { events += event }
        })
        val sdt = sdt(listOf(
            16 to serviceDescriptor(latin("Anbieter"), latin("Fussball Kanal")),
            17 to serviceDescriptor(latin("Anbieter"), latin("Fussball Kanal 1")),
        ))
        val other = section(0x4F, ByteArray(60) { 0x11 }) // EIT anderer Sender davor im selben Paket
        val now = eit(17, 0, 61386, intArrayOf(0x18, 0x30, 0), intArrayOf(2, 0, 0), shortEvent(latin("Bundesliga live")))
        val next = eit(17, 1, 61386, intArrayOf(0x20, 0x30, 0), intArrayOf(1, 0, 0), shortEvent(latin("Bundesliga - Highlights")))
        val foreign = eit(16, 0, 61386, intArrayOf(0x18, 0x30, 0), intArrayOf(2, 0, 0), shortEvent(latin("Konferenz")))
        val stream = ByteArrayOutputStream()
        stream.write(packets(0, pat(17, 0x100)))
        stream.write(packets(0x100, pmt(17)))
        repeat(3) {
            stream.write(packets(0x11, sdt))
            stream.write(packets(0x12, other + foreign + now + next))
        }
        // Kaputte Sektion (falsche Prüfsumme) darf nichts melden.
        val broken = eit(17, 0, 61386, intArrayOf(0x19, 0, 0), intArrayOf(1, 0, 0), shortEvent(latin("Falsch"))).also { it[25] = 0x41 }
        stream.write(packets(0x12, broken))
        val all = stream.toByteArray()
        // In krummen Stücken einspeisen wie aus dem Netz.
        var pos = 0
        while (pos < all.size) {
            val n = minOf(1000, all.size - pos)
            demux.feed(all, pos, n)
            pos += n
        }
        assertEquals(listOf(StreamService("Fussball Kanal 1", "Anbieter")), services)
        assertEquals(listOf("Bundesliga live", "Bundesliga - Highlights"), events.map { it.title })
        assertEquals(listOf(true, false), events.map { it.present })
    }

    @Test fun langeEitSektionUeberMehrerePakete() {
        val events = ArrayList<StreamEvent>()
        val demux = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) = Unit
            override fun onEvent(event: StreamEvent) { events += event }
        })
        val desc = shortEvent(latin("Nachrichten")) + bytes(0x4E, 245, 0x00) + ByteArray(244) { 0x20 } + bytes(0x4E, 200) + ByteArray(200) { 0x20 }
        val now = eit(17, 0, 61386, intArrayOf(0x18, 0, 0), intArrayOf(1, 0, 0), desc)
        assertTrue(now.size > 400)
        demux.feed(packets(0, pat(17, 0x100)) + packets(0x100, pmt(17)) + packets(0x12, now))
        assertEquals(listOf("Nachrichten"), events.map { it.title })
    }
}
