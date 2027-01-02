package de.ayutv.desktop.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.management.GarbageCollectionNotificationInfo
import de.ayutv.desktop.ui.VideoView
import de.ayutv.player.dna.engine.Track
import okhttp3.OkHttpClient
import org.jetbrains.skiko.ExperimentalSkikoApi
import org.jetbrains.skiko.GraphicsApi
import org.jetbrains.skiko.OS
import org.jetbrains.skiko.SkiaLayerAnalytics
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import javax.management.openmbean.CompositeData
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Bild und Ton unter Windows, am wirklichen Ausgang gemessen (CI: Windows mit virtueller Tonkarte, DNA_TONKARTE=1). Aufgenommen wird, was Windows
 * an die Tonkarte gibt. Links läuft ein Vergleichston, dessen Zeit am Lautsprecher Windows selbst nennt, rechts der geprüfte: Der Abstand der
 * beiden in der Aufnahme ist der wirkliche, auf die Probe genau.
 */
@OptIn(ExperimentalSkikoApi::class)
class WindowsSoundTest {
    private val closing = CopyOnWriteArrayList<() -> Unit>()

    /** Hängt etwas, zeigt das Protokoll, wo – statt dass der Auftrag still abläuft. */
    @get:Rule val limit: TestRule = TestRule { base, description ->
        object : Statement() {
            override fun evaluate() {
                // Ein abgebrochener Test spielt weiter, und seine Klicks landen in dieser Aufnahme.
                stuck?.let { throw AssertionError("Nicht zu messen: $it läuft noch") }
                var problem: Throwable? = null
                val run = thread(name = "test", isDaemon = true) { problem = runCatching { base.evaluate() }.exceptionOrNull() }
                run.join(120_000L + ROUNDS * 20_000L)
                if (run.isAlive) {
                    Thread.getAllStackTraces().filter { it.value.isNotEmpty() }.forEach { (t, stack) -> println("${t.name}\n    " + stack.take(12).joinToString("\n    ")) }
                    stuck = description.methodName
                    throw AssertionError("${description.methodName} hängt")
                }
                problem?.let { throw it }
            }
        }
    }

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
    private inner class Clicks(private val line: SoundLine, private val rate: Int, channel: Int, smooth: Boolean, /** Hier kommt so lange nichts nach: Der Puffer läuft leer. */ stall: LongRange = LongRange.EMPTY) {
        /**
         * Meldungen: echte Zeit (ns) und Stelle (s), alle 4 ms eine. Kein CopyOnWriteArrayList: Das kopiert sie bei jeder neuen alle, nach elf Minuten über 130 MB je Sekunde.
         * Java räumte dann dauernd auf, und die Bilder kamen zu spät (01.01., ab dem 54. Film).
         */
        private val seen = ArrayList<Pair<Long, Double>>()
        /** Jeder Schritt des Ausgangs selbst, wie er ihn nennt: echte Zeit (ns), als er zu sehen war, und Stelle (s). */
        val steps = ArrayList<Pair<Long, Double>>()

        init {
            var on = true
            val writer = thread(name = "klicks") {
                val block = ByteArray(rate / 100 * 4)
                var frame = 0L
                while (on) {
                    if (frame == stall.first * rate / 1000) Thread.sleep(stall.last - stall.first)
                    for (i in 0 until block.size / 4) {
                        val loud = (frame + i - FIRST_MS * rate / 1000) % (rate / 2) in 0 until rate / 500
                        for (c in 0..1) {
                            val v = if (loud && c == channel) 16_000 else 0
                            block[i * 4 + c * 2] = v.toByte()
                            block[i * 4 + c * 2 + 1] = (v shr 8).toByte()
                        }
                    }
                    var off = 0
                    while (on && off < block.size) off += line.write(block, off, block.size - off).also { if (it == 0) Thread.sleep(2) }
                    frame += block.size / 4
                }
            }
            val position = SoundPosition()
            val watcher = thread(name = "stelle") {
                while (on) {
                    val now = System.nanoTime()
                    val at = line.position * 1_000_000 / rate
                    synchronized(steps) { if (steps.lastOrNull()?.second != at / 1e6) steps += now to at / 1e6 }
                    val heardAt = (if (smooth) position.at(at, now / 1000) else at) / 1e6
                    synchronized(seen) { seen += now to heardAt }
                    Thread.sleep(4)
                }
            }
            closing += { on = false; writer.join(); watcher.join(); line.close() }
        }

        /** Wann (ns) war nach Angabe des Ausgangs der [n]-te Klick zu hören? */
        fun claimed(n: Int): Double = synchronized(seen) {
            val at = FIRST_MS / 1000.0 + n / 2.0
            val i = seen.indexOfFirst { it.second >= at }
            check(i > 0) { "Klick $n kam nicht, zuletzt ${seen.lastOrNull()?.second} s" }
            // Zwischen den beiden Meldungen davor und danach.
            val (t0, p0) = seen[i - 1]
            val (t1, p1) = seen[i]
            return t0 + (t1 - t0) * (at - p0) / (p1 - p0)
        }
    }

    private var recorderNow: Recorder? = null
    private val recorder: Recorder get() = recorderNow ?: Recorder().also { recorderNow = it }
    private var referenceNow: Clicks? = null
    private val reference: Clicks get() = referenceNow ?: newReference().also { referenceNow = it }
    private fun newReference() = Clicks(checkNotNull(WasapiLine.open(48_000)) { "WASAPI geht nicht" }, 48_000, 0, smooth = false)

    /** Wann (ns) war die Stelle [sample] der Aufnahme am Lautsprecher? */
    private fun heard(sample: Long): Double {
        val n = recorder.left.indices.minBy { abs(recorder.left[it] - sample) }
        return reference.claimed(n) + (sample - recorder.left[n]) * 1e9 / recorder.rate
    }

