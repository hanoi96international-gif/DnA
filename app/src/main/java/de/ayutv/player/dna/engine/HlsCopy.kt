package de.ayutv.player.dna.engine

import de.ayutv.player.TsContinuity
import okhttp3.OkHttpClient
import java.io.IOException

/**
 * Schreibt einen HLS-Sender oder -Film als fortlaufenden MPEG-TS (Aufnahmen und Downloads, Fernseher-App und Windows).
 *
 * Kommen die Teile als TS mit Bild und Ton, gehen sie unverändert durch (entschlüsselt), mit allen Tonspuren und Untertiteln.
 * Sonst (fMP4, Ton in eigenen Teilen) setzt [TsWriter] Bild und Ton zusammen. Springt die Uhr des Senders, läuft sie in der Datei
 * weiter ([TsContinuity]). Nur für einen Thread.
 */
class HlsCopy(
    private val http: OkHttpClient,
    private val userAgent: String?,
    private val continuity: TsContinuity = TsContinuity(),
    private val maxHeight: Int = 2160,
    private val audioLanguage: () -> String? = { java.util.Locale.getDefault().language },
    /** Weitermachen? Wird oft gefragt, auch während des Wartens auf den nächsten Teil. */
    private val running: () -> Boolean,
) {
    /** Nummer des letzten Teils, der ganz geschrieben ist (-1 = noch keiner). Für Downloads, die später weitergehen. */
    var position = -1L

    /** Anteil des Films, der geschrieben ist (0..1); Live-Sender: 0. */
    var progress = 0f
        private set

    /** Der Film ist ganz geschrieben (oder der Sender hat seine Sendung beendet). */
    var finished = false
        private set

    @Volatile private var loader: HlsLoader? = null
    private var joint: Joint? = null
    private var following: HlsPlaylist.Segment? = null
    private var writer: TsWriter? = null
    /** Zeit des letzten geschriebenen Tons je Spur, über alle Verbindungen hinweg. */
    private val soundUs = HashMap<Track, Long>()
    private var out: (ByteArray, Int, Int) -> Unit = { _, _, _ -> }
    private val write: (ByteArray, Int, Int) -> Unit = { b, o, l -> continuity.process(b, o, l, out) }

    /** Laufende Anfrage abbrechen (von einem anderen Thread aus). */
    fun abort() {
        loader?.abort()
    }

    /**
     * Adresse öffnen; alles Weitere geht an [out]. Nach einer Störung ([IOException] hier oder in [step]) noch einmal aufrufen: Die
     * Adressen der Teile können abgelaufen sein. Es geht beim nächsten Teil weiter, nichts steht doppelt da.
     */
    fun open(url: String, out: (ByteArray, Int, Int) -> Unit) {
        this.out = out
        finished = false
        val l = HlsLoader(http, userAgent, running, maxHeight, 0, audioLanguage)
        loader = l
        l.open(url)
        if (l.media?.segments.isNullOrEmpty()) throw IOException("Sender liefert nichts")
        joint = Joint(l)
        following = null
        if (position < 0) following = l.firstSegment(0) else l.resumeAfter(position)
    }

    /** Den nächsten Teil schreiben. false = Ende ([finished]) oder [running] sagt nein. */
    fun step(): Boolean {
        val l = loader ?: return false
        try {
            val segment = following ?: next(l)
            following = null
            if (segment == null || !running()) {
                if (segment == null && running()) {
                    finished = true
                    joint?.end()
                }
                return false
            }
            load(l, segment)?.let { (data, init) -> joint?.add(segment, data, init) }
            position = segment.sequence
            if (!l.live) l.media?.let { m -> if (m.durationUs > 0) progress = ((segment.startUs + segment.durationUs).toFloat() / m.durationUs).coerceIn(0f, 1f) }
            return true
        } catch (e: IOException) {
            if (!running()) return false
            throw e
        }
    }

    /** Verbindung zu Ende (vor dem nächsten [open] oder ganz): Zurückgehaltenes schreiben. */
    fun close() {
        // Das letzte Bild wartet im Leser noch auf das nächste: Es gehört zum fertigen Teil.
        if (!finished) joint?.interrupted()
        loader = null
        joint = null
        continuity.flush(out)
    }

    /** Nächster Teil; Live wird gewartet, bis es einen gibt. Null = Ende. Liefert der Sender lange nichts Neues, eine [IOException]. */
    private fun next(loader: HlsLoader): HlsPlaylist.Segment? {
        val started = System.nanoTime()
        while (running()) {
            loader.nextSegmentSoon(1_000)?.let { return it }
            if (!loader.live) return null
            if (loader.listFailures >= LIST_TRIES) throw IOException("Liste des Senders nicht mehr erreichbar")
            val waitedUs = (System.nanoTime() - started) / 1_000
            if (waitedUs > maxOf(STALLED_US, (loader.media?.targetDurationUs ?: 0) * 4)) throw IOException("Sender liefert nichts Neues")
        }
        return null
    }

    /** Teil laden. Live fehlt manchmal einer beim Anbieter: null = auslassen. */
    private fun load(loader: HlsLoader, segment: HlsPlaylist.Segment): Pair<ByteArray, ByteArray?>? {
        var failures = 0
        while (true) {
            try {
                return loader.load(segment) to loader.init(segment)
            } catch (e: SenderCheck.Substitute) {
                throw e
            } catch (e: IOException) {
                if (!running()) throw e
                failures++
                if (loader.live && failures == 2 && GONE.any { it in e.message.orEmpty() }) {
                    DnaLog.i(TAG, "Teil fehlt beim Anbieter (${e.message}) – ausgelassen")
                    return null
                }
                if (failures > SEGMENT_TRIES) throw e
                Thread.sleep(500L * failures)
            } catch (e: java.security.GeneralSecurityException) {
                throw IOException("Teil lässt sich nicht entschlüsseln", e)
            }
        }
    }

    /** Teile einer Verbindung zusammensetzen. */
    private inner class Joint(private val loader: HlsLoader) {
        private var direct: Boolean? = null
        private var sound: HlsSound? = null
        private var pictureTracks: List<Track> = emptyList()
        private val collected = ArrayList<Sample>()
        private val ts = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) { pictureTracks = tracks }
            override fun onSample(sample: Sample) { collected += sample }
        })

        fun add(segment: HlsPlaylist.Segment, data: ByteArray, init: ByteArray?) {
            val isTs = init == null && data.size >= PACKET && data[0] == SYNC && (data.size < 2 * PACKET || data[PACKET] == SYNC)
            if (direct == null) direct = isTs && (loader.audio == null || hasSound(data))
            if (direct == true && isTs) {
                write(data, 0, data.size / PACKET * PACKET)
                return
            }
            if (!isTs && init == null && !Mp4Demuxer.sniff(data)) throw IOException("Teil in unbekanntem Format")
            if (sound == null) sound = loader.audio?.let { list ->
                HlsSound(list, loader.audioRendition ?: return@let null, segment, loader.media ?: return@let null) { running() }
            }
            if (segment.discontinuity) {
                sound?.rest(::put)
                sound?.newClock()
                ts.reset()
            }
            if (isTs) ts.feed(data, 0, data.size) else {
                val demuxer = Mp4Demuxer(SourceReader(ArrayByteSource((init ?: ByteArray(0)) + data)))
                pictureTracks = demuxer.init().tracks
                while (true) collected += demuxer.read() ?: break
            }
            passOn(segment.durationUs)
        }

        private fun hasSound(data: ByteArray): Boolean {
            var found = false
            val probe = TsDemuxer(object : TsDemuxer.Output {
                override fun onTracks(tracks: List<Track>) { if (tracks.any { it.codec.kind == Kind.AUDIO }) found = true }
                override fun onSample(sample: Sample) = Unit
            })
            probe.feed(data, 0, data.size)
            return found
        }

        private fun passOn(durationUs: Long) {
            val own = sound
            own?.load(collected, durationUs)
            val all = pictureTracks + own?.tracks.orEmpty()
            if (all.isEmpty()) return
            val w = writer ?: TsWriter(write).also { writer = it }
            w.tracks(all)
            if (own != null) own.merge(collected, ::put) else collected.forEach(::put)
            collected.clear()
        }

        private fun put(sample: Sample) {
            if (sample.track.codec.kind == Kind.AUDIO) {
                // Nach dem erneuten Öffnen beginnt der Ton etwas vor dem Bild: Was davon schon in der Datei steht, nicht noch einmal.
                val last = soundUs[sample.track]
                if (last != null && sample.timeUs <= last && last - sample.timeUs < OVERLAP_US) return
                soundUs[sample.track] = sample.timeUs
            }
            writer?.write(sample)
        }

        fun end() {
            if (direct == true) return
            ts.flush()
            passOn(0)
            sound?.rest(::put)
        }

        /** Verbindung weg: Bilder aus dem letzten Teil ausgeben, ohne noch etwas zu laden. */
        fun interrupted() {
            if (direct != false) return
            ts.flush()
            writer?.let { w -> sound?.merge(collected, ::put) ?: collected.forEach(w::write) }
            collected.clear()
        }
    }

    companion object {
        private const val TAG = "DnaHls"
        private const val PACKET = 188
        private const val SYNC: Byte = 0x47
        private const val LIST_TRIES = 5
        private const val SEGMENT_TRIES = 4
        /** Kommt so lange kein neuer Teil, hängt der Sender: neu öffnen. */
        private const val STALLED_US = 45_000_000L
        private const val OVERLAP_US = 1_000_000L
        private val GONE = listOf("HTTP 404", "HTTP 410")

        /** Beginnt so eine HLS-Liste (statt der Daten selbst)? */
        fun isList(data: ByteArray, length: Int): Boolean {
            val mark = "#EXTM3U"
            val at = if (length > 3 && data[0] == 0xEF.toByte()) 3 else 0
            return length >= at + mark.length && mark.indices.all { data[at + it] == mark[it].code.toByte() }
        }
    }
}
