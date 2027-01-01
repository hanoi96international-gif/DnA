package de.ayutv.player.dna.engine

import java.io.EOFException
import java.io.IOException

/**
 * DNA Engine: eigener Leser für Matroska/WebM (MKV) – Spuren, Proben in Dateireihenfolge, Spulen über das
 * Cue-Verzeichnis (ohne Verzeichnis: Schätzung nach Dateiposition und Suche des nächsten Clusters).
 *
 * Bild: H.264/HEVC (Längenfelder werden zu Startcodes), MPEG-2/-4, VP8/VP9, AV1. Ton: AAC, AC-3, E-AC-3, DTS, TrueHD,
 * MP3/MP2, Opus, Vorbis, FLAC, PCM. Untertitel: SRT, ASS/SSA, WebVTT, PGS, VobSub, DVB. Header-Stripping und zlib.
 */
class MkvDemuxer(private val reader: SourceReader) : ContainerDemuxer {
    private class TrackState(
        var track: Track,
        val stripPrefix: ByteArray?,
        val zlib: Boolean,
        /** Dauer eines Rahmens (ns), 0 = unbekannt. */
        val defaultDurationNs: Long,
        /** Bild aus AVI übernommen: Anzeigezeiten selbst ausrechnen. */
        val vfw: VfwFrames? = null,
        /**
         * Anlaufzeit des Encoders (µs, CodecDelay): So viel später, als der Ton gehört, stehen die Zeiten in der Datei. ffmpeg schreibt sie bei AAC (21 ms),
         * MP3 (23 ms), MP2 (10 ms), Opus (6,5 ms) und AC-3 (5 ms). Bis 0.80.5 blieb sie stehen, und der Ton lief dem Bild um so viel nach.
         */
        val delayUs: Long = 0,
    ) {
        val crumbs = if (track.codec == Codec.TRUEHD) Crumbs(track) else null
    }

    /**
     * TrueHD kommt in 1200 winzigen Paketen je Sekunde. Jedes ging bis 0.80.5 einzeln durch den Vorrat: 1200-mal je Sekunde Sperre, zwei
     * Blicke auf die Uhr und alle Fäden wecken, 48 000 Einträge für 40 s Film. Hier werden daraus Stücke von etwa 20 ms. Alle Decoder
     * trennen sie wieder, denn jedes Paket nennt seine Länge selbst.
     */
    private class Crumbs(private val track: Track) {
        private val data = java.io.ByteArrayOutputStream(16 * 1024)
        private var fromUs = 0L
        private var lastUs = 0L

        fun add(packet: ByteArray, timeUs: Long, out: (Sample) -> Unit) {
            // Voll, oder das Paket schließt nicht an (Lücke, Sprung zurück): Das Stück bis hierher ist fertig.
            if (data.size() > 0 && (timeUs - fromUs !in 0 until CRUMBS_US || timeUs - lastUs > CRUMBS_GAP_US || data.size() + packet.size > CRUMBS_BYTES)) flush(out)
            if (data.size() == 0) fromUs = timeUs
            data.write(packet, 0, packet.size)
            lastUs = timeUs
        }

        fun flush(out: (Sample) -> Unit) {
            if (data.size() == 0) return
            out(Sample(track, data.toByteArray(), fromUs, keyframe = true, durationUs = lastUs - fromUs + TRUEHD_PACKET_US))
            data.reset()
        }

        fun reset() = data.reset()
    }

    private class Cue(val timeUs: Long, val clusterPosition: Long, val track: Int, val durationUs: Long)

    private var segmentStart = 0L
    private var segmentEnd = Long.MAX_VALUE
    private var timecodeScale = 1_000_000L
    private var durationUs = -1L
    private val tracks = LinkedHashMap<Int, TrackState>()
    private val cues = ArrayList<Cue>()
    private var cuesPosition = -1L
    private var firstClusterPosition = -1L
    private var clusterTimecode = 0L
    private val pending = ArrayDeque<Sample>()

    /** Beschädigte Stelle (kein Netzfehler): beim nächsten Cluster geht es weiter. */
    private class Malformed(message: String) : IOException(message)

