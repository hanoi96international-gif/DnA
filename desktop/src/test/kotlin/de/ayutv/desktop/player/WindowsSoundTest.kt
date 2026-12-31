package de.ayutv.desktop.player

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import de.ayutv.desktop.ui.VideoView
import de.ayutv.player.dna.engine.Track
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.awt.Point
import java.awt.Robot
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Bild und Ton unter Windows, am wirklichen Ausgang gemessen (CI: Windows mit virtueller Tonkarte, DNA_TONKARTE=1). Aufgenommen wird, was Windows
 * an die Tonkarte gibt. Links läuft ein Vergleichston, dessen Zeit am Lautsprecher Windows selbst nennt, rechts der geprüfte: Der Abstand der
 * beiden in der Aufnahme ist der wirkliche, auf die Probe genau.
 */
class WindowsSoundTest {
    private val closing = CopyOnWriteArrayList<() -> Unit>()

    @Before fun onlyWithASoundCard() = assumeTrue("DNA_TONKARTE fehlt", System.getenv("DNA_TONKARTE") != null)

    @After fun close() = closing.reversed().forEach { runCatching(it) }

    /** Nimmt auf, was Windows ausgibt, und merkt sich, wann in den beiden Kanälen ein Klick beginnt (Probe der Aufnahme). */
    private inner class Recorder {
        val left = CopyOnWriteArrayList<Long>()
        val right = CopyOnWriteArrayList<Long>()
        val rate: Int
        @Volatile var problem: Throwable? = null

        init {
            val (device, id) = checkNotNull(Wasapi.speaker()) { "keine Tonkarte" }
            val client = Wasapi.client(device)
            val out = PointerByReference()
            client.must("GetMixFormat", 8, out)
            val format = out.value
            val channels = format.getShort(2).toInt()
            rate = format.getInt(4)
            val frame = format.getShort(12).toInt()
            println("Tonkarte $id: $channels Kanäle, $rate Hz, ${format.getShort(14)} Bit")
            check(format.getShort(14).toInt() == 32 && channels >= 2)
            client.must("Initialize", 3, 0, LOOPBACK, 10_000_000L, 0L, format, null)
            val capture = Wasapi.service(client, "C8ADBD64-E71E-48a0-A4DE-185C395CD317")
            client.must("Start", 10)
            var on = true
            val worker = thread(name = "aufnahme") {
                runCatching {
                    val count = IntByReference()
                    val flags = IntByReference()
                    val at = LongByReference()
                    val stamp = LongByReference()
                    val quiet = longArrayOf(Long.MIN_VALUE, Long.MIN_VALUE)
                    while (on) {
                        val result = capture.call(3, out, count, flags, at, stamp)
                        check(result >= 0) { "GetBuffer 0x%08x".format(result) }
                        if (count.value == 0) {
                            Thread.sleep(3)
                            continue
                        }
                        val data: Pointer = out.value
                        if (flags.value and SILENT == 0) for (i in 0 until count.value) for (c in 0..1) {
                            if (abs(data.getFloat(i.toLong() * frame + c * 4)) < LOUD) continue
                            val sample = at.value + i
                            if (quiet[c] == Long.MIN_VALUE || sample - quiet[c] > rate / 10) (if (c == 0) left else right) += sample
                            quiet[c] = sample
                        }
                        capture.must("ReleaseBuffer", 4, count.value)
                    }
                }.onFailure { problem = it }
                client.call(11)
                capture.release(); client.release(); device.release()
            }
            closing += { on = false; worker.join() }
        }
    }

