package de.ayutv.player.dna.engine

import de.ayutv.data.parse.EventNames
import de.ayutv.data.parse.M3uParser
import de.ayutv.data.parse.OpenSubtitlesParsing
import de.ayutv.data.parse.Srt
import de.ayutv.data.parse.XmltvParser
import de.ayutv.data.parse.XtreamParsing
import de.ayutv.player.HevcSps
import org.junit.Assert.assertEquals
import org.junit.Test
import org.kxml2.io.KXmlParser
import java.io.IOException
import java.util.Random

/**
 * Was vom Anbieter kommt, kann kaputt sein: abgeschnitten, verdreht, mit Zahlen, die nicht stimmen. Kein Leser darf dabei hängen,
 * den Speicher füllen oder etwas anderes werfen als einen Lesefehler (den die Aufrufer als „Datei unlesbar“ behandeln).
 * [ROUNDS] Runden je Leser; für eine längere Suche mit -Dbroken.rounds=… starten.
 */
class BrokenDataTest {
    private val rounds = System.getProperty("broken.rounds")?.toIntOrNull() ?: ROUNDS
    private val problems = java.util.concurrent.ConcurrentSkipListMap<String, String>()

    private fun resource(name: String) = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    /** Verdrehen: einzelne Bytes, auffällige Zahlen, abschneiden, Stücke löschen, verdoppeln, tauschen. */
    private fun broken(clean: ByteArray, r: Random, head: Int): ByteArray {
        var d = clean.copyOf()
        repeat(1 + r.nextInt(4)) {
            if (d.size < 16) return d
            // Meist im Kopf: Dort stehen Längen, Zähler und Formate.
            val at = if (r.nextInt(3) > 0) r.nextInt(minOf(head, d.size - 8)) else r.nextInt(d.size - 8)
            when (r.nextInt(8)) {
                0, 1 -> d[at] = r.nextInt(256).toByte()
                2 -> d[at] = (d[at].toInt() xor (1 shl r.nextInt(8))).toByte()
                3 -> { val v = NASTY[r.nextInt(NASTY.size)]; for (i in 0..3) d[at + i] = (v shr (24 - 8 * i)).toByte() }
                4 -> { val v = NASTY[r.nextInt(NASTY.size)]; for (i in 0..3) d[at + i] = (v shr (8 * i)).toByte() }
                5 -> d = d.copyOf(at + 1)
                6 -> { val n = r.nextInt(minOf(2_000, d.size - at)); d = d.copyOf(at) + d.copyOfRange(at + n, d.size) }
                else -> { val n = r.nextInt(minOf(2_000, d.size - at)); d = d.copyOf(at + n) + d.copyOfRange(at, d.size) }
            }
        }
        return d
    }

    /** Ein Versuch auf einem eigenen Thread: Hängt er, steht im Ergebnis, wo. */
    private fun attempt(worker: Worker, what: String, seed: Long, block: () -> Unit) {
        val (error, stuck) = worker.run(block)
        fun places(trace: Array<StackTraceElement>) = trace.filter { it.className.startsWith("de.ayutv") && "BrokenDataTest" !in it.className }.take(4)
            .joinToString(" < ") { "${it.fileName}:${it.lineNumber}" }
        if (stuck != null) problems.putIfAbsent("$what: hängt ${places(stuck)}", "seed $seed")
        val reported = error is IOException || error is org.xmlpull.v1.XmlPullParserException || error is kotlinx.serialization.SerializationException
        if (error != null && !reported) problems.putIfAbsent("$what: ${error.javaClass.simpleName} ${places(error.stackTrace)}", "${error.message} (seed $seed)")
    }

    private class Worker {
        private fun executor() = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        private var pool = executor()
        fun run(block: () -> Unit): Pair<Throwable?, Array<StackTraceElement>?> {
            var thread: Thread? = null
            val job = pool.submit { thread = Thread.currentThread(); block() }
            return try {
                job.get(SLOW_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                null to null
            } catch (e: java.util.concurrent.ExecutionException) {
                e.cause to null
            } catch (_: java.util.concurrent.TimeoutException) {
                val trace = thread?.stackTrace ?: emptyArray()
                pool = executor()
                null to trace
            }
        }
    }

    private fun run(what: String, clean: ByteArray, head: Int = 2_000, count: Int = rounds, read: (ByteArray, Random) -> Unit) {
        val worker = Worker()
        for (i in 0 until count) {
            val seed = what.hashCode() * 31L + i
            val r = Random(seed)
            val data = broken(clean, r, head)
            attempt(worker, what, seed) { read(data, r) }
            if (problems.keys.count { it.startsWith("$what: hängt") } >= 3) return
        }
    }

    private fun check() = assertEquals("", problems.entries.joinToString("\n") { "${it.key}: ${it.value}" })