    override fun init(): ContainerDemuxer.Info {
        val header = readId()
        if (header != ID_EBML) throw IOException("kein Matroska")
        reader.skip(readSize())
        while (true) {
            val id = readId()
            val size = readSize()
            if (id == ID_SEGMENT) {
                segmentStart = reader.position
                segmentEnd = if (size == UNKNOWN) Long.MAX_VALUE else segmentStart + size
                break
            }
            reader.skip(size)
        }
        // Kopf bis zum ersten Cluster.
        while (true) {
            val at = reader.position
            if (at >= segmentEnd || reader.atEnd()) break
            val id = readId()
            val size = readSize()
            when (id) {
                ID_SEEK_HEAD -> parseSeekHead(reader.position + size)
                ID_INFO -> parseInfo(reader.position + size)
                ID_TRACKS -> parseTracks(reader.position + size)
                ID_CUES -> parseCues(reader.position + size)
                ID_CLUSTER -> {
                    firstClusterPosition = at
                    reader.seek(at)
                    break
                }
                else -> if (size == UNKNOWN) break else reader.skip(size)
            }
        }
        // Verzeichnis liegt meist am Ende: kurz hinspringen und zurück.
        // Nicht hinter das Dateiende springen (unvollständig hochgeladen: der Film ist da, das Verzeichnis fehlt).
        if (cues.isEmpty() && cuesPosition > 0 && cuesPosition < reader.length && firstClusterPosition > 0) {
            runCatching {
                reader.seek(cuesPosition)
                if (readId() == ID_CUES) {
                    val size = readSize()
                    parseCues(reader.position + size)
                }
            }
            reader.seek(firstClusterPosition)
        }
        val texts = textIndexes()
        // Zum Spulen zählen nur Einträge des Bildes (ffmpeg setzt auch welche für Untertitel – dort ist kein Schlüsselbild).
        tracks.values.firstOrNull { it.track.codec.kind == Kind.VIDEO }?.track?.id?.let { videoId ->
            val videoCues = cues.filter { it.track == videoId || it.track < 0 }
            if (videoCues.isNotEmpty()) {
                cues.clear()
                cues.addAll(videoCues)
            }
        }
        if (durationUs <= 0 && firstClusterPosition > 0 && reader.length > firstClusterPosition) {
            durationUs = cues.lastOrNull()?.timeUs?.takeIf { it > 0 } ?: runCatching { lastClusterUs() }.getOrDefault(-1)
            reader.seek(firstClusterPosition)
        }
        val list = tracks.values.map { it.track }
        return ContainerDemuxer.Info(list, durationUs, cues.isNotEmpty() || reader.length > 0 && durationUs > 0, texts)
    }

    /** Alle Einträge der Untertitelspuren (siehe [TextIndex]). */
    private fun textIndexes(): List<TextIndex> {
        val byTrack = cues.groupBy { it.track }
        // Vorsicht: Nennt ein Verzeichnis nur die Einblendungen an den Schlüsselbildern, sagt ihre Zahl nichts.
        val pictures = cues.filter { tracks[it.track]?.track?.codec?.kind == Kind.VIDEO }.mapTo(HashSet()) { it.timeUs }
        return tracks.values.filter { it.track.codec.kind == Kind.TEXT }.mapNotNull { state ->
            val own = byTrack[state.track.id] ?: return@mapNotNull null
            val pictureTrack = state.track.codec == Codec.PGS || state.track.codec == Codec.DVBSUB
            val shows = if (pictureTrack && own.none { it.durationUs > 0 }) own.size / 2 else own.size
            if (TextIndex.signsOnly(shows, durationUs) && own.count { it.timeUs in pictures } * 2 < own.size) state.track = state.track.asForced()
            TextIndex.of(state.track, LongArray(own.size) { own[it].timeUs }, LongArray(own.size) { own[it].durationUs }, durationUs)
        }
    }

    override fun read(): Sample? {
        while (true) {
            pending.removeFirstOrNull()?.let { return it }
            try {
                readElements()?.let { return it }
                tracks.values.forEach { t ->
                    t.vfw?.flush { pending.addLast(it) }
                    t.crumbs?.flush { pending.addLast(it) }
                }
                return pending.removeFirstOrNull()
            } catch (e: Malformed) {
                // Früher endete der Film an der ersten beschädigten Stelle; andere Player überspringen sie.
                DnaLog.w(TAG, "MKV: beschädigte Stelle bei ${reader.position / (1024 * 1024)} MB (${e.message}) – weiter beim nächsten Cluster")
                pending.clear()
                if (!syncToCluster()) return null
            }
        }
    }

    private fun readElements(): Sample? {
        while (true) {
            pending.removeFirstOrNull()?.let { return it }
            if (reader.position >= segmentEnd) return null
            val id = try {
                readId()
            } catch (e: EOFException) {
                return null
            }
            if (id < 0) return null
            val size = try { readSize() } catch (e: EOFException) { return null }
            when (id) {
                ID_CLUSTER -> clusterTimecode = 0 // Inhalt folgt (bekannte oder unbekannte Größe)
                ID_TIMECODE -> clusterTimecode = readUInt(checked(size, 8))
                ID_SIMPLE_BLOCK -> readBlock(checked(size))?.let { deliver(it, it.keyframe, durationTicks = -1) }
                ID_BLOCK_GROUP -> readBlockGroup(reader.position + checked(size))
                ID_SEGMENT -> Unit // verschachtelt (verkettete Dateien): weiterlesen
                else -> {
                    if (size == UNKNOWN) continue
                    // Reicht über das Dateiende: keine echte Angabe, sondern Datenmüll. Nicht den Rest des Films überspringen.
                    if (reader.length > 0 && reader.position + size > reader.length) throw Malformed("Element $size Bytes")
                    reader.skip(size)
                }
            }
        }
    }