    /** Spielt auf einem Kanal alle halbe Sekunde einen Klick und merkt sich, wann der Ausgang ihn gespielt haben will. */
    private inner class Clicks(private val line: SoundLine, private val rate: Int, channel: Int, smooth: Boolean) {
        /** Meldungen: echte Zeit (ns) und Stelle (Proben). */
        private val seen = CopyOnWriteArrayList<Pair<Long, Double>>()

        init {
            var on = true
            val writer = thread(name = "klicks") {
                val block = ByteArray(rate / 100 * 4)
                var frame = 0L
                while (on) {
                    for (i in 0 until block.size / 4) {
                        val loud = (frame + i - FIRST_MS * rate / 1000) % (rate / 2) in 0 until rate / 500
                        for (c in 0..1) {
                            val v = if (loud && c == channel) 16_000 else 0
                            block[i * 4 + c * 2] = v.toByte()
                            block[i * 4 + c * 2 + 1] = (v shr 8).toByte()
                        }
                    }
                    if (line.write(block, 0, block.size) < block.size) break
                    frame += block.size / 4
                }
            }
            val position = SoundPosition()
            val watcher = thread(name = "stelle") {
                while (on) {
                    val now = System.nanoTime()
                    val at = line.position * 1_000_000 / rate
                    seen += now to (if (smooth) position.at(at, now / 1000) else at) / 1e6
                    Thread.sleep(4)
                }
            }
            closing += { on = false; writer.join(); watcher.join(); line.close() }
        }

        /** Wann (ns) war nach Angabe des Ausgangs der [n]-te Klick zu hören? */
        fun claimed(n: Int): Double {
            val at = FIRST_MS / 1000.0 + n / 2.0
            val look = seen.toList()
            val i = look.indexOfFirst { it.second >= at }
            check(i > 0) { "Klick $n kam nicht, zuletzt ${look.lastOrNull()?.second} s" }
            // Zwischen den beiden Meldungen davor und danach.
            val (t0, p0) = look[i - 1]
            val (t1, p1) = look[i]
            return t0 + (t1 - t0) * (at - p0) / (p1 - p0)
        }
    }

    private val recorder by lazy { Recorder() }
    private val reference by lazy { Clicks(checkNotNull(WasapiLine.open(48_000)) { "WASAPI geht nicht" }, 48_000, 0, smooth = false) }

    /** Wann (ns) war die Stelle [sample] der Aufnahme am Lautsprecher? */
    private fun heard(sample: Long): Double {
        val n = recorder.left.indices.minBy { abs(recorder.left[it] - sample) }
        return reference.claimed(n) + (sample - recorder.left[n]) * 1e9 / recorder.rate
    }

