package de.ayutv.player.dna.engine

import java.text.Normalizer

/** Name des Programms im Strom (DVB-SDT): so heißt der Sender beim Sender selbst, nicht in der Liste des Anbieters. */
data class StreamService(val name: String, val provider: String)

/** Laufende ([present]) oder nächste Sendung laut Strom (DVB-EIT jetzt/danach). [startMs] in UTC-Millisekunden. */
data class StreamEvent(val present: Boolean, val title: String, val startMs: Long, val durationMs: Long, val sport: Boolean = false)

/**
 * DVB-Service-Informationen (ETSI EN 300 468) aus einem MPEG-TS: SDT (Sendername) und EIT jetzt/danach (laufende und
 * nächste Sendung). SAT-Ströme der Anbieter bringen sie meist mit. Damit lässt sich prüfen, ob der TV-Guide eines Senders
 * zu dem passt, was wirklich läuft – Kurzbericht 12.12.: „Sendername“ 1–10, „falsche Sendung, Fassungen verschieden“.
 */
object DvbSi {
    const val SDT_PID = 0x11
    const val EIT_PID = 0x12
    const val TABLE_SDT_ACTUAL = 0x42
    const val TABLE_EIT_PF_ACTUAL = 0x4E

    /** Dienste einer SDT-Sektion: Dienst-Kennung → Name und Anbieter. [d] beginnt mit table_id. */
    fun parseSdt(d: ByteArray, sectionLength: Int): Map<Int, StreamService> {
        val out = LinkedHashMap<Int, StreamService>()
        val end = minOf(3 + sectionLength - 4, d.size) // ohne CRC
        var i = 11
        while (i + 5 <= end) {
            val serviceId = u16(d, i)
            val loop = ((d[i + 3].toInt() and 0x0F) shl 8) or (d[i + 4].toInt() and 0xFF)
            var j = i + 5
            val loopEnd = minOf(j + loop, end)
            while (j + 2 <= loopEnd) {
                val tag = d[j].toInt() and 0xFF
                val len = d[j + 1].toInt() and 0xFF
                val body = j + 2
                if (body + len > loopEnd) break
                if (tag == 0x48 && len >= 3) {
                    val providerLen = d[body + 1].toInt() and 0xFF
                    val nameAt = body + 2 + providerLen
                    if (nameAt < body + len) {
                        val nameLen = d[nameAt].toInt() and 0xFF
                        val provider = text(d, body + 2, providerLen)
                        val name = text(d, nameAt + 1, minOf(nameLen, body + len - nameAt - 1))
                        if (name.isNotBlank()) out[serviceId] = StreamService(name.trim(), provider.trim())
                    }
                }
                j = body + len
            }
            i = j.coerceAtLeast(i + 5 + loop)
        }
        return out
    }

    /** Dienst-Kennung und erste Sendung einer EIT-Sektion jetzt/danach (Sektion 0 = jetzt, 1 = danach). */
    fun parseEit(d: ByteArray, sectionLength: Int): Pair<Int, StreamEvent?> {
        val serviceId = u16(d, 3)
        val present = (d[6].toInt() and 0xFF) == 0
        val end = minOf(3 + sectionLength - 4, d.size)
        val i = 14
        if (i + 12 > end) return serviceId to null
        val startMs = startTime(d, i + 2)
        val durationMs = bcd(d[i + 7]) * 3_600_000L + bcd(d[i + 8]) * 60_000L + bcd(d[i + 9]) * 1_000L
        val loop = ((d[i + 10].toInt() and 0x0F) shl 8) or (d[i + 11].toInt() and 0xFF)
        var j = i + 12
        val loopEnd = minOf(j + loop, end)
        var title: String? = null
        var sport = false
        while (j + 2 <= loopEnd) {
            val tag = d[j].toInt() and 0xFF
            val len = d[j + 1].toInt() and 0xFF
            val body = j + 2
            if (body + len > loopEnd) break
            when (tag) {
                // Kurze Sendungsbeschreibung: Sprache (3), Titel, Text.
                0x4D -> if (title == null && len >= 4) {
                    val nameLen = d[body + 3].toInt() and 0xFF
                    title = text(d, body + 4, minOf(nameLen, len - 4)).trim()
                }
                // Inhalt: Hauptgruppe 4 = Sport.
                0x54 -> for (k in 0 until len step 2) if ((d[body + k].toInt() and 0xF0) == 0x40) sport = true
            }
            j = body + len
        }
        val name = title?.takeIf { it.isNotBlank() } ?: return serviceId to null
        return serviceId to StreamEvent(present, name, startMs, durationMs, sport)
    }