    override fun seek(timeUs: Long): Long {
        pending.clear()
        tracks.values.forEach {
            it.vfw?.reset()
            it.crumbs?.reset()
        }
        if (cues.isNotEmpty()) {
            val cue = cues.lastOrNull { it.timeUs <= timeUs } ?: cues.first()
            reader.seek(segmentStart + cue.clusterPosition)
            return cue.timeUs
        }
        // Ohne Verzeichnis: nach Anteil an der Datei schätzen, dann den nächsten Cluster suchen.
        val start = if (firstClusterPosition > 0) firstClusterPosition else segmentStart
        if (timeUs <= 0 || durationUs <= 0 || reader.length <= 0) {
            reader.seek(start)
            return 0
        }
        val target = start + ((reader.length - start) * (timeUs.toDouble() / durationUs)).toLong()
        reader.seek(target.coerceIn(start, reader.length - 4))
        if (!syncToCluster()) reader.seek(start)
        return timeUs
    }

    /**
     * Beginn des letzten Clusters. Fehlen Länge und Verzeichnis (Mitschnitt, in einem Zug geschrieben), ist das die Länge des
     * Films – früher sprang jedes Spulen in solchen Dateien an den Anfang.
     */
    private fun lastClusterUs(): Long {
        for (tail in TAIL_BYTES) {
            var last = -1L
            reader.seek((reader.length - tail).coerceAtLeast(firstClusterPosition))
            // Am Dateiende ist Schluss: Dann gilt, was bis dahin gefunden wurde.
            try {
                while (syncToCluster()) {
                    readId()
                    readSize()
                    // Der Zeitstempel steht am Anfang des Clusters (davor höchstens eine Prüfsumme).
                    for (i in 0 until 3) {
                        val id = readId()
                        val size = readSize()
                        if (id == ID_TIMECODE) { last = readUInt(checked(size, 8)) * timecodeScale / 1000; break }
                        if (size !in 0..64) break
                        reader.skip(size)
                    }
                }
            } catch (_: EOFException) {
            }
            if (last > 0) return last
        }
        return -1
    }

