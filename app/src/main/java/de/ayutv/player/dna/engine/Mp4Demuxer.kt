package de.ayutv.player.dna.engine

import java.io.EOFException
import java.io.IOException

/**
 * DNA Engine: eigener Leser für MP4/MOV (ISO-BMFF). Klassisch (Inhaltsverzeichnis in `moov`, auch hinter den Daten)
 * und fragmentiert (`moof`/`trun`, wie bei HLS mit fMP4). Spulen über die Schlüsselbild-Tabelle (`stss`), bei
 * Fragmenten über `sidx`.
 *
 * Bild: H.264, HEVC (auch Dolby-Vision-Kennungen mit HEVC-Basis), MPEG-4, VP9, AV1. Ton: AAC, MP3, AC-3, E-AC-3,
 * Opus, FLAC, DTS. Untertitel: tx3g, WebVTT.
 */
class Mp4Demuxer(
    private val file: SourceReader,
    /** Liegen Bild und Ton höchstens so weit auseinander, wird der Reihe nach gelesen statt gesprungen (siehe [withinReach]). */
    private val reachBytes: Long = 0,
    private val reachUs: Long = 0,
) : ContainerDemuxer {
    /** Woraus gerade gelesen wird: die Datei, beim Auswerten des Verzeichnisses dessen Kopie im Speicher ([loadMoov]). */
    private var reader = file

    private class Table(
        var track: Track,
        val timescale: Long,
        val offsets: LongArray,
        val sizes: IntArray,
        /** Darstellungszeit (µs), Edit-List eingerechnet. */
        val timesUs: LongArray,
        val keyframes: BooleanArray?,
    ) {
        var next = 0
    }

    private class FragmentTrack(val track: Track, val timescale: Long, val defaultDuration: Long, val defaultSize: Int, val defaultFlags: Int, val shiftUs: Long)

    private class Pending(val offset: Long, val size: Int, val sample: (ByteArray) -> Sample)

    private var movieTimescale = 1000L
    private var durationUs = -1L
    private val tables = ArrayList<Table>()
    private val fragmentTracks = HashMap<Int, FragmentTrack>()
    private var fragmented = false
    /** Fragmentiert: Proben des aktuellen `moof`, nach Dateiposition. */
    private val fragmentQueue = ArrayDeque<Pending>()
    private var nextBoxPosition = 0L
    private var firstFragmentPosition = -1L
    private val fragmentDecodeTime = HashMap<Int, Long>()
    /** sidx: (Zeit µs, Dateiposition) je Abschnitt; [ofVideo]/[startsWithKey] siehe [parseSidx]. */
    private class Segment(val timeUs: Long, val offset: Long, val ofVideo: Boolean, val startsWithKey: Boolean)
    private val segments = ArrayList<Segment>()
    /** Ende des letzten Abschnitts laut sidx, 0 = keiner. */
    private var indexedUs = 0L

    /**
     * Stellen zum Spulen: nur Abschnitte des Bildes, die mit einem Schlüsselbild beginnen. Oft gibt es ein eigenes Verzeichnis
     * für den Ton – dorthin gespult käme erst beim nächsten Schlüsselbild ein Bild. Fehlen die Angaben, zählen alle.
     */
    private val segmentIndex: List<Pair<Long, Long>> by lazy {
        val video = segments.filter { it.ofVideo }.ifEmpty { segments }
        video.filter { it.startsWithKey }.ifEmpty { video }.map { it.timeUs to it.offset }.sortedBy { it.first }
    }

    override fun init(): ContainerDemuxer.Info {
        var moovSeen = false
        var fragmentSeen = false
        var position = 0L
        reader.seek(0)
        while (!reader.atEnd()) {
            reader.seek(position)
            val (type, size, header) = readBoxHeader() ?: break
            val bodyStart = position + header
            val end = if (size == 0L) (reader.length.takeIf { it > 0 } ?: Long.MAX_VALUE) else position + size
            when (type) {
                "moov" -> {
                    reader = loadMoov(bodyStart, end) ?: file
                    try { parseMoov(bodyStart, end) } finally { reader = file }
                    moovSeen = true
                    if (fragmented && firstFragmentPosition < 0) firstFragmentPosition = end
                }
                "sidx" -> parseSidx(bodyStart, end, position)
                "moof" -> {
                    fragmentSeen = true
                    if (firstFragmentPosition < 0) firstFragmentPosition = position
                }
                "mdat" -> if (moovSeen && !fragmented) break
            }
            if (moovSeen && !fragmented && type == "mdat") break
            if (moovSeen && fragmented && firstFragmentPosition >= 0 && type == "moof") break
            if (end == Long.MAX_VALUE || end <= position) break
            position = end
            if (reader.length in 1..position) break
        }
        if (!moovSeen) throw IOException("MP4 ohne Inhaltsverzeichnis")
        // Folgen Fragmente, beschreibt das Verzeichnis nur den Anfang – und seine Dauer auch: Der Film galt dann nach wenigen
        // Sekunden als zu Ende.
        val tablesCoverFilm = tables.isNotEmpty() && !fragmentSeen
        if (fragmented) {
            nextBoxPosition = if (firstFragmentPosition >= 0) firstFragmentPosition else position
            if (fragmentSeen && tables.isNotEmpty() && tablesEndUs() >= durationUs * 9 / 10) durationUs = -1
            if (durationUs <= 0 && indexedUs > 0) durationUs = indexedUs
            if (segments.isEmpty() && !tablesCoverFilm) runCatching { readFragmentIndex() }.onFailure { DnaLog.i(TAG, "Fragmentverzeichnis: ${it.message}") }
        }
        // Folgen Fragmente, nennt das Verzeichnis nur die Einblendungen am Anfang.
        val texts = if (tablesCoverFilm) tables.mapNotNull(::textIndex) else emptyList()
        val tracks = if (fragmented) fragmentTracks.values.map { it.track } else tables.map { it.track }
        return ContainerDemuxer.Info(tracks, durationUs, !fragmented || segments.isNotEmpty() || tablesCoverFilm, texts)
    }

    /** Einblendungen einer Untertitelspur aus ihrer Probentabelle; winzige Proben sind Pausen dazwischen. */
    private fun textIndex(table: Table): TextIndex? {
        val empty = when (table.track.codec) {
            Codec.TX3G -> 2
            Codec.WEBVTT -> 8
            else -> if (table.track.codec.kind == Kind.TEXT) 0 else return null
        }
        val shown = table.timesUs.indices.filter { table.sizes[it] > empty }
        if (!fragmented && TextIndex.signsOnly(shown.size, durationUs)) table.track = table.track.asForced()
        // Jede Probe steht bis zur nächsten (oder bis zur Pause dahinter).
        val times = table.timesUs
        return TextIndex.of(
            table.track, LongArray(shown.size) { times[shown[it]] },
            LongArray(shown.size) { i -> times.getOrNull(shown[i] + 1)?.let { it - times[shown[i]] } ?: 0L }, durationUs,
        )
    }

    /**
     * Auch „fragmentierte“ Dateien (mvex) können ein gefülltes Inhaltsverzeichnis haben: den Anfang des Films (ffmpeg mit
     * frag_keyframe) oder den ganzen. Erst das Verzeichnis, dann die Fragmente – früher fehlten diese Bilder.
     */
    override fun read(): Sample? = readTable() ?: if (fragmented) readFragmented() else null

    private fun tablesEndUs(): Long = tables.maxOfOrNull { it.timesUs.lastOrNull() ?: 0 } ?: 0

    override fun seek(timeUs: Long): Long {
        catchingUp = null
        fragmentQueue.clear()
        nextBoxPosition = firstFragmentPosition.coerceAtLeast(0)
        if (fragmented && (tables.isEmpty() || segmentIndex.isNotEmpty() && timeUs > tablesEndUs())) {
            for (table in tables) table.next = table.offsets.size
            val target = segmentIndex.lastOrNull { it.first <= timeUs } ?: segmentIndex.firstOrNull()
            nextBoxPosition = target?.second ?: firstFragmentPosition.coerceAtLeast(0)
            val startUs = target?.first ?: 0
            // Fragmente ohne eigene Zeit (kein tfdt) zählen ab der letzten weiter: hier neu ansetzen.
            for ((id, ft) in fragmentTracks) fragmentDecodeTime[id] = ((startUs + ft.shiftUs) * ft.timescale / 1_000_000).coerceAtLeast(0)
            return startUs
        }
        val video = tables.firstOrNull { it.track.codec.kind == Kind.VIDEO }
        var keyTime = timeUs
        if (video != null && video.timesUs.isNotEmpty()) {
            var best = 0
            for (i in video.timesUs.indices) {
                val key = video.keyframes?.get(i) ?: true
                if (key && video.timesUs[i] <= timeUs) best = i
                if (video.timesUs[i] > timeUs && key) break
            }
            video.next = best
            keyTime = video.timesUs[best]
        }
        for (table in tables) {
            if (table === video) continue
            // Ab dem ersten Rahmen kurz vor dem Schlüsselbild (Ton läuft dann gleich mit).
            val idx = table.timesUs.indexOfFirst { it >= keyTime - 100_000 }
            table.next = if (idx < 0) table.timesUs.size else idx
        }
        return keyTime
    }

    // ---------------------------------------------------------------- klassisch

    /** Spur, die gerade außer der Reihe aufholt (siehe [nextTable]). */
    private var catchingUp: Table? = null

    /**
     * Nächste Probe: in Dateireihenfolge – solange Bild und Ton dabei zeitlich beieinander bleiben. Schlecht verschachtelte
     * Dateien legen Minuten von Ton (oder allen Ton) vor das Bild oder umgekehrt: In Dateireihenfolge war der Vorrat dann mit
     * einer Spur voll, von der anderen kam nichts – kein Bild. Läuft eine Spur mehr als [INTERLEAVE_MAX_US] voraus, holt die
     * andere an ihrer Stelle in der Datei auf, bis sie ihrerseits [INTERLEAVE_LEAD_US] weiter ist (wenige Sprünge) – außer
     * ihre Stelle ist ohnehin in Reichweite ([withinReach]).
     */
    private fun nextTable(): Table? {
        var byOffset: Table? = null
        var behind: Table? = null
        for (t in tables) {
            if (t.next >= t.offsets.size) continue
            if (byOffset == null || t.offsets[t.next] < byOffset.offsets[byOffset.next]) byOffset = t
            if (t.track.codec.kind != Kind.TEXT && (behind == null || t.timesUs[t.next] < behind.timesUs[behind.next])) behind = t
        }
        val chosen = byOffset ?: return null
        val slow = behind ?: return chosen
        catchingUp?.let { late ->
            val others = tables.filter { it !== late && it.track.codec.kind != Kind.TEXT && it.next < it.offsets.size }
            if (late.next < late.offsets.size && others.any { late.timesUs[late.next] < it.timesUs[it.next] + INTERLEAVE_LEAD_US }) return late
            catchingUp = null
        }
        if (chosen !== slow && chosen.track.codec.kind != Kind.TEXT && chosen.timesUs[chosen.next] - slow.timesUs[slow.next] > INTERLEAVE_MAX_US &&
            !withinReach(chosen, slow)
        ) {
            catchingUp = slow
            return slow
        }
        return chosen
    }

    /**
     * Passt der Versatz zwischen den Spuren in den Vorrat? Dann einfach der Reihe nach weiterlesen. Liegt der Ton etwa durchweg
     * 12 s hinter dem Bild, brauchte jedes einzelne Tonstück einen Sprung über die Bilddaten dazwischen und damit eine neue
     * Anfrage beim Anbieter (gemessen: 73 je Filmminute). Über den Proxy blieben 0,2–0,4 Mbit/s übrig, der Vorrat wuchs nie
     * (Kurzbericht 23.12.: Film sechsmal gestartet, kam nicht ins Laufen).
     */
    private fun withinReach(ahead: Table, late: Table): Boolean {
        val lateUs = late.timesUs[late.next]
        val lateAt = late.offsets[late.next]
        // Was die vorauslaufende Spur seit der Zeit der späten schon gelesen hat und bis zu deren Stelle noch lesen wird.
        val from = firstIndex(ahead.offsets.size) { ahead.timesUs[it] >= lateUs }
        val to = firstIndex(ahead.offsets.size) { ahead.offsets[it] >= lateAt }
        if (from >= ahead.offsets.size) return false
        return lateAt - ahead.offsets[from] <= reachBytes && ahead.timesUs[minOf(to, ahead.offsets.size - 1)] - lateUs <= reachUs
    }

    /** Kleinster Index, ab dem [reached] gilt (aufsteigend sortiert), sonst [size]. */
    private inline fun firstIndex(size: Int, reached: (Int) -> Boolean): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (reached(mid)) high = mid else low = mid + 1
        }
        return low
    }

    private fun readTable(): Sample? {
        val t = nextTable() ?: return null
        val i = t.next++
        reader.seek(t.offsets[i])
        val data = try { reader.readBytes(t.sizes[i]) } catch (e: EOFException) { return null }
        return makeSample(t.track, data, t.timesUs[i], t.keyframes?.get(i) ?: true)
    }

    // ---------------------------------------------------------------- fragmentiert

    private fun readFragmented(): Sample? {
        while (true) {
            fragmentQueue.removeFirstOrNull()?.let { p ->
                reader.seek(p.offset)
                val data = try { reader.readBytes(p.size) } catch (e: EOFException) { return null }
                return p.sample(data)
            }
            if (nextBoxPosition == Long.MAX_VALUE || reader.length in 1..nextBoxPosition) return null
            reader.seek(nextBoxPosition)
            val (type, size, header) = (try { readBoxHeader() } catch (e: EOFException) { null }) ?: return null
            val start = nextBoxPosition
            val end = if (size == 0L) Long.MAX_VALUE else start + size
            if (type == "moof") {
                // Wie beim Verzeichnis am Stück: Die Tabellen darin werden nicht der Reihe nach gebraucht.
                reader = loadMoov(start + header, end) ?: file
                try { parseMoof(start, start + header, end) } finally { reader = file }
            }
            if (end == Long.MAX_VALUE) return null
            nextBoxPosition = end
            if (type == "moof") skipDataBox(end)
        }
    }

    /**
     * Den Kopf des Datenblocks (`mdat`) gleich hinter dem `moof` lesen: Danach geht es hinter ihm weiter. Früher sprang der Leser
     * dafür zurück, nachdem er die Proben schon gelesen hatte – je Fragment eine neue Anfrage beim Anbieter, bei Dateien mit
     * einem Fragment je Bild also eine je Bild (gemessen: 2156 Anfragen für 90 s Film, 0,3 Mbit/s über den Proxy).
     */
    private fun skipDataBox(at: Long) {
        if (fragmentQueue.isEmpty() || reader.length in 1..at) return
        reader.seek(at)
        val (type, size, _) = (try { readBoxHeader() } catch (e: EOFException) { null }) ?: return
        if (type == "mdat") nextBoxPosition = if (size == 0L) Long.MAX_VALUE else at + size
    }

    private fun parseMoof(moofStart: Long, bodyStart: Long, end: Long) {
        val collected = ArrayList<Pending>()
        forEachBox(bodyStart, end) { type, s, e ->
            if (type == "traf") parseTraf(moofStart, s, e, collected)
        }
        collected.sortBy { it.offset }
        fragmentQueue.addAll(collected)
    }

    private fun parseTraf(moofStart: Long, start: Long, end: Long, out: MutableList<Pending>) {
        var trackId = -1
        var baseOffset = moofStart
        var duration = 0L
        var sizeDefault = 0
        var flagsDefault = 0
        var decodeTime = -1L
        val runs = ArrayList<Pair<Long, Long>>()
        forEachBox(start, end) { type, s, e ->
            reader.seek(s)
            when (type) {
                "tfhd" -> {
                    val flags = reader.u32().toInt() and 0xFFFFFF
                    trackId = reader.u32().toInt()
                    val ft = fragmentTracks[trackId]
                    duration = ft?.defaultDuration ?: 0
                    sizeDefault = ft?.defaultSize ?: 0
                    flagsDefault = ft?.defaultFlags ?: 0
                    if (flags and 0x01 != 0) baseOffset = reader.u64()
                    if (flags and 0x02 != 0) reader.u32()
                    if (flags and 0x08 != 0) duration = reader.u32()
                    if (flags and 0x10 != 0) sizeDefault = reader.u32().toInt()
                    if (flags and 0x20 != 0) flagsDefault = reader.u32().toInt()
                }
                "tfdt" -> {
                    val version = reader.u8()
                    reader.u24()
                    decodeTime = if (version == 1) reader.u64() else reader.u32()
                }
                "trun" -> runs += s to e
            }
        }
        val ft = fragmentTracks[trackId] ?: return
        var dts = if (decodeTime >= 0) decodeTime else fragmentDecodeTime[trackId] ?: 0L
        for ((s, e) in runs) {
            reader.seek(s)
            val version = reader.u8()
            val flags = reader.u24()
            val fields = Integer.bitCount(flags and 0xF00)
            val count = if (fields > 0) entries(e, 32 * fields) else minOf(reader.u32(), MAX_RUN).toInt()
            var dataOffset = baseOffset
            if (flags and 0x01 != 0) dataOffset = baseOffset + reader.u32().toInt()
            val firstFlags = if (flags and 0x04 != 0) reader.u32().toInt() else -1
            for (i in 0 until count) {
                val d = if (flags and 0x100 != 0) reader.u32() else duration
                val size = if (flags and 0x200 != 0) reader.u32().toInt() else sizeDefault
                val sFlags = if (flags and 0x400 != 0) reader.u32().toInt() else if (i == 0 && firstFlags >= 0) firstFlags else flagsDefault
                val cts = if (flags and 0x800 != 0) (if (version == 0) reader.u32() else reader.u32().toInt().toLong()) else 0L
                val timeUs = (dts + cts) * 1_000_000 / ft.timescale - ft.shiftUs
                val keyframe = (sFlags and 0x10000) == 0
                val offset = dataOffset
                out += Pending(offset, size) { data -> makeSample(ft.track, data, timeUs, keyframe) }
                dataOffset += size
                dts += d
            }
        }
        fragmentDecodeTime[trackId] = dts
    }

    private fun parseSidx(start: Long, end: Long, boxStart: Long) {
        reader.seek(start)
        val version = reader.u8()
        reader.u24()
        val trackId = reader.u32().toInt()
        val ofVideo = fragmentTracks[trackId]?.track?.codec?.kind == Kind.VIDEO
        val timescale = reader.u32()
        var time = if (version == 0) reader.u32() else reader.u64()
        var offset = end + if (version == 0) reader.u32() else reader.u64()
        reader.u16()
        val count = reader.u16()
        repeat(count) {
            val ref = reader.u32()
            val duration = reader.u32()
            val startsWithKey = reader.u32() ushr 31 == 1L
            if (timescale > 0) segments += Segment(time * 1_000_000 / timescale, offset, ofVideo, startsWithKey)
            offset += ref and 0x7FFFFFFF
            time += duration
        }
        if (timescale > 0) indexedUs = maxOf(indexedUs, time * 1_000_000 / timescale)
    }

    /**
     * Verzeichnis der Fragmente am Dateiende (`mfra`): ohne `sidx` die einzige Angabe, wo welche Stelle liegt und wie lang der
     * Film ist. Früher ließen sich solche Filme weder spulen noch an der letzten Stelle fortsetzen.
     */
    private fun readFragmentIndex() {
        val length = file.length
        if (length < 1024 * 1024) return
        // Die letzten Bytes nennen die Länge des Verzeichnisses. Gleich etwas mehr holen: Meist ist es dann schon dabei.
        val tail = loadMoov(length - INDEX_TAIL, length) ?: return
        tail.seek(length - 12)
        if (String(tail.readBytes(4), Charsets.ISO_8859_1) != "mfro") return
        tail.u32()
        val size = tail.u32()
        val start = length - size
        if (size !in 24..MOOV_IN_MEMORY || start <= 0) return
        reader = if (size <= INDEX_TAIL) tail else loadMoov(start, length) ?: return
        try {
            forEachBox(start, length) { box, bodyStart, end ->
                if (box == "mfra") forEachBox(bodyStart, end) { type, s, e -> if (type == "tfra") parseTfra(s, e) }
            }
        } finally { reader = file }
        val times = segmentIndex.map { it.first }
        // Vom letzten Eintrag fehlt die Länge: so lang wie die übrigen im Mittel.
        if (durationUs <= 0 && times.size > 1) durationUs = times.last() + (times.last() - times.first()) / (times.size - 1)
    }

    private fun parseTfra(start: Long, end: Long) {
        reader.seek(start)
        val version = reader.u8()
        reader.u24()
        val ft = fragmentTracks[reader.u32().toInt()]
        val lengths = reader.u32().toInt()
        val skip = ((lengths shr 4) and 3) + ((lengths shr 2) and 3) + (lengths and 3) + 3
        repeat(entries(end, 8 * (skip + if (version == 1) 16 else 8))) {
            val time = if (version == 1) reader.u64() else reader.u32()
            val offset = if (version == 1) reader.u64() else reader.u32()
            reader.skip(skip.toLong())
            if (ft != null) segments += Segment(time * 1_000_000 / ft.timescale - ft.shiftUs, offset, ft.track.codec.kind == Kind.VIDEO, true)
        }
    }

    // ---------------------------------------------------------------- moov

    /**
     * Verzeichnis am Stück laden. Bei einem Spielfilm ist es mehrere MB groß, und seine Tabellen werden nicht der Reihe nach
     * gebraucht: Jeder Rücksprung darin war eine neue Anfrage beim Anbieter – über den Proxy gut eine halbe Sekunde, je Film
     * sechs- bis achtmal vor dem ersten Bild. Null = zu groß oder abgeschnitten, dann wie bisher direkt aus der Datei.
     */
    private fun loadMoov(start: Long, end: Long): SourceReader? {
        if (end - start !in 1..MOOV_IN_MEMORY) return null
        file.seek(start)
        val data = try { file.readBytes((end - start).toInt()) } catch (e: EOFException) { return null }
        return SourceReader(object : ByteSource {
            override val length = end
            override var position = start
            override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
                if (position !in start until end) return -1
                val n = minOf(len.toLong(), end - position).toInt()
                System.arraycopy(data, (position - start).toInt(), buffer, offset, n)
                position += n
                return n
            }
            override fun seek(position: Long) { this.position = position }
            override fun close() = Unit
        }, 16 * 1024)
    }

    private fun parseMoov(start: Long, end: Long) {
        forEachBox(start, end) { type, s, e ->
            when (type) {
                "mvhd" -> {
                    reader.seek(s)
                    val version = reader.u8()
                    reader.u24()
                    if (version == 1) { reader.u64(); reader.u64() } else { reader.u32(); reader.u32() }
                    movieTimescale = reader.u32().coerceAtLeast(1)
                    val d = if (version == 1) reader.u64() else reader.u32()
                    if (d > 0 && d != 0xFFFFFFFFL) durationUs = d * 1_000_000 / movieTimescale
                }
                "trak" -> runCatching { parseTrak(s, e) }.onFailure { DnaLog.i(TAG, "Spur übersprungen: ${it.message}") }
                "mvex" -> {
                    fragmented = true
                    forEachBox(s, e) { t, ts, _ ->
                        if (t == "trex") {
                            reader.seek(ts)
                            reader.u32()
                            val id = reader.u32().toInt()
                            reader.u32()
                            trex[id] = Triple(reader.u32(), reader.u32().toInt(), reader.u32().toInt())
                        }
                    }
                }
            }
        }
        // Fragmentiert: Spuren mit den trex-Standardwerten.
        if (fragmented) {
            for (p in parsedTracks) {
                val (dur, size, flags) = trex[p.track.id] ?: Triple(0L, 0, 0)
                fragmentTracks[p.track.id] = FragmentTrack(p.track, p.timescale, dur, size, flags, p.shiftUs)
            }
        }
    }

    private val trex = HashMap<Int, Triple<Long, Int, Int>>()

    private class ParsedTrack(val track: Track, val timescale: Long, val shiftUs: Long)

    private val parsedTracks = ArrayList<ParsedTrack>()

    private fun parseTrak(start: Long, end: Long) {
        var trackId = 0
        var timescale = 1L
        var handler = ""
        var language: String? = null
        var editMediaTime = 0L
        /** Leerer Abschnitt am Anfang (Edit-List −1): so viel später beginnt die Spur, in der Zeiteinheit des Films. */
        var editDelay = 0L
        var entry: SampleEntry? = null
        val stbl = HashMap<String, Pair<Long, Long>>()
        forEachBox(start, end) { type, s, e ->
            when (type) {
                "tkhd" -> {
                    reader.seek(s)
                    val version = reader.u8()
                    reader.u24()
                    if (version == 1) { reader.u64(); reader.u64() } else { reader.u32(); reader.u32() }
                    trackId = reader.u32().toInt()
                }
                "edts" -> forEachBox(s, e) { t, es, ee ->
                    if (t == "elst") {
                        reader.seek(es)
                        val version = reader.u8()
                        reader.u24()
                        val count = entries(ee, if (version == 1) 160 else 96)
                        for (i in 0 until count) {
                            val segmentDuration = if (version == 1) reader.u64() else reader.u32()
                            val mediaTime = if (version == 1) reader.u64() else reader.u32().toInt().toLong()
                            reader.u32()
                            // Leerer Abschnitt (-1) am Anfang verschiebt nach hinten; dann zählt der erste Medienbeginn. Die
                            // Verschiebung fehlte bisher: Ton, der so versetzt ist, lief um diesen Betrag zu früh.
                            if (mediaTime >= 0) { editMediaTime = mediaTime; break }
                            editDelay += segmentDuration
                        }
                    }
                }
                "mdia" -> forEachBox(s, e) { t, ms, me ->
                    when (t) {
                        "mdhd" -> {
                            reader.seek(ms)
                            val version = reader.u8()
                            reader.u24()
                            if (version == 1) { reader.u64(); reader.u64() } else { reader.u32(); reader.u32() }
                            timescale = reader.u32().coerceAtLeast(1)
                            if (version == 1) reader.u64() else reader.u32()
                            val packed = reader.u16()
                            language = String(charArrayOf(
                                (((packed shr 10) and 0x1F) + 0x60).toChar(),
                                (((packed shr 5) and 0x1F) + 0x60).toChar(),
                                ((packed and 0x1F) + 0x60).toChar(),
                            ))
                        }
                        "hdlr" -> {
                            reader.seek(ms + 8)
                            handler = String(reader.readBytes(4), Charsets.ISO_8859_1)
                        }
                        "minf" -> forEachBox(ms, me) { mt, mis, mie ->
                            if (mt == "stbl") forEachBox(mis, mie) { st, ss, se -> stbl[st] = ss to se }
                        }
                    }
                }
            }
        }
        val stsd = stbl["stsd"] ?: return
        entry = parseStsd(stsd.first, stsd.second, handler) ?: return
        val lang = normalizeLanguage(language)
        val track = entry.toTrack(trackId, lang) ?: return
        val shiftUs = editMediaTime * 1_000_000 / timescale - editDelay * 1_000_000 / movieTimescale
        parsedTracks += ParsedTrack(track, timescale, shiftUs)
        if (fragmented && stbl["stsz"]?.let { it.second - it.first <= 12 } != false && stbl["stz2"] == null) return
        buildTable(track, timescale, shiftUs, stbl)?.let { tables += it }
    }

    /**
     * Zahl der Einträge einer Tabelle, höchstens so viele, wie bis [end] hineinpassen ([bits] je Eintrag). In einer kaputten Datei
     * steht dort irgendetwas bis vier Milliarden: Der Leser zählte minutenlang oder verlangte mehr Speicher, als das Gerät hat.
     */
    private fun entries(end: Long, bits: Int): Int {
        val n = reader.u32()
        return minOf(n, ((end - reader.position).coerceAtLeast(0) * 8 / bits), MAX_SAMPLES).toInt()
    }

    private fun buildTable(track: Track, timescale: Long, shiftUs: Long, stbl: Map<String, Pair<Long, Long>>): Table? {
        // Größen
        val sizes: IntArray = stbl["stsz"]?.let { (s, e) ->
            reader.seek(s + 4)
            val fixed = reader.u32().toInt()
            // Alle gleich groß: Dann steht nur die Anzahl da, keine Liste.
            if (fixed != 0) reader.u32().let { n -> if (n > MAX_SAMPLES) return null else IntArray(n.toInt()) { fixed } }
            else IntArray(entries(e, 32)) { reader.u32().toInt() }
        } ?: stbl["stz2"]?.let { (s, e) ->
            reader.seek(s + 4)
            reader.u24()
            val fieldSize = reader.u8()
            val count = entries(e, if (fieldSize == 4 || fieldSize == 8) fieldSize else 16)
            var nibble = -1
            IntArray(count) {
                when (fieldSize) {
                    4 -> if (nibble < 0) { val b = reader.u8(); nibble = b and 0x0F; b shr 4 } else nibble.also { nibble = -1 }
                    8 -> reader.u8()
                    else -> reader.u16()
                }
            }
        } ?: return null
        val count = sizes.size
        if (count == 0) return null
        // Abschnitte (chunks)
        val chunkOffsets: LongArray = stbl["stco"]?.let { (s, e) ->
            reader.seek(s + 4)
            LongArray(entries(e, 32)) { reader.u32() }
        } ?: stbl["co64"]?.let { (s, e) ->
            reader.seek(s + 4)
            LongArray(entries(e, 64)) { reader.u64() }
        } ?: return null
        val stsc = stbl["stsc"]?.let { (s, e) ->
            reader.seek(s + 4)
            Array(entries(e, 96)) { longArrayOf(reader.u32(), reader.u32(), reader.u32()) }
        } ?: return null
        val offsets = LongArray(count)
        var sample = 0
        for (i in stsc.indices) {
            val firstChunk = stsc[i][0].toInt() - 1
            val perChunk = stsc[i][1].toInt()
            val lastChunk = if (i + 1 < stsc.size) stsc[i + 1][0].toInt() - 1 else chunkOffsets.size
            for (chunk in firstChunk until lastChunk) {
                if (chunk >= chunkOffsets.size) break
                var offset = chunkOffsets[chunk]
                repeat(minOf(perChunk, count - sample)) {
                    offsets[sample] = offset
                    offset += sizes[sample]
                    sample++
                }
            }
        }
        // Zeiten
        val dts = LongArray(count)
        stbl["stts"]?.let { (s, e) ->
            reader.seek(s + 4)
            var i = 0
            var t = 0L
            repeat(entries(e, 64)) {
                val c = reader.u32()
                val delta = reader.u32()
                repeat(minOf(c, (count - i).toLong()).toInt()) { dts[i++] = t; t += delta }
            }
        }
        val times = LongArray(count)
        val ctts = LongArray(count)
        stbl["ctts"]?.let { (s, e) ->
            reader.seek(s)
            val version = reader.u8()
            reader.u24()
            var i = 0
            repeat(entries(e, 64)) {
                val c = reader.u32()
                val raw = reader.u32()
                val offset = if (version == 1) raw.toInt().toLong() else raw
                repeat(minOf(c, (count - i).toLong()).toInt()) { ctts[i++] = offset }
            }
        }
        for (i in 0 until count) times[i] = (dts[i] + ctts[i]) * 1_000_000 / timescale - shiftUs
        val keyframes: BooleanArray? = stbl["stss"]?.let { (s, e) ->
            reader.seek(s + 4)
            BooleanArray(count).also { k -> repeat(entries(e, 32)) { val idx = reader.u32().toInt() - 1; if (idx in 0 until count) k[idx] = true } }
        }
        if (track.codec.kind == Kind.VIDEO) {
            val end = times.lastOrNull() ?: 0
            if (durationUs <= 0) durationUs = end
        }
        return Table(track, timescale, offsets, sizes, times, keyframes)
    }

    // ---------------------------------------------------------------- stsd

    private class SampleEntry(
        val format: String,
        val handler: String,
        val width: Int,
        val height: Int,
        val channels: Int,
        val sampleRate: Int,
        val boxes: Map<String, ByteArray>,
    ) {
        fun toTrack(id: Int, language: String?): Track? {
            fun video(codec: Codec, csd: List<ByteArray> = emptyList(), nal: Int = 0, w: Int = width, h: Int = height, hdr: Boolean = false) =
                Track(id, codec, language, csd = csd, width = if (w > 0) w else width, height = if (h > 0) h else height, nalLengthSize = nal, hdr = hdr,
                    pixelAspect = boxes["pasp"]?.takeIf { it.size >= 8 }?.let { java.nio.ByteBuffer.wrap(it).let { b -> b.getInt(0).toFloat() / b.getInt(4).coerceAtLeast(1) } } ?: 0f)
            fun audio(codec: Codec, csd: List<ByteArray> = emptyList()) = Track(id, codec, language, csd = csd, sampleRate = sampleRate, channels = channels)
            return when (format) {
                "avc1", "avc3" -> boxes["avcC"]?.let(NalUnits::avcC)?.let { video(Codec.H264, it.csd, it.nalLengthSize, it.width, it.height) }
                "hvc1", "hev1", "dvh1", "dvhe" -> boxes["hvcC"]?.let(NalUnits::hvcC)?.let { video(Codec.HEVC, it.csd, it.nalLengthSize, it.width, it.height) }
                "mp4v" -> when (boxes["esds"]?.let(::esdsObjectType)) {
                    in 0x60..0x65 -> video(Codec.MPEG2_VIDEO)
                    0x6A -> video(Codec.MPEG1_VIDEO)
                    0x6C -> video(Codec.MJPEG)
                    else -> video(Codec.MPEG4_VIDEO, listOfNotNull(boxes["esds"]?.let(::esdsConfig)))
                }
                "vp09" -> video(Codec.VP9)
                "av01" -> video(Codec.AV1, listOfNotNull(boxes["av1C"]))
                "mp4a" -> {
                    val esds = boxes["esds"]
                    when (esds?.let(::esdsObjectType)) {
                        0x6B, 0x69 -> audio(Codec.MPEG_AUDIO)
                        0xA5 -> audio(Codec.AC3)
                        0xA6 -> audio(Codec.EAC3)
                        0xA9, 0xAC -> audio(Codec.DTS)
                        else -> audio(Codec.AAC, listOfNotNull(esds?.let(::esdsConfig)))
                    }
                }
                ".mp3" -> audio(Codec.MPEG_AUDIO)
                "ac-3" -> audio(Codec.AC3)
                "ec-3" -> audio(Codec.EAC3)
                "dtsc", "dtsh", "dtsl", "dtse" -> audio(Codec.DTS)
                "Opus" -> boxes["dOps"]?.let { audio(Codec.OPUS, listOf(opusHead(it, channels, sampleRate), le64(0), le64(80_000_000))) }
                "fLaC" -> boxes["dfLa"]?.let { audio(Codec.FLAC, listOf(byteArrayOf(0x66, 0x4C, 0x61, 0x43) + it.copyOfRange(4, it.size))) }
                "tx3g" -> Track(id, Codec.TX3G, language)
                "wvtt" -> Track(id, Codec.WEBVTT, language)
                else -> null
            }
        }
    }

    private fun parseStsd(start: Long, end: Long, handler: String): SampleEntry? {
        reader.seek(start + 8)
        val entryStart = reader.position
        val (format, size, header) = readBoxHeader() ?: return null
        val body = entryStart + header
        val entryEnd = entryStart + size
        var width = 0
        var height = 0
        var channels = 0
        var rate = 0
        val childStart: Long
        when (handler) {
            "vide" -> {
                reader.seek(body + 24)
                width = reader.u16()
                height = reader.u16()
                childStart = body + 78
            }
            "soun" -> {
                reader.seek(body + 8)
                val version = reader.u16()
                reader.skip(6)
                channels = reader.u16()
                reader.u16()
                reader.u32()
                rate = (reader.u32() shr 16).toInt()
                childStart = body + 28 + when (version) { 1 -> 16; 2 -> 36; else -> 0 }
                if (version == 2) {
                    reader.seek(body + 28 + 4)
                    rate = java.lang.Double.longBitsToDouble(reader.u64()).toInt()
                    channels = reader.u32().toInt()
                }
            }
            else -> childStart = body + if (format == "tx3g") 38 else 8
        }
        val boxes = HashMap<String, ByteArray>()
        if (childStart < entryEnd) forEachBox(childStart, entryEnd) { type, s, e ->
            if (e - s < 4 * 1024 * 1024) {
                reader.seek(s)
                boxes[type] = reader.readBytes((e - s).toInt())
            }
        }
        // Verschlüsselt (encv/enca): echtes Format steht in sinf/frma – nicht abspielbar ohne DRM.
        return SampleEntry(format, handler, width, height, channels, rate, boxes)
    }

    // ---------------------------------------------------------------- Proben

    private fun makeSample(track: Track, data: ByteArray, timeUs: Long, keyframe: Boolean): Sample = when (track.codec) {
        Codec.H264, Codec.HEVC -> {
            val annexB = if (track.nalLengthSize > 0) NalUnits.toAnnexB(data, track.nalLengthSize) else data
            // Fehlt ein Bild im Verzeichnis der Schlüsselbilder (oder ist es leer), zählt der Strom selbst.
            Sample(track, annexB, timeUs, keyframe || NalUnits.isKeyframe(track.codec, annexB))
        }
        Codec.TX3G -> {
            val length = if (data.size >= 2) ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF) else 0
            Sample(track, if (data.size <= 2) ByteArray(0) else data.copyOfRange(2, (2 + length).coerceAtMost(data.size)), timeUs, true)
        }
        Codec.WEBVTT -> Sample(track, webvttText(data).toByteArray(), timeUs, true)
        else -> Sample(track, data, timeUs, keyframe)
    }

    // ---------------------------------------------------------------- Boxen

    private fun readBoxHeader(): Triple<String, Long, Int>? {
        val size32 = try { reader.u32() } catch (e: EOFException) { return null }
        val type = String(reader.readBytes(4), Charsets.ISO_8859_1)
        return when (size32) {
            1L -> Triple(type, reader.u64(), 16)
            else -> Triple(type, size32, 8)
        }
    }

    private inline fun forEachBox(start: Long, end: Long, block: (type: String, bodyStart: Long, end: Long) -> Unit) {
        var position = start
        while (position + 8 <= end) {
            reader.seek(position)
            val (type, size, header) = readBoxHeader() ?: return
            val boxEnd = if (size == 0L) end else position + size
            if (size in 1 until header) return
            val next = boxEnd
            block(type, position + header, boxEnd.coerceAtMost(end))
            if (next <= position) return
            position = next
        }
    }

    companion object {
        private const val TAG = "DnaMp4"
        /** Mehr Bilder oder Tonstücke hat keine Datei (24 h Ton sind 4 Millionen); das Verzeichnis braucht je Stück 36 Byte. */
        private const val MAX_SAMPLES = 5_000_000L
        /** … und so viele in einem einzelnen Fragment, wenn alle gleich groß sind (dann steht nur die Anzahl da). */
        private const val MAX_RUN = 1_000_000L
        /** Größtes Verzeichnis, das im Speicher ausgewertet wird. */
        private const val MOOV_IN_MEMORY = 32L * 1024 * 1024
        /** So viel vom Dateiende auf einmal, um das Verzeichnis der Fragmente zu finden. */
        private const val INDEX_TAIL = 256L * 1024
        /** Läuft eine Spur in Dateireihenfolge so weit voraus, wird die andere vorgezogen. */
        private const val INTERLEAVE_MAX_US = 10_000_000L
        /** … bis sie ihrerseits so weit voraus ist. */
        private const val INTERLEAVE_LEAD_US = 8_000_000L

        fun sniff(head: ByteArray): Boolean {
            if (head.size < 12) return false
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            return type in setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "styp", "moof", "sidx")
        }

        private fun le64(v: Long): ByteArray = ByteArray(8) { ((v shr (8 * it)) and 0xFF).toByte() }

        /** esds: Objekttyp aus dem DecoderConfigDescriptor. */
        private fun esdsObjectType(esds: ByteArray): Int? = descriptor(esds, 0x04)?.let { (at, _) -> esds[at].toInt() and 0xFF }

        /** esds: DecoderSpecificInfo (bei AAC die AudioSpecificConfig). */
        private fun esdsConfig(esds: ByteArray): ByteArray? = descriptor(esds, 0x05)?.let { (at, len) -> esds.copyOfRange(at, at + len) }

        private fun descriptor(esds: ByteArray, wanted: Int): Pair<Int, Int>? {
            var pos = 4 // Version + Flags
            while (pos < esds.size) {
                val tag = esds[pos++].toInt() and 0xFF
                var len = 0
                for (k in 0 until 4) {
                    if (pos >= esds.size) return null
                    val b = esds[pos++].toInt() and 0xFF
                    len = (len shl 7) or (b and 0x7F)
                    if (b and 0x80 == 0) break
                }
                if (tag == wanted) return pos to len.coerceAtMost(esds.size - pos)
                pos += when (tag) {
                    0x03 -> { // ES_Descriptor: Kopf, dann Unterdeskriptoren
                        val flags = esds[pos + 2].toInt() and 0xFF
                        var skip = 3
                        if (flags and 0x80 != 0) skip += 2
                        if (flags and 0x40 != 0) skip += 1 + (esds[pos + skip].toInt() and 0xFF)
                        if (flags and 0x20 != 0) skip += 2
                        skip
                    }
                    0x04 -> 13
                    else -> len
                }
            }
            return null
        }

        /** dOps → OpusHead (wie in Ogg). */
        private fun opusHead(dops: ByteArray, channels: Int, rate: Int): ByteArray {
            val body = dops.copyOfRange(0, dops.size)
            val out = java.io.ByteArrayOutputStream()
            out.write("OpusHead".toByteArray())
            out.write(1)
            out.write(body.getOrElse(1) { channels.toByte() }.toInt())
            // pre-skip, Rate, Gain: in dOps big-endian, in OpusHead little-endian
            val preSkip = ((body.getOrElse(2) { 0 }.toInt() and 0xFF) shl 8) or (body.getOrElse(3) { 0 }.toInt() and 0xFF)
            out.write(preSkip and 0xFF); out.write(preSkip shr 8)
            val r = if (body.size >= 8) ((body[4].toLong() and 0xFF) shl 24) or ((body[5].toLong() and 0xFF) shl 16) or ((body[6].toLong() and 0xFF) shl 8) or (body[7].toLong() and 0xFF) else rate.toLong()
            for (k in 0 until 4) out.write(((r shr (8 * k)) and 0xFF).toInt())
            val gain = if (body.size >= 10) ((body[8].toInt() and 0xFF) shl 8) or (body[9].toInt() and 0xFF) else 0
            out.write(gain and 0xFF); out.write(gain shr 8)
            out.write(body.getOrElse(10) { 0 }.toInt())
            if (body.size > 11) out.write(body, 11, body.size - 11)
            return out.toByteArray()
        }

        /** WebVTT in MP4: Text aus den payl-Boxen der vttc-Einträge. */
        private fun webvttText(data: ByteArray): String {
            val lines = ArrayList<String>()
            var pos = 0
            while (pos + 8 <= data.size) {
                val size = ((data[pos].toInt() and 0xFF) shl 24) or ((data[pos + 1].toInt() and 0xFF) shl 16) or ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
                if (size < 8 || pos + size > data.size) break
                if (type == "vttc") {
                    var inner = pos + 8
                    while (inner + 8 <= pos + size) {
                        val s = ((data[inner].toInt() and 0xFF) shl 24) or ((data[inner + 1].toInt() and 0xFF) shl 16) or ((data[inner + 2].toInt() and 0xFF) shl 8) or (data[inner + 3].toInt() and 0xFF)
                        val t = String(data, inner + 4, 4, Charsets.ISO_8859_1)
                        if (s < 8 || s > pos + size - inner) break
                        if (t == "payl") lines += String(data, inner + 8, s - 8, Charsets.UTF_8)
                        inner += s
                    }
                }
                pos += size
            }
            return lines.joinToString("\n")
        }
    }
}