    @Test(timeout = 60_000)
    fun films() {
        listOf("h264_aac_srt.mkv", "hevc_ac3.mkv", "vp9_opus.webm", "h264_10bit.mkv", "h264_aac_tx3g.mp4", "faststart.mp4", "frag.mp4", "hybrid_frag.mp4",
            "film_div3.avi", "film_divx.avi", "film_h264.avi").parallelStream().forEach { name ->
            run(name, resource(name)) { data, r ->
                val reader = SourceReader(ArrayByteSource(data), bufferSize = 4096)
                val d = when { name.endsWith("mp4") -> Mp4Demuxer(reader); name.endsWith("avi") -> AviDemuxer(reader); else -> MkvDemuxer(reader) }
                val info = d.init()
                var n = 0
                while (n++ < 400) d.read()?.also { if (it.keyframe) VideoConfig.forTrack(it.track, it.data) } ?: break
                if (info.seekable) repeat(3) {
                    d.seek(r.nextInt(4_000_000).toLong())
                    var k = 0
                    while (k++ < 30) d.read() ?: break
                }
            }
        }
        check()
    }

    @Test(timeout = 60_000)
    fun liveTv() {
        listOf("h264_aac.ts", "h264_latm.ts", "h264_eac3.ts", "h264_mp2.ts", "hevc10_ac3.ts", "h264_dvbsub.ts", "two_audio.ts").parallelStream().forEach { name ->
            run(name, resource(name).let { it.copyOf(minOf(it.size, 188 * 1_500)) }, head = 188 * 60) { data, r ->
                val out = object : TsDemuxer.Output {
                    override fun onTracks(tracks: List<Track>) = Unit
                    override fun onSample(sample: Sample) {
                        if (sample.keyframe && sample.track.codec.kind == Kind.VIDEO) {
                            VideoConfig.forTrack(sample.track, sample.data)
                            VideoConfig.pixelAspect(sample.track, sample.data)
                        }
                    }
                }
                val d = TsDemuxer(out)
                var at = 0
                while (at < data.size) { val n = minOf(1 + r.nextInt(30_000), data.size - at); d.feed(data, at, n); at += n }
                d.flush()
            }
        }
        check()
    }

