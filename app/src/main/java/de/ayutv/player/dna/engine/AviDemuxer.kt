package de.ayutv.player.dna.engine

import java.io.EOFException
import java.io.IOException

/**
 * DNA Engine: eigener Leser für AVI (RIFF, auch über 2 GB nach OpenDML). Bild meist MPEG-4 (XviD, DivX) oder DivX 3, Ton MP3,
 * AC-3, DTS, MP2, AAC oder PCM.
 *
 * AVI kennt keine Zeitstempel: Ein Bild ist das wievielte im Strom, die Zeit des Tons ergibt sich aus der Menge davor. Die
 * Reihenfolge ist die des Decoders – die Anzeigezeiten rechnet [FrameOrder] (MPEG-4) bzw. [H264Order] aus. DivX packte zwei
 * Bilder in einen Block und füllte danach mit einem leeren auf („packed bitstream“); hier kommt wieder jedes einzeln heraus.
 *
 * Das Verzeichnis (am Dateiende bzw. in mehreren Teilen) wird erst beim ersten Spulen gelesen: Der Film beginnt sofort.
 */
class AviDemuxer(private val reader: SourceReader) : ContainerDemuxer {
    /** Eine Spur, auch eine, die nicht abgespielt wird ([track] = null): Ihre Blöcke müssen trotzdem erkannt werden. */
    private class Stream(val index: Int) {
        var video = false
        var audio = false
        var scale = 1L
        var rate = 25L
        /** Versatz am Anfang, in Einheiten von [scale]/[rate]. */
        var start = 0L
        /** Länge laut Kopf, in Einheiten. */
        var lengthUnits = 0L
        /** Bytes je Einheit; 0: Ein Block ist eine Einheit (Bild, Ton mit wechselnder Datenrate). */
        var sampleSize = 0
        var blockAlign = 0
        var bits = 0
        var formatTag = 0
        var bytesPerSecond = 0L
        var track: Track? = null
        /** Einheiten (Bilder, Rahmen) bzw. Bytes vor der jetzigen Stelle. */
        var done = 0L
        var framer: AudioFramer? = null
        var language: String? = null
        var label: String? = null
        /** Zeit des nächsten Tonrahmens aus der Menge davor bestimmen (Anfang, nach dem Spulen, nach einer beschädigten Stelle). */
        var anchor = true
        var anchorUs = TsDemuxer.NO_TIME
        var order: FrameOrder? = null
        var h264: H264Order? = null
        var packed: PackedFrames? = null
        /** Verzeichnis nach OpenDML: Teile mit Stelle und Dauer. */
        var superIndex: List<IndexPart> = emptyList()
        /** Einheiten bzw. Bytes vor jedem Teil, siehe [baseOf]. */
        var partBases: LongArray? = null

        fun units(bytes: Long): Long = when {
            sampleSize > 0 -> bytes / sampleSize
            // Ton mit wechselnder Datenrate: Ein Block hat so viele Rahmen, wie er in ganze Einheiten passt (wie Windows).
            audio && blockAlign > 0 -> (bytes + blockAlign - 1) / blockAlign
            else -> 1
        }

        fun timeUs(units: Long): Long {
            val n = units + start
            // Üblich: passt genau in 64 Bit. Sonst (ungewöhnliche Angaben im Kopf) als Kommazahl.
            return if (n < Long.MAX_VALUE / (scale * 1_000_000)) n * (scale * 1_000_000) / rate else (n.toDouble() * scale * 1e6 / rate).toLong()
        }

        /** Einheit zur Zeit [timeUs]. */
        fun unitAt(timeUs: Long): Long = ((timeUs.toDouble() * rate / (scale * 1e6) + 1e-6).toLong() - start).coerceAtLeast(0)

        /** Menge vor der jetzigen Stelle als Zeit. */
        val nowUs: Long get() = timeUs(if (sampleSize > 0) done / sampleSize else done)

        /** Einen Block mitzählen. */
        fun count(bytes: Int) { done += if (sampleSize > 0) bytes.toLong() else units(bytes.toLong()) }

        /** So weit ist dieser Ton in der Datei vor dem Bild, siehe [noteLead]. */
        var leadUs = 0L
        var leadKnown = false
    }

    private class IndexPart(val position: Long, val size: Long, val durationUnits: Long)

    /** Blöcke einer Spur aus dem Verzeichnis: Stelle der Daten, Größe, Schlüsselbild. */
    private class Entries {
        var positions = LongArray(4_096)
        var sizes = IntArray(4_096)
        val keys = java.util.BitSet()
        var count = 0
        /** Einheiten bzw. Bytes vor dem ersten Eintrag. */
        var base = 0L

        fun add(position: Long, size: Int, key: Boolean) {
            if (count == positions.size) {
                positions = positions.copyOf(count * 2)
                sizes = sizes.copyOf(count * 2)
            }
            positions[count] = position
            sizes[count] = size
            if (key && size > 0) keys.set(count)
            count++
        }
    }

    /** Bildformat in der Datei, das hier niemand dekodieren kann. */
    class Unsupported(format: String) : IOException("AVI mit $format-Bild")

    /** Beschädigtes oder fehlendes Verzeichnis (kein Netzfehler): dann eben ohne. */
    private class Malformed(message: String) : IOException(message)