    private fun waitFor(ms: Long, what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!condition()) {
            recorderNow?.problem?.let { throw it }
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
    private fun apart(name: String, rate: Int, line: SoundLine, stall: LongRange = LongRange.EMPTY): Pair<Double, Double> {
        recorder; reference
        val before = recorder.right.size
        val clicks = Clicks(line, rate, 1, smooth = true, stall)
        waitFor(20_000, "$name: Klicks fehlen, ${recorder.right.size - before}") { recorder.right.size >= before + 8 && recorder.left.size > 4 }
        Thread.sleep(300)
        val off = (2..7).map { (clicks.claimed(it) - heard(recorder.right[before + it])) / 1e6 }
        closing.removeLast().invoke()
        return report(name, off)
    }

    /**
     * Jeder Schritt von Java Sound neben der Aufnahme: wie weit (ms) er die Stelle im Augenblick des Schritts zu früh (+) oder zu spät nennt. Damit lässt
     * sich [SoundPosition] am Rechner nachrechnen.
     */
    @Test
    fun theStepsOfJavaSound() {
        for (round in 1..3) {
            recorder; reference
            val before = recorder.right.size
            val clicks = Clicks(JavaSoundLine.open(48_000), 48_000, 1, smooth = true)
            waitFor(60_000, "Klicks fehlen") { recorder.right.size >= before + 42 }
            Thread.sleep(300)
            val heard = (2..41).map { FIRST_MS / 1000.0 + it / 2.0 to heard(recorder.right[before + it]) / 1e9 }
            val steps = synchronized(clicks.steps) { clicks.steps.toList() }
            closing.removeLast().invoke()
            val began = heard.first().second
            println("Schritte von Java Sound, Runde $round (Zeit in ms: Stelle minus wirkliche Stelle in ms): " + steps.mapNotNull { (ns, at) ->
                val t = ns / 1e9
                val i = heard.indexOfLast { it.second <= t }
                if (i < 0 || i == heard.lastIndex) return@mapNotNull null
                val (p0, t0) = heard[i]
                val (p1, t1) = heard[i + 1]
                "${((t - began) * 1000).toInt()}:${"%.1f".format(java.util.Locale.ROOT, (at - p0 - (t - t0) * (p1 - p0) / (t1 - t0)) * 1000)}"
            }.joinToString(" "))
        }
    }

    /** Die Stelle des Tons stimmt, bei jeder Abtastrate. Java Sound zum Vergleich. */
    @Test
    fun theSoundIsWhereTheOutputSaysItIs() {
        for (rate in listOf(48_000, 44_100)) runCatching { apart("Java Sound $rate Hz", rate, JavaSoundLine.open(rate)) }.onFailure { println("Java Sound $rate Hz: $it") }
        for (rate in listOf(48_000, 44_100, 32_000)) {
            val (_, worst) = apart("WASAPI $rate Hz", rate, checkNotNull(WasapiLine.open(rate)))
            assertTrue("$rate Hz: $worst ms daneben", abs(worst) < 10)
        }
        val (_, worst) = apart("WASAPI nach Leerlauf", 48_000, checkNotNull(WasapiLine.open(48_000)), stall = 1_000L..1_600L)
        assertTrue("Nach einem Leerlauf: $worst ms daneben", abs(worst) < 10)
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
        for ((name, open) in listOf<Pair<String, ((Int) -> SoundLine)?>>("Film über Java Sound" to { JavaSoundLine.open(it) }, "Film über WASAPI" to null)) {
            val (_, worst) = film(name, open)
            assertTrue("$name: Bild $worst ms neben dem Ton", abs(worst) < 10)
        }
    }

    /** Das Tongerät in den Einstellungen von Windows aus- und einschalten. */
    private fun show(device: String, on: Boolean) {
        val out = PointerByReference()
        val made = Native.load("ole32", Ole::class.java).CoCreateInstance(Wasapi.guid("870af99c-171d-4f9e-af0d-e63df40c2bc9"), null, 23, Wasapi.guid("f8679f50-850a-41cf-9c72-430f290290c8"), out)
        check(made >= 0) { "PolicyConfig 0x%08x".format(made) }
        Wasapi.Com(out.value).run {
            must("SetEndpointVisibility", 14, WString(device), if (on) 1 else 0)
            release()
        }
    }

    @Suppress("FunctionName")
    private interface Ole : Library { fun CoCreateInstance(kind: Pointer, outer: Pointer?, context: Int, id: Pointer, result: PointerByReference): Int }

    /** Das Gerät verschwindet mitten im Film und kommt wieder (Kopfhörer, Fernseher aus): Das Bild läuft weiter, danach passt wieder beides. */
    @Test
    fun soundComesBackWithTheDevice() {
        val cable = checkNotNull(Wasapi.speaker()) { "keine Tonkarte" }.let { (device, id) -> device.release(); id }
        val out = Pictures()
        val engine = DesktopEngine(OkHttpClient(), out)
        closing += { engine.release() }
        engine.open(clickFilm().path, null, live = false, startUs = 0)
        waitFor(15_000, "Bilder fehlen ${out.error}") { out.shown.size > 50 }
        closing += { show(cable, true) }
        show(cable, false)
        waitFor(5_000, "Windows hat noch ein Tongerät") { Wasapi.speaker()?.first?.release() == null }
        val without = out.shown.size
        Thread.sleep(1_500)
        assertTrue("Ohne Tongerät nur ${out.shown.size - without} Bilder in 1,5 s", out.shown.size - without > 60)
        show(cable, true)
        waitFor(10_000, "Tongerät kommt nicht wieder") { Wasapi.speaker()?.first?.release() != null }
        reference
        waitFor(10_000, "Vergleichston fehlt") { recorder.left.size > 2 }
        assertNull(out.error)
        val back = recorder.right.size
        // Der Film dauert nur 12 s: noch einmal von vorn. Einen neuen Ausgang versucht die Engine alle 5 s.
        out.shown.clear()
        engine.seekTo(0)
        waitFor(12_000, "Ton kommt nicht wieder ${out.error} ${out.infos}") { recorder.right.size >= back + 6 }
        // Aufgenommen ist der Ton, kurz bevor er zu hören ist: Das Bild zum letzten Klick kommt erst noch.
        Thread.sleep(300)
        val off = recorder.right.subList(back + 1, back + 6).map { click ->
            val at = heard(click)
            (0 until 24).mapNotNull { out.shown[(240 + it * 500) * 1_000L] }.map { (it - at) / 1e6 }.minBy { abs(it) }
        }
        val (_, worst) = report("Nach dem Wiederkommen", off)
        assertTrue("Bild $worst ms neben dem Ton", abs(worst) < 10)
    }

    /**
     * Dasselbe im Fenster der App: Abgelesen wird der Bildschirm. Der Prüfrechner hat keinen echten: Windows setzt dort sofort zusammen statt
     * zum Bildwechsel. Wie lange das dauert, misst [box] vorher, und nur dieser eine Wert wird der App vorgegeben. Wie sie auf einem echten
     * Bildschirm den Bildwechsel trifft, prüft [PictureDelayTest].
     */
    @Test
    fun theScreenChangesWhenTheSoundIsHeard() {
        val fixed = box("Fläche")
        // Der erste Film der App braucht am längsten bis zum ersten Bild, die folgenden zeigen, wie gleichmäßig es läuft.
        val bad = (1..ROUNDS).mapNotNull { n ->
            screen("Bildschirm $n", fixed)
        }
        translated()
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Was Java beim Übersetzen an Speicher brauchte. Den räumt es danach am Stück weg, und wer dabei selbst welchen braucht, steht so lange ([WindowsSoundTest.Interface]). */
    private fun translated() {
        val name = javax.management.ObjectName("com.sun.management:type=DiagnosticCommand")
        val text = java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(name, "compilerMemory", arrayOf(arrayOf<String>()), arrayOf(Array<String>::class.java.name)) as String
        println("Beim Übersetzen gebraucht, das meiste zuerst:\n" + text.lines().take(14).joinToString("\n"))
    }

    private interface Processes : Library {
        fun OpenProcess(access: Int, inherit: Boolean, id: Int): Pointer?
        fun SetPriorityClass(process: Pointer, level: Int): Boolean
        fun CloseHandle(handle: Pointer): Boolean
    }

    /** Ein anderes Programm belegt alle Rechenkerne (Update, Virenscanner): Jedes Bild kommt trotzdem, wenn sein Ton zu hören ist. Erst zum Vergleich ohne Vorrang. */
    @Test
    fun theScreenKeepsUpWhileAnotherProgramComputes() {
        val fixed = box("Fläche")
        val code = File(File.createTempFile("dna-", "").apply { delete(); mkdirs() }, "Busy.java").apply {
            writeText("""public class Busy { public static void main(String[] a) throws Exception {
                for (int i = 0; i < Runtime.getRuntime().availableProcessors(); i++) { Thread t = new Thread(() -> { while (true) Thread.onSpinWait(); }); t.setDaemon(true); t.start(); }
                System.out.println("los"); System.in.read(); } }""")
        }
        val other = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, code.path).redirectErrorStream(true).start()
        closing += { other.destroyForcibly().waitFor() }
        assertEquals("los", other.inputStream.bufferedReader().readLine())
        // Beide wie vom Nutzer gestartet. Der Prüfrechner gibt sonst allem „niedriger als normal“ mit.
        val own = checkNotNull(Precedence.level())
        closing += { Precedence.set(own) }
        Precedence.set(Precedence.NORMAL)
        Native.load("kernel32", Processes::class.java).run {
            val process = checkNotNull(OpenProcess(0x0200, false, other.pid().toInt())) { "Programm nicht zu öffnen" }
            assertTrue(SetPriorityClass(process, Precedence.NORMAL))
            CloseHandle(process)
        }
        Precedence.off = true
        closing += { Precedence.off = false }
        println("Unter Last, ohne Vorrang: " + (runCatching { screen("Unter Last, ohne Vorrang", fixed) }.getOrElse { it.toString() } ?: "alles pünktlich"))
        Precedence.off = false
        assertNull(screen("Unter Last", fixed))
    }

    /**
     * Ein zweites Programm, das nichts tut als jede Millisekunde auf die Uhr zu sehen, auf jedem Rechenkern für sich und mit dem höchsten Vorrang, den Windows ohne Weiteres gibt: Kam es auf
     * einem nicht dran, stand dieser Kern (bei GitHub ein virtueller, den sein Wirt anhält), und mit ihm der Faden, der gerade darauf lief. Lief es überall weiter, lag es an der App oder an
     * Java. Beide lesen denselben Zähler von Windows, die Zeiten sind direkt vergleichbar.
     *
     * Und es sieht von außen nach, worauf der Faden der Oberfläche wartet ([watch]): Von innen ginge das nur, indem Java alle Fäden anhält.
     *
     * Bis 02.01. war es ein einziger Faden für alle Kerne: Stand ein anderer als seiner, sagte er nichts dazu (53311367310, die Oberfläche 70 ms, er keine).
     */
    private class Witness : AutoCloseable {
        private class Gap(val core: Int, val from: Long, val to: Long)
        private val gaps = CopyOnWriteArrayList<Gap>()
        /** Was den Faden der Oberfläche gerade aufhielt (ns), siehe [watch]. */
        private val looks = CopyOnWriteArrayList<Pair<Long, String>>()
        private val jna = File(Native::class.java.protectionDomain.codeSource.location.toURI()).path
        private val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-Xmx32m", "-XX:+UseSerialGC", "-Dfile.encoding=UTF-8", "-cp", jna,
            File(File.createTempFile("dna-", "").apply { delete(); mkdirs() }, "Witness.java").apply { writeBytes(checkNotNull(WindowsSoundTest::class.java.getResourceAsStream("/Witness.java")).readBytes()) }.path)
            .redirectErrorStream(true).start()
        private val lines = process.inputStream.bufferedReader(Charsets.UTF_8)
        /** So weit gehen die Uhren beider Programme höchstens auseinander (ms), samt dem Weg der Meldung. */
        val apartMs: Long

        init {
            val theirs = generateSequence { lines.readLine() }.onEach { if ("Picked up" !in it && it.toLongOrNull() == null) println("Zeuge: $it") }.firstNotNullOf { it.toLongOrNull() }
            apartMs = abs(System.nanoTime() - theirs) / 1_000_000
            Native.load("kernel32", Processes::class.java).run {
                OpenProcess(0x0200, false, process.pid().toInt())?.let {
                    SetPriorityClass(it, Precedence.HIGH)
                    CloseHandle(it)
                }
            }
            thread(name = "zeuge", isDaemon = true) {
                runCatching {
                    lines.forEachLine { line ->
                        val (core, from, to) = line.split(' ', limit = 3)
                        if (core == "O") looks += from.toLong() to to else gaps += Gap(core.toInt(), from.toLong(), to.toLong())
                    }
                }.onFailure { println("Zeuge: $it") }
            }
        }

        /** Ab jetzt sieht er nach, worauf der Faden [id] dieses Programms wartet, wenn er über 6 ms an einer Aufgabe ist. Bei [since] steht, seit wann (ns), 0 = an keiner. */
        fun watch(id: Int, since: Pointer) {
            looks.clear()
            process.outputStream.run {
                write("${ProcessHandle.current().pid()} $id ${Pointer.nativeValue(since)}\n".toByteArray())
                flush()
            }
            val until = System.nanoTime() + 20_000_000_000
            while (looks.none { it.first == 0L } && System.nanoTime() < until) Thread.sleep(5)
            check(looks.firstOrNull()?.second == "bereit") { "Der Zeuge sieht die Oberfläche nicht: ${looks.firstOrNull()}" }
        }

        /** Was er dabei sah (ms seit [from]). */
        fun looked(from: Long, to: Long): String = looks.filter { it.first in from..to }.joinToString("") { (ns, what) -> "\n        nach %.0f ms: $what".format((ns - from) / 1e6) }

        fun during(from: Long, to: Long): List<String> = gaps.filter { it.from < to && it.to > from }.sortedBy { it.from }.map { "Kern ${it.core} stand %.1f ms".format((it.to - it.from) / 1e6) }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    private val witness: Witness by lazy { Witness().also { closing.add(0) { it.close() }; println("Zeuge: läuft, Uhren höchstens ${it.apartMs} ms auseinander") } }

    /**
     * Wann Java selbst alle Threads der App anhielt, nicht nur für die Speicherbereinigung, und wann es Heap an Windows zurückgab (ns, mit Grund). Steht im Protokoll, das
     * `desktop/build.gradle.kts` einschaltet.
     */
    private fun holds(zeroNs: Long): List<Triple<Long, Long, String>> = File("build/halte.log").takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { line ->
        HOLD.find(line)?.destructured?.let { (end, why, reached, total) ->
            val to = zeroNs + end.toLong()
            Triple(to - total.toLong(), to, "Java hielt an: $why ${total.toLong() / 1_000_000} ms, davon ${reached.toLong() / 1_000_000} bis alle standen")
        } ?: RETURNED.find(line)?.destructured?.let { (end, size, ms) ->
            val to = zeroNs + end.toLong()
            Triple(to - (ms.toDouble() * 1e6).toLong(), to, "Java gab $size Heap zurück, $ms ms")
        }
    }

    /**
     * Was den Rechner aufhielt: Pausen der Speicherbereinigung und Lücken, in denen selbst ein Thread mit höchstem Vorrang nicht drankam (ns).
     *
     * Gemessen wird nur, was die App nicht stört. Bis 02.01. sah ein weiterer Thread jede Millisekunde nach, in welcher Methode der zeichnende gerade war. Java hält dafür jedes Mal alle
     * Threads an, und einmal in rund 30 Filmen dauerte das 19 bis 28 ms: Das Bild kam 18 und 19 ms zu spät, weil gemessen wurde (53287333684, 53288317623).
     */
    private inner class Stalls : AutoCloseable {
        private val found = CopyOnWriteArrayList<Triple<Long, Long, String>>()
        private val zeroNs = System.nanoTime() - ManagementFactory.getRuntimeMXBean().uptime * 1_000_000
        @Volatile private var on = true
        private val listener = NotificationListener { n, _ ->
            if (n.type == GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION) GarbageCollectionNotificationInfo.from(n.userData as CompositeData).let {
                found += Triple(zeroNs + it.gcInfo.startTime * 1_000_000, zeroNs + it.gcInfo.endTime * 1_000_000, "${it.gcName} (${it.gcCause}) ${it.gcInfo.duration} ms")
            }
        }
        private val beans = ManagementFactory.getGarbageCollectorMXBeans().filterIsInstance<NotificationEmitter>().onEach { it.addNotificationListener(listener, null, null) }
        private val watch = thread(name = "lücken", priority = Thread.MAX_PRIORITY) {
            var last = System.nanoTime()
            while (on) {
                Thread.sleep(1)
                val now = System.nanoTime()
                if (now - last > 6_000_000) found += Triple(last, now, "Lücke ${(now - last) / 1_000_000} ms")
                last = now
            }
        }

        fun during(from: Long, to: Long): String {
            val all = (found + holds(zeroNs).filter { it.second - it.first > 1_500_000 }).filter { it.first < to && it.second > from }.map { it.third } +
                witness.during(from, to)
            return all.joinToString(", ").ifEmpty { "nichts" }
        }

        /** Alles, was Java seit [from] an Windows zurückgab. */
        fun returned(from: Long): String = holds(zeroNs).filter { it.second > from && "zurück" in it.third }.joinToString("; ") { "%.0f: ${it.third}".format((it.first - from) / 1e6) }.ifEmpty { "nichts" }

        override fun close() {
            on = false
            watch.join()
            beans.forEach { it.removeNotificationListener(listener) }
        }
    }

    private interface Cores : Library { fun GetCurrentProcessorNumber(): Int; fun GetCurrentThreadId(): Int }

    /**
     * Was den Thread der Oberfläche aufhielt: jede seiner Aufgaben über 2 ms (ns), auf welchem Kern sie begann und endete und wie lange er dabei rechnete. Dieselbe Zeit wie vergangen heißt:
     * Windows hielt ihn für laufend. Worauf er sonst wartete, sieht [Witness] von außen. Von innen nachzusehen hielt alle Threads an, und am 02.01. stand dadurch auch alles andere 64 ms
     * (53311367310).
     */
    private inner class Interface : java.awt.EventQueue(), AutoCloseable {
        private val cores = Native.load("kernel32", Cores::class.java)
        private val load = Load()
        private val long = CopyOnWriteArrayList<Triple<Long, Long, String>>()
        /** Seit wann er an seiner Aufgabe ist, für den Zeugen. */
        private val since = Memory(8).apply { setLong(0, 0) }

        init {
            var id = 0
            SwingUtilities.invokeAndWait { id = cores.GetCurrentThreadId() }
            witness.watch(id, since)
            java.awt.Toolkit.getDefaultToolkit().systemEventQueue.push(this)
            // Sieht er wirklich etwas? Einmal absichtlich aufgehalten, bis er es meldet. Mit festen 30 ms und 50 ms danach kam die Meldung einmal in 30 Filmen nicht an (53319242352).
            val from = System.nanoTime()
            fun seen() = witness.looked(from, System.nanoTime())
            fun enough() = seen().let { "wartet" in it && "ntdll" in it && "jvm" in it }
            SwingUtilities.invokeAndWait { while (!enough() && System.nanoTime() - from < 5_000_000_000) Thread.sleep(5) }
            check(enough()) { "Der Zeuge sieht nicht, worauf die Oberfläche wartet: ${seen()}" }
            val seen = seen()
            if (!shown) println("Zeuge, zur Probe aufgehalten, Java ${System.getProperty("java.vm.version")}:$seen")
            shown = true
        }

        override fun dispatchEvent(event: java.awt.AWTEvent) {
            val core = cores.GetCurrentProcessorNumber()
            val worked = load.thread()
            val from = System.nanoTime()
            since.setLong(0, from)
            try {
                super.dispatchEvent(event)
            } finally {
                since.setLong(0, 0)
                val to = System.nanoTime()
                if (to - from > 2_000_000) long += Triple(from, to, "gerechnet %.1f ms, Kern $core → ${cores.GetCurrentProcessorNumber()}".format(load.ms(load.thread() - worked)))
            }
        }

        fun during(from: Long, to: Long) = long.filter { it.first < to && it.second > from }.map { Triple(it.first, it.second, it.third + witness.looked(it.first, it.second)) }

        override fun close() = SwingUtilities.invokeAndWait { pop() }
    }

    /** Wie viel jedes andere Programm in einer Zeit rechnete. */
    private class Others {
        private fun now() = ProcessHandle.allProcesses().toList().associate { it.pid() to (it.info().command().orElse("?").substringAfterLast('\\') to it.info().totalCpuDuration().orElse(java.time.Duration.ZERO).toMillis()) }
        private val before = now()
        fun most(): String = now().mapNotNull { (id, now) -> (now.second - (before[id]?.second ?: 0)).takeIf { it > 50 }?.let { "${now.first} $it ms" to it } }.sortedByDescending { it.second }.take(6).joinToString(", ") { it.first }
    }

    /** Zählt, wie lange gerechnet wurde (ns): dieser Thread, die ganze App, und wie lange Rechenkerne frei waren. */
    private class Load {
        private interface Cycles : Library {
            fun QueryThreadCycleTime(thread: Pointer, cycles: LongByReference): Boolean
            fun QueryProcessCycleTime(process: Pointer, cycles: LongByReference): Boolean
            fun QueryIdleProcessorCycleTime(bytes: IntByReference, cycles: Pointer): Boolean
            fun GetCurrentThread(): Pointer
            fun GetCurrentProcess(): Pointer
        }
        private val native = Native.load("kernel32", Cycles::class.java)
        private val cores = Runtime.getRuntime().availableProcessors()
        /** Takte je ns: Ein Thread rechnet eine Weile ohne Pause. */
        private val rate = (1..5).maxOf {
            val from = System.nanoTime()
            val before = thread()
            while (System.nanoTime() - from < 10_000_000) Thread.onSpinWait()
            (thread() - before).toDouble() / (System.nanoTime() - from)
        }
        fun thread() = LongByReference().also { native.QueryThreadCycleTime(native.GetCurrentThread(), it) }.value
        private fun app() = LongByReference().also { native.QueryProcessCycleTime(native.GetCurrentProcess(), it) }.value
        private fun idle() = Memory(8L * cores).let { native.QueryIdleProcessorCycleTime(IntByReference(8 * cores), it); it.getLongArray(0, cores).sum() }
        fun now() = longArrayOf(thread(), app(), idle())
        fun ms(cycles: Long) = cycles / rate / 1e6
        fun each(from: LongArray, to: LongArray) = List(3) { (to[it] - from[it]) / rate / 1e6 }
        fun between(from: LongArray, to: LongArray) = "selbst %.0f, App %.0f, frei %.0f ms".format(*Array(3) { (to[it] - from[it]) / rate / 1e6 })
    }

    /** Wann die Oberfläche ein Bild zu zeichnen beginnt und wann es an Windows übergeben ist. */
    private class Drawing : SkiaLayerAnalytics {
        val begun = CopyOnWriteArrayList<Long>()
        val given = CopyOnWriteArrayList<Long>()
        private val load = Load()
        private val loads = java.util.concurrent.ConcurrentHashMap<Long, LongArray>()
        /** Im Mittel aller Bilder: selbst, App, frei (ms). */
        fun usual(): String = all().mapNotNull { (from, to) -> loads[from]?.let { a -> loads[to]?.let { load.each(a, it) } } }
            .let { all -> List(3) { n -> all.map { it[n] }.sorted().let { it[it.size / 2] } } }.let { "selbst %.1f, App %.1f, frei %.1f ms".format(*it.toTypedArray()) }
        fun load(from: Long, to: Long) = loads[from]?.let { a -> loads[to]?.let { load.between(a, it) } } ?: "?"
        override fun device(skikoVersion: String, os: OS, api: GraphicsApi, deviceName: String?) = object : SkiaLayerAnalytics.DeviceAnalytics {
            override fun beforeFrameRender() { begun += System.nanoTime().also { loads[it] = load.now() } }
            override fun afterFrameRender() { given += System.nanoTime().also { loads[it] = load.now() } }
        }
        /** Anfang und Ende jedes Zeichnens. Beim ersten fragt die Oberfläche zweimal an, bevor das erste fertig ist. */
        fun all(): List<Pair<Long, Long>> = begun.toList().let { from -> given.map { to -> from.last { it <= to } to to } }
        /** Dauer in ms: mittlere und längste. */
        fun took(): String = all().map { (it.second - it.first) / 1e6 }.sorted().let { "%.1f, längstens %.1f ms".format(it[it.size / 2], it.last()) }
    }

    private fun window(drawing: Drawing, content: @Composable () -> Unit): ComposeWindow {
        lateinit var window: ComposeWindow
        SwingUtilities.invokeAndWait {
            window = ComposeWindow(skiaLayerAnalytics = drawing).apply {
                setBounds(80, 60, 640, 420)
                isAlwaysOnTop = true
                val window: java.awt.Window = this
                setContent { CompositionLocalProvider(LocalVideoWindow provides window) { content() } }
                isVisible = true
            }
        }
        closing += { SwingUtilities.invokeAndWait { window.dispose() } }
        return window
    }

    /**
     * Eine einfache Fläche, die sich ständig ändert, auf dem kurzen Weg: höchstens ein Bild je Bildwechsel. Liefert, wie lange ein Bild auf
     * diesem Rechner von der Übergabe an Windows bis auf den Schirm braucht (µs).
     */
    private fun box(name: String): Long {
        val drawing = Drawing()
        val window = window(drawing) {
            var tick by remember { mutableLongStateOf(0L) }
            LaunchedEffect(Unit) { while (true) withFrameNanos { tick = it } }
            Canvas(Modifier.fillMaxSize()) { drawRect(if (tick / 100_000_000 % 2 == 0L) Color.Black else Color.White) }
        }
        lateinit var way: ShortWay
        SwingUtilities.invokeAndWait { way = checkNotNull(ShortWay.of(window)) { "Kurzer Bildweg geht nicht" }.apply { rate = DisplayRate.current(); enter() } }
        Thread.sleep(1_000)
        val seen = CopyOnWriteArrayList<Long>()
        val screen = WindowsScreen(window.x + 320, window.y + 210) { _, ns -> seen += ns }
        val from = drawing.given.size
        val pictures = screen.pictures
        Thread.sleep(3_000)
        val perSecond = (drawing.given.size - from) / 3
        println("$name: $perSecond gezeichnet je Sekunde, ${(screen.pictures - pictures) / 3} zu sehen, eins braucht im Mittel ${drawing.took()}")
        println("$name: Zähler von Windows, alle 2 ms und dazwischen gleich noch einmal: " + (1..6).joinToString("  ") { Thread.sleep(2); "${ScreenClock.raw()} ${ScreenClock.raw()}" } + "; brauchbar: ${ScreenClock.composed() ?: "nein"}")
        ScreenClock.beat()?.let { beat ->
            println("$name: Windows nennt einen Wechsel alle ${"%.2f".format(beat.periodNs / 1e6)} ms, der letzte vor ${"%.1f".format((System.nanoTime() - beat.atNs) / 1e6)} ms; " +
                "gelesene Wechsel dagegen " + seen.takeLast(12).joinToString(" ") { "%.1f".format(Math.floorMod(it - beat.atNs, beat.periodNs) / 1e6) })
        } ?: println("$name: Windows nennt keinen Bildwechsel")
        screen.close()
        // Die Übergabe ist erst danach vermerkt: Manches Bild ist da schon einen Hauch zu sehen. Deshalb die nächstliegende, nicht die davor.
        val toScreen = seen.map { at -> (at - drawing.given.minBy { abs(it - at) }) / 1000 }.sorted()
        println("$name: von der Übergabe bis zu sehen ${toScreen.joinToString(" ") { "%.1f".format(it / 1e3) }} ms")
        SwingUtilities.invokeAndWait { way.leave() }
        closing.removeLast().invoke()
        assertTrue("$perSecond Bilder je Sekunde bei ${way.rate} Hz", perSecond <= way.rate * 1.1)
        return toScreen[toScreen.size / 2]
    }

    /** Liefert, was nicht stimmt: Die übrigen Runden zeigen, ob es immer so ist. */
    private fun screen(name: String, fixedScreenUs: Long): String? {
        recorder; reference
        waitFor(10_000, "Vergleichston fehlt") { recorder.left.size > 2 }
        awayFromTheMinute()
        val before = recorder.right.size
        val player = VideoPlayer()
        // Der Weg eines Bildes: abgegeben, gezeichnet, an Windows übergeben, zu sehen.
        val drawn = CopyOnWriteArrayList<Pair<Long, Long>>()
        player.delay.trace = { from, to -> drawn += from to to }
        // Und jede Station davor, samt dem, was dort aufhielt.
        val stations = java.util.concurrent.ConcurrentLinkedQueue<Triple<Long, String, Long>>()
        player.steps = { what, timeUs -> stations += Triple(System.nanoTime(), what, timeUs) }
        player.delay.fixedScreenUs = fixedScreenUs
        val drawing = Drawing()
        val window = window(drawing) { VideoView(player, Modifier.fillMaxSize()) }
        Thread.sleep(1_000)
        println("$name: ${window.renderApi}, ${DisplayRate.current()} Hz, schneller Bildweg ${player.gpuVideo}")
        val seen = CopyOnWriteArrayList<Long>()
        val scale = window.graphicsConfiguration.defaultTransform.scaleX
        val screen = WindowsScreen(((window.x + window.width / 2) * scale).toInt(), ((window.y + window.height / 2) * scale).toInt()) { _, ns -> seen += ns }
        witness
        val stalls = Stalls()
        val surface = Interface()
        val others = Others()
        val trace = if (TRACE && traced < 3) WindowsTrace() else null
        try {
            SwingUtilities.invokeAndWait { player.play(clickFilm().path, null, 0) }
            waitFor(30_000, "Klicks: ${recorder.right.size - before}, Fehler ${player.error}") { recorder.right.size >= before + 23 }
            Thread.sleep(300)
            // Der Film läuft weiter, und beim Auswerten käme sonst der letzte Klick noch dazu.
            val changes = seen.toList()
            trace?.stop()
            screen.problem?.let { throw it }
            val steps = recorder.right.drop(before).subList(0, 23).map { click ->
                val heard = heard(click)
                val seen = changes.minBy { abs(it - heard) }
                // Das Bild zum Klick: das, das der Zeit nach am ehesten seins ist.
                val (from, to) = drawn.minBy { abs(it.first + player.pictureDelayUs * 1000 - heard) }
                val begun = drawing.begun.firstOrNull { it >= to } ?: to
                val given = drawing.given.firstOrNull { it >= to } ?: to
                listOf(from - heard, to - from, begun - to, given - begun, seen - given).joinToString("/") { "%.0f".format(it.toDouble() / 1e6) }
            }
            println("$name: abgegeben gegen Ton/aufgenommen/begonnen/übergeben/zu sehen, ms: ${steps.joinToString("  ")}")
            println("$name: aufgenommen ${drawn.size}, übergeben ${drawing.given.size}, eins braucht im Mittel ${drawing.took()}, ${screen.pictures} auf dem Bildschirm, " +
                "davon nicht gelesen ${screen.missed}, ${changes.size} Wechsel, ${player.pictureDelayUs / 1000.0} ms früher abgegeben, Rechenkerne ${Runtime.getRuntime().availableProcessors()}")
            println("$name: %d Ausgaben von anderem, zuletzt %s".format(screen.others.size, screen.others.entries.maxByOrNull { it.key }?.value ?: "keine"))
            val first = heard(recorder.right[before])
            println("$name: länger als gedacht (ms nach dem ersten Klick): " + stations.filter { "statt" in it.second || "Uhr" in it.second }.take(20).joinToString("; ") { (ns, what, _) -> "%.0f %s".format((ns - first) / 1e6, what) }.ifEmpty { "nichts" })
            // Jedes Bild, das pünktlich bei der Oberfläche war und trotzdem nicht gleich gezeichnet wurde.
            val draws = drawing.all().sortedBy { it.first }
            val waiting = stations.filter { it.second == "Oberfläche" && it.first > first - 260_000_000 }.mapNotNull { (ns, _, timeUs) ->
                draws.firstOrNull { it.second >= ns }?.takeIf { it.first - ns > 4_000_000 }?.let { Triple(ns, it.first, timeUs) }
            }
            println("$name: ${waiting.size} Bilder erst über 4 ms nach der Oberfläche gezeichnet; zurückgegebener Speicher (ms nach dem ersten Klick): ${stalls.returned(first.toLong())}")
            for ((ns, _, timeUs) in waiting.take(6)) {
                fun after(at: Long) = "%.1f".format((at - ns) / 1e6)
                val near = ns - 25_000_000..ns + 45_000_000
                println("$name: Bild ${timeUs / 1000} wartet bei der Oberfläche, ${"%.0f".format((ns - first) / 1e6)} ms nach dem ersten Klick (ms danach): " +
                    (stations.filter { it.first in near && (it.second == "Oberfläche" || it.second == "ab") }.map { (at, what, of) -> at to "$what ${of / 1000}" } +
                        drawn.filter { it.second in near }.map { it.second to "aufgenommen" } + draws.filter { it.first in near }.map { (from, to) -> from to "gezeichnet %.1f ms".format((to - from) / 1e6) } +
                        surface.during(near.first, near.last).map { (from, to, what) -> from to "AUFGABE %.1f ms: %s".format((to - from) / 1e6, what) }).sortedBy { it.first }.joinToString("; ") { "${after(it.first)} ${it.second}" } +
                    "; Rechner stand: " + stalls.during(near.first, near.last))
            }
            println("$name: am längsten gezeichnet (ms nach dem ersten Klick): " + drawing.all().sortedByDescending { it.second - it.first }.take(8)
                .joinToString("; ") { (from, to) -> "%.0f ms bei %.0f (%s, %s)".format((to - from) / 1e6, (from - first) / 1e6, stalls.during(from, to), drawing.load(from, to)) })
            println("$name: gezeichnet im Mittel ${drawing.usual()}; andere Programme: ${others.most()}")
            // Jedes verspätete Bild mit seiner Vorgeschichte: wann gezeichnet (Anfang:Dauer) und wann Windows etwas ausgab, in ms nach seinem Ton.
            for (click in recorder.right.drop(before).subList(0, 23)) {
                val heard = heard(click)
                val off = (changes.minBy { abs(it - heard) } - heard) / 1e6
                if (abs(off) < 8) continue
                fun near(ns: Long) = ns > heard - 160_000_000 && ns < heard + 60_000_000
                println("$name: %.1f ms daneben; gezeichnet ".format(off) + drawing.all().filter { near(it.first) }.joinToString(" ") { (from, to) -> "%.0f:%.1f".format((from - heard) / 1e6, (to - from) / 1e6) } +
                    "; ausgegeben " + screen.shown.filter(::near).joinToString(" ") { "%.0f".format((it - heard) / 1e6) + screen.others[it]?.let { at -> "[fremd $at]" }.orEmpty() } + "; Rechner stand: " + stalls.during(heard.toLong() - 160_000_000, heard.toLong() + 60_000_000))
            }
            // Wann Windows ein Bild nahm, das die App ihm übergeben hatte: sonst nach etwa 1 ms. Hält es das vorige fest, wartet das nächste Zeichnen so lange.
            val shown = screen.shown.toList()
            // Gezählt wird ab dem Anfang des Zeichnens: Dass es übergeben ist, vermerkt die App manchmal erst 2 ms danach, da war es schon zu sehen. Galt dann die nächste
            // Ausgabe als seine, sah ein pünktliches Bild 17 bis 19 ms verspätet aus (01.01., vier von acht). Kommt erst das nächste, war es mit ihm zusammen zu sehen.
            val ours = shown.filter { screen.others[it] == null }
            val drawnAll = drawing.all()
            val taken = drawnAll.withIndex().filter { it.value.second > first - 260_000_000 }.mapNotNull { (i, picture) ->
                val next = drawnAll.getOrNull(i + 1)?.second ?: Long.MAX_VALUE
                ours.firstOrNull { it >= picture.first }?.takeIf { it < next }?.let { picture.second to (it - picture.second) / 1e6 }
            }
            val slow = drawing.all().filter { it.first > first - 260_000_000 && it.second - it.first > 5_000_000 }
            println("$name: Windows nahm %d von %d Bildern erst nach über 5 ms, längstens %.1f ms; %d gingen im nächsten auf; %d Zeichnungen länger als 5 ms"
                .format(taken.count { it.second > 5 }, taken.size, taken.maxOf { it.second }, drawnAll.count { it.second > first - 260_000_000 } - taken.size, slow.size))
            // Was davor und dazwischen war: andere Ausgaben, Pausen, freie Rechenkerne.
            for ((at, ms) in taken.filter { it.second > 5 }) {
                val next = drawing.given.firstOrNull { it > at } ?: continue
                fun after(ns: Long) = "%.1f".format((ns - at) / 1e6)
                println("$name: verspätet angenommen, %.1f ms nach der Übergabe bei %.0f; davor ausgegeben %s, danach %s; das nächste begonnen %s, übergeben %s; bis dahin %s; Rechner stand: %s".format(
                    ms, (at - first) / 1e6, shown.filter { it < at - 1_000_000 }.takeLast(4).joinToString(" ") { after(it) + screen.others[it]?.let { rect -> "[fremd $rect]" }.orEmpty() },
                    shown.filter { it >= at - 1_000_000 }.take(3).joinToString(" ") { after(it) + screen.others[it]?.let { rect -> "[fremd $rect]" }.orEmpty() },
                    drawing.begun.firstOrNull { it > at }?.let(::after) ?: "?", after(next), drawing.load(at, next), stalls.during(at - 20_000_000, next)))
                println("$name: der Weg dorthin (ms nach der Übergabe, Bild): " + (stations.filter { it.first in at - 110_000_000..at + 5_000_000 }.map { (ns, what, timeUs) -> ns to "$what ${timeUs / 1000}" } +
                    drawing.all().filter { it.first in at - 110_000_000..at + 5_000_000 }.map { (from, to) -> from to "gezeichnet %.1f ms".format((to - from) / 1e6) }).sortedBy { it.first }.joinToString("; ") { "${after(it.first)} ${it.second}" })
            }
            taken.filter { it.second > 5 }.maxByOrNull { it.second }?.let { (at, ms) ->
                trace?.lines(at - 30_000_000, at + (ms * 1e6).toLong() + 5_000_000, at, drawing.given.toList())?.let { lines ->
                    traced++
                    println("$name: Takt von Windows: ${trace.beats()}")
                    println("$name: was Windows dabei tat (ms nach der Übergabe):\n" + lines.take(1_500).joinToString("\n"))
                }
            }
            println("$name: die ersten Zeichnungen (ms nach dem ersten Klick): " + drawing.all().dropWhile { it.second < drawn[0].first }.take(24)
                .joinToString(" ") { (from, to) -> "%.0f:%.1f".format((from - first) / 1e6, (to - from) / 1e6) })
            // So lange steht das erste Bild, bis sein Ton kommt: Die Oberfläche meldet es, niemand wartet die Frist ab.
            val stood = (first - 240e6 - drawing.given.first { it >= drawn[0].second }) / 1e6
            println("$name: Ton ${"%.0f".format(stood)} ms nach dem ersten Bild")
            // Das erste Bild steht schon, ab dem zweiten läuft der Ton. Hier wechselt noch nichts zu sehen, gerechnet ist es ab der Übergabe.
            val early = (1..12).map { n -> (drawing.given.first { it >= drawn[n].second } + fixedScreenUs * 1_000 - (first - 240e6 + n * 20e6)) / 1e6 }
            report("$name, zweites bis dreizehntes Bild", early)
            if (early.any { abs(it) >= 8 }) {
                fun near(ns: Long) = ns > first - 300e6 && ns < first + 60e6
                println("$name: Anfang daneben (ms nach dem ersten Klick); gezeichnet " + drawing.all().filter { near(it.first) }.joinToString(" ") { (from, to) -> "%.0f:%.1f".format((from - first) / 1e6, (to - from) / 1e6) } +
                    "; ausgegeben " + shown.filter(::near).joinToString(" ") { "%.0f".format((it - first) / 1e6) + screen.others[it]?.let { at -> "[fremd $at]" }.orEmpty() })
            }
            val (_, worst) = report(name, recorder.right.drop(before).subList(0, 23).map { click ->
                val heard = heard(click)
                (changes.minBy { abs(it - heard) } - heard) / 1e6
            })
            // Zu sehen wechselt nur jedes 25. Bild etwas. Bis 02.01. wurden nur diese geprüft, und die Oberfläche stand unbemerkt in jedem vierten Film einmal 50 bis 150 ms.
            // Jedes andere zählt ab der Übergabe an Windows, sein Ton liegt zwischen den Klicks.
            val clicks = recorder.right.drop(before).subList(0, 23).map(::heard)
            val off = stations.filter { it.second == "Oberfläche" && it.third in 240_000L..11_240_000L }.sortedBy { it.first }.mapNotNull { (ns, _, timeUs) ->
                val at = (timeUs - 240_000) / 500_000.0
                val n = at.toInt().coerceAtMost(21)
                val heard = clicks[n] + (at - n) * (clicks[n + 1] - clicks[n])
                drawnAll.firstOrNull { it.first >= ns }?.let { timeUs / 1_000 to (it.second + fixedScreenUs * 1_000 - heard) / 1e6 }
            }.toMap()
            val missing = (240L..11_240L step 20).filter { it !in off }
            val late = off.filter { abs(it.value) >= 10 }
            println("$name: ${off.size} Bilder gegen den Ton, im Mittel %.1f ms, höchstens %.1f ms; %d über 10 ms daneben%s; %d fehlen%s".format(
                off.values.sorted()[off.size / 2], off.values.maxBy { abs(it) }, late.size, late.entries.joinToString("") { " ${it.key}:%.0f".format(it.value) }, missing.size, missing.take(20).joinToString("") { " $it" }))
            return listOfNotNull(
                "$name: ${late.size} Bilder mindestens 10 ms neben dem Ton (Bild:ms)${late.entries.take(20).joinToString("") { " ${it.key}:%.0f".format(it.value) }}".takeIf { late.isNotEmpty() },
                "$name: ${missing.size} Bilder kamen nicht an, ab ${missing.firstOrNull()} ms".takeIf { missing.isNotEmpty() },
                "$name: Ton erst $stood ms nach dem ersten Bild".takeIf { stood >= 400 },
                "$name: Anfang ${early.joinToString(" ") { "%.1f".format(it) }}".takeIf { early.any { abs(it) >= 10 } },
                "$name: ${changes.size} von 24 Wechseln".takeIf { changes.size != 24 },
                "$name: $worst ms neben dem Ton".takeIf { abs(worst) >= 10 },
            ).joinToString("\n").ifEmpty { null }
        } finally {
            trace?.close()
            stalls.close()
            surface.close()
            screen.close()
            closing.removeLast().invoke()
            SwingUtilities.invokeAndWait { player.release() }
        }
    }

    /**
     * Wartet, bis die nächsten 15 Sekunden keine volle Minute enthalten. Zu jeder gibt die Uhr der Taskleiste etwas aus, auch ausgeblendet. Der Bildschirm des
     * Prüfrechners hat keinen Bildwechsel: Windows setzt ihn sofort zusammen, sobald sich etwas ändert, dann aber einen Takt lang (16 ms) nicht mehr. Kommt das Bild
     * der App gleich nach der Uhr, nimmt Windows es erst danach. Die Mitschrift (53195985430) zeigt es, und alle neun Bilder, die auf dem freien Rechner um
     * mehr als 6 ms verspätet waren, lagen auf einer vollen Minute. Die App kann das nicht verhindern: Wann die Uhr dran ist, sagt ihr niemand.
     */
    private fun awayFromTheMinute() {
        val second = System.currentTimeMillis() % 60_000
        if (second !in 2_000..45_000) Thread.sleep(Math.floorMod(2_000 - second, 60_000L))
    }

    private companion object {
        /** Die Probe des Zeugen steht schon im Protokoll. */
        @Volatile var shown = false
        /** Ein Test, der nicht fertig wurde und noch läuft. */
        @Volatile var stuck: String? = null
        val RETURNED = Regex("""^\[(\d+)ns].*Concurrent Uncommit: (\S+), \d+ regions, ([\d.]+)ms""")
        val HOLD = Regex("""^\[(\d+)ns].*Safepoint "([^"]+)".*Reaching safepoint: +(\d+) ns.*Total: +(\d+) ns""")
        const val LOOPBACK = 0x00020000
        const val SILENT = 2
        const val LOUD = 0.15f
        const val FIRST_MS = 100L
        /** So viele Filme nacheinander auf dem Bildschirm. */
        val ROUNDS = System.getenv("DNA_RUNDEN")?.toIntOrNull() ?: 3
        /** Bei den ersten drei Filmen mit einem verspätet angenommenen Bild: mitschreiben, was Windows dabei tat. */
        val TRACE = System.getenv("DNA_SPUR") == "true"
        @Volatile var traced = 0
    }
}
