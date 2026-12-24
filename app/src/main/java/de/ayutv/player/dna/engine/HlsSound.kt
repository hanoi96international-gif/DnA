package de.ayutv.player.dna.engine

import java.io.IOException

/**
 * Ton einer HLS-Quelle, der in einer eigenen Liste steht (öffentliche Sender, Mediatheken): lädt ihn passend zu den
 * Bild-Abschnitten und reiht ihn der Zeit nach dazwischen, so wie es in einem gemeinsamen Strom wäre. Bis 0.74.3 wurde nur das
 * Bild geladen – der Sender blieb stumm.
 *
 * Liest TS-, fMP4- und reine Ton-Abschnitte (AAC, AC-3, E-AC-3, MP3 mit Zeitstempel im ID3-Kopf). Fehlt Ton, geht das Bild weiter.
 * Nur für den Lese-Thread.
 */
internal class HlsSound(
    private val loader: HlsLoader,
    private val rendition: HlsPlaylist.Rendition,
    private val picture: HlsPlaylist.Segment,
    private val pictureList: HlsPlaylist.Media,
    private val running: () -> Boolean,
) {
    private val queue = ArrayDeque<Sample>()
    private val known = LinkedHashMap<Track, Track>()
    /** Tonspuren, wie sie in [queue] stehen (eigene Nummern, Sprache und Name aus der Übersicht). */
    val tracks: List<Track> get() = known.values.toList()

    /** Zeit des letzten geladenen Rahmens. */
    private var lastUs = NONE
    /** Geholt, aber noch nicht an der Reihe (gehört zur nächsten Uhr). */
    private var waiting: HlsPlaylist.Segment? = null
    private var waited = 0
    private var started = false
    /** Der nächste Abschnitt darf eine neue Uhr mitbringen. */
    private var newClockAllowed = true
    /** Anfang oder neue Uhr: Das Bild gibt vor, ab wann Ton gilt. */
    private var fresh = true
    private var failures = 0
    /** Die Tonliste kam zuletzt nicht mit: nicht bei jedem Abschnitt wieder warten. */
    private var late = false

    private val ts = TsDemuxer(object : TsDemuxer.Output {
        override fun onTracks(tracks: List<Track>) = Unit
        override fun onSample(sample: Sample) = add(sample)
    })
    private var plain: Pair<Track, AudioFramer>? = null

    /** Bis dahin (ms) keinen Ton holen: Der Server dafür hängt, und jedes Warten kostet Vorrat des Bildes. */
    private var quietUntilMs = 0L

    private fun nowMs() = System.nanoTime() / 1_000_000

    /** Ton bis zum Ende von [samples] (dem Bild-Abschnitt mit [durationUs]) laden. */
    fun load(samples: List<Sample>, durationUs: Long) {
        val untilUs = samples.lastOrNull { it.track.codec.kind == Kind.VIDEO }?.timeUs ?: return
        val startMs = nowMs()
        if (quietUntilMs != 0L && startMs < quietUntilMs) return
        loadUntil(untilUs, durationUs)
        val tookMs = nowMs() - startMs
        val behind = lastUs == NONE || distance(lastUs, untilUs) > SLACK_US
        quietUntilMs = if (behind && tookMs > SLOW_MS && running()) nowMs() + minOf(tookMs * 5, QUIET_MAX_MS) else 0
        if (quietUntilMs != 0L) DnaLog.i(TAG, "Ton kommt nicht nach ($tookMs ms gewartet) – Bild erst einmal ohne")
    }

    private fun loadUntil(untilUs: Long, durationUs: Long) {
        var loadedUs = 0L
        while (running() && (lastUs == NONE || distance(lastUs, untilUs) > SLACK_US) && loadedUs <= durationUs + EXTRA_US) {
            val segment = waiting ?: next(durationUs) ?: return
            if (segment.discontinuity && !newClockAllowed && waited < WAIT_SEGMENTS) {
                waiting = segment
                waited++
                return
            }
            waiting = segment
            val askedMs = nowMs()
            val data = try {
                loader.load(segment) to loader.init(segment)
            } catch (e: IOException) {
                if (!running()) return
                DnaLog.i(TAG, "Ton-Abschnitt nicht geladen: ${e.message}")
                if (++failures % TRIES != 0 && nowMs() - askedMs < SLOW_MS) {
                    Thread.sleep(300)
                    continue
                }
                waiting = null
                return
            }
            failures = 0
            waiting = null
            waited = 0
            newClockAllowed = false
            if (segment.discontinuity) {
                ts.reset()
                plain = null
            }
            // Ein kaputter Abschnitt darf das Bild nicht anhalten.
            runCatching { read(data.first, data.second) }.onFailure {
                if (it is InterruptedException) throw it
                DnaLog.i(TAG, "Ton-Abschnitt nicht lesbar: ${it.message}")
            }
            loadedUs += segment.durationUs
        }
    }

    private fun next(durationUs: Long): HlsPlaylist.Segment? {
        if (!started) {
            if (loader.media == null) runCatching { loader.reload() }.onFailure {
                if (running()) DnaLog.i(TAG, "Tonliste nicht geladen: ${it.message}")
                return null
            }
            started = true
            return loader.firstSegmentFor(picture, pictureList)
        }
        val segment = loader.nextSegmentSoon(if (late) 0 else (durationUs / 2_000).coerceIn(0, WAIT_MAX_MS))
        late = segment == null
        return segment
    }

    /** Bild [samples] weitergeben, den Ton der Zeit nach dazwischen. */
    fun merge(samples: List<Sample>, deliver: (Sample) -> Unit) {
        if (samples.isEmpty()) return
        val first = samples.firstOrNull { it.track.codec.kind == Kind.VIDEO } ?: samples.first()
        if (fresh) {
            queue.removeAll { distance(it.timeUs, first.timeUs) > LEAD_US }
            fresh = false
        }
        var newestUs = NONE
        for (sample in samples) {
            // Die erste Probe ist immer ein Bild: An ihr hängt bei Filmen die Stelle in der Liste.
            if (newestUs != NONE) giveUntil(newestUs, deliver)
            deliver(sample)
            if (newestUs == NONE || distance(newestUs, sample.timeUs) > 0) newestUs = sample.timeUs
        }
        giveUntil(newestUs, deliver)
    }

    private fun giveUntil(timeUs: Long, deliver: (Sample) -> Unit) {
        while (queue.isNotEmpty() && distance(queue.first().timeUs, timeUs) >= 0) deliver(queue.removeFirst())
    }

    /** Alles, was noch da ist (vor einer neuen Uhr und am Ende). */
    fun rest(deliver: (Sample) -> Unit) {
        if (!fresh) while (queue.isNotEmpty()) deliver(queue.removeFirst())
        queue.clear()
    }

    /** Das Bild beginnt mit einer neuen Uhr: der Ton auch. */
    fun newClock() {
        queue.clear()
        known.clear()
        lastUs = NONE
        fresh = true
        newClockAllowed = true
        waited = 0
        if (started && waiting == null) loader.skipToDiscontinuity()
    }

    private fun read(data: ByteArray, init: ByteArray?) {
        when {
            init != null || Mp4Demuxer.sniff(data) -> {
                val demuxer = Mp4Demuxer(SourceReader(ArrayByteSource((init ?: ByteArray(0)) + data)))
                demuxer.init()
                while (true) add(demuxer.read() ?: break)
            }
            data.isNotEmpty() && data[0] == TS_SYNC && (data.size <= TS_PACKET || data[TS_PACKET] == TS_SYNC) -> ts.feed(data, 0, data.size)
            else -> readPlain(data)
        }
    }

    /** Reiner Ton: vorn ein ID3-Kopf mit der Zeit auf der Uhr des Bildes, dahinter Rahmen an Rahmen. */
    private fun readPlain(data: ByteArray) {
        var at = 0
        var timeUs = TsDemuxer.NO_TIME
        while (data.size >= at + 10 && data[at] == 'I'.code.toByte() && data[at + 1] == 'D'.code.toByte() && data[at + 2] == '3'.code.toByte()) {
            val size = (6..9).fold(0) { sum, i -> (sum shl 7) or (data[at + i].toInt() and 0x7F) }
            val end = minOf(at + 10 + size, data.size)
            timeStamp(data, at + 10, end)?.let { timeUs = it }
            at = end
        }
        val codec = plainCodec(data, at) ?: return DnaLog.i(TAG, "Ton-Abschnitt in unbekanntem Format")
        val (track, framer) = plain?.takeIf { it.first.codec == codec } ?: Track(1, codec, null).let { it to AudioFramer(it) }.also { plain = it }
        framer.frames(data.copyOfRange(at, data.size), timeUs) { frame, time, format -> add(Sample(track, frame, time, true, format)) }
    }

    private fun timeStamp(data: ByteArray, from: Int, to: Int): Long? {
        val at = (from..to - STAMP_OWNER.size - 8).firstOrNull { i -> STAMP_OWNER.indices.all { data[i + it] == STAMP_OWNER[it] } } ?: return null
        val stamp = (0 until 8).fold(0L) { sum, i -> (sum shl 8) or (data[at + STAMP_OWNER.size + i].toLong() and 0xFF) }
        return (stamp and 0x1_FFFF_FFFFL) * 100 / 9
    }

    private fun plainCodec(data: ByteArray, at: Int): Codec? {
        if (data.size < at + 6) return null
        val a = data[at].toInt() and 0xFF
        val b = data[at + 1].toInt() and 0xFF
        return when {
            a == 0x0B && b == 0x77 -> if ((data[at + 5].toInt() and 0xFF) shr 3 > 10) Codec.EAC3 else Codec.AC3
            a == 0xFF && b and 0xF6 == 0xF0 -> Codec.AAC_ADTS
            a == 0xFF && b and 0xE0 == 0xE0 -> Codec.MPEG_AUDIO
            else -> null
        }
    }

    private fun add(sample: Sample) {
        val t = sample.track
        if (t.codec.kind != Kind.AUDIO) return
        val track = known.getOrPut(t) {
            Track(FIRST_ID + t.id, t.codec, rendition.language ?: t.language, rendition.name ?: t.label, t.csd, sampleRate = t.sampleRate,
                channels = t.channels, isDefault = rendition.isDefault, extra = t.extra)
        }
        queue.addLast(Sample(track, sample.data, sample.timeUs, sample.keyframe, sample.audio, sample.durationUs))
        lastUs = sample.timeUs
    }

    /** Von [fromUs] bis [toUs], auch über das Ende der 33-Bit-Uhr hinweg. */
    private fun distance(fromUs: Long, toUs: Long): Long {
        val d = toUs - fromUs
        return if (d > CLOCK_US / 2) d - CLOCK_US else if (d < -CLOCK_US / 2) d + CLOCK_US else d
    }

    private companion object {
        const val TAG = "DnaHls"
        const val NONE = Long.MIN_VALUE
        /** Über allen Nummern im Bild-Strom (PID höchstens 8191). */
        const val FIRST_ID = 0x10000
        /** So viel darf am Ende fehlen: Der letzte Rahmen eines Abschnitts kommt erst mit dem nächsten heraus. */
        const val SLACK_US = 500_000L
        /** So weit vor dem ersten Bild darf der Ton beginnen. */
        const val LEAD_US = 200_000L
        /** Je Bild-Abschnitt höchstens so viel mehr Ton laden, wie das Bild lang ist (Uhren, die nicht zusammenpassen). */
        const val EXTRA_US = 10_000_000L
        const val WAIT_MAX_MS = 3_000L
        /** So viele Bild-Abschnitte lang wartet der Ton auf die neue Uhr, die er schon angekündigt hat. */
        const val WAIT_SEGMENTS = 3
        const val TRIES = 3
        /** So lange (ms) darf der Ton das Bild höchstens aufhalten, ohne dass er danach eine Weile ausgesetzt wird. */
        const val SLOW_MS = 4_000L
        const val QUIET_MAX_MS = 60_000L
        const val CLOCK_US = (1L shl 33) * 100 / 9
        const val TS_SYNC: Byte = 0x47
        const val TS_PACKET = 188
        val STAMP_OWNER = "com.apple.streaming.transportStreamTimestamp\u0000".toByteArray(Charsets.ISO_8859_1)
    }
}