    private val streams = ArrayList<Stream>()
    private var frameUs = 0L
    private var totalFrames = 0L
    /** Stelle des Wortes „movi“: Darauf (oder auf den Dateianfang) beziehen sich die Stellen im Verzeichnis. */
    private var moviAt = -1L
    private var moviEnd = -1L
    private var durationUs = -1L
    private val pending = ArrayDeque<Sample>()
    /** Verzeichnis am Dateiende (idx1), je Spur; null = noch nicht gelesen. */
    private var oldIndex: Array<Entries>? = null
    private var oldIndexFailed = false
    /** Nach dem Spulen: Bilder bis zu diesem (dem Schlüsselbild) auslassen. */
    private var skipVideoBelow = -1L
    /** Nächstes Bild ist laut Verzeichnis ein Schlüsselbild, auch wenn es sich im Bild selbst nicht ablesen lässt. */
    private var forceKey = true
    private var ended = false
    /** Nach dem Spulen ohne Verzeichnis: Die Zählung ist geschätzt. */
    private var estimated = false

    override fun init(): ContainerDemuxer.Info {
        if (fourCc() != "RIFF") throw IOException("kein AVI")
        reader.skip(4)
        if (fourCc() != "AVI ") throw IOException("kein AVI")
        while (moviAt < 0) {
            val at = reader.position
            val id = try { fourCc() } catch (e: EOFException) { break }
            val size = u32()
            val data = reader.position
            when (id) {
                "LIST" -> when (fourCc()) {
                    "hdrl" -> readHeader(data + size)
                    "movi" -> {
                        moviAt = data
                        // Abgebrochene Aufnahme: Größe 0 – dann bis zum Dateiende.
                        moviEnd = if (size > 4) data + size else reader.length
                    }
                    else -> reader.seek(data + padded(size))
                }
                else -> {
                    if (size <= 0 && id.any { it.code !in 32..126 }) throw IOException("AVI-Kopf beschädigt bei $at")
                    reader.seek(data + padded(size))
                }
            }
        }
        if (moviAt < 0) throw IOException("AVI ohne Inhalt")
        val video = streams.firstOrNull { it.video }
        val tracks = streams.mapNotNull { it.track }
        if (video != null && video.track == null) throw Unsupported(unknownVideo)
        if (tracks.isEmpty()) throw IOException("AVI ohne abspielbare Spur")
        val main = video ?: streams.first { it.track != null }
        // Das Verzeichnis kennt alle Teile einer großen Datei; der Kopf nennt oft nur den ersten, manchmal auch Unsinn.
        val parts = if (video != null) main.superIndex.sumOf { it.durationUnits } else 0L
        val units = maxOf(main.lengthUnits, parts).takeIf { it > 0 } ?: if (video != null) totalFrames else 0L
        durationUs = if (units > 0) main.timeUs(units) else -1L
        if (video != null && durationUs > 0) streams.forEach(::checkAudioRate)
        return ContainerDemuxer.Info(tracks, durationUs, durationUs > 0 && reader.length > 0)
    }

    private var unknownVideo = ""

    // ------------------------------------------------------------------ Kopf

    private fun readHeader(end: Long) {
        while (reader.position + 8 <= end) {
            val id = fourCc()
            val size = u32()
            val data = reader.position
            val next = data + padded(size)
            when (id) {
                "avih" -> {
                    frameUs = u32()
                    reader.skip(12)
                    totalFrames = u32()
                }
                "LIST" -> when (fourCc()) {
                    "strl" -> readStream(minOf(data + size, end))
                    "odml" -> if (fourCc() == "dmlh") {
                        reader.skip(4)
                        // Gesamtzahl über alle Teile (avih zählt bei Dateien über 1 GB oft nur den ersten).
                        totalFrames = maxOf(totalFrames, u32())
                    }
                }
            }
            reader.seek(next)
        }
        reader.seek(end + (end and 1))
    }

    private fun readStream(end: Long) {
        val s = Stream(streams.size)
        streams += s
        var handler = ""
        var format = ByteArray(0)
        while (reader.position + 8 <= end) {
            val id = fourCc()
            val size = u32()
            val data = reader.position
            when (id) {
                "strh" -> {
                    when (fourCc()) {
                        "vids" -> s.video = streams.none { it !== s && it.video }
                        "auds" -> s.audio = true
                    }
                    handler = fourCc()
                    reader.skip(6)
                    s.language = LANGUAGES[le16() and 0x3FF]
                    reader.skip(4)
                    s.scale = u32()
                    s.rate = u32()
                    s.start = u32()
                    s.lengthUnits = u32()
                    reader.skip(8)
                    s.sampleSize = u32().coerceIn(0, 1 shl 20).toInt()
                }
                "strf" -> format = reader.readBytes(size.coerceIn(0, minOf(1L shl 20, end - data)).toInt())
                "strn" -> s.label = String(reader.readBytes(size.coerceIn(0, minOf(200L, end - data)).toInt()), Charsets.ISO_8859_1)
                    .substringBefore('\u0000').trim().takeIf { it.isNotEmpty() }
                "indx" -> s.superIndex = readSuperIndex(minOf(data + size, end))
            }
            reader.seek(data + padded(size))
        }
        if (s.scale <= 0 || s.rate <= 0) {
            if (s.video && frameUs > 0) { s.scale = frameUs; s.rate = 1_000_000 } else { s.scale = 1; s.rate = 25 }
        }
        // Unsinniger Versatz (mehr als eine Stunde): kaputter Kopf.
        if (s.start * s.scale / s.rate > 3_600) s.start = 0
        if (s.video) setUpVideo(s, handler, format) else if (s.audio) setUpAudio(s, format)
    }

