package de.ayutv.player.dna.engine

/**
 * DNA Engine: eigener Leser für MPEG-TS (ISO/IEC 13818-1) – ohne ExoPlayer- oder VLC-Code.
 *
 * Nimmt den Strom in beliebigen Stücken ([feed]), findet Programm (PAT/PMT) und Spuren, setzt die PES-Pakete zusammen
 * und gibt Zugriffseinheiten aus: ein Bild (H.264, HEVC, MPEG-2) bzw. einen Tonrahmen (AAC in ADTS oder LATM, AC-3,
 * E-AC-3, MPEG-Audio) mit Zeitstempel in Mikrosekunden. Kaputte Pakete werden übersprungen; ein Fehler in einer Spur
 * beendet nie den Strom. Zusatz-Tonspuren für Hör-/Sehbehinderte (ISO-639 audio_type 2/3) werden nicht ausgegeben.
 */
class TsDemuxer(
    private val output: Output,
    /** Nichts ins Protokoll: Denselben Strom liest gleich noch jemand. */
    private val quiet: Boolean = false,
) {

    interface Output {
        /** Spuren des Programms (nach jeder neuen PMT-Version). */
        fun onTracks(tracks: List<Track>)
        /** Eine Zugriffseinheit; [Sample.data] gehört dem Empfänger. */
        fun onSample(sample: Sample)
        /** Name des Programms laut Strom (SDT), sobald bekannt oder geändert. */
        fun onService(service: StreamService) {}
        /** Laufende oder nächste Sendung laut Strom (EIT jetzt/danach), bei jeder Änderung. */
        fun onEvent(event: StreamEvent) {}
    }

    private val carry = ByteArray(PACKET)
    private var carried = 0
    private var pmtPid = -1
    /** Zuletzt übernommene Spurliste: Inhalt der PMT ohne Kopf und Prüfsumme (siehe [newPmt]). */
    private var pmtContent: ByteArray? = null
    /** Geänderte Spurliste ohne gültige Prüfsumme: gilt erst, wenn sie genauso noch einmal kommt. */
    private var pmtDoubtful: ByteArray? = null
    /** Programmnummer aus der PAT: Dienst-Kennung in SDT und EIT (-1 = noch unbekannt). */
    private var programNumber = -1
    // Zuletzt gemeldete Senderangaben: SDT und EIT wiederholen sich alle paar Sekunden, gemeldet wird nur eine Änderung.
    private var lastService: StreamService? = null
    private var lastPresent: StreamEvent? = null
    private var lastFollowing: StreamEvent? = null
    private val sections = HashMap<Int, SectionBuffer>()
    private val streams = HashMap<Int, Stream>()
    /** Kaputte oder übersprungene Pakete (für die Anzeige). */
    var corruptPackets = 0
        private set

    /** Neuer Abschnitt (Sprung, Neuverbinden): angefangene Pakete verwerfen, Programm behalten. */
    fun reset() {
        carried = 0
        sections.clear()
        streams.values.forEach { it.reset() }
    }

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        var pos = offset
        val end = offset + length
        // Rest vom letzten Mal zu einem ganzen Paket ergänzen.
        if (carried > 0) {
            val need = PACKET - carried
            val take = minOf(need, end - pos)
            System.arraycopy(data, pos, carry, carried, take)
            carried += take
            pos += take
            if (carried < PACKET) return
            carried = 0
            if (carry[0] == SYNC) packet(carry, 0) else corruptPackets++
        }
        while (pos < end) {
            if (data[pos] != SYNC) {
                // Synchronisation verloren: bis zum nächsten Syncbyte, das ein Paket weiter wieder eins hat.
                corruptPackets++
                pos = resync(data, pos + 1, end)
                continue
            }
            if (end - pos < PACKET) {
                System.arraycopy(data, pos, carry, 0, end - pos)
                carried = end - pos
                return
            }
            packet(data, pos)
            pos += PACKET
        }
    }

    /** Am Ende eines Stroms: angefangene PES ausgeben. */
    fun flush() {
        streams.values.forEach { it.last() }
    }

    private fun resync(data: ByteArray, from: Int, end: Int): Int {
        var i = from
        while (i < end) {
            if (data[i] == SYNC && (i + PACKET >= end || data[i + PACKET] == SYNC)) return i
            i++
        }
        return end
    }

    private fun packet(b: ByteArray, o: Int) {
        val b1 = b[o + 1].toInt() and 0xFF
        if (b1 and 0x80 != 0) { // transport_error_indicator
            corruptPackets++
            return
        }
        val pusi = b1 and 0x40 != 0
        val pid = ((b1 and 0x1F) shl 8) or (b[o + 2].toInt() and 0xFF)
        val b3 = b[o + 3].toInt() and 0xFF
        val afc = (b3 shr 4) and 3
        var payload = o + 4
        if (afc == 2 || afc == 0) return // nur Anpassungsfeld oder reserviert
        if (afc == 3) payload += 1 + (b[o + 4].toInt() and 0xFF)
        val payloadEnd = o + PACKET
        if (payload >= payloadEnd) return
        when {
            pid == PAT_PID -> section(pid, b, payload, payloadEnd, pusi)
            pid == pmtPid -> section(pid, b, payload, payloadEnd, pusi)
            (pid == DvbSi.SDT_PID || pid == DvbSi.EIT_PID) && pmtPid >= 0 && pid !in streams -> section(pid, b, payload, payloadEnd, pusi)
            else -> streams[pid]?.packet(b, payload, payloadEnd, pusi, b3 and 0x0F)
        }
    }

    // ------------------------------------------------------------------ PSI (PAT/PMT)

    private class SectionBuffer {
        var data = ByteArray(1024)
        var length = 0
    }

    private fun section(pid: Int, b: ByteArray, start: Int, end: Int, pusi: Boolean) {
        val buffer = sections.getOrPut(pid) { SectionBuffer() }
        var pos = start
        if (pusi) {
            val pointer = b[pos].toInt() and 0xFF
            pos += 1
            // Ende der vorigen Sektion (vor dem Zeiger) noch anhängen.
            if (buffer.length > 0 && pointer > 0) append(buffer, b, pos, minOf(pos + pointer, end))
            tryParse(pid, buffer)
            buffer.length = 0
            pos += pointer
        } else if (buffer.length == 0) return
        if (pos < end) append(buffer, b, pos, end)
        tryParse(pid, buffer)
    }

    private fun append(buffer: SectionBuffer, b: ByteArray, from: Int, to: Int) {
        val n = to - from
        if (n <= 0) return
        if (buffer.length + n > buffer.data.size) buffer.data = buffer.data.copyOf(maxOf(buffer.length + n, buffer.data.size * 2))
        System.arraycopy(b, from, buffer.data, buffer.length, n)
        buffer.length += n
    }

    private fun tryParse(pid: Int, buffer: SectionBuffer) {
        if (pid == DvbSi.SDT_PID || pid == DvbSi.EIT_PID) return trySi(pid, buffer)
        if (buffer.length < 3) return
        val d = buffer.data
        val sectionLength = ((d[1].toInt() and 0x0F) shl 8) or (d[2].toInt() and 0xFF)
        if (buffer.length < 3 + sectionLength) return
        val table = d[0].toInt() and 0xFF
        runCatching {
            when {
                pid == PAT_PID && table == 0x00 -> parsePat(d, sectionLength)
                pid == pmtPid && table == 0x02 -> parsePmt(d, sectionLength)
            }
        }
        buffer.length = 0
    }

    /**
     * SDT/EIT: Auf diesen PIDs stehen oft mehrere Sektionen hintereinander in einem Paket (EIT jetzt/danach zwischen den
     * Tabellen anderer Sender) – alle vollständigen werden gelesen, nur solche mit gültiger Prüfsumme.
     */
    private fun trySi(pid: Int, buffer: SectionBuffer) {
        val d = buffer.data
        var at = 0
        while (buffer.length - at >= 3) {
            val table = d[at].toInt() and 0xFF
            if (table == 0xFF) { at = buffer.length; break } // Füllbytes: Rest des Pakets leer
            val sectionLength = ((d[at + 1].toInt() and 0x0F) shl 8) or (d[at + 2].toInt() and 0xFF)
            if (buffer.length - at < 3 + sectionLength) break
            val wanted = (pid == DvbSi.SDT_PID && table == DvbSi.TABLE_SDT_ACTUAL) ||
                (pid == DvbSi.EIT_PID && table == DvbSi.TABLE_EIT_PF_ACTUAL)
            if (wanted && sectionLength >= 15 && DvbSi.crcOk(d, at, 3 + sectionLength)) {
                val section = d.copyOfRange(at, at + 3 + sectionLength)
                runCatching {
                    if (table == DvbSi.TABLE_SDT_ACTUAL) parseSdt(section, sectionLength) else parseEit(section, sectionLength)
                }
            }
            at += 3 + sectionLength
        }
        if (at >= buffer.length) buffer.length = 0
        else if (at > 0) {
            System.arraycopy(d, at, d, 0, buffer.length - at)
            buffer.length -= at
        }
    }

    private fun parseSdt(d: ByteArray, sectionLength: Int) {
        val services = DvbSi.parseSdt(d, sectionLength)
        // Der Dienst dieses Programms; ohne bekannte Programmnummer nur, wenn es genau einen gibt.
        val service = services[programNumber] ?: services.values.singleOrNull() ?: return
        if (service == lastService) return
        lastService = service
        runCatching { output.onService(service) }
    }

    private fun parseEit(d: ByteArray, sectionLength: Int) {
        val (serviceId, event) = DvbSi.parseEit(d, sectionLength)
        if (programNumber >= 0 && serviceId != programNumber) return
        event ?: return
        if (event == (if (event.present) lastPresent else lastFollowing)) return
        if (event.present) lastPresent = event else lastFollowing = event
        runCatching { output.onEvent(event) }
    }

    private fun parsePat(d: ByteArray, sectionLength: Int) {
        var i = 8
        val end = 3 + sectionLength - 4 // ohne CRC
        while (i + 4 <= end) {
            val program = ((d[i].toInt() and 0xFF) shl 8) or (d[i + 1].toInt() and 0xFF)
            val pid = ((d[i + 2].toInt() and 0x1F) shl 8) or (d[i + 3].toInt() and 0xFF)
            if (program != 0) {
                if (pid != pmtPid) {
                    pmtPid = pid
                    pmtContent = null
                }
                if (program != programNumber) {
                    programNumber = program
                    lastService = null
                    lastPresent = null
                    lastFollowing = null
                }
                return
            }
            i += 4
        }
    }

    /**
     * Neue oder geänderte Spurliste? Verglichen wird der Inhalt, nicht die Versionsnummer: Startet die Quelle beim Anbieter neu,
     * vergibt sein Umrechner die Spuren neu, die Version beginnt aber wieder bei derselben Zahl. Die Änderung blieb dann
     * unbemerkt, der Ton lief auf einer anderen Nummer weiter und kam nicht mehr an (Kurzbericht 24.12., Sky Bundesliga: 28 s
     * Bild im Vorrat, kein Ton, Wiedergabe stand).
     */
    private fun newPmt(d: ByteArray, sectionLength: Int): Boolean {
        val end = 3 + sectionLength - 4 // ohne CRC
        if (end < 12) return false
        fun same(old: ByteArray?): Boolean = old != null && old.size == end - 8 && old.indices.all { old[it] == d[8 + it] }
        if (same(pmtContent)) {
            pmtDoubtful = null
            return false
        }
        if (pmtContent != null) {
            // Dieselbe PID kann Listen mehrerer Programme führen: Nur die eigene zählt.
            val program = ((d[3].toInt() and 0xFF) shl 8) or (d[4].toInt() and 0xFF)
            if (programNumber >= 0 && program != programNumber) return false
            if (!DvbSi.crcOk(d, 0, 3 + sectionLength) && !same(pmtDoubtful)) {
                pmtDoubtful = d.copyOfRange(8, end)
                return false
            }
        }
        pmtDoubtful = null
        pmtContent = d.copyOfRange(8, end)
        return true
    }

    private fun parsePmt(d: ByteArray, sectionLength: Int) {
        val before = pmtContent != null
        if (!newPmt(d, sectionLength)) return
        val programInfoLength = ((d[10].toInt() and 0x0F) shl 8) or (d[11].toInt() and 0xFF)
        var i = 12 + programInfoLength
        val end = 3 + sectionLength - 4
        val tracks = ArrayList<Track>()
        val seen = HashSet<Int>()
        // Fürs Protokoll: alle Spuren im Strom, auch unbekannte (Art und Deskriptoren). Daran sieht man im Kurzbericht,
        // ob der Anbieter Videotext/Untertitel überhaupt mitschickt.
        val summary = ArrayList<String>()
        while (i + 5 <= end) {
            val type = d[i].toInt() and 0xFF
            val pid = ((d[i + 1].toInt() and 0x1F) shl 8) or (d[i + 2].toInt() and 0xFF)
            val infoLength = ((d[i + 3].toInt() and 0x0F) shl 8) or (d[i + 4].toInt() and 0xFF)
            val descriptors = Descriptors.parse(d, i + 5, minOf(i + 5 + infoLength, end))
            val codecForLog = codecFor(type, descriptors)
            summary += when {
                codecForLog == Codec.TELETEXT -> "Videotext" + (if (descriptors.teletextPage != 0) " Tafel ${TeletextDecoder.pageLabel(descriptors.teletextPage)}" else " (keine Untertitel-Tafel angegeben)") +
                    (descriptors.teletextLanguage ?: descriptors.language)?.let { " $it" }.orEmpty()
                codecForLog != null -> codecForLog.name + (descriptors.subtitleLanguage ?: descriptors.language)?.let { " $it" }.orEmpty()
                else -> "unbekannt (Art 0x%02X, Deskriptoren %s)".format(type, descriptorTags(d, i + 5, minOf(i + 5 + infoLength, end)))
            }
            i += 5 + infoLength
            val codec = codecForLog ?: continue
            if (codec.kind == Kind.AUDIO && descriptors.audioType in 2..3) continue
            seen += pid
            val track = if (codec == Codec.DVBSUB) {
                val pages = byteArrayOf((descriptors.compositionPage shr 8).toByte(), descriptors.compositionPage.toByte(),
                    (descriptors.ancillaryPage shr 8).toByte(), descriptors.ancillaryPage.toByte())
                Track(pid, codec, descriptors.subtitleLanguage ?: descriptors.language,
                    label = if (descriptors.subtitlingType in 0x20..0x25) "Hörgeschädigte" else null, extra = pages)
            } else if (codec == Codec.TELETEXT) {
                // Für alle Sender: Ist keine Untertitel-Tafel angegeben, sucht der Leser selbst die als Untertitel
                // gekennzeichnete Tafel (meist 150 oder 777).
                val page = descriptors.teletextPage
                Track(pid, codec, descriptors.teletextLanguage ?: descriptors.language ?: "deu",
                    label = (if (page != 0) "Videotext ${TeletextDecoder.pageLabel(page)}" else "Videotext") +
                        (if (descriptors.teletextHearing) " (Hörgeschädigte)" else ""),
                    extra = byteArrayOf((page shr 8).toByte(), page.toByte()))
            } else Track(pid, codec, descriptors.language)
            tracks += track
            val existing = streams[pid]
            if (existing == null || existing.track != track) {
                existing?.last() // Das letzte Stück der bisherigen Spur gehört noch ihr.
                streams[pid] = Stream(track)
            }
        }
        streams.filterKeys { it !in seen }.values.forEach { it.last() }
        streams.keys.retainAll(seen)
        if (!quiet) DnaLog.i("DnaTs", (if (before) "Spuren im Strom geändert: " else "Spuren im Strom: ") + summary.joinToString() +
            (if (tracks.none { it.codec == Codec.TELETEXT || it.codec == Codec.DVBSUB }) " – keine Untertitel/Videotext vom Anbieter" else ""))
        output.onTracks(tracks)
    }

    private class Descriptors(
        val language: String?, val audioType: Int, val ac3: Boolean, val eac3: Boolean, val registration: String?,
        /** DVB-Untertitel (Deskriptor 0x59): Sprache, Art und Seiten. */
        val subtitle: Boolean = false, val subtitleLanguage: String? = null, val subtitlingType: Int = 0,
        val compositionPage: Int = 0, val ancillaryPage: Int = 0,
        val dts: Boolean = false,
        /** Videotext (Deskriptor 0x56/0x46): Untertitel-Tafel (0x150 …, 0 = keine angegeben), Sprache, für Hörgeschädigte. */
        val teletext: Boolean = false, val teletextPage: Int = 0, val teletextLanguage: String? = null, val teletextHearing: Boolean = false,
    ) {
        companion object {
            fun parse(d: ByteArray, from: Int, to: Int): Descriptors {
                var language: String? = null
                var audioType = 0
                var ac3 = false
                var eac3 = false
                var registration: String? = null
                var subtitle = false
                var subtitleLanguage: String? = null
                var subtitlingType = 0
                var compositionPage = 0
                var ancillaryPage = 0
                var dts = false
                var teletext = false
                var teletextPage = 0
                var teletextLanguage: String? = null
                var teletextHearing = false
                var i = from
                while (i + 2 <= to) {
                    val tag = d[i].toInt() and 0xFF
                    val len = d[i + 1].toInt() and 0xFF
                    val body = i + 2
                    if (body + len > to) break
                    when (tag) {
                        0x0A -> if (len >= 4) {
                            language = String(d, body, 3, Charsets.ISO_8859_1).trim().lowercase().takeIf { it.isNotBlank() }
                            audioType = d[body + 3].toInt() and 0xFF
                        }
                        // Videotext: je 5 Byte Sprache, Art (5 Bit) + Magazin (3 Bit), Seite (BCD). Art 2 = Untertitel,
                        // 5 = Untertitel für Hörgeschädigte. Die erste Untertitel-Tafel zählt (deutsche bevorzugt).
                        0x56, 0x46 -> {
                            teletext = true
                            var k = body
                            while (k + 5 <= body + len) {
                                val type = (d[k + 3].toInt() and 0xFF) shr 3
                                val magazine = d[k + 3].toInt() and 0x07
                                val lang = String(d, k, 3, Charsets.ISO_8859_1).trim().lowercase().takeIf { it.isNotBlank() }
                                if (type == 2 || type == 5) {
                                    val german = lang == "deu" || lang == "ger"
                                    if (teletextPage == 0 || (german && teletextLanguage != "deu" && teletextLanguage != "ger")) {
                                        teletextPage = TeletextDecoder.pageFromDescriptor(magazine, d[k + 4].toInt() and 0xFF)
                                        teletextLanguage = lang
                                        teletextHearing = type == 5
                                    }
                                }
                                k += 5
                            }
                        }
                        0x6A -> ac3 = true
                        0x7B -> dts = true
                        0x7A -> eac3 = true
                        0x05 -> if (len >= 4) registration = String(d, body, 4, Charsets.ISO_8859_1)
                        0x59 -> if (len >= 8) {
                            subtitle = true
                            subtitleLanguage = String(d, body, 3, Charsets.ISO_8859_1).trim().lowercase().takeIf { it.isNotBlank() }
                            subtitlingType = d[body + 3].toInt() and 0xFF
                            compositionPage = ((d[body + 4].toInt() and 0xFF) shl 8) or (d[body + 5].toInt() and 0xFF)
                            ancillaryPage = ((d[body + 6].toInt() and 0xFF) shl 8) or (d[body + 7].toInt() and 0xFF)
                        }
                    }
                    i = body + len
                }
                return Descriptors(language, audioType, ac3, eac3, registration, subtitle, subtitleLanguage, subtitlingType, compositionPage, ancillaryPage, dts,
                    teletext, teletextPage, teletextLanguage, teletextHearing)
            }
        }
    }

    private fun descriptorTags(d: ByteArray, from: Int, to: Int): String {
        val tags = ArrayList<String>()
        var k = from
        while (k + 2 <= to) {
            tags += "0x%02X".format(d[k].toInt() and 0xFF)
            k += 2 + (d[k + 1].toInt() and 0xFF)
        }
        return tags.joinToString(" ").ifEmpty { "keine" }
    }

    private fun codecFor(type: Int, desc: Descriptors): Codec? = when (type) {
        0x01, 0x02 -> Codec.MPEG2_VIDEO
        0x1B -> Codec.H264
        0x24 -> Codec.HEVC
        0x03, 0x04 -> Codec.MPEG_AUDIO
        0x0F -> Codec.AAC_ADTS
        0x11 -> Codec.AAC_LATM
        0x81 -> Codec.AC3
        0x87 -> Codec.EAC3
        0x82, 0x85, 0x86 -> Codec.DTS
        0x06 -> when {
            desc.dts || desc.registration?.startsWith("DTS") == true -> Codec.DTS
            desc.eac3 || desc.registration == "EAC3" -> Codec.EAC3
            desc.ac3 || desc.registration == "AC-3" -> Codec.AC3
            desc.subtitle -> Codec.DVBSUB
            desc.teletext -> Codec.TELETEXT
            else -> null
        }
        else -> null
    }

    // ------------------------------------------------------------------ PES und Zugriffseinheiten

    private inner class Stream(val track: Track) {
        /** Das laufende PES-Paket samt Kopf (der Kopf darf über mehrere TS-Pakete reichen). */
        private var pes = ByteArray(if (track.codec.kind == Kind.VIDEO) 512 * 1024 else 16 * 1024)
        private var length = 0
        private var started = false
        private var lastCc = -1
        private val audio = if (track.codec.kind == Kind.AUDIO) AudioFramer(track) else null
        /** H.264/HEVC: Bilder werden an den Bildgrenzen im Videostrom getrennt (wie VLC/ExoPlayer), nicht an den PES-Grenzen. */
        private val units = if (track.codec == Codec.H264 || track.codec == Codec.HEVC) AccessUnits(track) else null

        /** Alles noch Zurückgehaltene ausgeben (Ende des Stroms oder der Spur). */
        fun last() {
            finish()
            emitPending()
        }

        fun reset() {
            length = 0
            started = false
            lastCc = -1
            audio?.reset()
            units?.reset()
            pendingVideo = null
            pendingTimeUs = NO_TIME
        }

        /**
         * Andere Bildformate (MPEG-2): Bild, das noch weitergehen kann – Folgepakete ohne (oder mit gleichem) Zeitstempel
         * gehören noch dazu; ausgegeben wird es, sobald das nächste mit eigenem Zeitstempel beginnt.
         */
        private var pendingVideo: ArrayList<ByteArray>? = null
        private var pendingTimeUs = NO_TIME

        private fun addVideo(data: ByteArray, time: Long) {
            val pending = pendingVideo
            if (pending != null && (time == NO_TIME || time == pendingTimeUs)) {
                pending += data
                return
            }
            emitPending()
            if (time == NO_TIME) return // Anfang verpasst: ohne Zeitstempel nicht zuordenbar
            pendingVideo = arrayListOf(data)
            pendingTimeUs = time
        }

        /** Gesammeltes Bild ausgeben (am Ende des Stroms). */
        fun emitPending() {
            units?.flush()
            val pending = pendingVideo ?: return
            pendingVideo = null
            val data = if (pending.size == 1) pending[0] else {
                val out = ByteArray(pending.sumOf { it.size })
                var at = 0
                for (part in pending) {
                    System.arraycopy(part, 0, out, at, part.size)
                    at += part.size
                }
                out
            }
            output.onSample(Sample(track, data, pendingTimeUs, isKeyframe(track.codec, data)))
        }

        fun packet(b: ByteArray, start: Int, end: Int, pusi: Boolean, cc: Int) {
            // Doppelt gesendetes Paket (gleicher Zähler, erlaubt in MPEG-TS): verwerfen – angehängt verdarb es das Bild.
            if (lastCc >= 0 && cc == lastCc) return
            // Lücke im Zähler: angefangenes Paket ist unvollständig – verwerfen, beim nächsten Anfang weiter. Auch wenn
            // das Paket nach der Lücke ein neues PES beginnt: dann fehlt das Ende des vorigen (Bild unvollständig).
            if (lastCc >= 0 && cc != ((lastCc + 1) and 0x0F)) {
                corruptPackets++
                // Begann das verlorene PES selbst ein Bild, ist das Bild davor vollständig (nur dieses fehlt);
                // sonst setzte es das Bild davor fort, und auch das ist unbrauchbar.
                val previousComplete = units != null && started && pesStartsUnit()
                length = 0
                started = false
                audio?.reset()
                units?.gap(previousComplete)
            }
            lastCc = cc
            if (pusi) {
                finish()
                started = true
                length = 0
                append(b, start, end)
            } else if (started) append(b, start, end)
            // Untertitel: sofort, wenn die angekündigte Länge da ist (nicht erst mit dem nächsten Paket).
            if (track.codec.kind == Kind.TEXT && started && length >= 6) {
                val packetLength = ((pes[4].toInt() and 0xFF) shl 8) or (pes[5].toInt() and 0xFF)
                if (packetLength > 0 && length >= 6 + packetLength) finish()
            }
        }

        /** Das angefangene PES beginnt mit einer Bildgrenze (Trenner, Parametersätze, erste Scheibe). */
        private fun pesStartsUnit(): Boolean {
            if (length < 9 || pes[0].toInt() != 0 || pes[1].toInt() != 0 || pes[2].toInt() != 1) return false
            val at = 9 + (pes[8].toInt() and 0xFF)
            return units?.startsUnit(pes, at, length) == true
        }

        private fun append(b: ByteArray, from: Int, to: Int) {
            val n = to - from
            if (n <= 0) return
            if (length + n > pes.size) {
                if (length + n > MAX_PES) { // nie unbegrenzt wachsen (kaputter Strom)
                    length = 0
                    started = false
                    corruptPackets++
                    return
                }
                pes = pes.copyOf(maxOf(length + n, pes.size * 2))
            }
            System.arraycopy(b, from, pes, length, n)
            length += n
        }

        /** PES fertig: Kopf lesen (auch wenn er über mehrere TS-Pakete ging), Nutzdaten weitergeben. */
        fun finish() {
            if (!started || length == 0) {
                length = 0
                started = false
                return
            }
            started = false
            val total = length
            length = 0
            if (total < 9 || pes[0].toInt() != 0 || pes[1].toInt() != 0 || pes[2].toInt() != 1) {
                corruptPackets++
                units?.lost()
                return
            }
            val flags = pes[7].toInt() and 0xFF
            val headerLength = pes[8].toInt() and 0xFF
            val payloadStart = 9 + headerLength
            if (payloadStart > total) {
                corruptPackets++
                units?.lost()
                return
            }
            val timeUs = if (flags and 0x80 != 0 && headerLength >= 5) pts(pes, 9) else NO_TIME
            // Angekündigte Länge (falls angegeben): nichts dahinter mitnehmen.
            val packetLength = ((pes[4].toInt() and 0xFF) shl 8) or (pes[5].toInt() and 0xFF)
            val end = if (packetLength > 0) minOf(total, 6 + packetLength) else total
            if (end <= payloadStart) return
            when {
                units != null -> units.feed(pes, payloadStart, end, timeUs)
                track.codec.kind == Kind.VIDEO -> addVideo(pes.copyOfRange(payloadStart, end), timeUs)
                track.codec.kind == Kind.TEXT -> if (timeUs != NO_TIME) output.onSample(Sample(track, pes.copyOfRange(payloadStart, end), timeUs, true))
                else -> audio?.frames(pes.copyOfRange(payloadStart, end), timeUs) { frame, time, format -> output.onSample(Sample(track, frame, time, true, format)) }
            }
        }
    }

    /**
     * Zugriffseinheiten (ein Bild) aus dem H.264/HEVC-Strom, getrennt an den Bildgrenzen im Strom selbst – wie VLC und
     * ExoPlayer: ein Trenner (AUD), Parametersätze oder SEI nach einem Bild, oder die erste Scheibe eines neuen Bildes
     * (first_mb_in_slice = 0 bzw. first_slice_segment_in_pic_flag). Die PES-Grenzen zählen dafür nicht: Viele Sender
     * (gerade 4K) verteilen ein Bild auf mehrere PES-Pakete oder geben nicht jedem Bild einen Zeitstempel – an den
     * PES-Grenzen getrennt kamen beim Decoder zerstückelte oder zusammengeklebte Bilder an; die Hardware-Decoder brachen
     * mit Fehler ab (4K-Sender auf dem Handy: kein Bild).
     *
     * Zeitstempel: Ein Bild bekommt den Zeitstempel des PES-Pakets, in dem es beginnt (nur das erste dort beginnende);
     * Bilder ohne eigenen Zeitstempel werden im Bildabstand weitergezählt.
     */
    private inner class AccessUnits(private val track: Track) {
        private val hevc = track.codec == Codec.HEVC
        private var es = ByteArray(1 shl 20)
        private var size = 0
        /** Ab hier noch nicht nach Startcodes durchsucht. */
        private var scanned = 0
        /** Beginn des laufenden Bildes im Puffer (-1 = noch keins). */
        private var auStart = -1
        private var auHasPicture = false
        private var auTimeUs = NO_TIME
        /** PES-Anfänge im Puffer mit ihrem Zeitstempel (noch nicht vergeben). */
        private val pesStarts = ArrayDeque<LongArray>()
        private var lastTimeUs = NO_TIME
        private var frameUs = 40_000L
        private val fieldSpacing = FieldSpacing()
        /** Letzter Parametersatz (H.264), um Halbbilder zu erkennen. */
        private var sps: H264Sps.Info? = null

        /**
         * Nach verlorenen Daten (Lücke im Strom, meist beim Neuverbinden zum Anbieter) bauen die folgenden Bilder auf ein
         * fehlendes auf: Der Decoder zeigte bis zum nächsten Schlüsselbild Schlieren und Klötzchen („verschwommen, kleine
         * Bildstörungen“, Fire TV 13.11.). Jetzt erst ab dem nächsten Schlüsselbild weiter – das letzte saubere Bild bleibt
         * so lange stehen; höchstens [WAIT_KEY_MAX_US], dann (bei sehr langen Abständen) doch weiter.
         */
        private var waitKey = false
        private var waitSinceUs = NO_TIME
        private var waitDropped = 0

        private fun afterLoss() {
            if (!waitKey) {
                waitKey = true
                waitSinceUs = NO_TIME
                waitDropped = 0
            }
        }

        fun reset() {
            waitKey = false
            size = 0
            scanned = 0
            auStart = -1
            auHasPicture = false
            auTimeUs = NO_TIME
            pesStarts.clear()
            lastTimeUs = NO_TIME
        }

        /** Daten gingen verloren (Zähler-Lücke, kaputter Kopf): das laufende Bild ist unbrauchbar – verwerfen. */
        fun lost() {
            afterLoss()
            if (auStart >= 0) {
                // Ab der nächsten Bildgrenze weiter; was bis dahin kommt, gehört zum verworfenen Bild.
                size = 0
                scanned = 0
                auStart = -1
                auHasPicture = false
                auTimeUs = NO_TIME
                pesStarts.clear()
            }
        }

        fun feed(data: ByteArray, from: Int, to: Int, pesTimeUs: Long) {
            val n = to - from
            if (size + n > es.size) {
                if (size + n > MAX_PES) { // nie unbegrenzt (kein Bildende gefunden)
                    reset()
                    corruptPackets++
                    return
                }
                es = es.copyOf(maxOf(size + n, es.size * 2))
            }
            if (pesTimeUs != NO_TIME) pesStarts.addLast(longArrayOf(size.toLong(), pesTimeUs))
            System.arraycopy(data, from, es, size, n)
            size += n
            scan()
        }

        /**
         * Lücke im Strom (verlorene Pakete): Ist das laufende Bild vollständig ([previousComplete]), geht es jetzt hinaus,
         * sonst wird es verworfen. Danach geht es erst an der nächsten echten Bildgrenze weiter (nie mitten im Bild).
         */
        fun gap(previousComplete: Boolean) {
            if (previousComplete && auStart >= 0) emit(auStart, size)
            afterLoss()
            size = 0
            scanned = 0
            auStart = -1
            auHasPicture = false
            auTimeUs = NO_TIME
            pesStarts.clear()
        }

        /** Beginnen die Daten ab [from] (gleich mit einem Startcode) eine Zugriffseinheit? */
        fun startsUnit(data: ByteArray, from: Int, to: Int): Boolean {
            var i = from
            if (i + 4 < to && data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) i++
            if (i + 5 >= to || data[i].toInt() != 0 || data[i + 1].toInt() != 0 || data[i + 2].toInt() != 1) return false
            val nal = i + 3
            return if (hevc) {
                val type = (data[nal].toInt() shr 1) and 0x3F
                type == 35 || type in 32..34 || type == 39 || type in 41..44 || type in 48..55 ||
                    (type <= 31 && (data[nal + 2].toInt() and 0x80) != 0)
            } else {
                val type = data[nal].toInt() and 0x1F
                type == 9 || type in 6..8 || type in 14..18 || (type in 1..5 && (data[nal + 1].toInt() and 0x80) != 0)
            }
        }

        private fun scan() {
            var i = maxOf(scanned, 0)
            // Startcode 00 00 01 + mindestens 3 Bytes dahinter (Kopf + erstes Bit der Scheibe).
            while (i + 5 < size) {
                if (es[i].toInt() != 0 || es[i + 1].toInt() != 0 || es[i + 2].toInt() != 1) {
                    i++
                    continue
                }
                val nal = i + 3
                val startsNew: Boolean
                val picture: Boolean
                /** Hier kann ein Bild beginnen (für den Einstieg nach einer Lücke). */
                val canStart: Boolean
                if (hevc) {
                    val type = (es[nal].toInt() shr 1) and 0x3F
                    picture = type <= 31
                    val prefix = type in 32..34 || type == 39 || type in 41..44 || type in 48..55
                    val firstSlice = picture && (es[nal + 2].toInt() and 0x80) != 0 // first_slice_segment_in_pic_flag
                    canStart = type == 35 || prefix || firstSlice
                    startsNew = when {
                        // Trenner (AUD): neues Bild – außer das laufende hat noch keins. Manche Sender schicken
                        // „AUD + Parametersätze“ als eigene Einheit vor „AUD + Bild“: die Parametersätze gehören zum Bild
                        // (früher fielen sie weg – „Schlüsselbild ohne Parametersätze“, kein Bild).
                        type == 35 -> auHasPicture
                        prefix -> auHasPicture
                        firstSlice -> auHasPicture
                        else -> false
                    }
                } else {
                    val type = es[nal].toInt() and 0x1F
                    picture = type in 1..5
                    val prefix = type in 6..8 || type in 14..18
                    val firstSlice = picture && (es[nal + 1].toInt() and 0x80) != 0 // first_mb_in_slice = 0
                    canStart = type == 9 || prefix || firstSlice
                    startsNew = when {
                        type == 9 -> auHasPicture // AUD (siehe HEVC)
                        prefix -> auHasPicture
                        firstSlice -> auHasPicture
                        else -> false
                    }
                }
                // 4-Byte-Startcode: die Null davor gehört zum neuen Bild.
                val codeStart = if (i > 0 && es[i - 1].toInt() == 0) i - 1 else i
                if (auStart < 0) {
                    // Einstieg (Anfang, nach einer Lücke): erst an einer echten Bildgrenze, nie mitten im Bild.
                    if (!canStart) {
                        i += 3
                        continue
                    }
                    beginAu(codeStart)
                } else if (startsNew) {
                    emit(auStart, codeStart)
                    beginAu(codeStart)
                }
                if (picture && !auHasPicture && auTimeUs == NO_TIME) {
                    // Einheit begann ohne Zeitstempel (Parametersätze in eigenem PES): den des Bildes nehmen.
                    var time = NO_TIME
                    while (pesStarts.isNotEmpty() && pesStarts.first()[0] <= codeStart) time = pesStarts.removeFirst()[1]
                    auTimeUs = time
                }
                if (picture) auHasPicture = true
                i += 3
            }
            scanned = i
            compact()
        }

        private fun beginAu(at: Int) {
            auStart = at
            auHasPicture = false
            // Zeitstempel des PES-Pakets, in dem das Bild beginnt (ältere, nicht vergebene verfallen).
            var time = NO_TIME
            while (pesStarts.isNotEmpty() && pesStarts.first()[0] <= at) time = pesStarts.removeFirst()[1]
            auTimeUs = time
        }

        private fun emit(from: Int, to: Int) {
            if (to <= from || !auHasPicture) return
            val data = es.copyOfRange(from, to)
            val key = isKeyframe(track.codec, data)
            if (key && !hevc) H264Sps.infoIn(data)?.let { sps = it }
            var time = auTimeUs
            if (time == NO_TIME) {
                if (lastTimeUs == NO_TIME) return // Anfang ohne Zeitstempel: nicht zuordenbar
                // Zweites Halbbild eines Bildes: genau ein Halbbild nach dem ersten. Vorher zählte der Abstand der letzten beiden
                // Bilder im Strom – die kommen nicht in der Reihenfolge, in der sie gezeigt werden (B-Bilder): Das zweite Halbbild
                // lag dann 80–160 ms daneben, also zu früh oder zu spät.
                val field = sps?.let { H264Sps.isField(data, it) } == true
                time = lastTimeUs + if (field) fieldSpacing.us else frameUs
            } else {
                fieldSpacing.stamped(time)
                if (lastTimeUs != NO_TIME) {
                    val d = time - lastTimeUs
                    if (d in 5_000..200_000) frameUs = d
                }
            }
            lastTimeUs = time
            if (waitKey) {
                if (waitSinceUs == NO_TIME) waitSinceUs = time
                val waited = time - waitSinceUs
                if (!key && waited in 0 until WAIT_KEY_MAX_US) {
                    waitDropped++
                    return
                }
                waitKey = false
                if (waitDropped > 0) DnaLog.i("DnaTs", "Lücke im Strom: $waitDropped Bilder bis zum nächsten " +
                    (if (key) "Schlüsselbild" else "Bild nach ${WAIT_KEY_MAX_US / 1000} ms") + " ausgelassen (statt Bildfehlern)")
            }
            output.onSample(Sample(track, data, time, key))
        }

        /** Am Ende des Stroms: das letzte Bild ausgeben. */
        fun flush() {
            if (auStart >= 0) emit(auStart, size)
            reset()
        }

        /** Ausgegebenes vorn abschneiden. */
        private fun compact() {
            val keep = if (auStart >= 0) auStart else maxOf(0, scanned - 3)
            if (keep < 256 * 1024 && keep < size / 2) return
            System.arraycopy(es, keep, es, 0, size - keep)
            size -= keep
            scanned -= keep
            if (auStart >= 0) auStart -= keep
            for (p in pesStarts) p[0] -= keep
        }
    }

    companion object {
        const val PACKET = 188
        private const val SYNC = 0x47.toByte()
        private const val PAT_PID = 0
        private const val MAX_PES = 16 * 1024 * 1024
        /** Nach verlorenen Daten höchstens so lange (Bildzeit) auf das nächste Schlüsselbild warten. */
        private const val WAIT_KEY_MAX_US = 2_000_000L
        const val NO_TIME = Long.MIN_VALUE

        /** 33-Bit-PTS (90 kHz) in Mikrosekunden. */
        fun pts(b: ByteArray, o: Int): Long {
            val v = ((b[o].toLong() and 0x0E) shl 29) or
                ((b[o + 1].toLong() and 0xFF) shl 22) or
                ((b[o + 2].toLong() and 0xFE) shl 14) or
                ((b[o + 3].toLong() and 0xFF) shl 7) or
                ((b[o + 4].toLong() and 0xFE) shr 1)
            return v * 100 / 9
        }

        /**
         * Schlüsselbild: H.264 IDR (5) oder ein I-Bild ohne IDR (Scheibe vom Typ I/SI), HEVC IRAP (16–23), MPEG-2
         * Sequenzkopf. Viele Sender (Sender, Sender & Co. in HD) senden nie ein IDR-Bild, nur I-Bilder mit
         * Wiederherstellungspunkt – nur mit IDR als Einstieg startete der Bild-Decoder dort nie: Ton lief, das Bild stand
         * (wie ExoPlayer mit FLAG_ALLOW_NON_IDR_KEYFRAMES).
         */
        fun isKeyframe(codec: Codec, data: ByteArray): Boolean {
            var i = 0
            while (i + 4 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    val h = data[i + 3].toInt() and 0xFF
                    when (codec) {
                        Codec.H264 -> when (h and 0x1F) {
                            5 -> return true
                            // Erste Scheibe des Bildes entscheidet: I-Bild oder nicht.
                            1 -> return H264Sps.isIntraSlice(data, i + 4)
                        }
                        Codec.HEVC -> if (((h shr 1) and 0x3F) in 16..23) return true
                        Codec.MPEG2_VIDEO -> if (h == 0xB3) return true
                        else -> return true
                    }
                    i += 3
                } else i++
            }
            return false
        }
    }
}

