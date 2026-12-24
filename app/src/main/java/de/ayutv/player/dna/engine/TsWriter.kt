package de.ayutv.player.dna.engine

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Schreibt Bild und Ton als MPEG-TS (für Aufnahmen aus HLS, wenn die Teile kein fertiges TS sind oder der Ton in eigenen Teilen
 * kommt, siehe [HlsCopy]). Bild und Ton bleiben unverändert. Nur für einen Thread.
 */
class TsWriter(private val out: (ByteArray, Int, Int) -> Unit) {
    private class Stream(val track: Track, val pid: Int, val type: Int, val streamId: Int) {
        var counter = 0
    }

    private var streams = LinkedHashMap<Track, Stream>()
    private var version = 0
    private var patCounter = 0
    private var pmtCounter = 0
    private var tablesUs = Long.MIN_VALUE
    private var pcr = Long.MIN_VALUE
    private val packet = ByteArray(PACKET)

    /** Spuren, die ab jetzt kommen können. Was TS nicht aufnehmen kann, fällt weg; ohne Bild geht es nicht. */
    fun tracks(tracks: List<Track>) {
        val next = LinkedHashMap<Track, Stream>()
        var sounds = 0
        for (t in tracks) {
            val type = typeOf(t.codec) ?: continue
            val picture = t.codec.kind == Kind.VIDEO
            if (picture && next.keys.any { it.codec.kind == Kind.VIDEO }) continue
            next[t] = streams[t] ?: Stream(t, if (picture) VIDEO_PID else AUDIO_PID + sounds, type, if (picture) 0xE0 else if (type == PRIVATE) 0xBD else 0xC0)
            if (!picture) sounds++
        }
        if (next.keys.none { it.codec.kind == Kind.VIDEO }) throw IOException("Bildformat lässt sich nicht aufnehmen")
        if (next.keys.toList() == streams.keys.toList()) return
        streams = next
        version = (version + 1) and 31
        tablesUs = Long.MIN_VALUE
    }

    fun write(sample: Sample) {
        val s = streams[sample.track] ?: return
        val picture = sample.track.codec.kind == Kind.VIDEO
        val pts = (sample.timeUs * 9 / 100 + START) and CLOCK
        // Tabellen vor jedem Schlüsselbild und mindestens jede halbe Sekunde: Abspielen und Spulen beginnen dort.
        if (picture && sample.keyframe || tablesUs == Long.MIN_VALUE || kotlin.math.abs(sample.timeUs - tablesUs) > TABLES_US) {
            tables()
            tablesUs = sample.timeUs
        }
        var clock = -1L
        if (picture) {
            // Bilder stehen in Dekodier-Reihenfolge: Die Uhr läuft mit und bleibt hinter jedem, das noch kommt. Nach einem Sprung neu.
            val wanted = pts - LEAD
            val ahead = if (pcr == Long.MIN_VALUE) 0 else diff(wanted, pcr)
            if (pcr == Long.MIN_VALUE || ahead > 0 || ahead < -2 * LEAD) pcr = wanted and CLOCK
            clock = pcr
        }
        pes(s, if (picture) picture(sample) else sound(sample), pts, clock, picture && sample.keyframe)
    }

    /** Bild mit Trenner und, vor Schlüsselbildern aus MP4, den Kopfdaten (die stehen dort sonst nur einmal am Anfang). */
    private fun picture(sample: Sample): ByteArray {
        val delimiter = when (sample.track.codec) {
            Codec.H264 -> H264_DELIMITER
            Codec.HEVC -> HEVC_DELIMITER
            else -> return sample.data
        }
        val head = if (sample.keyframe) sample.track.csd else emptyList()
        if (head.isEmpty() && starts(sample.data, delimiter)) return sample.data
        val o = ByteArrayOutputStream(sample.data.size + 256)
        o.write(delimiter)
        head.forEach(o::write)
        o.write(sample.data)
        return o.toByteArray()
    }

    private fun starts(data: ByteArray, delimiter: ByteArray): Boolean {
        val at = if (data.size > 4 && data[2] == 1.toByte()) 3 else 4
        val kind = if (delimiter === H264_DELIMITER) 0x1F else 0x7E
        return data.size > at && (data[at].toInt() and kind) == (delimiter[4].toInt() and kind)
    }