    private fun setUpVideo(s: Stream, handler: String, format: ByteArray) {
        s.sampleSize = 0
        if (format.size < 40) { unknownVideo = handler; return }
        val width = le32(format, 4).toInt()
        val height = kotlin.math.abs(le32(format, 8).toInt())
        val compression = String(format, 16, 4, Charsets.ISO_8859_1)
        val codec = AviFormats.video(compression) ?: AviFormats.video(handler)
        if (codec == null) { unknownVideo = compression.filter { it.code in 33..126 }.ifEmpty { handler.trim() }; return }
        val extra = if (format.size > 40) format.copyOfRange(40, format.size) else ByteArray(0)
        val fps = s.rate.toFloat() / s.scale
        val track = when {
            codec == Codec.H264 && extra.size > 7 && extra[0].toInt() == 1 -> NalUnits.avcC(extra)?.let {
                Track(s.index, codec, null, csd = it.csd, width = width, height = height, nalLengthSize = it.nalLengthSize, frameRate = fps)
            }
            // Kopfdaten im Startcode-Format (Annex B, MPEG-4-VOL) bzw. was der Decoder dieses Formats dort erwartet.
            codec == Codec.H264 || codec == Codec.HEVC -> null
            else -> Track(s.index, codec, null, csd = listOf(extra).filter { it.isNotEmpty() }, width = width, height = height, frameRate = fps)
        } ?: Track(s.index, codec, null, width = width, height = height, frameRate = fps)
        s.track = track
        when (codec) {
            Codec.MPEG4_VIDEO -> { s.packed = PackedFrames(); s.order = FrameOrder() }
            Codec.MPEG2_VIDEO, Codec.MPEG1_VIDEO -> s.order = FrameOrder()
            Codec.H264 -> s.h264 = H264Order(track.csd.firstOrNull())
            else -> Unit
        }
    }

    private fun setUpAudio(s: Stream, format: ByteArray) {
        if (format.size < 14) return
        var tag = le16(format, 0)
        val channels = le16(format, 2)
        val rate = le32(format, 4).toInt()
        val bytesPerSecond = le32(format, 8)
        s.bytesPerSecond = bytesPerSecond
        s.blockAlign = le16(format, 12)
        s.bits = if (format.size >= 16) le16(format, 14) else 16
        var extra = if (format.size >= 18) format.copyOfRange(18, minOf(format.size, 18 + le16(format, 16))) else ByteArray(0)
        // WAVE_FORMAT_EXTENSIBLE: Das eigentliche Format steht am Anfang der Kennung dahinter.
        if (tag == 0xFFFE && extra.size >= 8) { tag = le16(extra, 6); extra = ByteArray(0) }
        s.formatTag = tag
        val codec = AviFormats.audio(tag, extra) ?: return
        if (codec == Codec.PCM) {
            if (s.bits !in setOf(8, 16, 24, 32) || channels !in 1..8 || rate !in 4_000..192_000) return
            // Einheit = ein Abtastwert über alle Kanäle, egal was im Kopf steht.
            s.blockAlign = s.bits / 8 * channels
            s.sampleSize = s.blockAlign
            s.scale = 1
            s.rate = rate.toLong()
        } else if (s.sampleSize > 0 && bytesPerSecond > 0) {
            // Feste Datenrate: Manche Dateien haben im Kopf der Spur Unsinn und nur im Tonformat die richtige Rate.
            val stated = s.rate.toDouble() / s.scale * s.sampleSize
            if (stated < bytesPerSecond * 0.5 || stated > bytesPerSecond * 2.0) { s.sampleSize = 1; s.scale = 1; s.rate = bytesPerSecond }
        }
        val csd = if (codec == Codec.AAC && extra.isNotEmpty()) listOf(extra) else emptyList()
        s.track = Track(s.index, codec, s.language, s.label, csd = csd, sampleRate = rate, channels = channels, isDefault = streams.none { it !== s && it.audio })
        if (codec != Codec.PCM && codec != Codec.AAC) s.framer = AudioFramer(s.track!!)
    }

    /**
     * Ist der Ton laut Kopf viel länger oder kürzer als das Bild, stimmt seine Zeiteinheit nicht (kommt bei DTS vor): dann nach
     * der Datenrate aus dem Tonformat.
     */
    private fun checkAudioRate(s: Stream) {
        if (!s.audio || s.track == null || s.track?.codec == Codec.PCM || s.lengthUnits <= 0 || s.bytesPerSecond <= 0) return
        val share = s.timeUs(s.lengthUnits).toDouble() / durationUs
        if (share in 0.5..2.0) return
        DnaLog.i(TAG, "AVI: Tonspur ${s.index} hat laut Kopf ${"%.1f".format(java.util.Locale.ROOT, share)}-mal die Länge des Bildes – rechne mit ${s.bytesPerSecond * 8 / 1000} kbit/s")
        s.sampleSize = 1
        s.scale = 1
        s.rate = s.bytesPerSecond
        s.start = 0
    }

