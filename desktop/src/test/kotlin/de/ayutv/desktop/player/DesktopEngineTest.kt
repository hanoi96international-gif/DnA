package de.ayutv.desktop.player

import de.ayutv.data.parse.Hid

import de.ayutv.player.dna.engine.Codec
import de.ayutv.player.dna.engine.Track
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Windows-Engine (DNA Engine mit FFmpeg statt VLC) unter Linux: Testvideos abspielen, Bilder, Ton und Untertitel
 * (Text aus MKV, Bild aus DVB im TS) kommen an, Spulen landet an der richtigen Stelle.
 */
class DesktopEngineTest {
    private class Collect : DesktopEngine.Output {
        val frames = AtomicInteger()
        val lastWidth = AtomicInteger()
        val lastHeight = AtomicInteger()
        val lastTimeUs = AtomicLong(-1)
        val pcmFrames = AtomicLong()
        @Volatile var error: String? = null
        @Volatile var ended = false
        @Volatile var text: List<Track> = emptyList()
        @Volatile var video: Track? = null
        @Volatile var audio: List<Track> = emptyList()
        val infos = CopyOnWriteArrayList<String>()

        override fun onPrepared(durationMs: Long, seekable: Boolean, live: Boolean) = Unit
        override fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?) {
            this.video = video
            this.audio = audio
            this.text = text
        }
        override fun onFrame(frame: DesktopEngine.Frame) {
            lastWidth.set(frame.yuv.width)
            lastHeight.set(frame.yuv.height)
            lastTimeUs.set(frame.timeUs)
            frames.incrementAndGet()
            onPicture(frame.timeUs)
            onYuv(frame.yuv)
            frame.yuv.close()
        }
        override fun onBuffering(buffering: Boolean) = Unit
        override fun onEnded() { ended = true }
        override fun onError(message: String) { error = message }
        override fun onInfo(text: String) { infos += text }
        override fun onPcm(data: ByteArray, frames: Int, rate: Int, timeUs: Long) {
            pcmFrames.addAndGet(frames.toLong())
            // Tonhöhe an den Nulldurchgängen (16 Bit, zwei Kanäle).
            val left = IntArray(frames) { (data[it * 4 + 1].toInt() shl 8) or (data[it * 4].toInt() and 0xFF) }
            onSound(timeUs)
            onWave(left, rate, timeUs)
            pitch = (1 until frames).count { left[it - 1] < 0 && left[it] >= 0 } * rate / frames
        }
        @Volatile var pitch = 0
        /** Läuft auf dem Bild-Thread: Hier lässt sich ein langsames Gerät nachstellen. */
        @Volatile var onPicture: (Long) -> Unit = {}
        @Volatile var onYuv: (YuvFrame) -> Unit = {}
        /** Läuft auf dem Ton-Thread, unmittelbar bevor der Block in den Ausgang geht. */
        @Volatile var onSound: (Long) -> Unit = {}
        /** Der linke Kanal dieses Blocks, seine Abtastrate und die Zeit seines ersten Werts (µs). */
        @Volatile var onWave: (IntArray, Int, Long) -> Unit = { _, _, _ -> }
    }

    private val out = Collect()
    private val engine = DesktopEngine(OkHttpClient(), out).apply { muted = true }

    @After
    fun release() = engine.release()

    private fun resource(path: String): String {
        val file = File.createTempFile("dna-", "-" + path.substringAfterLast('/'))
        file.deleteOnExit()
        javaClass.getResourceAsStream(path)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file.absolutePath
    }

    /** Testmedien der Android-App (gleiche Engine-Dateien). */
    private fun appMedia(name: String): String = File("../app/src/test/resources/dna/$name").absoluteFile.also { assertTrue(it.isFile) }.path

    private fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    @Test
    fun playsH264AacTs() {
        engine.open(resource("/selftest/blue.ts"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${out.frames.get()} ${out.error} ${out.infos}", waitFor(15_000) { out.frames.get() >= 25 })
        assertNull(out.error)
        assertEquals(640, out.lastWidth.get())
        assertEquals(360, out.lastHeight.get())
        assertTrue("Ton: ${out.pcmFrames.get()}", waitFor(5_000) { out.pcmFrames.get() > 48_000 })
        assertTrue(engine.decoderName, engine.decoderName.isNotBlank())
        assertTrue(engine.audioDecoderName, engine.audioDecoderName.isNotBlank())
        // Takt läuft mit (nicht schneller als die Wanduhr, nicht stehen geblieben).
        val p1 = engine.positionUs
        Thread.sleep(1_000)
        val moved = engine.positionUs - p1
        assertTrue("Takt: $moved µs je Sekunde", moved in 600_000..1_400_000)
    }

    /** Ohne Grafikkarte kommt jedes Bild schon fertig in der Größe an, in der es zu sehen ist, auch nach einer neuen Fenstergröße. Mit Grafikkarte nicht. */
    @Test
    fun withoutAGraphicsCardPicturesComeReady() {
        val area = java.util.concurrent.atomic.AtomicReference(ShownArea(640, 400, 0))
        val sizes = CopyOnWriteArrayList<String>()
        out.onYuv = { sizes += it.ready?.let { r -> "${r.width}×${r.height}" } ?: "keins" }
        engine.shownArea = { area.get() }
        engine.open(resource("/selftest/blue.ts"), null, live = false, startUs = 0)
        assertTrue("$sizes ${out.error}", waitFor(20_000) { "640×360" in sizes })
        area.set(ShownArea(320, 180, 0))
        assertTrue("$sizes", waitFor(10_000) { sizes.last() == "320×180" })
        area.set(null)
        assertTrue("$sizes", waitFor(10_000) { sizes.last() == "keins" })
        assertEquals("$sizes", setOf("640×360", "320×180", "keins"), sizes.toSet())
    }

    /**
     * Wie groß das Bild zu sehen ist, steht manchmal erst fest, wenn das erste schon gezeichnet wird, und mit einem neuen Fenster ändert es sich mitten im Film. Was dann
     * schon auf Vorrat liegt, wird neu fertig gemacht: Sonst kam das zweite Bild eines Films bis 8 ms zu spät (Windows-Prüfrechner 01.01.).
     */
    @Test
    fun theReserveFitsTheWindow() {
        val area = java.util.concurrent.atomic.AtomicReference<ShownArea?>(null)
        val sizes = CopyOnWriteArrayList<String>()
        out.onYuv = {
            sizes += it.ready?.let { r -> "${r.width}×${r.height}" } ?: "keins"
            if (sizes.size == 1) area.set(ShownArea(640, 400, 0))
            if (sizes.size == 20) area.set(ShownArea(1280, 720, 0))
        }
        engine.shownArea = { area.get() }
        engine.open(resource("/selftest/blue.ts"), null, live = false, startUs = 0)
        assertTrue("$sizes ${out.error}", waitFor(20_000) { sizes.size >= 30 })
        assertEquals("$sizes", "keins", sizes[0])
        assertEquals("$sizes", setOf("640×360"), sizes.subList(1, 20).toSet())
        // Das nächste ist vielleicht schon dran, ehe es fertig ist.
        assertEquals("$sizes", setOf("1280×720"), sizes.subList(22, 30).toSet())
    }

    @Test
    fun playsHevc10Ac3InP010() {
        engine.config = DesktopEngine.Config(layout = "P010")
        engine.open(resource("/selftest/blue10.ts"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${out.frames.get()} ${out.error} ${out.infos}", waitFor(15_000) { out.frames.get() >= 10 })
        assertNull(out.error)
        assertEquals(YuvVideo.Layout.P010, engine.layout)
        assertTrue("Ton (AC-3): ${out.pcmFrames.get()}", waitFor(5_000) { out.pcmFrames.get() > 24_000 })
    }

    /**
     * Jeder Ton liegt auf die Millisekunde dort, wo er im Film hingehört. Alle Testtöne sind gleich: jede halbe Sekunde 60 ms, Mitte bei 0,25 s + n/2. Bis 0.80.5
     * lag HE-AAC 20 bis 30 ms daneben (Anlauf des Decoders) und Ton, den ffmpeg umgerechnet hat, 5 bis 23 ms (Anlauf des Encoders, in MKV angegeben).
     */
    @Test
    fun everySoundLiesWhereItBelongs() {
        // Die AAC-Dateien tragen den Vorlauf des Encoders nicht in sich: Er steht hier dabei (ms).
        val files = listOf("aac_lc.mkv" to 2048 / 48.0, "aac_he.mkv" to 4096 / 48.0, "aac_he32.mkv" to 4096 / 32.0, "aac_hev2.mkv" to 6144 / 48.0, "encoder_delay.mkv" to 0.0, "encoder_delay.mp4" to 0.0)
        val bad = ArrayList<String>()
        for ((name, leadMs) in files) {
            var tracks = 1
            var index = 0
            while (index < tracks) {
                val collect = Collect()
                val sum = DoubleArray(4)
                val place = DoubleArray(4)
                var before = Long.MIN_VALUE
                collect.onWave = { wave, rate, timeUs ->
                    // Wieder von vorn (andere Spur gewählt): neu messen.
                    if (timeUs < before) { sum.fill(0.0); place.fill(0.0) }
                    before = timeUs
                    for (i in wave.indices) {
                        val at = (timeUs / 1000.0 + i * 1000.0 / rate - leadMs) / 500
                        val tone = kotlin.math.floor(at).toInt()
                        if (tone in sum.indices) {
                            val power = wave[i].toDouble() * wave[i]
                            sum[tone] += power
                            place[tone] += power * (at - tone - 0.5) * 500
                        }
                    }
                }
                val player = DesktopEngine(OkHttpClient(), collect, audioOutput = { null }).apply { muted = true }
                try {
                    player.open(appMedia(name), null, live = false, startUs = 0)
                    assertTrue("$name: keine Spur", waitFor(10_000) { collect.audio.isNotEmpty() })
                    tracks = collect.audio.size
                    val codec = collect.audio[index].codec
                    if (index > 0) {
                        player.selectAudio(collect.audio[index])
                        player.seekTo(0)
                    }
                    waitFor(10_000) { collect.ended }
                    val off = sum.indices.map { if (sum[it] > 0) place[it] / sum[it] else Double.NaN }
                    val worst = off.maxByOrNull { if (it.isNaN()) 1e9 else kotlin.math.abs(it) }!!
                    println("$name $codec: höchstens ${"%.2f".format(worst)} ms daneben (${off.joinToString(" ") { "%.2f".format(it) }})")
                    // MKV nennt nur ganze Millisekunden. Bei Opus (6,5 ms Anlauf) rundet ffmpeg zweimal auf, die Datei selbst liegt 1,03 ms daneben.
                    if (worst.isNaN() || kotlin.math.abs(worst) > 1.1) bad += "$name $codec: $worst ms"
                } finally {
                    player.release()
                }
                index++
            }
        }
        assertTrue(bad.joinToString(), bad.isEmpty())
    }

    /** Ohne Grafikkarte rechnet die App auch Dolby Vision selbst fertig, mit denselben Farben wie der Shader. */
    @Test
    fun dolbyVisionComesReadyInTheSameColours() {
        var apart: List<Pair<Int, Int>>? = null
        engine.shownArea = { ShownArea(640, 360, 2) }
        out.onYuv = onYuv@{ yuv ->
            if (apart != null) return@onYuv
            fun colours(picture: YuvFrame, w: Int, h: Int) = org.jetbrains.skia.Surface.makeRasterN32Premul(w, h).let { surface ->
                picture.draw(surface.canvas, w.toFloat(), h.toFloat(), fit = 2)
                val bmp = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
                // Die Mitte jedes Feldes (40×40 Bildpunkte im Film).
                (0 until yuv.height / 40).flatMap { r -> (0 until yuv.width / 40).map { c -> bmp.getColor((c * 40 + 20) * w / yuv.width, (r * 40 + 20) * h / yuv.height) } }
            }
            assertTrue(yuv.ready != null)
            // In anderer Größe zeichnet der Shader.
            apart = colours(yuv, yuv.width, yuv.height) zip colours(yuv, 640, 360)
        }
        engine.open(appMedia("dolby5.mkv"), null, live = false, startUs = 0)
        assertTrue("${out.error}", waitFor(20_000) { apart != null })
        val off = apart!!.map { (a, b) -> listOf(16, 8, 0).maxOf { kotlin.math.abs((a shr it and 255) - (b shr it and 255)) } }
        println("Dolby Vision, ${off.size} Felder: im Mittel ${"%.1f".format(off.average())}, höchstens ${off.max()} daneben")
        assertTrue("$off", off.isNotEmpty() && off.max() <= 6)
    }

    /** Film in Dolby Vision Profil 5 (Farben in IPT): Ohne Umrechnung wäre Weiß grün und Rot lila. */
    @Test
    fun dolbyVisionProfileFiveHasRightColours() {
        // Felder zu 40×40: Zeile 5 hat 203 Nits (Weiß eines normalen Bildschirms) in Weiß, Rot, Grün, Blau, Gelb …
        var shot: List<IntArray>? = null
        out.onYuv = onYuv@{ yuv ->
            // Nur das erste: Auf dem Prozessor gezeichnet dauert eins länger, als es zu sehen ist.
            if (shot != null) return@onYuv
            val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(yuv.width, yuv.height)
            yuv.draw(surface.canvas, yuv.width.toFloat(), yuv.height.toFloat())
            val bmp = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
            shot = (0..4).map { c -> bmp.getColor(c * 40 + 20, 5 * 40 + 20).let { intArrayOf((it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) } }
        }
        engine.open(appMedia("dolby5.mkv"), null, live = false, startUs = 0)
        val shown = waitFor(15_000) { shot != null }
        assertTrue("Bilder: ${out.frames.get()} ${out.error} ${out.infos}", shown)
        assertNull(out.error)
        val (white, red, green, blue, yellow) = shot!!
        val seen = shot!!.joinToString { it.toList().toString() }
        assertTrue(seen, white.min() > 225 && white.max() - white.min() <= 4)
        assertTrue(seen, red[0] > 200 && red[1] < 60 && red[2] < 60)
        assertTrue(seen, green[1] > 200 && green[0] < 60 && green[2] < 60)
        assertTrue(seen, blue[2] > 200 && blue[0] < 60 && blue[1] < 60)
        assertTrue(seen, yellow[0] > 200 && yellow[1] > 200 && yellow[2] < 60)
        assertTrue(engine.dolbyVision)
        assertTrue("Ende", waitFor(5_000) { out.ended })
    }

    /** Der Decoder hält je Prozessorkern ein Bild zurück: Am Ende des Films müssen auch die noch kommen. */
    @Test
    fun lastPicturesOfAFilmAreShown() {
        engine.open(appMedia("dolby5.mkv"), null, live = false, startUs = 0)
        val last = waitFor(15_000) { out.lastTimeUs.get() == 458_000L }
        assertTrue("Letztes Bild: ${out.lastTimeUs.get()} ${out.error} ${out.infos}", last)
        assertTrue("Ende", waitFor(5_000) { out.ended })
    }

    /** TrueHD kommt gebündelt aus dem MKV-Leser: Der Decoder muss die Pakete wieder trennen, kein Stück Ton darf fehlen. */
    @Test
    fun trueHdSoundIsComplete() {
        engine.open(appMedia("h264_truehd.mkv"), null, live = false, startUs = 0)
        assertTrue("Ende: ${out.error} ${out.infos}", waitFor(20_000) { out.ended })
        assertNull(out.error)
        assertEquals("FFmpeg truehd", engine.audioDecoderName)
        assertTrue("Ton: ${out.pcmFrames.get()} von 96000", out.pcmFrames.get() in 95_900..96_000)
    }

    @Test
    fun mkvTextSubtitlesAndSeek() {
        engine.open(appMedia("h264_aac_srt.mkv"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${out.frames.get()} ${out.error}", waitFor(15_000) { out.frames.get() >= 5 })
        val srt = out.text.firstOrNull { it.codec == Codec.SRT }
        assertNotNull("Untertitel-Spur", srt)
        assertTrue(waitFor(5_000) { engine.subtitles.at(srt!!.id, 700_000)?.text != null })
        assertEquals("Hallo Welt", engine.subtitles.at(srt!!.id, 700_000)!!.text)
        // Spulen auf 1,5 s: das nächste Bild liegt dort (Schlüsselbild davor, bis zur Stelle vorgelaufen).
        val before = out.frames.get()
        engine.seekTo(1_500_000)
        assertTrue(waitFor(10_000) { out.frames.get() > before && out.lastTimeUs.get() >= 1_400_000 })
        assertTrue("Position ${engine.positionUs}", engine.positionUs in 1_300_000..2_200_000)
    }

    @Test
    fun dvbSubtitlesFromTs() {
        engine.open(appMedia("h264_dvbsub.ts"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${out.frames.get()} ${out.error}", waitFor(15_000) { out.frames.get() >= 5 })
        val dvb = out.text.firstOrNull { it.codec == Codec.DVBSUB }
        assertNotNull("DVB-Spur", dvb)
        assertEquals("deu", dvb!!.language)
        val shown = waitFor(10_000) {
            (0L..4_000_000L step 250_000).any { t -> engine.subtitles.at(dvb.id, t)?.images?.any { it.opaquePixels > 100 } == true }
        }
        assertTrue("DVB-Bild-Untertitel nicht dekodiert", shown)
    }

    @Test
    fun plays4kHevc10() {
        // 4K HEVC 10 Bit, 25 fps – hier ohne Grafikkarte, also in Software (der härteste Fall).
        engine.open(resource(Hid.s("axspSXsjfz7yOWoaMg==")), null, live = false, startUs = 0)
        assertTrue("4K: kein Bild ${out.error} ${out.infos}", waitFor(30_000) { out.frames.get() >= 1 })
        assertNull(out.error)
        assertEquals(3840, out.lastWidth.get())
        assertEquals(2160, out.lastHeight.get())
        val f0 = out.frames.get()
        val p0 = engine.positionUs
        Thread.sleep(3_000)
        val shown = out.frames.get() - f0
        val moved = engine.positionUs - p0
        println("4K: $shown Bilder in 3 s, Uhr ${moved / 1000} ms, verworfen ${engine.droppedFrames}, Decoder ${engine.decoderName}")
        assertTrue("4K: Uhr steht ($moved µs)", moved > 2_000_000)
        assertTrue("4K: zu wenige Bilder ($shown in 3 s)", shown >= 15)
    }

    /** Tonausgang, der wie ein echter spielt: 200 ms Puffer, Position nur, solange er läuft und etwas zu spielen hat. */
    private class FakeLine(private val rate: Int, /** So grob (Samples) zählt er seine Stelle, wie die Tonausgänge von Windows. */ private val step: Int = 1) : SoundLine {
        private var written = 0L
        private var played = 0.0
        private var last = System.nanoTime()
        @Volatile override var running = false
            private set
        /** Gerät abgezogen: nimmt nichts mehr an und meldet das wie Java Sound nur mit „0 geschrieben“. */
        @Volatile var unplugged = false
        /** Wo der Ton wirklich ist, ohne die groben Schritte. */
        val exact: Double @Synchronized get() { advance(); return played }
        /** Bisher geschriebene Samples (auch Stille). */
        val frames: Long @Synchronized get() = written

        @Synchronized private fun advance() {
            val now = System.nanoTime()
            if (running) played = minOf(written.toDouble(), played + (now - last) / 1e9 * rate)
            last = now
        }

        override val position: Long @Synchronized get() { advance(); return played.toLong() / step * step }
        @Synchronized private fun run(on: Boolean) { advance(); running = on }
        @Synchronized private fun offer(frames: Int): Int {
            advance()
            val n = minOf(frames.toLong(), rate / 5 - (written - played.toLong())).coerceAtLeast(0).toInt()
            written += n
            return n
        }

        override fun start() = run(true)
        override fun stop() = run(false)
        override fun close() = Unit
        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            var left = length / 4
            while (left > 0 && !unplugged) {
                val n = offer(left)
                left -= n
                if (n == 0) Thread.sleep(5)
            }
            return length - left * 4
        }
    }

    private val lines = CopyOnWriteArrayList<FakeLine>()
    @Volatile private var lineStep = 1
    private val withSound = DesktopEngine(OkHttpClient(), out) { rate -> FakeLine(rate, lineStep).also { lines += it } }

    @After
    fun releaseWithSound() {
        withSound.release()
        DesktopEngine.forgetContests()
    }

    @Test
    fun filmWhoseSoundEndsEarlyStillReachesItsEnd() {
        // 5 s Bild, nur 2 s Ton: Die Uhr blieb am Ende des Tons stehen, der Film kam nie zum Ende.
        withSound.open(resource("/selftest/short_audio.mkv"), null, live = false, startUs = 0)
        val started = System.currentTimeMillis()
        val ended = waitFor(12_000) { out.ended }
        assertTrue("Ende fehlt, Bilder ${out.frames.get()}, Stelle ${withSound.positionUs}", ended)
        assertNull(out.error)
        assertTrue("Bilder: ${out.frames.get()}, verworfen ${withSound.droppedFrames}", out.frames.get() >= 115)
        assertTrue("zu schnell vorbei", System.currentTimeMillis() - started > 4_000)
    }

    /** Kopfhörer abgezogen: Der Ton drehte sich endlos im Kreis (ein Prozessorkern voll belegt) und kam nie wieder. */
    @Test
    fun soundOutputThatDisappearsIsOpenedAgain() {
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        assertTrue(waitFor(8_000) { lines.isNotEmpty() && lines[0].frames > 5_000 })
        lines[0].unplugged = true
        assertTrue("Tonausgänge: ${lines.size}", waitFor(5_000) { lines.size == 2 })
        assertTrue("Ton im neuen Ausgang: ${lines[1].frames}", waitFor(8_000) { lines[1].frames > 48_000 })
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(15_000) { out.ended })
        assertNull(out.error)
    }

    @Test
    fun holeInTheSoundKeepsSoundAndPictureTogether() {
        // 6 s Bild, im Ton fehlen die Sekunden 1 bis 3: Danach muss der Ton wieder zu seiner Zeit kommen.
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        val ended = waitFor(15_000) { out.ended }
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", ended)
        assertTrue("Bilder: ${out.frames.get()}, verworfen ${withSound.droppedFrames}", out.frames.get() >= 140)
        val seconds = lines.single().frames / 48_000.0
        assertTrue("Ton samt Stille: $seconds s", seconds in 5.7..6.3)
    }

    @Test
    fun lateSoundDoesNotSkipTheBeginning() {
        // Ton beginnt 1,5 s nach dem Bild: Die Uhr sprang auf den Ton, der Anfang fehlte.
        withSound.open(appMedia("late_audio.mp4"), null, live = false, startUs = 0)
        assertTrue("Ende fehlt", waitFor(15_000) { out.ended })
        assertTrue("verworfen ${withSound.droppedFrames} von ${out.frames.get()}", withSound.droppedFrames <= 3)
    }

    /**
     * Zählt der Tonausgang seine Stelle nur in Schritten (Windows: 10 ms und mehr), dürfen die Bilder trotzdem nicht ruckeln. Bis 0.80.5
     * richteten sie sich nach den Schritten: Jedes Bild kam um bis zu einen Schritt zu spät, mal mehr, mal weniger.
     */
    @Test
    fun coarseSoundPositionDoesNotMakeThePictureStutter() {
        lineStep = 48_000 * 22 / 1000
        val shown = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Long>>())
        out.onPicture = { us -> shown += us to System.nanoTime() / 1000 }
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${shown.size}", waitFor(15_000) { out.ended })
        // Die erste Sekunde (Anlauf) und die Lücke im Ton zählen nicht, nur das Stück danach.
        val part = shown.toList().filter { it.first in 3_600_000..5_600_000 }
        assertTrue("Bilder: ${part.size}", part.size >= 40)
        val off = part.zipWithNext { a, b -> kotlin.math.abs((b.second - a.second) - (b.first - a.first)) }.sorted()
        val typical = off[off.size * 3 / 4]
        println("Abstand der Bilder: drei von vier höchstens $typical µs daneben, größte ${off.last()} µs")
        assertTrue("Abstand der Bilder $typical µs daneben ($off)", typical < 5_000)
    }

    /**
     * Bild und Ton höchstens 10 ms auseinander, bei jedem Bild: Gemessen wird, welche Stelle des Tons wirklich zu hören ist, wenn das Bild an die
     * Oberfläche geht – auch hier mit einem Ausgang, der nur alle 22 ms weiterzählt.
     */
    @Test
    fun everyPictureComesWithItsSound() = picturesComeWithTheirSound(early = 0)

    /** Braucht die Oberfläche danach noch 33 ms bis auf den Bildschirm, gibt die Engine jedes Bild um so viel früher ab. */
    @Test
    fun everyPictureLeavesInTimeForTheScreen() {
        withSound.pictureDelayUs = { 33_000L }
        picturesComeWithTheirSound(early = 33)
    }

    private fun picturesComeWithTheirSound(early: Int) {
        lineStep = 48_000 * 22 / 1000
        val apart = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Double>>())
        // Der Ausgang zählt ab dem ersten Ton. Der beginnt vor dem Film: Die Datei nennt 21 ms Anlauf des Encoders, und der liegt vor der Null.
        val firstSoundUs = AtomicLong(Long.MIN_VALUE)
        out.onSound = { us -> firstSoundUs.compareAndSet(Long.MIN_VALUE, us) }
        out.onPicture = { us ->
            val startUs = firstSoundUs.get()
            if (startUs != Long.MIN_VALUE) lines.singleOrNull()?.let { apart += us to (us - startUs) / 1000.0 - it.exact / 48 - early }
        }
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        assertTrue("Bilder: ${apart.size}", waitFor(15_000) { out.ended })
        val seen = apart.toList().filter { it.first in 1_000_000..5_600_000 }
        assertTrue("Bilder: ${seen.size}", seen.size >= 110)
        val worst = seen.maxByOrNull { kotlin.math.abs(it.second) }!!
        assertEquals("Anlauf vor der Null", -21_333.0, firstSoundUs.get().toDouble(), 500.0)
        println("Bild gegen Ton: höchstens ${"%.1f".format(worst.second)} ms bei ${worst.first / 1000} ms")
        assertTrue("Bild ${worst.first / 1000} ms: ${worst.second} ms neben dem Ton ($seen)", kotlin.math.abs(worst.second) < 10)
    }

    /**
     * Schlechter Empfang: Immer wieder fehlt ein Stück Ton. Bis 0.80.5 blieb unter Windows alles unter 60 ms ungefüllt, der Ton lief dem Bild davon,
     * bis genug zusammengekommen war. Jeder Block muss dort liegen, wo er hingehört.
     */
    @Test
    fun lostSoundIsFilledWhereItIsMissing() {
        val source = File(appMedia("two_audio.ts")).readBytes()
        val packets = (0 until source.size / 188).map { source.copyOfRange(it * 188, it * 188 + 188) }
        fun pid(p: ByteArray) = (p[1].toInt() and 0x1F shl 8) or (p[2].toInt() and 0xFF)
        fun start(p: ByteArray) = p[1].toInt() and 0x40 != 0
        // Tonspuren: ihre Pakete beginnen mit 00 00 01 C0.
        fun sound(p: ByteArray): Boolean {
            val at = 4 + if (p[3].toInt() and 0x20 != 0) 1 + (p[4].toInt() and 0xFF) else 0
            return start(p) && at + 3 < 188 && p[at].toInt() == 0 && p[at + 1].toInt() == 0 && p[at + 2].toInt() == 1 && p[at + 3].toInt() and 0xE0 == 0xC0
        }
        val pids = packets.filter(::sound).map(::pid).toSet()
        assertEquals("Tonspuren", 2, pids.size)
        val count = HashMap<Int, Int>()
        val counter = HashMap<Int, Int>()
        val file = File.createTempFile("dna-", ".ts").apply { deleteOnExit() }
        var lost = 0
        file.outputStream().use { o ->
            for (p in packets) {
                val id = pid(p)
                if (id in pids) {
                    if (start(p)) count[id] = (count[id] ?: 0) + 1
                    if (count[id]!! % 5 == 4) { if (start(p)) lost++; continue }
                    // Durchgezählt wie beim Sender, der diesen Ton gar nicht erst hatte.
                    val next = ((counter[id] ?: 0) + 1) and 15
                    counter[id] = next
                    p[3] = ((p[3].toInt() and 0xF0) or next).toByte()
                }
                o.write(p)
            }
        }
        val apart = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Double>>())
        var first = Long.MIN_VALUE
        out.onSound = { us ->
            if (first == Long.MIN_VALUE) first = us
            apart += us to (us - first) / 1000.0 - lines.single().frames / 48.0
        }
        withSound.open(file.path, null, live = false, startUs = 0)
        assertTrue("Ende fehlt ${out.error} ${out.infos}", waitFor(20_000) { out.ended })
        val worst = apart.toList().maxByOrNull { kotlin.math.abs(it.second) }!!
        println("Verlorener Ton: $lost Stücke, höchstens ${"%.1f".format(worst.second)} ms daneben, ${apart.size} Blöcke, gefüllt ${lines.single().frames / 48 - apart.size * 1024 / 48} ms")
        assertTrue("fehlende Stücke: $lost", lost >= 8)
        assertTrue("Ton bei ${worst.first / 1000} ms: ${worst.second} ms daneben", kotlin.math.abs(worst.second) < 10)
    }

    @Test
    fun soundLaterMeansPictureEarlier() {
        withSound.audioDelayMs = 1_000
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        assertTrue(waitFor(10_000) { lines.isNotEmpty() && lines[0].position > 24_000 })
        val sound = lines[0].position * 1_000_000 / 48_000
        val ahead = withSound.positionUs - sound
        assertTrue("Bild $ahead µs vor dem Ton", ahead in 900_000..1_150_000)
    }

    /**
     * Der Decoder schafft nur 70 %, und jedes Bild bezieht sich auf das davor: Einzelne auslassen geht nicht. Bis 0.80.5 waren hier
     * 104 von 250 Bildern zu sehen, bis zu 615 ms zu spät. Jetzt endet manche Bildgruppe früher, und jedes Bild, das zu sehen ist, passt zum Ton.
     */
    @Test
    fun pictureStaysWithTheSoundWhenTheDecoderIsTooSlow() {
        val shown = CopyOnWriteArrayList<Pair<Long, Long>>()
        withSound.beforeDecode = { Thread.sleep(57) }
        out.onPicture = { shown += it to withSound.positionUs - it }
        withSound.open(resource("/selftest/every_picture_needed.mkv"), null, live = false, startUs = 0)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(25_000) { out.ended })
        assertNull(out.error)
        // Die ersten Sekunden lernt die App das Tempo.
        val settled = shown.filter { it.first > 4_000_000 }
        val late = settled.map { it.second / 1000 }
        println("Decoder 70 %: ${settled.size} von 250 Bildern, spät (ms): ${shown.map { it.second / 1000 }}")
        assertTrue("zu spät: $late", late.count { it > 10 } <= 2)
        // 57 ms je Bild: Mehr als 34 von 50 schafft er nicht. Etwas Luft bleibt für einen ausgelasteten Rechner.
        assertTrue("nur ${settled.size} von 250 Bildern", settled.size > 140)
    }

    /**
     * Ein Film in HEVC, den der Rechner nur mit 40 % schafft: Er springt von Schlüsselbild zu Schlüsselbild, und die liegen alle schon bereit. Bis 0.80.5 lief der
     * Decoder vor jedem erst leer und fing dann mit allen Threads neu an. Was die Bilder danach zeigen, prüft [SpliceTest].
     */
    @Test
    fun afterAJumpTheDecoderGoesOn() {
        val shown = CopyOnWriteArrayList<Pair<Long, Long>>()
        withSound.beforeDecode = { Thread.sleep(50) }
        out.onPicture = { shown += it to withSound.positionUs - it }
        withSound.open(resource("/selftest/splice_cra.ts"), null, live = false, startUs = 0)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(20_000) { out.ended })
        assertNull(out.error)
        val settled = shown.filter { it.first - shown.first().first > 2_000_000 }
        println("Decoder 40 %: ${shown.size} von 300 Bildern, davon ${settled.size} ab der dritten Sekunde, ${withSound.splices} nahtlose Sprünge, spät (ms): ${shown.map { it.second / 1000 }}")
        assertTrue("kein nahtloser Sprung", withSound.splices.get() > 0)
        assertEquals("Reihenfolge", shown.map { it.first }.sorted(), shown.map { it.first })
        assertTrue("zu spät: ${settled.map { it.second / 1000 }}", settled.count { it.second > 10_000 } <= 2)
        assertTrue("nur ${settled.size} von 200 Bildern", settled.size >= 35)
    }

    /** Wer dekodiert wie schnell? Liefert, wann (Film, ms) gewechselt wurde, und was danach zu sehen war. */
    private fun cardAgainstProcessor(cardMs: Long, processorMs: Long, untilMs: Long, enough: () -> Boolean = { false }): List<Pair<Long, Boolean>> {
        val shown = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        withSound.pretendsCard = true
        withSound.beforeDecode = { Thread.sleep(if (withSound.decodesOnCard) cardMs else processorMs) }
        out.onPicture = { shown += it / 1000 to withSound.hardwareDecoding }
        withSound.open(resource("/selftest/slow_card.mkv"), null, live = false, startUs = 0)
        waitFor(untilMs + 10_000) { withSound.positionUs > untilMs * 1000 || enough() }
        assertNull(out.error)
        assertEquals("Reihenfolge", shown.map { it.first }.sorted(), shown.map { it.first })
        println("Grafikkarte $cardMs ms, Prozessor $processorMs ms: ${shown.size} Bilder bis ${shown.last().first} ms, je Sekunde " +
            shown.groupBy { it.first / 1000 }.map { (_, s) -> "${s.size}${if (s.last().second) "G" else "P"}" })
        return shown
    }

    /**
     * Die Grafikkarte schafft nur ein Drittel der Bilder, der Prozessor alle: Bis 0.80.5 blieb es trotzdem bei ihr. Jetzt übernimmt der Prozessor am nächsten Schlüsselbild, und
     * beim nächsten Film dieser Art fängt er gleich an.
     */
    @Test
    fun aSlowGraphicsCardIsReplaced() {
        DesktopEngine.forgetContests()
        val shown = cardAgainstProcessor(cardMs = 110, processorMs = 4, untilMs = 26_000)
        val since = shown.first { !it.second }.first
        assertTrue("erst nach $since ms", since < 14_000)
        val after = shown.count { it.first in since + 1_000 until since + 9_000 }
        assertTrue("danach nur $after von 200 Bildern", after >= 190)
        assertTrue("blieb nicht dabei", shown.filter { it.first > since }.none { it.second })
        out.onPicture = {}
        assertTrue("beim nächsten Film nicht gleich", cardAgainstProcessor(cardMs = 110, processorMs = 4, untilMs = 3_000).none { it.second })
    }

    /**
     * Auch der Prozessor schafft nicht alle Bilder: Vielleicht war der Rechner bei der Grafikkarte nur gerade beschäftigt. Beim nächsten Film fängt noch einmal sie an. Kommt sie
     * wieder nicht nach, gilt es ab dann.
     */
    @Test
    fun aNarrowWinOfTheProcessorHasToBeConfirmed() {
        DesktopEngine.forgetContests()
        fun film(untilMs: Long) = cardAgainstProcessor(cardMs = 180, processorMs = 55, untilMs = untilMs).also { out.onPicture = {} }
        for (round in 1..2) {
            val shown = film(24_000)
            assertTrue("Runde $round: fing nicht mit der Grafikkarte an", shown.first().second)
            assertTrue("Runde $round: der Prozessor blieb nicht", !shown.last().second)
        }
        assertTrue("und dann nicht gleich der Prozessor", film(3_000).none { it.second })
    }

    /** Auch der Prozessor schafft nicht mehr: Die Grafikkarte kommt zurück und bleibt. */
    @Test
    fun theGraphicsCardComesBackIfItIsBetter() {
        DesktopEngine.forgetContests()
        val shown = cardAgainstProcessor(cardMs = 90, processorMs = 400, untilMs = 40_000)
        val back = shown.dropWhile { it.second }.dropWhile { !it.second }
        assertTrue("der Prozessor war nie dran", shown.any { !it.second })
        assertTrue("die Grafikkarte kam nicht zurück", back.isNotEmpty())
        assertTrue("noch ein Wechsel", back.all { it.second })
    }

    /** Eine Grafikkarte, die mitkommt, bleibt. */
    @Test
    fun aGoodGraphicsCardStays() {
        DesktopEngine.forgetContests()
        assertTrue(cardAgainstProcessor(cardMs = 20, processorMs = 1, untilMs = 15_000).all { it.second })
    }

    /**
     * 120 Bilder/s, und der Decoder kommt locker mit (fünf von acht Millisekunden je Bild). Seine sechs fertigen Bilder reichen aber nur 50 ms
     * weit, so viel wie drei bei 60 Bildern/s. Hielt man das Warten auf den Bildschirm für Arbeit, sah er langsam aus, und jedes weggelassene Bild
     * verstärkte den Eindruck: Hier fehlte dauerhaft jedes vierte.
     */
    @Test
    fun smoothPictureStaysSmooth() {
        val shown = CopyOnWriteArrayList<Long>()
        withSound.beforeDecode = { Thread.sleep(5) }
        withSound.pictureDelayUs = { 25_000 }
        withSound.meanDelayUs = { 25_000 }
        out.onPicture = { shown += it }
        withSound.open(resource("/selftest/smooth120.mkv"), null, live = false, startUs = 0)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(25_000) { out.ended })
        assertNull(out.error)
        val settled = shown.count { it >= 1_000_000 }
        println("120 Bilder/s: $settled von 1200 Bildern, verworfen ${withSound.droppedFrames}")
        // Mit dem Fehler waren es rund 940. Etwas Luft für einen ausgelasteten Rechner.
        assertTrue("nur $settled von 1200 Bildern", settled > 1_130)
    }

    /**
     * Halbbilder (1080i): Aus jedem Bild werden zwei, das zweite 20 ms später. Bis 0.80.5 galten beide für denselben Augenblick, und aus 50 Bildern je
     * Sekunde wurden doch nur 25. In der dritten Sekunde kommen ganze Bilder: Auch dann bleibt alles in der richtigen Reihenfolge.
     */
    @Test
    fun bothHalvesOfAPictureAreSeen() {
        val shown = CopyOnWriteArrayList<Long>()
        out.onPicture = { shown += it / 1000 }
        withSound.open(resource("/selftest/halves.ts"), null, live = false, startUs = 0)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(20_000) { out.ended })
        assertNull(out.error)
        assertTrue("nicht entflochten: ${withSound.decoderName}", withSound.deinterlacing)
        assertEquals("Reihenfolge: $shown", shown.sorted().distinct(), shown.toList())
        val start = shown.first()
        val wanted = (0L until 100L).map { it * 20 } + (0L until 25L).map { 2_000 + it * 40 } + (0L until 100L).map { 3_000 + it * 20 }
        val missing = wanted.filter { at -> shown.none { kotlin.math.abs(it - start - at) <= 2 } }
        println("Halbbilder: ${shown.size} gezeigt, es fehlen $missing")
        // An den beiden Nahtstellen gibt FFmpeg selbst je ein Bild nicht heraus, dazu etwas Luft für einen ausgelasteten Rechner.
        assertTrue("es fehlen $missing in $shown", missing.size <= 10)
    }

    /**
     * Frisch geöffnet braucht der Decoder für ein Bild ein Vielfaches seiner Zeit (Threads und Speicher anlegen). Der Ton wartet darum nach dem ersten
     * Bild, bis er vorgearbeitet hat. Bis 0.80.5 lief er gleich los: Die nächsten Bilder kamen bis 78 ms zu spät oder gar nicht.
     */
    @Test
    fun theFirstPicturesAreInTimeToo() {
        val shown = CopyOnWriteArrayList<Pair<Long, Long>>()
        val fed = java.util.concurrent.atomic.AtomicInteger()
        withSound.beforeDecode = { if (fed.incrementAndGet() <= 9) Thread.sleep(50) }
        out.onPicture = { shown += it to withSound.positionUs - it }
        withSound.open(resource("/selftest/halves.ts"), null, live = false, startUs = 0)
        assertTrue("${out.error} ${out.infos}", waitFor(15_000) { shown.size >= 40 })
        val first = shown.take(40).map { (at, late) -> "${at / 1000}:${late / 1000}" }
        println("Anfang: $first")
        assertTrue("zu spät: $first", shown.take(40).count { it.second > 10_000 } <= 1)
        assertTrue("es fehlen Bilder: $first", shown[39].first - shown[0].first in 770_000..800_000)
    }

    /**
     * Das allererste Bild braucht unter Windows bis zu 950 ms, bis es zu sehen ist. Bis 0.80.5 lief der Ton solange schon, und alle Bilder dieser Zeit
     * fielen aus. Jetzt wartet er, und danach fehlt keins.
     */
    @Test
    fun theSoundWaitsUntilTheFirstPictureIsSeen() {
        val shown = CopyOnWriteArrayList<Triple<Long, Long, Long>>()
        withSound.reportsPicture = { true }
        out.onPicture = {
            shown += Triple(it, withSound.positionUs - it, System.nanoTime())
            if (shown.size == 1) kotlin.concurrent.thread {
                Thread.sleep(700)
                withSound.pictureSeen()
            }
        }
        withSound.open(resource("/selftest/halves.ts"), null, live = false, startUs = 0)
        assertTrue("${out.error} ${out.infos}", waitFor(15_000) { shown.size >= 40 })
        val waitedMs = (shown[1].third - shown[0].third) / 1_000_000
        val first = shown.take(40).map { (at, late) -> "${at / 1000}:${late / 1000}" }
        println("Erstes Bild nach 700 ms zu sehen: das zweite kam nach $waitedMs ms, $first")
        assertTrue("das zweite Bild kam nach $waitedMs ms", waitedMs in 700..850)
        assertTrue("zu spät: $first", shown.take(40).count { it.second > 10_000 } <= 1)
        assertTrue("es fehlen Bilder: $first", shown[39].first - shown[0].first in 770_000..800_000)
    }

    /** Ist das Fenster verdeckt oder wird es gerade umgebaut, meldet niemand das erste Bild: Der Ton kommt trotzdem. */
    @Test
    fun aPictureNobodyReportsDoesNotHoldTheSound() {
        withSound.reportsPicture = { true }
        withSound.open(resource("/selftest/halves.ts"), null, live = false, startUs = 0)
        assertTrue("${out.error} ${out.infos}", waitFor(15_000) { out.pcmFrames.get() > 24_000 })
        assertTrue("Bilder: ${out.frames.get()}", waitFor(3_000) { out.frames.get() > 20 })
    }

    /** Live: Nach dem Wechsel der Tonspur fehlte der Ton, bis der Vorrat (bis 8 s) durch war. */
    @Test
    fun otherSoundTrackPlaysAtOnceInLiveTv() {
        val data = File(appMedia("two_audio.ts")).readBytes()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { ex ->
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write(data)
            ex.responseBody.flush()
            runCatching { Thread.sleep(20_000) }
        }
        server.start()
        try {
            withSound.open("http://127.0.0.1:${server.address.port}/live.ts", null, live = true, startUs = 0)
            assertTrue("${out.error} ${out.infos}", waitFor(10_000) { out.pcmFrames.get() > 48_000 })
            assertEquals(2, out.audio.size)
            assertTrue("erste Spur: ${out.pitch} Hz", out.pitch in 380..500)
            for (index in listOf(1, 0)) {
                withSound.selectAudio(out.audio[index])
                val wanted = if (index == 1) 820..940 else 380..500
                assertTrue("Spur $index: nach 1 s noch ${out.pitch} Hz", waitFor(1_000) { out.pitch in wanted })
                Thread.sleep(700)
            }
            assertTrue("Bild stand: ${withSound.positionUs}", withSound.positionUs > 2_000_000)
        } finally {
            withSound.release()
            server.stop(0)
        }
    }

    /**
     * Live-TV auf einem überlasteten Rechner: Das Bild steht viereinhalb Sekunden, der Ton läuft weiter. Das galt als Zeitsprung des Senders, die Uhr
     * ging auf das alte Bild zurück – und der Ton schwieg, bis das Bild wieder bei ihm war.
     */
    @Test
    fun pictureThatFallsBehindCatchesUpWithTheSoundInLiveTv() {
        val data = File(appMedia("two_audio.ts")).readBytes()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { ex ->
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write(data)
            ex.responseBody.flush()
            runCatching { Thread.sleep(30_000) }
        }
        server.start()
        try {
            var stalled = false
            out.onPicture = { us -> if (!stalled && us > 1_500_000) { stalled = true; Thread.sleep(4_500) } }
            withSound.open("http://127.0.0.1:${server.address.port}/live.ts", null, live = true, startUs = 0)
            assertTrue("${out.error} ${out.infos}", waitFor(10_000) { stalled })
            val at = System.nanoTime() / 1000
            val from = withSound.positionUs
            val sound = lines.single().frames
            val seen = positions(7_500)
            val back = seen.zipWithNext().minOf { (a, b) -> b.second - a.second }
            assertTrue("Stelle sprang um ${-back / 1000} ms zurück", back > -100_000)
            val moved = seen.last().second - from
            val took = seen.last().first - at
            assertTrue("Stelle ging in ${took / 1000} ms um ${moved / 1000} ms weiter", moved in took - 500_000..took + 500_000)
            val played = (lines.sumOf { it.frames } - sound) / 48_000.0
            assertTrue("in ${took / 1000} ms nur $played s Ton", played > took / 1e6 - 0.7)
            assertTrue("Bild ${out.lastTimeUs.get() / 1000} ms, Uhr ${withSound.positionUs / 1000} ms", withSound.positionUs - out.lastTimeUs.get() < 500_000)
        } finally {
            withSound.release()
            server.stop(0)
        }
    }

    @Test
    fun badlyInterleavedFileShowsThePictureFromTheStart() {
        // Erst aller Ton, dann das ganze Bild: Der Vorrat galt als voll, das Bild kam viel zu spät.
        val source = File(appMedia("h264_aac.ts")).readBytes()
        val packets = (0 until source.size / 188).map { source.copyOfRange(it * 188, it * 188 + 188) }
        fun pid(p: ByteArray) = (p[1].toInt() and 0x1F shl 8) or (p[2].toInt() and 0xFF)
        val video = packets.groupingBy(::pid).eachCount().maxByOrNull { it.value }!!.key
        val file = File.createTempFile("dna-", ".ts").apply { deleteOnExit() }
        file.outputStream().use { o -> (packets.filter { pid(it) != video } + packets.filter { pid(it) == video }).forEach(o::write) }
        withSound.config = DesktopEngine.Config(vodBufferUs = 500_000, startBufferUs = 300_000)
        withSound.open(file.path, null, live = false, startUs = 0)
        assertTrue("Ende fehlt", waitFor(12_000) { out.ended })
        assertTrue("Bilder: ${out.frames.get()}, verworfen ${withSound.droppedFrames}", out.frames.get() >= 40)
    }

    /** Alle 5 ms die Stelle, [ms] lang. */
    private fun positions(ms: Long): List<Pair<Long, Long>> {
        val list = ArrayList<Pair<Long, Long>>()
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            list += System.nanoTime() / 1000 to withSound.positionUs
            Thread.sleep(5)
        }
        return list
    }

    /**
     * Pause: Die Stelle steht ab dem Druck auf Pause, und weiter geht es genau dort. Der Ton-Thread hält den Ausgang erst an, wenn er
     * wieder vorbeikommt; wartete er gerade auf Daten, lief die Stelle in der Pause weiter, bis der Ausgang leer war.
     */
    private fun pausesWhereItWas(what: String, playedUs: Long) {
        assertTrue("$what: läuft nicht (${withSound.positionUs})", waitFor(8_000) { withSound.positionUs > playedUs })
        for (round in 1..3) {
            val pressed = System.nanoTime() / 1000
            val before = withSound.positionUs
            withSound.setPaused(true)
            // So lange dauerte der Druck auf Pause selbst (belasteter Rechner).
            val took = System.nanoTime() / 1000 - pressed
            val held = positions(500).map { it.second }
            assertTrue("$what $round: in der Pause ${(held.max() - before) / 1000} ms weiter ($took µs)", held.max() - before <= took + 10_000)
            assertTrue("$what $round: in der Pause ${(before - held.min()) / 1000} ms zurück", before <= held.min())
            assertEquals("$what $round: steht in der Pause nicht still", held.first(), held.last())
            val at = System.nanoTime() / 1000
            withSound.setPaused(false)
            val after = positions(250)
            val ahead = after.maxOf { (now, us) -> (us - held.last()) - (now - at) }
            assertTrue("$what $round: beim Weiterspielen ${ahead / 1000} ms übersprungen", ahead < 80_000)
            assertTrue("$what $round: springt zurück", after.all { it.second >= held.last() })
        }
    }

    @Test
    fun pausedFilmStaysWhereItIs() {
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        pausesWhereItWas("Film", 400_000)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(15_000) { out.ended })
        assertNull(out.error)
    }

    /** Ton zu Ende, der Rest liegt noch im Ausgang: Der Ton-Thread hat nichts mehr zu schreiben und hielt ihn deshalb nie an. */
    @Test
    fun pausedAfterTheLastSoundStaysWhereItIs() {
        withSound.open(resource("/selftest/short_audio.mkv"), null, live = false, startUs = 0)
        pausesWhereItWas("Tonende", 1_850_000)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(12_000) { out.ended })
        assertNull(out.error)
    }

    /** Kurz vor Schluss angehalten: Der Film endet erst nach dem Weiterspielen. */
    @Test
    fun filmPausedJustBeforeItsEndDoesNotEnd() {
        withSound.open(resource("/selftest/audio_hole.mkv"), null, live = false, startUs = 0)
        assertTrue("kommt nicht ans Ende", waitFor(15_000) { withSound.positionUs > 5_400_000 })
        // Der Film ist 6 s lang und gilt 0,2 s vor Schluss als zu Ende.
        while (withSound.positionUs < 5_730_000) Thread.sleep(1)
        withSound.setPaused(true)
        assertTrue("schon vor der Pause zu Ende, Stelle ${withSound.positionUs}", !out.ended)
        Thread.sleep(1_200)
        assertTrue("endete in der Pause, Stelle ${withSound.positionUs}", !out.ended)
        withSound.setPaused(false)
        assertTrue("Ende fehlt, Stelle ${withSound.positionUs}", waitFor(5_000) { out.ended })
    }
}