    private fun waitFor(ms: Long, what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!condition()) {
            recorder.problem?.let { throw it }
            assertTrue(what, System.currentTimeMillis() < until)
            Thread.sleep(50)
        }
    }

    private fun report(name: String, off: List<Double>): Pair<Double, Double> {
        val sorted = off.sorted()
        val worst = off.maxBy { abs(it) }
        println("$name: im Mittel ${"%.1f".format(sorted[sorted.size / 2])} ms, höchstens ${"%.1f".format(worst)} ms (${off.joinToString(" ") { "%.1f".format(it) }})")
        return sorted[sorted.size / 2] to worst
    }

    /** Wie weit liegt die Stelle, die ein Ausgang nennt, neben der wirklichen? (−: Er hält den Ton für gespielt, bevor er zu hören ist.) */
    private fun apart(name: String, rate: Int, line: SoundLine): Pair<Double, Double> {
        recorder; reference
        val before = recorder.right.size
        val clicks = Clicks(line, rate, 1, smooth = true)
        waitFor(20_000, "$name: Klicks fehlen, ${recorder.right.size - before}") { recorder.right.size >= before + 8 && recorder.left.size > 4 }
        Thread.sleep(300)
        val off = (2..7).map { (clicks.claimed(it) - heard(recorder.right[before + it])) / 1e6 }
        closing.removeLast().invoke()
        return report(name, off)
    }

    /** Die Stelle des Tons stimmt, bei jeder Abtastrate. Java Sound zum Vergleich. */
    @Test
    fun theSoundIsWhereTheOutputSaysItIs() {
        for (rate in listOf(48_000, 44_100)) runCatching { apart("Java Sound $rate Hz", rate, JavaSoundLine.open(rate)) }.onFailure { println("Java Sound $rate Hz: $it") }
        for (rate in listOf(48_000, 44_100, 32_000)) {
            val (_, worst) = apart("WASAPI $rate Hz", rate, checkNotNull(WasapiLine.open(rate)))
            assertTrue("$rate Hz: $worst ms daneben", abs(worst) < 10)
        }
    }

    private class Pictures : DesktopEngine.Output {
        val shown = ConcurrentHashMap<Long, Long>()
        @Volatile var ended = false
        @Volatile var error: String? = null
        val infos = CopyOnWriteArrayList<String>()
        override fun onPrepared(durationMs: Long, seekable: Boolean, live: Boolean) = Unit
        override fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?) = Unit
        override fun onFrame(frame: DesktopEngine.Frame) {
            shown[frame.timeUs] = System.nanoTime()
            frame.yuv.close()
        }
        override fun onBuffering(buffering: Boolean) = Unit
        override fun onEnded() { ended = true }
        override fun onError(message: String) { error = message }
        override fun onInfo(text: String) { infos += text }
        override fun onPcm(data: ByteArray, frames: Int, rate: Int, timeUs: Long) = Unit
    }

    /** 12 s: Bei jedem Klick (0,24 s + n/2) wechselt das Bild zwischen Schwarz und Weiß. */
    private fun clickFilm(): File = File.createTempFile("dna-", ".mkv").apply {
        deleteOnExit()
        this@WindowsSoundTest.javaClass.getResourceAsStream("/ton/klick.mkv")!!.use { from -> outputStream().use { from.copyTo(it) } }
    }

    private fun film(name: String, open: ((Int) -> SoundLine?)?): Pair<Double, Double> {
        recorder; reference
        waitFor(10_000, "Vergleichston fehlt") { recorder.left.size > 2 }
        val before = recorder.right.size
        val out = Pictures()
        val engine = DesktopEngine(OkHttpClient(), out, audioOutput = open)
        try {
            engine.open(clickFilm().path, null, live = false, startUs = 0)
            waitFor(30_000, "$name: Ende fehlt ${out.error} ${out.infos}") { out.ended }
            assertNull(out.error)
            Thread.sleep(300)
            val heard = recorder.right.drop(before)
            assertTrue("$name: ${heard.size} von 24 Klicks", heard.size == 24)
            val off = (2 until 23).map { n ->
                (checkNotNull(out.shown[(240 + n * 500) * 1_000L]) { "$name: Bild zu Klick $n fehlt" } - heard(heard[n])) / 1e6
            }
            return report(name, off)
        } finally {
            engine.release()
        }
    }

    /** Ein ganzer Film: Jedes Bild kommt, wenn sein Ton am Lautsprecher ist (−: vorher). */
    @Test
    fun picturesComeWhenTheirSoundIsHeard() {
        runCatching { film("Film über Java Sound") { JavaSoundLine.open(it) } }.onFailure { println("Film über Java Sound: $it") }
        val (_, worst) = film("Film über WASAPI", null)
        assertTrue("Bild $worst ms neben dem Ton", abs(worst) < 10)
    }

    /** Dasselbe im Fenster der App: Abgelesen wird der Bildschirm. */
    @Test
    fun theScreenChangesWhenTheSoundIsHeard() {
        recorder; reference
        waitFor(10_000, "Vergleichston fehlt") { recorder.left.size > 2 }
        val before = recorder.right.size
        val player = VideoPlayer()
        lateinit var window: ComposeWindow
        SwingUtilities.invokeAndWait {
            window = ComposeWindow().apply {
                setBounds(80, 60, 640, 420)
                isAlwaysOnTop = true
                setContent { VideoView(player, Modifier.fillMaxSize()) }
                isVisible = true
            }
        }
        closing += { SwingUtilities.invokeAndWait { window.dispose() }; player.release() }
        Thread.sleep(1_000)
        println("Fenster: ${window.renderApi}, ${DisplayRate.current()} Hz, schneller Bildweg ${player.gpuVideo}")
        // Wechsel des Punktes in der Mitte: frühestens (letztes Mal noch alt) und spätestens (neu gesehen).
        val changes = CopyOnWriteArrayList<Pair<Long, Long>>()
        var on = true
        var looks = 0
        val at = Point(window.x + window.width / 2, window.y + window.height / 2)
        val watcher = thread(name = "bildschirm") {
            val robot = Robot()
            var last = System.nanoTime()
            var bright = robot.getPixelColor(at.x, at.y).green > 128
            while (on) {
                val start = System.nanoTime()
                val now = robot.getPixelColor(at.x, at.y).green > 128
                looks++
                if (now != bright) changes += last to System.nanoTime()
                bright = now
                last = start
            }
        }
        closing += { on = false; watcher.join() }
        val started = System.nanoTime()
        SwingUtilities.invokeAndWait { player.play(clickFilm().path, null, 0) }
        waitFor(30_000, "Klicks: ${recorder.right.size - before}, Fehler ${player.error}") { recorder.right.size >= before + 23 }
        Thread.sleep(300)
        println("Bildschirm: ${looks * 1_000_000_000L / (System.nanoTime() - started)} Blicke je Sekunde, ${changes.size} Wechsel")
        val off = recorder.right.drop(before).subList(2, 23).map { click ->
            val heard = heard(click)
            val (from, to) = changes.minBy { abs((it.first + it.second) / 2 - heard) }
            ((from + to) / 2 - heard) / 1e6
        }
        val (_, worst) = report("Bildschirm", off)
        assertTrue("Bildschirm $worst ms neben dem Ton", abs(worst) < 10)
    }

    private companion object {
        const val LOOPBACK = 0x00020000
        const val SILENT = 2
        const val LOUD = 0.15f
        const val FIRST_MS = 100L
    }
}