    private fun readSuperIndex(end: Long): List<IndexPart> {
        val longs = le16()
        reader.skip(1)
        val type = reader.u8()
        val count = u32()
        reader.skip(16)
        // Nur das Verzeichnis der Verzeichnisse (Art 0, vier Worte je Eintrag).
        if (type != 0 || longs != 4 || count > 100_000) return emptyList()
        val parts = ArrayList<IndexPart>()
        repeat(count.toInt()) {
            if (reader.position + 16 > end) return parts
            val position = u32() or (u32() shl 32)
            val size = u32()
            val duration = u32()
            if (position > 0 && size > 0) parts += IndexPart(position, size, duration)
        }
        return parts
    }

    // ------------------------------------------------------------------ Lesen

    override fun read(): Sample? {
        while (true) {
            pending.removeFirstOrNull()?.let { return it }
            if (ended) return null
            val chunk = try {
                nextChunk()
            } catch (e: EOFException) {
                null
            }
            if (chunk == null) {
                ended = true
                streams.forEach { s -> s.order?.flush { deliver(s, it.data, it.unit, it.key) } }
                continue
            }
            val data = try {
                reader.readBytes(chunk.size)
            } catch (e: EOFException) {
                ended = true
                streams.forEach { s -> s.order?.flush { deliver(s, it.data, it.unit, it.key) } }
                continue
            }
            oddEnd = chunk.size and 1 == 1
            if (chunk.stream.video) onVideo(chunk.stream, data) else if (chunk.stream.audio) onAudio(chunk.stream, data)
        }
    }

    private class Chunk(val stream: Stream, val size: Int)

    /** Der vorige Block hatte eine ungerade Länge: Danach folgt ein Füllbyte – das manche Programme vergaßen. */
    private var oddEnd = false
    private val head = ByteArray(9)

    /** Kopf des nächsten Daten-Blocks; null am Ende. Überspringt Verzeichnisse und beschädigte Stellen. */
    private fun nextChunk(): Chunk? {
        while (true) {
            // Höchstens ein Byte mehr lesen als nötig: Füllbyte und Kopf.
            val at = reader.position
            if (reader.length in 0 until at + 8) return null
            if (oddEnd) {
                oddEnd = false
                val have = readSome(head, 9)
                if (have < 8) return null
                val offset = if (have == 9 && plausible(head, 1, at + 1)) 1 else if (plausible(head, 0, at)) 0 else 1
                reader.seek(at + offset)
            }
            val start = reader.position
            reader.readFully(head, 0, 8)
            if (!plausible(head, 0, start)) {
                if (!resync(start + 1, recount = true)) return null
                continue
            }
            val id = String(head, 0, 4, Charsets.ISO_8859_1)
            val size = le32(head, 4)
            when {
                // Behälter: hinein (auch in die weiteren Teile großer Dateien).
                id == "LIST" || id == "RIFF" -> {
                    val type = fourCc()
                    if (type != "movi" && type != "rec " && type != "AVIX") reader.seek(start + 8 + padded(size))
                }
                streamOf(head, 0) != null -> return Chunk(streamOf(head, 0)!!, size.toInt())
                else -> reader.seek(start + 8 + padded(size))
            }
        }
    }

    /** Mengen vor der Stelle [at] aus dem Verzeichnis – nur wenn es dort wirklich einen Block nennt. */
    private fun countUpTo(at: Long) {
        val counts = orNull {
            val all = readOldIndex()
            val lists = streams.map { s -> (if (s.superIndex.isNotEmpty()) partAt(s, at) else null) ?: all?.get(s.index) }
            var hit = false
            val done = streams.mapIndexed { k, s ->
                val list = lists[k] ?: return@mapIndexed null
                var i = 0
                while (i < list.count && list.positions[i] < at) i++
                if (i < list.count && list.positions[i] == at) hit = true
                if (i == list.count) null else amountBefore(s, list, i)
            }
            done.takeIf { hit }
        } ?: return
        streams.forEachIndexed { k, s -> counts[k]?.let { s.done = it } }
        DnaLog.i(TAG, "AVI: Zeit nach dem Verzeichnis neu bestimmt")
    }

    private fun readSome(target: ByteArray, wanted: Int): Int {
        var n = 0
        while (n < wanted) {
            val b = reader.readByte()
            if (b < 0) break
            target[n++] = b.toByte()
        }
        return n
    }

    /** Spur eines Daten-Blocks („01wb“, „00dc“ …). */
    private fun streamOf(d: ByteArray, at: Int): Stream? {
        val tens = d[at].toInt() - '0'.code
        val ones = d[at + 1].toInt() - '0'.code
        if (tens !in 0..9 || ones !in 0..9) return null
        val kind = String(d, at + 2, 2, Charsets.ISO_8859_1).lowercase()
        if (kind !in DATA_KINDS) return null
        val stream = streams.getOrNull(tens * 10 + ones) ?: return null
        // Palettenwechsel und Text haben keine Zeit und kein Bild.
        return stream.takeIf { !(it.video && kind != "dc" && kind != "db") }
    }

    private fun plausible(d: ByteArray, at: Int, position: Long): Boolean {
        val size = le32(d, at + 4)
        val rest = reader.length - position - 8
        val id = String(d, at, 4, Charsets.ISO_8859_1)
        if (streamOf(d, at) != null) return size <= SourceReader.MAX_ELEMENT && (reader.length < 0 || size <= rest)
        if (id == "LIST" || id == "RIFF" || id == "JUNK" || id == "idx1") return true
        val known = id.startsWith("ix") || id[0].isDigit() && id[1].isDigit() && id.substring(2).lowercase() in OTHER_KINDS
        return known && (reader.length < 0 || size <= rest)
    }