    /** Bis zur nächsten Cluster-Kennung lesen (1F 43 B6 75). */
    private fun syncToCluster(): Boolean {
        var window = 0
        var scanned = 0L
        while (scanned < 32L * 1024 * 1024) {
            val b = reader.readByte()
            if (b < 0) return false
            window = (window shl 8) or b
            scanned++
            if (window == ID_CLUSTER) {
                reader.seek(reader.position - 4)
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------- Kopf

    private fun parseSeekHead(end: Long) {
        while (reader.position < end) {
            val id = readId()
            val size = readSize()
            if (id != ID_SEEK) {
                reader.skip(size); continue
            }
            val seekEnd = reader.position + size
            var target = -1L
            var position = -1L
            while (reader.position < seekEnd) {
                val cid = readId()
                val csize = readSize().toInt()
                when (cid) {
                    ID_SEEK_ID -> target = readUInt(csize)
                    ID_SEEK_POSITION -> position = readUInt(csize)
                    else -> reader.skip(csize.toLong())
                }
            }
            if (target == ID_CUES.toLong() && position >= 0) cuesPosition = segmentStart + position
        }
    }

    private fun parseInfo(end: Long) {
        var rawDuration = -1.0
        while (reader.position < end) {
            val id = readId()
            val size = readSize().toInt()
            when (id) {
                ID_TIMECODE_SCALE -> timecodeScale = readUInt(size)
                ID_DURATION -> rawDuration = readFloat(size)
                else -> reader.skip(size.toLong())
            }
        }
        if (rawDuration > 0) durationUs = (rawDuration * timecodeScale / 1000).toLong()
    }

    private fun parseTracks(end: Long) {
        while (reader.position < end) {
            val id = readId()
            val size = readSize()
            if (id == ID_TRACK_ENTRY) parseTrackEntry(reader.position + size)?.let { tracks[it.track.id] = it } else reader.skip(size)
        }
    }

    private fun parseTrackEntry(end: Long): TrackState? {
        var number = -1
        var type = 0
        var codecId = ""
        var private: ByteArray? = null
        var language: String? = null
        var bcp47: String? = null
        var name: String? = null
        var isDefault = true
        var forced = false
        var width = 0
        var height = 0
        var rate = 8000.0
        var channels = 1
        var bitDepth = 0
        var hdr = false
        var displayWidth = 0L
        var displayHeight = 0L
        var defaultDurationNs = 0L
        var codecDelayNs = 0L
        var seekPreRollNs = 0L
        var stripPrefix: ByteArray? = null
        var zlib = false
        while (reader.position < end) {
            val id = readId()
            val size = readSize()
            val n = size.toInt()
            when (id) {
                ID_TRACK_NUMBER -> number = readUInt(n).toInt()
                ID_TRACK_TYPE -> type = readUInt(n).toInt()
                ID_CODEC_ID -> codecId = readString(n)
                ID_CODEC_PRIVATE -> private = reader.readBytes(n)
                ID_LANGUAGE -> language = readString(n)
                ID_LANGUAGE_BCP47 -> bcp47 = readString(n)
                ID_NAME -> name = readString(n)
                ID_FLAG_DEFAULT -> isDefault = readUInt(n) != 0L
                ID_FLAG_FORCED -> forced = readUInt(n) != 0L
                ID_DEFAULT_DURATION -> defaultDurationNs = readUInt(n)
                ID_CODEC_DELAY -> codecDelayNs = readUInt(n)
                ID_SEEK_PRE_ROLL -> seekPreRollNs = readUInt(n)
                ID_VIDEO -> {
                    val vEnd = reader.position + size
                    while (reader.position < vEnd) {
                        val vid = readId()
                        val vsize = readSize()
                        when (vid) {
                            ID_PIXEL_WIDTH -> width = readUInt(vsize.toInt()).toInt()
                            ID_PIXEL_HEIGHT -> height = readUInt(vsize.toInt()).toInt()
                            ID_DISPLAY_WIDTH -> displayWidth = readUInt(vsize.toInt())
                            ID_DISPLAY_HEIGHT -> displayHeight = readUInt(vsize.toInt())
                            ID_COLOUR -> {
                                val cEnd = reader.position + vsize
                                while (reader.position < cEnd) {
                                    val cid = readId()
                                    val csize = readSize().toInt()
                                    if (cid == ID_TRANSFER) {
                                        val t = readUInt(csize).toInt()
                                        hdr = t == 16 || t == 18
                                    } else reader.skip(csize.toLong())
                                }
                            }
                            else -> reader.skip(vsize)
                        }
                    }
                }
                ID_AUDIO -> {
                    val aEnd = reader.position + size
                    var output = 0.0
                    while (reader.position < aEnd) {
                        val aid = readId()
                        val asize = readSize().toInt()
                        when (aid) {
                            ID_SAMPLING_FREQUENCY -> rate = readFloat(asize)
                            ID_OUTPUT_SAMPLING_FREQUENCY -> output = readFloat(asize)
                            ID_CHANNELS -> channels = readUInt(asize).toInt()
                            ID_BIT_DEPTH -> bitDepth = readUInt(asize).toInt()
                            else -> reader.skip(asize.toLong())
                        }
                    }
                    if (output > 0) rate = output
                }
                ID_CONTENT_ENCODINGS -> {
                    val eEnd = reader.position + size
                    while (reader.position < eEnd) {
                        val eid = readId()
                        val esize = readSize()
                        if (eid != ID_CONTENT_ENCODING) { reader.skip(esize); continue }
                        val ceEnd = reader.position + esize
                        while (reader.position < ceEnd) {
                            val cid = readId()
                            val csize = readSize()
                            if (cid != ID_CONTENT_COMPRESSION) { reader.skip(csize); continue }
                            val ccEnd = reader.position + csize
                            var algo = 0
                            var settings: ByteArray? = null
                            while (reader.position < ccEnd) {
                                val xid = readId()
                                val xsize = readSize().toInt()
                                when (xid) {
                                    ID_CONTENT_COMP_ALGO -> algo = readUInt(xsize).toInt()
                                    ID_CONTENT_COMP_SETTINGS -> settings = reader.readBytes(xsize)
                                    else -> reader.skip(xsize.toLong())
                                }
                            }
                            if (algo == 3) stripPrefix = settings else if (algo == 0) zlib = true
                        }
                    }
                }
                else -> reader.skip(size)
            }
        }
        if (number < 0) return null
        // Ohne Angabe gilt nach Matroska Englisch. Heißt die Spur aber „Deutsch“, stimmt der Name.
        val lang = normalizeLanguage(bcp47 ?: language) ?: languageFromName(name) ?: "en".takeIf { bcp47 == null && language == null }
        val track = buildTrack(
            number, type, codecId, private, lang, name, isDefault, forced, width, height, rate.toInt(), channels, bitDepth,
            hdr, seekPreRollNs, if (defaultDurationNs > 0) 1e9f / defaultDurationNs else 0f,
            // Anzeigegröße (Bildpunkte oder Verhältnis): Daraus folgt, wie breit ein Bildpunkt ist.
            if (displayWidth <= 0 || displayHeight <= 0 || width <= 0 || height <= 0) 0f
            else (displayWidth.toDouble() * height / (displayHeight.toDouble() * width)).toFloat(),
        ) ?: return null
        val vfw = if (codecId == ID_VFW && track.codec == Codec.MPEG4_VIDEO) VfwFrames(track) else null
        return TrackState(track, stripPrefix, zlib, defaultDurationNs, vfw, if (track.codec.kind == Kind.AUDIO) codecDelayNs / 1000 else 0)
    }

    private fun buildTrack(
        number: Int, type: Int, codecId: String, private: ByteArray?, language: String?, name: String?, isDefault: Boolean,
        forced: Boolean, width: Int, height: Int, rate: Int, channels: Int, bitDepth: Int, hdr: Boolean,
        seekPreRollNs: Long, frameRate: Float, pixelAspect: Float,
    ): Track? {
        fun video(codec: Codec, csd: List<ByteArray> = emptyList(), nal: Int = 0, w: Int = width, h: Int = height) =
            Track(number, codec, language, name, csd, w.takeIf { it > 0 } ?: width, h.takeIf { it > 0 } ?: height, nalLengthSize = nal,
                isDefault = isDefault, forced = forced, hdr = hdr, frameRate = frameRate, pixelAspect = pixelAspect)
        fun audio(codec: Codec, csd: List<ByteArray> = emptyList(), extra: ByteArray? = null) =
            Track(number, codec, language, name, csd, sampleRate = rate, channels = channels, isDefault = isDefault, forced = forced, extra = extra)
        fun text(codec: Codec, extra: ByteArray? = private) = Track(number, codec, language, name, isDefault = isDefault, forced = forced, extra = extra)
        return when {
            codecId == "V_MPEG4/ISO/AVC" -> (private?.let(NalUnits::avcC) ?: NalUnits.IN_BAND).let { video(Codec.H264, it.csd, it.nalLengthSize, it.width, it.height) }
            codecId == "V_MPEGH/ISO/HEVC" -> (private?.let(NalUnits::hvcC) ?: NalUnits.IN_BAND).let { video(Codec.HEVC, it.csd, it.nalLengthSize, it.width, it.height) }
            codecId == "V_MPEG2" || codecId == "V_MPEG1" -> video(Codec.MPEG2_VIDEO)
            codecId == "V_MPEG4/MS/V3" -> video(Codec.MSMPEG4V3)
            codecId == "V_MJPEG" -> video(Codec.MJPEG)
            // Aus AVI umgepackt: Das Format steht im Bitmap-Kopf (40 Bytes, dahinter die Kopfdaten des Decoders).
            codecId == ID_VFW && private != null && private.size >= 40 -> AviFormats.video(String(private, 16, 4, Charsets.ISO_8859_1))?.let { codec ->
                val extra = private.copyOfRange(40, private.size)
                if (codec == Codec.H264 && extra.size > 7 && extra[0].toInt() == 1) NalUnits.avcC(extra)?.let { video(codec, it.csd, it.nalLengthSize, it.width, it.height) }
                else video(codec, if (codec == Codec.H264 || codec == Codec.HEVC || extra.isEmpty()) emptyList() else listOf(extra))
            }
            codecId.startsWith("V_MPEG4/ISO/") -> video(Codec.MPEG4_VIDEO, listOfNotNull(private))
            codecId == "V_VP8" -> video(Codec.VP8)
            codecId == "V_VP9" -> video(Codec.VP9, listOfNotNull(private))
            codecId == "V_AV1" -> video(Codec.AV1, listOfNotNull(private))
            codecId == "A_AAC" -> audio(Codec.AAC, listOfNotNull(private))
            codecId.startsWith("A_AAC/") -> audio(Codec.AAC, listOf(legacyAacConfig(codecId, rate, channels)))
            codecId == "A_AC3" -> audio(Codec.AC3)
            codecId == "A_EAC3" -> audio(Codec.EAC3)
            codecId.startsWith("A_DTS") -> audio(Codec.DTS)
            codecId == "A_TRUEHD" -> audio(Codec.TRUEHD)
            codecId == "A_MPEG/L3" || codecId == "A_MPEG/L2" || codecId == "A_MPEG/L1" -> audio(Codec.MPEG_AUDIO)
            codecId == "A_OPUS" -> audio(Codec.OPUS, listOfNotNull(private, le64(0), le64(seekPreRollNs))) // Anlaufzeit: schon in den Zeiten (delayUs)
            codecId == "A_VORBIS" -> private?.let(::vorbisHeaders)?.let { audio(Codec.VORBIS, it) }
            codecId == "A_FLAC" -> audio(Codec.FLAC, listOfNotNull(private))
            codecId == "A_PCM/INT/LIT" && (bitDepth == 16 || bitDepth == 0) -> audio(Codec.PCM)
            codecId == "S_TEXT/UTF8" || codecId == "S_TEXT/ASCII" -> text(Codec.SRT, null)
            codecId == "S_TEXT/ASS" || codecId == "S_TEXT/SSA" || codecId == "S_ASS" || codecId == "S_SSA" -> text(Codec.ASS)
            codecId == "S_TEXT/WEBVTT" || codecId == "D_WEBVTT/SUBTITLES" -> text(Codec.WEBVTT)
            codecId == "S_HDMV/PGS" -> text(Codec.PGS, null)
            codecId == "S_VOBSUB" -> text(Codec.VOBSUB)
            codecId == "S_DVBSUB" -> text(Codec.DVBSUB)
            else -> null
        }.also { if (it == null && type in 1..2) DnaLog.i(TAG, "MKV: $codecId nicht unterstützt") }
    }

    private fun le64(v: Long): ByteArray = ByteArray(8) { ((v shr (8 * it)) and 0xFF).toByte() }

    /** Vorbis: CodecPrivate = Xiph-Lacing aus Kennung, Kommentar, Setup → csd-0 Kennung, csd-1 Setup. */
    private fun vorbisHeaders(data: ByteArray): List<ByteArray>? {
        if (data.isEmpty() || data[0].toInt() != 2) return null
        var pos = 1
        fun lace(): Int {
            var v = 0
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                v += b
                if (b != 255) break
            }
            return v
        }
        val idLength = lace()
        val commentLength = lace()
        if (pos + idLength + commentLength > data.size) return null
        val id = data.copyOfRange(pos, pos + idLength)
        val setup = data.copyOfRange(pos + idLength + commentLength, data.size)
        return listOf(id, setup)
    }

    private fun legacyAacConfig(codecId: String, rate: Int, channels: Int): ByteArray {
        val profile = when {
            codecId.contains("/MAIN") -> 1
            codecId.contains("/SSR") -> 3
            codecId.contains("/LTP") -> 4
            else -> 2
        }
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val index = rates.indexOfFirst { it == rate }.let { if (it < 0) 4 else it }
        val v = (profile shl 11) or (index shl 7) or (channels.coerceIn(0, 7) shl 3)
        return byteArrayOf((v shr 8).toByte(), v.toByte())
    }

    private fun parseCues(end: Long) {
        while (reader.position < end) {
            val id = readId()
            val size = readSize()
            if (id != ID_CUE_POINT) { reader.skip(size); continue }
            val pEnd = reader.position + size
            var time = -1L
            // Ein Zeitpunkt kann mehrere Spuren nennen (Bild und Untertitel zugleich): jede zählt.
            val found = ArrayList<LongArray>(1)
            while (reader.position < pEnd) {
                val cid = readId()
                val csize = readSize()
                when (cid) {
                    ID_CUE_TIME -> time = readUInt(csize.toInt())
                    ID_CUE_TRACK_POSITIONS -> {
                        val tEnd = reader.position + csize
                        var cluster = -1L
                        var cueTrack = -1L
                        var duration = 0L
                        while (reader.position < tEnd) {
                            val tid = readId()
                            val tsize = readSize().toInt()
                            when {
                                tid == ID_CUE_CLUSTER_POSITION && cluster < 0 -> cluster = readUInt(tsize)
                                tid == ID_CUE_TRACK && cueTrack < 0 -> cueTrack = readUInt(tsize)
                                tid == ID_CUE_DURATION -> duration = readUInt(tsize)
                                else -> reader.skip(tsize.toLong())
                            }
                        }
                        if (cluster >= 0) found += longArrayOf(cluster, cueTrack, duration)
                    }
                    else -> reader.skip(csize)
                }
            }
            if (time >= 0) for ((cluster, cueTrack, duration) in found)
                cues += Cue(time * timecodeScale / 1000, cluster, cueTrack.toInt(), duration * timecodeScale / 1000)
        }
        cues.sortBy { it.timeUs }
    }

    // ---------------------------------------------------------------- Blöcke

    /** Gelesener Block. Ob es ein Schlüsselbild ist und wie lange er dauert, steht bei einer Blockgruppe erst dahinter. */
    private class Block(val state: TrackState, val timeUs: Long, val frameUs: Long, val keyframe: Boolean, val frames: List<ByteArray>)

    /**
     * Blockgruppe der Reihe nach lesen. Früher wurde der Block erst übersprungen und nach den Angaben dahinter noch einmal
     * angesprungen: Aus dem Netz war das für jedes einzelne Bild eine neue Anfrage beim Anbieter. Ein Film, dessen Bilder so
     * verpackt sind, kam über den Proxy auf 0,3 Mbit/s und lief nie an (Kurzbericht 23.12.: 29 Anfragen in 22 s, je ein Bild).
     */
    private fun readBlockGroup(end: Long) {
        var block: Block? = null
        var duration = -1L
        var reference = false
        while (reader.position < end) {
            val id = readId()
            val size = readSize()
            when (id) {
                ID_BLOCK -> block = readBlock(checked(size)) ?: block
                ID_BLOCK_DURATION -> duration = readUInt(checked(size, 8))
                ID_REFERENCE_BLOCK -> { reference = true; reader.skip(size) }
                else -> reader.skip(size)
            }
        }
        block?.let { deliver(it, keyframe = !reference, durationTicks = duration) }
        reader.seek(end)
    }

    /** Liest einen Block ganz (danach steht der Leser dahinter); null = Spur unbekannt oder leer. */
    private fun readBlock(size: Int): Block? {
        val start = reader.position
        val trackNumber = readVint(keepMarker = false).toInt()
        val state = tracks[trackNumber]
        if (state == null) {
            reader.seek(start + size)
            return null
        }
        val relative = (reader.u16().toShort()).toLong()
        val flags = reader.u8()
        val timeUs = (clusterTimecode + relative) * timecodeScale / 1000 - state.delayUs
        val lacing = (flags shr 1) and 3
        val headerLength = (reader.position - start).toInt()
        val payload = size - headerLength
        if (payload < 0) {
            reader.seek(start + size)
            return null
        }
        val sizes: IntArray = if (lacing == 0) intArrayOf(payload) else readLaces(lacing, payload)
        val frames = ArrayList<ByteArray>(sizes.size)
        for (frameSize in sizes) {
            if (frameSize < 0) break
            if (frameSize > payload) throw Malformed("Bild $frameSize Bytes")
            frames += unpack(state, reader.readBytes(frameSize)) ?: continue
        }
        reader.seek(start + size)
        val frameUs = if (state.defaultDurationNs > 0) state.defaultDurationNs / 1000 else 0
        return Block(state, timeUs, frameUs, keyframe = (flags and 0x80) != 0, frames)
    }

    private fun deliver(block: Block, keyframe: Boolean, durationTicks: Long) {
        val track = block.state.track
        val durationUs = if (durationTicks > 0) durationTicks * timecodeScale / 1000 else 0
        var t = block.timeUs
        for (data in block.frames) {
            val vfw = block.state.vfw
            val crumbs = block.state.crumbs
            if (vfw != null) vfw.add(data, t, keyframe) { pending.addLast(it) }
            else if (crumbs != null) crumbs.add(data, t) { pending.addLast(it) }
            else pending.addLast(makeSample(track, data, t, keyframe || track.codec.kind == Kind.AUDIO, durationUs))
            t += block.frameUs
        }
    }

    private fun readLaces(lacing: Int, payload: Int): IntArray {
        val start = reader.position
        val count = reader.u8() + 1
        val sizes = IntArray(count)
        when (lacing) {
            1 -> { // Xiph
                for (i in 0 until count - 1) {
                    var v = 0
                    while (true) {
                        val b = reader.u8()
                        v += b
                        if (b != 255) break
                    }
                    sizes[i] = v
                }
            }
            3 -> { // EBML
                var previous = readVint(keepMarker = false).toInt()
                sizes[0] = previous
                for (i in 1 until count - 1) {
                    val (raw, length) = readVintWithLength()
                    val bias = (1L shl (7 * length - 1)) - 1
                    previous += (raw - bias).toInt()
                    sizes[i] = previous
                }
            }
            2 -> { // feste Größe
                val laceHeader = (reader.position - start).toInt()
                val each = (payload - laceHeader) / count
                sizes.fill(each)
                return sizes
            }
        }
        val laceHeader = (reader.position - start).toInt()
        val known = sizes.take(count - 1).sum()
        sizes[count - 1] = payload - laceHeader - known
        return sizes
    }

    private fun unpack(state: TrackState, data: ByteArray): ByteArray? {
        var d = data
        state.stripPrefix?.let { d = it + d }
        if (state.zlib) {
            d = runCatching {
                val inflater = java.util.zip.Inflater()
                inflater.setInput(d)
                val out = java.io.ByteArrayOutputStream(d.size * 3)
                val buf = ByteArray(16 * 1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    out.write(buf, 0, n)
                }
                inflater.end()
                out.toByteArray()
            }.getOrNull() ?: return null
        }
        return d
    }

    private fun makeSample(track: Track, data: ByteArray, timeUs: Long, keyframe: Boolean, durationUs: Long): Sample = when (track.codec) {
        Codec.H264, Codec.HEVC -> {
            val annexB = if (track.nalLengthSize > 0) NalUnits.toAnnexB(data, track.nalLengthSize) else data
            Sample(track, annexB, timeUs, keyframe || NalUnits.isKeyframe(track.codec, annexB), durationUs = durationUs)
        }
        else -> Sample(track, data, timeUs, keyframe, durationUs = durationUs)
    }

    // ---------------------------------------------------------------- EBML

    /** Größe eines Elements innerhalb eines Clusters; Unplausibles ist eine beschädigte Stelle. */
    private fun checked(size: Long, max: Int = SourceReader.MAX_ELEMENT): Int =
        if (size in 0..max.toLong()) size.toInt() else throw Malformed("Größe $size")

    private fun readId(): Int {
        var first: Int
        // Ungültige Kennung (Lücke aus Nullen): Bytes überspringen. In einer Schleife – der frühere Selbstaufruf je Byte
        // sprengte bei einer größeren Lücke den Stapel.
        do {
            first = reader.readByte()
            if (first < 0) throw EOFException()
        } while (first and 0xF0 == 0)
        val length = when {
            first and 0x80 != 0 -> 1
            first and 0x40 != 0 -> 2
            first and 0x20 != 0 -> 3
            else -> 4
        }
        var v = first
        repeat(length - 1) { v = (v shl 8) or reader.u8() }
        return v
    }

    private fun readSize(): Long {
        val (raw, length) = readVintWithLength()
        val allOnes = (1L shl (7 * length)) - 1
        return if (raw == allOnes) UNKNOWN else raw
    }

    private fun readVint(keepMarker: Boolean): Long = readVintWithLength().first

    private fun readVintWithLength(): Pair<Long, Int> {
        val first = reader.u8()
        var length = 1
        var mask = 0x80
        while (length <= 8 && first and mask == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8) throw Malformed("EBML-Zahl ungültig")
        var v = (first and (mask - 1)).toLong()
        repeat(length - 1) { v = (v shl 8) or reader.u8().toLong() }
        return v to length
    }

    private fun readUInt(size: Int): Long {
        var v = 0L
        repeat(size) { v = (v shl 8) or reader.u8().toLong() }
        return v
    }

    private fun readFloat(size: Int): Double = when (size) {
        4 -> Float.fromBits(readUInt(4).toInt()).toDouble()
        8 -> Double.fromBits(readUInt(8))
        else -> { reader.skip(size.toLong()); 0.0 }
    }

    private fun readString(size: Int): String = String(reader.readBytes(size), Charsets.UTF_8).trimEnd('\u0000')

    companion object {
        private const val TAG = "DnaMkv"
        private const val UNKNOWN = Long.MAX_VALUE
        /** So weit vor dem Dateiende nach dem letzten Cluster suchen; große Cluster (4K) brauchen den zweiten Versuch. */
        private val TAIL_BYTES = longArrayOf(4L * 1024 * 1024, 24L * 1024 * 1024)
        /** So viel Ton je Stück ([Crumbs]); eine größere Lücke zwischen zwei Paketen beendet es, und so groß wird es höchstens. */
        private const val CRUMBS_US = 20_000L
        private const val CRUMBS_GAP_US = 5_000L
        private const val CRUMBS_BYTES = 64 * 1024
        /** Ein TrueHD-Paket: 1/1200 s. */
        private const val TRUEHD_PACKET_US = 833L
        private const val ID_VFW = "V_MS/VFW/FOURCC"
        private const val ID_EBML = 0x1A45DFA3
        private const val ID_SEGMENT = 0x18538067
        private const val ID_SEEK_HEAD = 0x114D9B74
        private const val ID_SEEK = 0x4DBB
        private const val ID_SEEK_ID = 0x53AB
        private const val ID_SEEK_POSITION = 0x53AC
        private const val ID_INFO = 0x1549A966
        private const val ID_TIMECODE_SCALE = 0x2AD7B1
        private const val ID_DURATION = 0x4489
        private const val ID_TRACKS = 0x1654AE6B
        private const val ID_TRACK_ENTRY = 0xAE
        private const val ID_TRACK_NUMBER = 0xD7
        private const val ID_TRACK_TYPE = 0x83
        private const val ID_CODEC_ID = 0x86
        private const val ID_CODEC_PRIVATE = 0x63A2
        private const val ID_LANGUAGE = 0x22B59C
        private const val ID_LANGUAGE_BCP47 = 0x22B59D
        private const val ID_NAME = 0x536E
        private const val ID_FLAG_DEFAULT = 0x88
        private const val ID_FLAG_FORCED = 0x55AA
        private const val ID_DEFAULT_DURATION = 0x23E383
        private const val ID_CODEC_DELAY = 0x56AA
        private const val ID_SEEK_PRE_ROLL = 0x56BB
        private const val ID_VIDEO = 0xE0
        private const val ID_PIXEL_WIDTH = 0xB0
        private const val ID_DISPLAY_WIDTH = 0x54B0
        private const val ID_DISPLAY_HEIGHT = 0x54BA
        private const val ID_PIXEL_HEIGHT = 0xBA
        private const val ID_COLOUR = 0x55B0
        private const val ID_TRANSFER = 0x55BA
        private const val ID_AUDIO = 0xE1
        private const val ID_SAMPLING_FREQUENCY = 0xB5
        private const val ID_OUTPUT_SAMPLING_FREQUENCY = 0x78B5
        private const val ID_CHANNELS = 0x9F
        private const val ID_BIT_DEPTH = 0x6264
        private const val ID_CONTENT_ENCODINGS = 0x6D80
        private const val ID_CONTENT_ENCODING = 0x6240
        private const val ID_CONTENT_COMPRESSION = 0x5034
        private const val ID_CONTENT_COMP_ALGO = 0x4254
        private const val ID_CONTENT_COMP_SETTINGS = 0x4255
        private const val ID_CUES = 0x1C53BB6B
        private const val ID_CUE_POINT = 0xBB
        private const val ID_CUE_TIME = 0xB3
        private const val ID_CUE_TRACK_POSITIONS = 0xB7
        private const val ID_CUE_CLUSTER_POSITION = 0xF1
        private const val ID_CUE_TRACK = 0xF7
        private const val ID_CUE_DURATION = 0xB2
        private const val ID_CLUSTER = 0x1F43B675
        private const val ID_TIMECODE = 0xE7
        private const val ID_SIMPLE_BLOCK = 0xA3
        private const val ID_BLOCK_GROUP = 0xA0
        private const val ID_BLOCK = 0xA1
        private const val ID_BLOCK_DURATION = 0x9B
        private const val ID_REFERENCE_BLOCK = 0xFB

        /** Erkennung am Dateianfang. */
        fun sniff(head: ByteArray): Boolean =
            head.size >= 4 && (head[0].toInt() and 0xFF) == 0x1A && (head[1].toInt() and 0xFF) == 0x45 &&
                (head[2].toInt() and 0xFF) == 0xDF && (head[3].toInt() and 0xFF) == 0xA3
    }
}
