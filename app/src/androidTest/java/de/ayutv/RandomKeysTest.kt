package de.ayutv

import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random

/**
 * Drückt zufällige Tasten der Fernbedienung quer durch die App (Menüs, Einstellungen, Player), wie es kein Plan vorsieht.
 * Rot wird der Test, wenn die App abstürzt (dann endet der ganze Lauf) oder die Bedienung hängt. Gleicher [Random]-Anfang
 * (`-e seed`), gleiche Tasten: So lässt sich ein Fund wiederholen. Aufruf: ci/run-random-keys.sh.
 */
@RunWith(AndroidJUnit4::class)
class RandomKeysTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private fun log(s: String) { android.util.Log.i(TAG, s) }

    /** Läuft gerade eine Taste, und seit wann? Der Wächter sieht nach, woran sie hängt. */
    @Volatile private var pressedAt = 0L

    @Test
    fun randomKeys() {
        val args = InstrumentationRegistry.getArguments()
        val seed = args.getString("seed")?.toLong() ?: 1L
        val seconds = args.getString("sekunden")?.toLong() ?: 60L
        val container = app.container
        runBlocking {
            container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
            if (container.db.playlists().all().isEmpty()) {
                val base = "http://10.0.2.2:8000"
                val id = container.playlists.add(PlaylistEntity(name = "Zufall", type = PlaylistType.M3U, url = "$base/playlist.m3u", epgUrl = "$base/epg.xml"))
                container.playlists.sync(id)
            }
        }
        // Wie auf einem schwachen Stick: einfache Kacheln, eigene Wege beim Zeichnen.
        if (args.getString("schwach") != null) de.ayutv.ui.UiPerformance.force(true)
        val random = Random(seed)
        fun open() = app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // Hat die App das Bild und nimmt Tasten an? Während eines Seitenwechsels kurz nicht.
        fun focused(waitMs: Long): Boolean {
            val end = System.currentTimeMillis() + waitMs
            while (true) {
                if (container.foreground?.get()?.let { !it.isFinishing && it.hasWindowFocus() } == true) return true
                if (System.currentTimeMillis() > end) return false
                Thread.sleep(100)
            }
        }
        open()
        if (!focused(60_000)) fail("App geht nicht auf, vorn liegt: ${UncleanEndTest.frontWindow()}")
        Thread.sleep(5_000)
        watchHangs(closely = args.getString("nachsehen") != null)
        val until = System.currentTimeMillis() + seconds * 1000
        var pressed = 0
        var reopened = 0
        var worst = 0L
        val pages = HashMap<String, Int>()
        val recent = ArrayDeque<String>()
        var reported = 0
        while (System.currentTimeMillis() < until) {
            val top = container.foreground?.get()
            // Startseite des Geräts, eine andere App oder ein Fenster des Systems: erst zurück, sonst neu öffnen.
            if (top == null || !focused(4_000)) {
                if (container.foreground?.get()?.isFinishing == false) {
                    inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                }
                if (!focused(1_500)) {
                    open()
                    reopened++
                    focused(15_000)
                }
                continue
            }
            pages.merge(top.javaClass.simpleName, 1, Int::plus)
            val code = nextKey(random)
            val long = code == KeyEvent.KEYCODE_DPAD_CENTER && random.nextInt(20) == 0
            val burst = if (!long && random.nextInt(12) == 0) 2 + random.nextInt(8) else 1
            recent.addLast(KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_") + (if (long) " lang" else "") + if (burst > 1) "×$burst" else "")
            if (recent.size > 15) recent.removeFirst()
            pressedAt = System.nanoTime()
            // Wechselt gerade das Fenster, lehnt Android die Taste ab: kein Fehler der App.
            runCatching {
                repeat(burst) {
                    val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
                    inst.sendKeySync(down)
                    if (long) {
                        Thread.sleep(600)
                        inst.sendKeySync(KeyEvent.changeTimeRepeat(down, android.os.SystemClock.uptimeMillis(), 1))
                    }
                    inst.sendKeySync(KeyEvent(KeyEvent.ACTION_UP, code))
                }
            }.onFailure { log("Taste ${recent.last()}: ${it.javaClass.simpleName}"); Thread.sleep(500) }
            val took = (System.nanoTime() - pressedAt) / 1_000_000 / burst
            pressedAt = 0
            if (took > SLOW_MS) log("$took ms für ${recent.last()} in ${top.javaClass.simpleName}, davor $recent")
            worst = maxOf(worst, took)
            pressed += burst
            if (pressed - reported >= 200) {
                reported = pressed
                log("$pressed Tasten, $pages, neu geöffnet $reopened, längste $worst ms, ${usage()}")
            }
            Thread.sleep(if (random.nextInt(8) == 0) 1_200L else random.nextInt(180).toLong())
        }
        log("ENDE seed=$seed: $pressed Tasten, $pages, neu geöffnet $reopened, längste $worst ms, ${usage()}")
        assertTrue("Bedienung hing $worst ms", worst < HANG_MS)
        assertTrue("nur $pressed Tasten", pressed > seconds)
    }

    /**
     * Steht eine Taste länger an, den Hauptthread zeigen: Damit ist klar, wer ihn aufhält. [closely]: auch die Bildausgabe ansehen. Das hält
     * die App selbst an – auf dem gebremsten Gerät 2 s, und Android brach den Lauf nach 5 s ab (26.12.). Nur zum Suchen, nie zum Prüfen.
     */
    private fun watchHangs(closely: Boolean) = Thread {
        val main = Looper.getMainLooper().thread
        var looked = 0L
        while (true) {
            Thread.sleep(250)
            val since = pressedAt.takeIf { it != 0L } ?: continue
            val ms = (System.nanoTime() - since) / 1_000_000
            if (ms > SLOW_MS) {
                val all = main.stackTrace
                val own = all.filter { "de.ayutv" in it.className }.take(6).joinToString(" < ") { "${it.fileName}:${it.lineNumber}" }
                // Auch die Stelle ganz oben: Am 30.12. hing es in OkHttp, zu sehen war nur unsere Zeile, die es aufrief.
                log("seit $ms ms: " + if (own.isEmpty()) all.take(4).toString() else "$own, darin ${all.take(3).joinToString(" < ")}")
            }
            if (ms > SLOW_MS && main.stackTrace.firstOrNull()?.methodName == "nSyncAndDrawFrame") log("  Zeichen-Faden: ${drawing()}")
            if (closely && ms > LOOK_MS && looked != since) {
                looked = since
                Thread { lookAtDisplay() }.start()
            }
        }
    }.apply { isDaemon = true }.start()

    /**
     * Der Hauptthread wartet auf den Zeichen-Faden – und worauf wartet der? Rechnet er (R, die Zeit wächst), wartet er auf die Grafik des
     * Emulators (goldfish_pipe), auf die Bildausgabe des Systems (binder), auf ein fertiges Bild (sync_file) oder auf einen anderen Faden (futex)?
     * Nur Dateien des eigenen Prozesses: Anders als debuggerd hält das nichts an.
     */
    private fun drawing(): String = runCatching {
        File("/proc/self/task").listFiles().orEmpty().filter { t -> runCatching { File(t, "comm").readText().trim() }.getOrNull().orEmpty().let { it == "RenderThread" || it.startsWith("hwuiTask") } }.joinToString { t ->
            val stat = File(t, "stat").readText().substringAfterLast(") ").split(' ')
            val call = runCatching { File(t, "syscall").readText().trim().split(' ') }.getOrElse { listOf(it.javaClass.simpleName) }
            val fd = call.getOrNull(1)?.takeIf { call[0] in FD_CALLS }?.let { java.lang.Long.decode(it) }
            val on = fd?.let { runCatching { java.nio.file.Files.readSymbolicLink(File("/proc/self/fd/$it").toPath()).toString() }.getOrDefault("fd $it") }
            "${File(t, "comm").readText().trim()} ${stat[0]}, gerechnet ${(stat[11].toLong() + stat[12].toLong()) * 10} ms, ${CALLS[call[0]] ?: call[0]}" + (on?.let { " $it" } ?: "")
        }
    }.getOrElse { it.toString() }

    private fun shell(command: String): List<String> =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().readLines()

    /**
     * Steht die Bildausgabe („dequeueBuffer failed“, am 24. und 25.12. mehrmals beim Verlassen des Players)? Währenddessen nachsehen, wer
     * wartet: der Zeichen-Faden der App, die Bildausgabe des Systems (surfaceflinger) oder ihr Treiber (composer), und welches Fenster seine
     * Bilder nicht loswird. Das Schnelle zuerst: Nach 5 s beendet Android den Test. Die Aufzeichnung (atrace) startet das Skript, es holt sie
     * nach einem Abbruch auch selbst ab.
     */
    private fun lookAtDisplay() {
        // Woran genau steht ein Faden? Geht nur mit Root (Testgerät).
        fun stacks(what: String, pid: String, threads: (String) -> Boolean) = runCatching {
            val started = System.nanoTime()
            val blocks = shell("debuggerd -b $pid").joinToString("\n").split("\n\n").filter { "sysTid=" in it }
            log("$what (${(System.nanoTime() - started) / 1_000_000} ms, ${blocks.size} Fäden)")
            for (block in blocks) {
                val lines = block.trim().lines()
                if (!threads(lines.first { "sysTid=" in it })) continue
                val frames = lines.filter { it.trim().startsWith("#") }.map { it.trim().substringAfterLast("/").take(110) }
                log("  ${lines.first { "sysTid=" in it }.substringBefore(" sysTid")}: " + frames.take(16).joinToString(" < "))
            }
        }.onFailure { log("$what: $it") }
        stacks("Zeichen-Faden", "${android.os.Process.myPid()}") { "\"RenderThread\"" in it }
        val flinger = shell("pidof surfaceflinger").firstOrNull()?.trim().orEmpty()
        stacks("Bildausgabe", flinger) { "sysTid=$flinger" in it }
        runCatching {
            var layer = ""
            val started = System.nanoTime()
            val out = shell("dumpsys SurfaceFlinger")
            // Über 1 s heißt: Der Dienst selbst steht („appears to be unresponsive“).
            log("SurfaceFlinger: ${out.size} Zeilen in ${(System.nanoTime() - started) / 1_000_000} ms" + out.filter { "unresponsive" in it }.joinToString { " · $it" })
            // Nur die Fenster der App: Welche Bilder sind in Arbeit, welche warten auf die Anzeige?
            for (line in out) {
                if (line.startsWith("+ ")) layer = line
                if ("ayutv" in layer && Regex("queued-frames=[1-9]|mRefreshPending=1|FIFO|state=|parent=|zOrder|^\\+ .*BufferQueue").containsMatchIn(line)) log("  " + line.trim().take(260))
            }
        }.onFailure { log("SurfaceFlinger: $it") }
        stacks("Treiber", shell("pidof android.hardware.graphics.composer@2.3-service android.hardware.graphics.composer@2.1-service").firstOrNull()?.trim()?.substringBefore(' ').orEmpty()) { true }
        runCatching {
            val lines = shell("atrace --async_dump -b 4096 gfx view")
            val time = Regex("\\s(\\d+\\.\\d+): tracing_mark_write: (.*)")
            val marks = lines.mapNotNull { line -> time.find(line)?.let { Triple(line.trim().substringBefore('-'), it.groupValues[1].toDouble(), it.groupValues[2]) } }
            val end = marks.maxOfOrNull { it.second } ?: 0.0
            log("Aufzeichnung: ${lines.size} Zeilen, ${marks.size} Marken")
            for (thread in listOf("surfaceflinger", "RenderThread")) {
                val recent = marks.filter { it.first == thread && it.second > end - 1.5 && it.third.startsWith("B|") }.map { it.third.substringAfterLast("|").take(70) }
                log("  $thread, letzte 1,5 s: " + recent.groupingBy { it.replace(Regex("\\d+"), "N") }.eachCount().entries.sortedByDescending { it.value }.take(45).joinToString { "${it.key}×${it.value}" })
            }
            marks.filter { it.first == "surfaceflinger" && it.third.startsWith("C|") && "ayutv" in it.third }.takeLast(12).forEach { log("  ${it.second} ${it.third.take(150)}") }
        }.onFailure { log("Aufzeichnung: $it") }
    }

    /** Wächst hier etwas ohne Ende, wird irgendwo nicht aufgeräumt. */
    private fun usage(): String {
        val r = Runtime.getRuntime()
        return "Speicher ${(r.totalMemory() - r.freeMemory()) shr 20} MB, nativ ${android.os.Debug.getNativeHeapAllocatedSize() shr 20} MB, " +
            "Fäden ${File("/proc/self/task").list()?.size}, Dateien ${File("/proc/self/fd").list()?.size}"
    }

    private fun nextKey(random: Random): Int {
        var n = random.nextInt(KEYS.sumOf { it.second })
        for ((key, weight) in KEYS) {
            n -= weight
            if (n < 0) return key
        }
        return KeyEvent.KEYCODE_BACK
    }

    private companion object {
        const val TAG = "AyuKeys"
        const val SLOW_MS = 1_500L
        /** Nach 4 s gibt Android das Warten auf ein freies Bild auf: vorher nachsehen. */
        const val LOOK_MS = 1_500L
        /** Systemaufrufe auf x86_64, wie /proc/…/syscall sie nennt; bei [FD_CALLS] steht zuerst, auf welche Datei. */
        val CALLS = mapOf("0" to "read", "1" to "write", "7" to "poll", "16" to "ioctl", "35" to "nanosleep", "202" to "futex", "232" to "epoll_wait", "271" to "ppoll", "281" to "epoll_pwait")
        val FD_CALLS = setOf("0", "1", "16")
        /** Ab 5 s bietet Android an, die App zu schließen; der Emulator darf etwas langsamer sein. */
        const val HANG_MS = 8_000L
        val KEYS = listOf(
            KeyEvent.KEYCODE_DPAD_DOWN to 22, KeyEvent.KEYCODE_DPAD_UP to 14, KeyEvent.KEYCODE_DPAD_RIGHT to 18, KeyEvent.KEYCODE_DPAD_LEFT to 14,
            KeyEvent.KEYCODE_DPAD_CENTER to 20, KeyEvent.KEYCODE_BACK to 9, KeyEvent.KEYCODE_MENU to 4, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to 4,
            KeyEvent.KEYCODE_CHANNEL_UP to 3, KeyEvent.KEYCODE_CHANNEL_DOWN to 3, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to 3, KeyEvent.KEYCODE_MEDIA_REWIND to 3,
            KeyEvent.KEYCODE_5 to 1, KeyEvent.KEYCODE_1 to 1, KeyEvent.KEYCODE_INFO to 1, KeyEvent.KEYCODE_GUIDE to 1, KeyEvent.KEYCODE_CAPTIONS to 1,
        )
    }
}