    /** Die Einstellungen des Bildes (SPS), wie sie im Strom stehen: Falsche Angaben dürfen höchstens „unbekannt“ ergeben. */
    @Test(timeout = 60_000)
    fun pictureSetup() {
        val keys = ArrayList<Pair<Codec, ByteArray>>()
        for (name in listOf("h264_aac.ts", "hevc10_ac3.ts")) TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { if (sample.keyframe && sample.track.codec.kind == Kind.VIDEO && keys.none { it.first == sample.track.codec }) keys += sample.track.codec to sample.data.copyOf(minOf(600, sample.data.size)) }
        }).run { feed(resource(name)); flush() }
        assertEquals(listOf(Codec.H264, Codec.HEVC), keys.map { it.first })
        for ((codec, key) in keys) run("SPS $codec", key, head = 120, count = rounds * 20) { data, _ ->
            VideoConfig.from(codec, data)
            VideoConfig.parameterSets(codec, data)
            HevcSps.find(data)
        }
        check()
    }

    @Test(timeout = 60_000)
    fun subtitlesAndText() {
        val pes = ArrayList<ByteArray>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { if (sample.track.codec == Codec.DVBSUB) pes += sample.data }
        }).run { feed(resource("h264_dvbsub.ts")); flush() }
        for ((k, sample) in pes.sortedByDescending { it.size }.take(3).withIndex()) run("DVB $k", sample, head = 200, count = rounds * 5) { data, _ ->
            DvbSubtitleDecoder(1, 1).apply { decodeImages(data); decodeImages(sample); decodeImages(data) }
        }
        // Kopf, Palette, Objekt, Ende – wie auf einer Blu-ray.
        val pgs = pgs()
        run("PGS", pgs, head = pgs.size, count = rounds * 5) { data, _ -> PgsDecoder().apply { decodeImages(data); decodeImages(data) } }
        val r = Random(5)
        val text = Worker()
        for (i in 0 until rounds * 5) attempt(text, "Videotext", i.toLong()) { TeletextDecoder(0x150, "de").decode(ByteArray(r.nextInt(400)).also(r::nextBytes)) }
        val teletext = byteArrayOf(0x10) + List(4) { byteArrayOf(0x02, 0x2C) + ByteArray(44).also(r::nextBytes) }.reduce { a, b -> a + b }
        run("Videotext Zeilen", teletext, head = teletext.size, count = rounds * 5) { data, _ -> TeletextDecoder(0x150, "de").decode(data) }
        val srt = "1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>Hallo</i> {\\an8}Welt\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\nZweite\r\nZeile\r\n".repeat(20)
        run("SRT", srt.toByteArray(), count = rounds * 5) { data, _ -> val s = String(data); Srt.parse(s).also(Srt::write); OpenSubtitlesParsing.lastCueEndMs(s) }
        check()
    }

    private fun pgs(): ByteArray {
        fun part(type: Int, vararg body: Int) = byteArrayOf(type.toByte(), (body.size shr 8).toByte(), body.size.toByte()) + ByteArray(body.size) { body[it].toByte() }
        return part(0x16, 7, 128, 4, 56, 16, 0, 1, 128, 0, 0, 1, 0, 1, 0, 0, 0, 100, 0, 200) + part(0x17, 1, 0, 0, 100, 0, 200, 0, 8, 0, 2) +
            part(0x14, 0, 0, 1, 235, 128, 128, 255, 2, 16, 128, 128, 255) +
            part(0x15, 0, 1, 0, 192, 0, 0, 14, 0, 8, 0, 2, 0, 136, 1, 0, 0, 1, 1, 2, 2, 0, 0) + part(0x80)
    }

    /** Listen und Programm des Anbieters. */
    @Test(timeout = 60_000)
    fun listsAndGuide() {
        val m3u = buildString {
            append("#EXTM3U url-tvg=\"http://localhost/epg.xml.gz\" x-tvg-url='http://localhost/b'\n")
            repeat(30) { append("#EXTINF:-1 tvg-id=\"s$it.de\" tvg-logo=\"http://localhost/$it.png\" group-title=\"DE | Sport\" catchup=\"shift\" catchup-days=\"7\",DE: Sender $it HD 14:30 24.12.\n#EXTVLCOPT:http-user-agent=X\nhttp://localhost/$it.ts\n") }
        }
        run("M3U", m3u.toByteArray(), count = rounds * 5) { data, _ ->
            M3uParser.parse(data.inputStream().bufferedReader()) { e -> EventNames.parse(e.name, 1_766_000_000_000); EventNames.baseKey(e.name) }
        }
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv><channel id=\"a\"><display-name>A</display-name><icon src=\"http://localhost/a.png\"/></channel>" +
            "<programme start=\"20261224180000 +0100\" stop=\"20261224190000 +0100\" channel=\"a\"><title lang=\"de\">Film &amp; mehr</title><sub-title>X</sub-title><desc>Text</desc><category>Sport</category><date>2020</date><live/></programme>".repeat(20) + "</tv>"
        run("XMLTV", xml.toByteArray(), count = rounds * 5) { data, _ -> XmltvParser(KXmlParser()).parse(data.inputStream(), wanted = { _, _, _ -> true }) { } }
        val live = "[" + List(20) { "{\"num\":$it,\"name\":\"DE: Sender $it\",\"stream_id\":$it,\"stream_icon\":null,\"epg_channel_id\":\"a\",\"category_id\":\"3\",\"tv_archive\":1,\"tv_archive_duration\":\"7\",\"rating\":\"7.5\",\"added\":\"1700000000\",\"series_id\":$it,\"container_extension\":\"mkv\"}" }.joinToString(",") + "]"
        val episodes = "{\"info\":{\"name\":\"X\",\"duration\":\"01:32:00\",\"rating\":7.1,\"backdrop_path\":[\"http://localhost/a\"]},\"movie_data\":{\"stream_id\":5},\"user_info\":{\"auth\":1,\"exp_date\":\"1800000000\",\"max_connections\":\"1\"},\"server_info\":{\"timezone\":\"Europe/Berlin\"}," +
            "\"episodes\":{\"1\":[{\"id\":\"77\",\"episode_num\":1,\"title\":\"A\",\"container_extension\":\"mkv\",\"info\":{\"duration_secs\":3000,\"plot\":\"P\"}}],\"2\":[{\"id\":78,\"episode_num\":\"2\"}]}}"
        run("Xtream Listen", live.toByteArray(), count = rounds * 5) { data, _ ->
            XtreamParsing.liveStreams(data.inputStream()) { }
            XtreamParsing.vodStreams(data.inputStream()) { }
            XtreamParsing.series(data.inputStream()) { }
            XtreamParsing.categories(data.inputStream())
        }
        run("Xtream Angaben", episodes.toByteArray(), count = rounds * 5) { data, _ ->
            XtreamParsing.account(data.inputStream())
            XtreamParsing.movieInfo(data.inputStream())
            XtreamParsing.episodes(data.inputStream())
        }
        val hls = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:100\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0x0000000000000000000000000000000F\n#EXT-X-MAP:URI=\"i.mp4\",BYTERANGE=\"800@0\"\n" +
            List(10) { "#EXTINF:6.0,\n#EXT-X-BYTERANGE:1000@$it\nseg$it.ts\n" }.joinToString("") + "#EXT-X-DISCONTINUITY\n#EXT-X-ENDLIST\n"
        val master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",LANGUAGE=\"de\",NAME=\"Deutsch\",DEFAULT=YES,URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401e\",AUDIO=\"a\"\nlow.m3u8\n"
        run("HLS", hls.toByteArray(), count = rounds * 5) { data, _ -> HlsPlaylist.parseMedia(String(data), "http://localhost/x/index.m3u8") }
        run("HLS Auswahl", master.toByteArray(), count = rounds * 5) { data, _ -> HlsPlaylist.parseMaster(String(data), "http://localhost/x/index.m3u8") }
        check()
    }

    companion object {
        private const val ROUNDS = 40
        private const val SLOW_MS = 4_000L
        private val NASTY = intArrayOf(-1, 0, 1, Int.MAX_VALUE, Int.MIN_VALUE, 0x7FFFFFF0, 0x00FFFFFF, 0x10000000, 0x40000001, 0x0000FFFF)
    }
}