    private fun sound(sample: Sample): ByteArray {
        if (typeOf(sample.track.codec) != AAC) return sample.data
        val config = sample.audio?.config ?: sample.track.csd.firstOrNull() ?: throw IOException("Tonformat unbekannt")
        return adtsHead(config, sample.data.size) + sample.data
    }

    private fun pes(s: Stream, data: ByteArray, pts: Long, clock: Long, keyframe: Boolean) {
        val length = data.size + 8
        val head = byteArrayOf(
            0, 0, 1, s.streamId.toByte(),
            (if (length > 0xFFFF) 0 else length shr 8).toByte(), (if (length > 0xFFFF) 0 else length).toByte(),
            0x84.toByte(), 0x80.toByte(), 5,
            (0x21 or ((pts shr 29).toInt() and 0x0E)).toByte(), (pts shr 22).toByte(), (((pts shr 14).toInt() and 0xFE) or 1).toByte(),
            (pts shr 7).toByte(), (((pts shl 1).toInt() and 0xFE) or 1).toByte(),
        )
        val total = head.size + data.size
        var at = 0
        while (at < total) {
            val first = at == 0
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0) or (s.pid shr 8)).toByte()
            packet[2] = s.pid.toByte()
            // Zusatzfeld: Uhr am Anfang des Bildes, sonst nur zum Auffüllen des letzten Pakets.
            var extra = if (first && clock >= 0) 8 else 0
            val room = PACKET - 4 - extra
            if (total - at < room) extra += room - (total - at)
            packet[3] = ((if (extra > 0) 0x30 else 0x10) or s.counter).toByte()
            s.counter = (s.counter + 1) and 15
            if (extra > 0) {
                packet[4] = (extra - 1).toByte()
                if (extra > 1) {
                    val withClock = first && clock >= 0
                    packet[5] = ((if (withClock) 0x10 else 0) or (if (withClock && keyframe) 0x40 else 0)).toByte()
                    packet.fill(-1, 6, 4 + extra)
                    if (withClock) {
                        packet[6] = (clock shr 25).toByte()
                        packet[7] = (clock shr 17).toByte()
                        packet[8] = (clock shr 9).toByte()
                        packet[9] = (clock shr 1).toByte()
                        packet[10] = (((clock and 1).toInt() shl 7) or 0x7E).toByte()
                        packet[11] = 0
                    }
                }
            }
            var to = 4 + extra
            while (to < PACKET) {
                val n: Int
                if (at < head.size) {
                    n = minOf(PACKET - to, head.size - at)
                    System.arraycopy(head, at, packet, to, n)
                } else {
                    n = minOf(PACKET - to, total - at)
                    System.arraycopy(data, at - head.size, packet, to, n)
                }
                at += n
                to += n
            }
            out(packet, 0, PACKET)
        }
    }

    private fun tables() {
        section(0, patCounter, byteArrayOf(0x00, 0xB0.toByte(), 13, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, (0xE0 or (PMT_PID shr 8)).toByte(), PMT_PID.toByte()))
        patCounter = (patCounter + 1) and 15
        val body = ByteArrayOutputStream()
        for (s in streams.values) {
            val info = ByteArrayOutputStream()
            if (s.type == PRIVATE) info.write(byteArrayOf(if (s.track.codec == Codec.EAC3) 0x7A else 0x6A, 1, 0))
            language(s.track.language)?.let { info.write(byteArrayOf(0x0A, 4) + it + 0) }
            body.write(byteArrayOf(s.type.toByte(), (0xE0 or (s.pid shr 8)).toByte(), s.pid.toByte(), 0xF0.toByte(), info.size().toByte()))
            body.write(info.toByteArray())
        }
        val length = 9 + body.size() + 4
        section(
            PMT_PID, pmtCounter,
            byteArrayOf(
                0x02, (0xB0 or (length shr 8)).toByte(), length.toByte(), 0, 1, (0xC1 or (version shl 1)).toByte(), 0, 0,
                (0xE0 or (VIDEO_PID shr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0,
            ) + body.toByteArray(),
        )
        pmtCounter = (pmtCounter + 1) and 15
    }

    private fun section(pid: Int, counter: Int, body: ByteArray) {
        if (body.size + 9 > PACKET) throw IOException("Zu viele Tonspuren")
        packet.fill(-1)
        packet[0] = 0x47
        packet[1] = (0x40 or (pid shr 8)).toByte()
        packet[2] = pid.toByte()
        packet[3] = (0x10 or counter).toByte()
        packet[4] = 0
        System.arraycopy(body, 0, packet, 5, body.size)
        val crc = crc(body)
        for (i in 0 until 4) packet[5 + body.size + i] = (crc shr (24 - 8 * i)).toByte()
        out(packet, 0, PACKET)
    }

    companion object {
        private const val PACKET = 188
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x100
        private const val AUDIO_PID = 0x110
        private const val AAC = 0x0F
        private const val PRIVATE = 0x06
        private const val CLOCK = (1L shl 33) - 1
        /** Vorlauf des Bildes vor der Uhr (90 kHz) und Beginn der Zeitrechnung, damit sie nie unter null fällt. */
        private const val LEAD = 63_000L
        private const val START = 126_000L
        private const val TABLES_US = 500_000L
        private val H264_DELIMITER = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
        private val HEVC_DELIMITER = byteArrayOf(0, 0, 0, 1, 0x46, 0x01, 0x50)

        private fun typeOf(codec: Codec): Int? = when (codec) {
            Codec.H264 -> 0x1B
            Codec.HEVC -> 0x24
            Codec.MPEG2_VIDEO -> 0x02
            Codec.MPEG1_VIDEO -> 0x01
            Codec.AAC, Codec.AAC_ADTS, Codec.AAC_LATM -> AAC
            Codec.MPEG_AUDIO -> 0x03
            Codec.AC3, Codec.EAC3 -> PRIVATE
            else -> null
        }

        private fun diff(a: Long, b: Long): Long {
            val d = (a - b) and CLOCK
            return if (d > CLOCK / 2) d - CLOCK - 1 else d
        }

        /** „de“ → „deu“ wie in DVB üblich; null = unbekannt. */
        private fun language(code: String?): ByteArray? {
            if (code.isNullOrBlank()) return null
            val three = if (code.length == 3) code else runCatching { java.util.Locale.forLanguageTag(code).isO3Language }.getOrNull()
            return three?.lowercase()?.toByteArray(Charsets.ISO_8859_1)?.takeIf { it.size == 3 }
        }

        /** Kopf vor einem AAC-Rahmen aus der Beschreibung [config] (AudioSpecificConfig). */
        internal fun adtsHead(config: ByteArray, frame: Int): ByteArray {
            var bit = 0
            fun bits(n: Int): Int {
                var v = 0
                repeat(n) {
                    val b = config.getOrNull(bit shr 3)?.toInt() ?: throw IOException("Tonformat unvollständig")
                    v = (v shl 1) or ((b shr (7 - (bit and 7))) and 1)
                    bit++
                }
                return v
            }
            fun type(): Int = bits(5).let { if (it == 31) 32 + bits(6) else it }
            fun rate(): Int = bits(4).let { index -> if (index != 15) index else RATES.indexOf(bits(24)).also { if (it < 0) throw IOException("Abtastrate passt nicht in TS") } }
            var kind = type()
            val rate = rate()
            val channels = bits(4)
            // HE-AAC: Der Kopf nennt den Kern, die Erweiterung steckt im Rahmen selbst.
            if (kind == 5 || kind == 29) {
                rate()
                kind = type()
            }
            if (kind !in 1..4) throw IOException("Tonformat passt nicht in TS")
            val length = frame + 7
            return byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(),
                (((kind - 1) shl 6) or (rate shl 2) or (channels shr 2)).toByte(),
                (((channels and 3) shl 6) or (length shr 11)).toByte(), (length shr 3).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte(),
            )
        }

        private val RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        private val CRC = IntArray(256) { i -> (0 until 8).fold(i shl 24) { c, _ -> if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 } }
        internal fun crc(data: ByteArray): Int = data.fold(-1) { c, b -> (c shl 8) xor CRC[((c ushr 24) xor b.toInt()) and 0xFF] }
    }
}