/**
 * Abstand zweier Halbbilder (µs) aus den Zeitstempeln der Bilder: die Hälfte des kleinsten Abstands zweier Bilder. Die Zeitstempel
 * kommen in der Reihenfolge des Stroms, nicht der Anzeige – der Abstand zweier aufeinander folgender sagt deshalb nichts, erst
 * sortiert liegen sie im Bildabstand.
 */
internal class FieldSpacing {
    private val times = LongArray(12)
    private var count = 0

    /** Bis genug Bilder da sind: 50 Halbbilder/s (Europa). */
    var us = DEFAULT_US
        private set

    fun stamped(timeUs: Long) {
        times[count % times.size] = timeUs
        count++
        if (count < times.size) return
        val sorted = times.sortedArray()
        var least = Long.MAX_VALUE
        for (i in 1 until sorted.size) {
            val d = sorted[i] - sorted[i - 1]
            if (d in FRAME_US) least = minOf(least, d)
        }
        us = if (least == Long.MAX_VALUE) DEFAULT_US else least / 2
    }

    private companion object {
        const val DEFAULT_US = 20_000L
        /** Vollbilder mit Halbbildern: 25 oder 30 je Sekunde (mit etwas Spielraum für gerundete Zeitstempel). */
        val FRAME_US = 30_000L..45_000L
    }
}