    /**
     * Zum nächsten glaubwürdigen Block ab [from]. [recount]: Es ist eine beschädigte Stelle – mit dem Verzeichnis neu zählen,
     * damit Bild und Ton danach wieder genau zusammenpassen; ohne läuft die Zählung einfach weiter.
     */
    private fun resync(from: Long, recount: Boolean): Boolean {
        if (recount) DnaLog.w(TAG, "AVI: beschädigte Stelle bei ${from / (1024 * 1024)} MB – weiter beim nächsten Block")
        reader.seek(from)
        val window = ByteArray(8)
        try {
            reader.readFully(window)
            var at = from
            while (true) {
                if (streamOf(window, 0) != null && plausible(window, 0, at)) {
                    if (recount && !estimated) countUpTo(at)
                    reader.seek(at)
                    streams.forEach { it.framer?.reset(); it.anchor = true; it.anchorUs = TsDemuxer.NO_TIME }
                    return true
                }
                System.arraycopy(window, 1, window, 0, 7)
                window[7] = reader.u8().toByte()
                at++
            }
        } catch (e: EOFException) {
            return false
        }
    }

    // ------------------------------------------------------------------ Bild

    private fun onVideo(s: Stream, data: ByteArray) {
        noteLead(s)
        val unit = s.done++
        val track = s.track ?: return
        val single = s.packed?.next(data) ?: data
        // Leerer Block: Das vorige Bild bleibt stehen.
        if (single.isEmpty()) return
        val type = VideoFrameType.of(track.codec, single, track.nalLengthSize)
        val key = type == VideoFrameType.KEY || forceKey && unit >= skipVideoBelow
        if (unit < skipVideoBelow) return
        skipVideoBelow = -1
        forceKey = false
        val order = s.order
        val h264 = s.h264
        when {
            order != null -> order.add(FrameOrder.Frame(single, unit, key, type == VideoFrameType.B)) { deliver(s, it.data, it.unit, it.key) }
            h264 != null -> {
                val bytes = if (track.nalLengthSize > 0) NalUnits.toAnnexB(single, track.nalLengthSize) else single
                deliver(s, bytes, h264.display(bytes, unit), key || NalUnits.isKeyframe(Codec.H264, bytes))
            }
            else -> deliver(s, single, unit, key)
        }
    }

    private fun deliver(s: Stream, data: ByteArray, unit: Long, key: Boolean) {
        pending.addLast(Sample(s.track ?: return, data, s.timeUs(unit), key))
    }

    // ------------------------------------------------------------------ Ton

    private fun onAudio(s: Stream, data: ByteArray) {
        val track = s.track
        val timeUs = s.nowUs
        s.count(data.size)
        if (track == null || data.isEmpty()) return
        val framer = s.framer
        when {
            track.codec == Codec.PCM -> pcm(s, track, data, timeUs)
            framer == null -> pending.addLast(Sample(track, data, timeUs, true))
            else -> {
                // Zeit nur am Anfang aus der Menge davor, danach zählt der Rahmen: Bei fester Datenrate beginnt ein Rahmen
                // irgendwo im Block, und Dateien mit falscher Datenrate im Kopf liefen sonst Stück für Stück davon.
                if (s.anchor && s.anchorUs == TsDemuxer.NO_TIME || track.codec == Codec.DTS) s.anchorUs = timeUs
                framer.frames(data, if (s.anchor) s.anchorUs else TsDemuxer.NO_TIME) { bytes, t, info ->
                    s.anchor = track.codec == Codec.DTS
                    pending.addLast(Sample(track, bytes, t, true, info))
                }
            }
        }
    }

    /** PCM in Stücken von höchstens 50 ms und als 16 Bit (8, 24 und 32 Bit werden umgerechnet). */
    private fun pcm(s: Stream, track: Track, data: ByteArray, timeUs: Long) {
        val frames = data.size / s.blockAlign
        val step = maxOf(track.sampleRate / 20, 1)
        var at = 0
        while (at < frames) {
            val n = minOf(step, frames - at)
            val part = to16Bit(data, at * s.blockAlign, n * track.channels, s.bits, float = s.formatTag == 3)
            pending.addLast(Sample(track, part, timeUs + at * 1_000_000L / track.sampleRate, true, AudioInfo(track.sampleRate, track.channels, n)))
            at += n
        }
    }

    // ------------------------------------------------------------------ Spulen

    override fun seek(timeUs: Long): Long {
        pending.clear()
        ended = false
        oddEnd = false
        streams.forEach { s ->
            s.framer?.reset()
            s.anchor = true
            s.anchorUs = TsDemuxer.NO_TIME
            s.order?.reset()
            s.packed?.reset()
            s.h264?.reset()
        }
        val s = streams.firstOrNull { it.video } ?: streams.first { it.track != null }
        if (timeUs <= 0) return toStart()
        val unit = s.unitAt(timeUs)
        return orNull { seekWithParts(s, unit) } ?: orNull { seekWithIndex(s, unit) } ?: seekByGuess(s, timeUs)
    }