    /** MPEG-2-Prüfsumme (CRC-32, Polynom 0x04C11DB7) über die ganze Sektion samt CRC: stimmt, wenn der Rest 0 ist. */
    fun crcOk(d: ByteArray, at: Int, length: Int): Boolean {
        if (length < 4 || at < 0 || at + length > d.size) return false
        var crc = -1
        for (k in at until at + length) crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (d[k].toInt() and 0xFF)) and 0xFF]
        return crc == 0
    }

    private val CRC_TABLE = IntArray(256) { n ->
        var c = n shl 24
        repeat(8) { c = if (c and Int.MIN_VALUE != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        c
    }

    /** Beginn (MJD + UTC in BCD) in Millisekunden seit 1970; 0, wenn unbekannt (alle Bits gesetzt). */
    fun startTime(d: ByteArray, at: Int): Long {
        val mjd = u16(d, at)
        if (mjd == 0xFFFF || mjd == 0) return 0L
        return (mjd - 40_587L) * 86_400_000L + bcd(d[at + 2]) * 3_600_000L + bcd(d[at + 3]) * 60_000L + bcd(d[at + 4]) * 1_000L
    }

    private fun bcd(b: Byte): Int {
        val v = b.toInt() and 0xFF
        return (v shr 4) * 10 + (v and 0x0F)
    }

    private fun u16(d: ByteArray, at: Int) = ((d[at].toInt() and 0xFF) shl 8) or (d[at + 1].toInt() and 0xFF)

    /**
     * DVB-Text (Anhang A): ohne Kennbyte ISO 6937 (Umlaute als vorangestelltes Akzentzeichen), sonst die angegebene
     * Zeichentabelle (ISO 8859-x, UTF-8, UCS-2). Steuerzeichen (Hervorhebung, Zeilenumbruch) fallen weg.
     */
    fun text(d: ByteArray, at: Int, length: Int): String {
        if (length <= 0 || at < 0 || at + length > d.size) return ""
        var start = at
        val end = at + length
        val first = d[start].toInt() and 0xFF
        val charset: String? = when {
            first >= 0x20 -> null
            first in 0x01..0x0B -> { start++; "ISO-8859-${first + 4}" }
            first == 0x10 && length >= 3 -> { val n = d[start + 2].toInt() and 0xFF; start += 3; "ISO-8859-$n" }
            first == 0x11 -> { start++; "UTF-16BE" }
            first == 0x13 -> { start++; "GB2312" }
            first == 0x14 -> { start++; "UTF-16BE" }
            first == 0x15 -> { start++; "UTF-8" }
            else -> { start++; null }
        }
        if (start >= end) return ""
        val raw = if (charset == null) iso6937(d, start, end) else runCatching {
            String(d, start, end - start, java.nio.charset.Charset.forName(charset))
        }.getOrElse { String(d, start, end - start, Charsets.ISO_8859_1) }
        // Steuerzeichen 0x80–0x9F (in Einbyte-Tabellen) und ASCII-Steuerzeichen: Zeilenumbruch → Leerzeichen, Rest weg.
        val clean = StringBuilder(raw.length)
        for (c in raw) when {
            c == '\u008A' || c == '\n' || c == '\r' -> clean.append(' ')
            c.code < 0x20 || c.code in 0x80..0x9F -> Unit
            else -> clean.append(c)
        }
        return clean.toString().replace(Regex("""\s{2,}"""), " ")
    }

    /** ISO/IEC 6937: 0xC1–0xCF stehen als Akzent vor dem Buchstaben. Nur das Nötige für west- und mitteleuropäische Namen. */
    private fun iso6937(d: ByteArray, from: Int, to: Int): String {
        val out = StringBuilder(to - from)
        var i = from
        while (i < to) {
            val b = d[i].toInt() and 0xFF
            val accent = when (b) {
                0xC1 -> '̀'; 0xC2 -> '́'; 0xC3 -> '̂'; 0xC4 -> '̃'; 0xC5 -> '̄'
                0xC6 -> '̆'; 0xC7 -> '̇'; 0xC8 -> '̈'; 0xCA -> '̊'; 0xCB -> '̧'
                0xCD -> '̋'; 0xCE -> '̨'; 0xCF -> '̌'
                else -> null
            }
            if (accent != null && i + 1 < to) {
                out.append((d[i + 1].toInt() and 0xFF).toChar()).append(accent)
                i += 2
                continue
            }
            out.append(
                when (b) {
                    0xFB -> 'ß'; 0xA4 -> '$'; 0xA6 -> '#'; 0xA9 -> '‘'; 0xAA -> '“'; 0xB9 -> '’'; 0xBA -> '”'
                    0xE1 -> 'Æ'; 0xE9 -> 'Ø'; 0xF1 -> 'æ'; 0xF9 -> 'ø'; 0xD0 -> '―'
                    else -> b.toChar()
                },
            )
            i++
        }
        return Normalizer.normalize(out, Normalizer.Form.NFC)
    }
}