    /** Kaputtes Verzeichnis: null, dann kommt der nächste Weg. Netzfehler gehen weiter nach oben. */
    private inline fun <T> orNull(block: () -> T?): T? = try {
        block()
    } catch (e: Malformed) {
        DnaLog.i(TAG, "AVI: ${e.message}")
        null
    } catch (e: EOFException) {
        null
    } catch (e: IndexOutOfBoundsException) {
        null
    }

    private fun toStart(): Long {
        estimated = false
        streams.forEach { it.done = 0 }
        skipVideoBelow = -1
        forceKey = true
        reader.seek(moviAt + 4)
        return 0
    }

    /** Verzeichnis in Teilen (OpenDML): nur die Teile lesen, die um [unit] herum liegen. */
    private fun seekWithParts(s: Stream, unit: Long): Long? {
        if (s.superIndex.isEmpty()) return null
        var part = 0
        while (part < s.superIndex.size - 1 && (baseOf(s, part + 1) ?: return null) / maxOf(s.sampleSize, 1) <= unit) part++
        while (true) {
            val entries = readPart(s, part) ?: return null
            val key = keyAtOrBefore(s, entries, unit)
            if (key >= 0) return land(s, entries, key) { other, position -> partAt(other, position) }
            if (part-- == 0) return toStart()
        }
    }

    /**
     * Einheiten bzw. Bytes vor dem Teil [index] des Verzeichnisses. Die Dauer, die im Verzeichnis selbst steht, gilt nur, wenn sie
     * zusammen zur Länge der Spur passt – bei MP3 mit wechselnder Datenrate ist sie oft falsch. Sonst die Blöcke zählen.
     */
    private fun baseOf(s: Stream, index: Int): Long? {
        s.partBases?.let { return it[index] }
        val durations = s.superIndex.map { it.durationUnits }
        val exact = kotlin.math.abs(durations.sum() - s.lengthUnits) > s.superIndex.size
        val bases = LongArray(s.superIndex.size)
        for (i in 1 until bases.size) {
            bases[i] = bases[i - 1] + if (exact) (readPart(s, i - 1, 0) ?: return null).let { amountBefore(s, it, it.count) }
                else durations[i - 1] * maxOf(s.sampleSize, 1)
        }
        s.partBases = bases
        return bases[index]
    }

    /** Teil des Verzeichnisses der Spur [s], in dem die Datei-Stelle [position] liegt. */
    private fun partAt(s: Stream, position: Long): Entries? {
        // Erst grob: Das Verzeichnis eines Teils steht bei seinen Daten.
        var last: Entries? = null
        for (i in s.superIndex.indices) {
            if (i < s.superIndex.size - 1 && s.superIndex[i].position < position && s.superIndex[i + 1].position < position) continue
            val entries = readPart(s, i) ?: return last
            if (entries.count > 0 && entries.positions[entries.count - 1] >= position) return entries
            last = entries
        }
        return last
    }

    private val partCache = HashMap<Long, Entries>()

    private fun readPart(s: Stream, index: Int, base: Long? = null): Entries? {
        val part = s.superIndex.getOrNull(index) ?: return null
        val before = base ?: baseOf(s, index) ?: return null
        partCache[part.position]?.let { return it.also { e -> e.base = before } }
        reader.seek(part.position)
        val id = fourCc()
        if (!id.startsWith("ix")) return null
        val size = u32()
        val longs = le16()
        reader.skip(1)
        val type = reader.u8()
        val count = u32()
        reader.skip(4)
        val offsets = u32() or (u32() shl 32)
        reader.skip(4)
        if (type != 1 || longs < 2 || count > size / 8 || count * longs * 4 > SourceReader.MAX_ELEMENT) return null
        val entries = Entries()
        val raw = reader.readBytes((count * longs * 4).toInt())
        for (i in 0 until count.toInt()) {
            val offset = le32(raw, i * longs * 4)
            val length = le32(raw, i * longs * 4 + 4)
            entries.add(offsets + offset - 8, (length and 0x7FFF_FFFF).toInt(), length and 0x8000_0000L == 0L)
        }
        entries.base = before
        partCache[part.position] = entries
        return entries
    }

    /** Verzeichnis am Ende des (ersten) Teils: idx1. */
    private fun seekWithIndex(s: Stream, unit: Long): Long? {
        val all = readOldIndex() ?: return null
        val entries = all[s.index]
        if (entries.count == 0) return null
        // Datei in mehreren Teilen, hier steht nur der erste: dahinter schätzen.
        if (s.video && unit > entries.count + 250) return null
        val key = keyAtOrBefore(s, entries, unit)
        if (key < 0) return toStart()
        return land(s, entries, key) { other, _ -> all[other.index] }
    }

    private fun readOldIndex(): Array<Entries>? {
        oldIndex?.let { return it }
        if (oldIndexFailed || moviEnd <= moviAt || reader.length in 0..moviEnd) return null
        oldIndexFailed = true
        reader.seek(moviEnd + (moviEnd and 1))
        while (true) {
            val id = try { fourCc() } catch (e: EOFException) { return null }
            val size = u32()
            if (id == "RIFF" || id == "LIST" || id.any { it.code !in 32..126 }) return null
            if (id != "idx1") { reader.skip(padded(size)); continue }
            val all = Array(streams.size) { Entries() }
            val block = ByteArray(16 * 1_024)
            var left = if (reader.length > 0) minOf(size, reader.length - reader.position) else size
            var base = Long.MIN_VALUE
            while (left >= 16) {
                val n = minOf(left, block.size.toLong()).toInt() / 16 * 16
                reader.readFully(block, 0, n)
                left -= n
                for (at in 0 until n step 16) {
                    val stream = streamOf(block, at) ?: continue
                    val offset = le32(block, at + 8)
                    // Die Stellen zählen ab dem Wort „movi“ – bei manchen Programmen ab dem Dateianfang.
                    if (base == Long.MIN_VALUE) base = if (offset > moviAt) 0L else moviAt
                    all[stream.index].add(base + offset, le32(block, at + 12).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), le32(block, at + 4) and 0x10L != 0L)
                }
            }
            oldIndexFailed = false
            oldIndex = all
            return all
        }
    }

    /** Letztes Schlüsselbild an oder vor der Einheit [unit]; bei Ton der Block, der sie enthält. */
    private fun keyAtOrBefore(s: Stream, entries: Entries, unit: Long): Int {
        if (entries.count == 0) return -1
        if (s.video) return entries.keys.previousSetBit((unit - entries.base).coerceIn(-1, entries.count - 1L).toInt())
        return blockAt(s, entries, unit)
    }

    /** Block einer Tonspur, der die Einheit [unit] enthält (Menge bis dahin aufsummieren). */
    private fun blockAt(s: Stream, entries: Entries, unit: Long): Int {
        val wanted = if (s.sampleSize > 0) unit * s.sampleSize else unit
        var sum = entries.base
        for (i in 0 until entries.count) {
            val next = sum + if (s.sampleSize > 0) entries.sizes[i].toLong() else s.units(entries.sizes[i].toLong())
            if (next > wanted) return i
            sum = next
        }
        return entries.count - 1
    }

    private fun amountBefore(s: Stream, entries: Entries, index: Int): Long {
        if (s.video) return entries.base + index
        var sum = entries.base
        for (i in 0 until index) sum += if (s.sampleSize > 0) entries.sizes[i].toLong() else s.units(entries.sizes[i].toLong())
        return sum
    }

    /** Beim Eintrag [key] weiterlesen; [index] liefert das Verzeichnis der anderen Spuren um eine Stelle der Datei. */
    private fun land(s: Stream, entries: Entries, key: Int, index: (Stream, Long) -> Entries?): Long {
        estimated = false
        val keyUnit = amountBefore(s, entries, key)
        val at = entries.positions[key]
        val keyUs = s.timeUs(if (s.sampleSize > 0) keyUnit / s.sampleSize else keyUnit)
        // Liegt der passende Ton in der Datei vor dem Bild (locker verschachtelt), dort beginnen – sonst fehlte er am Anfang.
        var from = at
        val others = streams.filter { it !== s && it.track != null }
        val indexes = others.associateWith { orNull { index(it, at) } }
        for ((other, list) in indexes) {
            if (list == null || list.count == 0) continue
            val position = list.positions[blockAt(other, list, other.unitAt(keyUs))]
            if (position in maxOf(0L, at - MAX_REACH) until from) from = position
        }
        for ((other, list) in indexes) {
            if (list == null || list.count == 0) continue
            var i = 0
            while (i < list.count && list.positions[i] < from) i++
            other.done = amountBefore(other, list, i)
        }
        // Eigene Bilder zwischen dem Ton und dem Schlüsselbild werden ausgelassen.
        var first = key
        while (first > 0 && entries.positions[first - 1] >= from) first--
        s.done = amountBefore(s, entries, first)
        if (s.video) {
            skipVideoBelow = keyUnit
            forceKey = true
        }
        reader.seek(from)
        checkLanding(from)
        return keyUs
    }

    /** Falsche Stellen im Verzeichnis (andere Zählweise): gleich hier merken statt mitten in Daten weiterzulesen. */
    private fun checkLanding(at: Long) {
        reader.readFully(head, 0, 8)
        if (!plausible(head, 0, at)) throw Malformed("Verzeichnis zeigt nicht auf einen Block")
        reader.seek(at)
    }

    /**
     * Ohne brauchbares Verzeichnis (abgebrochener Download, abgebrochene Aufnahme): die Stelle nach dem Verhältnis von Zeit und
     * Dateigröße schätzen und dort zum letzten Schlüsselbild vor dem Ziel. Bild und Ton bekommen denselben Abstand wie am
     * Anfang der Datei, damit sie zusammenbleiben.
     */
    private fun seekByGuess(s: Stream, timeUs: Long): Long {
        if (durationUs <= 0 || reader.length <= 0) return toStart()
        DnaLog.i(TAG, "AVI: kein Verzeichnis – Stelle geschätzt")
        measureLead(s)
        // Abgeschnitten: Der Kopf nennt noch die ganze Länge, auf die sich auch die Dauer bezieht.
        val from = moviAt + 4
        val whole = maxOf(moviEnd, reader.length) - from
        fun positionOf(us: Long) = (from + (whole * (us.toDouble() / durationUs)).toLong()).coerceIn(from, maxOf(from, reader.length - 64_000))
        val target = positionOf(timeUs)
        val startUs = (timeUs - KEY_REACH_US).coerceAtLeast(0)
        val start = positionOf(startUs)
        // Nahe am Anfang: von dort zählen – dann ist nichts geschätzt.
        val exact = start <= from
        if (exact) toStart() else {
            if (!resync(start, recount = false)) return toStart()
            estimated = true
            val shareUs = ((start - from).toDouble() / whole * durationUs).toLong()
            streams.forEach { other ->
                val units = other.unitAt((shareUs + if (other === s) 0 else other.leadUs).coerceAtLeast(0))
                other.done = if (other.sampleSize > 0) units * other.sampleSize else units
            }
        }
        skipVideoBelow = -1
        // Nur bei Formaten, die ein Schlüsselbild erkennen lassen, danach suchen; sonst gleich hier weiter.
        if (s.video && VideoFrameType.known(s.track!!.codec)) {
            var best: Pair<Long, LongArray>? = null
            while (best == null || exact || reader.position < target) {
                val chunk = try { nextChunk() } catch (e: EOFException) { null } ?: break
                val at = reader.position - 8
                if (best != null && if (exact) chunk.stream === s && s.nowUs > timeUs else at >= target) break
                if (chunk.stream === s) {
                    val counts = LongArray(streams.size) { streams[it].done }
                    val data = reader.readBytes(chunk.size)
                    if (VideoFrameType.of(s.track!!.codec, data, s.track!!.nalLengthSize) == VideoFrameType.KEY) best = at to counts
                    s.done++
                } else {
                    reader.skip(chunk.size.toLong())
                    chunk.stream.count(chunk.size)
                }
                oddEnd = chunk.size and 1 == 1
            }
            val (at, counts) = best ?: return toStart()
            streams.forEachIndexed { k, other -> other.done = counts[k] }
            reader.seek(at)
            oddEnd = false
        }
        forceKey = true
        return s.nowUs.coerceAtMost(timeUs)
    }

    /** Vorsprung des Tons vor dem Bild in der Datei: beim Lesen gemessen, sonst jetzt am Anfang. */
    private fun measureLead(s: Stream) {
        if (streams.any { it.leadKnown } || !s.video) return
        toStart()
        val end = reader.position + LEAD_BYTES
        try {
            while (reader.position < end) {
                val chunk = nextChunk() ?: break
                reader.skip(chunk.size.toLong())
                oddEnd = chunk.size and 1 == 1
                if (chunk.stream === s) noteLead(s)
                chunk.stream.count(chunk.size)
            }
        } catch (_: EOFException) {
        }
        oddEnd = false
        toStart()
    }

    /** Vor jedem Bild: Wie weit ist der Ton in der Datei voraus? */
    private fun noteLead(video: Stream) {
        if (estimated || video.done < 8) return
        streams.forEach { other ->
            if (!other.audio || other.track == null) return@forEach
            other.leadUs = other.nowUs - video.nowUs
            other.leadKnown = true
        }
    }

    // ------------------------------------------------------------------ Bausteine (alles Little Endian)

    private fun fourCc(): String = String(ByteArray(4).also { reader.readFully(it) }, Charsets.ISO_8859_1)
    private fun le16(): Int = reader.u8() or (reader.u8() shl 8)
    private fun u32(): Long = le16().toLong() or (le16().toLong() shl 16)
    private fun padded(size: Long) = size + (size and 1)

    companion object {
        fun sniff(head: ByteArray): Boolean = head.size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(head, 8, 4, Charsets.ISO_8859_1) == "AVI "

        internal fun le16(d: ByteArray, at: Int): Int = (d[at].toInt() and 0xFF) or ((d[at + 1].toInt() and 0xFF) shl 8)
        internal fun le32(d: ByteArray, at: Int): Long = le16(d, at).toLong() or (le16(d, at + 2).toLong() shl 16)

        /** [count] Werte ab [at] als PCM 16 Bit. */
        internal fun to16Bit(d: ByteArray, at: Int, count: Int, bits: Int, float: Boolean): ByteArray {
            if (bits == 16) return d.copyOfRange(at, at + count * 2)
            val out = ByteArray(count * 2)
            val size = bits / 8
            for (i in 0 until count) {
                val p = at + i * size
                val v = when {
                    bits == 8 -> ((d[p].toInt() and 0xFF) - 128) shl 8
                    float -> (java.lang.Float.intBitsToFloat(le32(d, p).toInt()).coerceIn(-1f, 1f) * 32_767).toInt()
                    else -> le16(d, p + size - 2) // die oberen 16 Bit
                }
                out[i * 2] = v.toByte()
                out[i * 2 + 1] = (v shr 8).toByte()
            }
            return out
        }

        private const val TAG = "AviDemuxer"
        private val DATA_KINDS = setOf("dc", "db", "wb", "iv", "__")
        /** Sprache aus dem Spurkopf (Windows-Sprachkennung, untere 10 Bit). */
        private val LANGUAGES = mapOf(0x07 to "de", 0x09 to "en", 0x0C to "fr", 0x0A to "es", 0x10 to "it", 0x1F to "tr", 0x15 to "pl",
            0x19 to "ru", 0x13 to "nl", 0x16 to "pt", 0x01 to "ar", 0x11 to "ja", 0x12 to "ko", 0x04 to "zh")
        private val OTHER_KINDS = setOf("pc", "tx", "sb", "ix")
        /** So weit darf der Ton in der Datei vor dem zugehörigen Bild liegen. */
        private const val MAX_REACH = 16L * 1024 * 1024
        /** So weit liegen Schlüsselbilder höchstens auseinander (XviD und DivX: 250–300 Bilder). */
        private const val KEY_REACH_US = 12_000_000L
        private const val LEAD_BYTES = 1024L * 1024
    }
}
