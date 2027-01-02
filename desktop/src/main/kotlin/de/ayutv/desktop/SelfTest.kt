package de.ayutv.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import de.ayutv.data.security.SealedStore
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import de.ayutv.desktop.data.WindowsVault
import de.ayutv.desktop.player.KeepAwake
import de.ayutv.desktop.player.VideoPlayer
import java.awt.Dimension
import java.awt.Frame
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Starttest für die CI (`DnA-TV.exe --selftest <Datei>`): den Schlüssel mit dem echten Schutz von Windows anlegen und wieder
 * öffnen, DNA Engine (FFmpeg-Bibliotheken) laden, mitgelieferte Testvideos (Blau 3DA9FC, H.264 8 Bit mit AAC und HEVC 10 Bit
 * mit AC-3) abspielen und prüfen, dass Bilder und Ton ankommen und die Farbe stimmt. Dazu ein Fenster ins Vollbild und zurück
 * schalten, auch maximiert. Ergebnis zeilenweise in die Datei.
 */
object SelfTest {
    fun run(output: String?) {
        val lines = ArrayList<String>()
        var ok = false
        try {
            val vault = vault()
            lines += "vault=$vault"
            // Fire-TV-Fernbedienung: Raw Input und Tastatur-Hook unter Windows einrichten (ohne Taste zu drücken).
            if (de.ayutv.desktop.input.WindowsRemote.isWindows) {
                val remote = de.ayutv.desktop.input.WindowsRemote(onButton = { _, _, _ -> }, isForeground = { false })
                remote.start()
                Thread.sleep(1_500)
                lines += "remote=" + (remote.problem?.let { "FEHLER $it" } ?: if (remote.running) "OK" else "beendet")
                remote.stop()
            }
            // Mit einem älteren Java steht der Faden, der die Bilder zeichnet, alle paar Sekunden (build.gradle.kts).
            val java = if (Runtime.version().feature() >= 24) "OK" else "FEHLER zu alt"
            lines += "java=$java ${Runtime.version()}"
            // Mit einem anderen steht beim Aufräumen alles, und einzelne Bilder kommen zu spät (build.gradle.kts).
            val collectors = ManagementFactory.getGarbageCollectorMXBeans().map { it.name }
            val cleanup = if (collectors.all { it.startsWith("Shenandoah") }) "OK" else "FEHLER"
            lines += "cleanup=$cleanup ${collectors.joinToString()}"
            val window = window()
            lines += "window=$window"
            val awake = if (!TvMode.isWindows || KeepAwake.reset(KeepAwake.Need.SCREEN) && KeepAwake.reset(KeepAwake.Need.PC)) "OK" else "FEHLER Windows nimmt es nicht an"
            lines += "awake=$awake"
            val player = VideoPlayer()
            lines += "video=" + if (player.gpuVideo) "gpu" else "rgb"
            lines += "engine=${player.engineVersion} ${player.error.orEmpty()}".trim()
            if (player.available) {
                val h264 = resource("blue.ts")
                val hevc10 = resource("blue10.ts")
                // Jeder Videoweg einmal: Automatisch, 10 Bit (P010) und Kompatibel (I420).
                val runs = if (player.gpuVideo) listOf("AUTO" to h264, "I420" to h264, "AUTO" to hevc10, "P010" to hevc10) else listOf("AUTO" to h264)
                ok = vault == "OK" && java == "OK" && cleanup == "OK" && window == "OK" && awake == "OK"
                player.tapAudio = true
                for ((mode, file) in runs) {
                    player.videoLayout = mode
                    val before = player.framesRendered.get()
                    player.play(file.absolutePath, null, 0)
                    val until = System.currentTimeMillis() + 30_000
                    // Bild und genug Ton. Der geht durch die Auswertung für das Ausrichten der Untertitel, je Video von vorn.
                    while ((player.framesRendered.get() <= before + 5 || player.speech.seconds() < 2) && System.currentTimeMillis() < until) Thread.sleep(200)
                    val frames = player.framesRendered.get() - before
                    val info = player.streamInfo()
                    val heard = player.speech.seconds()
                    lines += "[$mode ${file.name}] frames=$frames layout=${player.layout} video=${info?.videoCodec} audio=${info?.audioCodec} heard=$heard s error=${player.error}"
                    ok = ok && frames > 0 && heard > 0 && player.error == null
                    if (player.gpuVideo) {
                        // Auf dem Oberflächen-Thread zeichnen, wie in der App (dort werden alte Bilder freigegeben).
                        var color: Triple<Int, Int, Int>? = null
                        var drawn: String? = null
                        SwingUtilities.invokeAndWait { color = player.currentFrame()?.let { f ->
                            drawn = f.layout.name
                            val info = org.jetbrains.skia.ImageInfo(64, 36, org.jetbrains.skia.ColorType.RGBA_8888, org.jetbrains.skia.ColorAlphaType.PREMUL)
                            val surface = org.jetbrains.skia.Surface.makeRaster(info)
                            f.draw(surface.canvas, 64f, 36f)
                            val px = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot()).readPixels(info, 64 * 4, 0, 0)
                            px?.let { val at = (18 * 64 + 32) * 4; Triple(it[at].toInt() and 0xFF, it[at + 1].toInt() and 0xFF, it[at + 2].toInt() and 0xFF) }
                        } }
                        val c = color
                        lines += "[$mode ${file.name}] pixel=${c?.toList()} frame=$drawn (erwartet etwa [61, 169, 252])"
                        ok = ok && c != null && kotlin.math.abs(c.first - 61) < 25 && kotlin.math.abs(c.second - 169) < 25 && kotlin.math.abs(c.third - 252) < 25
                    }
                    player.stop()
                }
                player.release()
                h264.delete()
                hevc10.delete()
            }
        } catch (t: Throwable) {
            lines += "error=$t"
            ok = false
        }
        lines += "result=" + if (ok) "OK" else "FEHLER"
        val text = lines.joinToString("\n")
        if (output != null) File(output).writeText(text) else println(text)
        exitProcess(if (ok) 0 else 1)
    }

    /** Schlüssel anlegen, wieder öffnen, und ist die erste Fassung weg, die zweite nehmen: Jedes Mal muss das Gespeicherte lesbar sein. */
    private fun vault(): String {
        val dir = Files.createTempDirectory("dna-tv-tresor").toFile()
        try {
            val probe = File(dir, "probe.json")
            WindowsVault.install(dir)
            probe.writeSealed("Probe")
            if ("Probe" in probe.readText(Charsets.ISO_8859_1)) return "FEHLER die Datei ist lesbar"
            // Unter Windows liegt nicht der Schlüssel selbst da (32 Byte), sondern was sein Schutz daraus macht.
            if (com.sun.jna.Platform.isWindows() && File(dir, WindowsVault.KEY_FILE).length() <= 32) return "FEHLER der Schlüssel liegt offen da"
            for (lost in listOf(null, WindowsVault.KEY_FILE)) {
                lost?.let { File(dir, it).delete() }
                WindowsVault.install(dir)
                if (runCatching { probe.readSealed() }.getOrNull() != "Probe") return "FEHLER nicht wieder zu öffnen (${lost ?: "nächster Start"})"
            }
            return "OK"
        } finally {
            SealedStore.provider = null
            dir.deleteRecursively()
        }
    }

    /** Vollbild: Der Inhalt füllt genau den Monitor, danach steht das Fenster wieder dort, wo es war – auch wenn es maximiert war. */
    private fun window(): String {
        if (!TvMode.isWindows) return "OK"
        fun <T> ui(block: () -> T): T {
            var value: Result<T>? = null
            SwingUtilities.invokeAndWait { value = runCatching(block) }
            return value!!.getOrThrow()
        }
        var content = IntSize.Zero
        val window = ui {
            ComposeWindow().apply {
                setBounds(60, 50, 800, 560)
                setContent { Box(Modifier.fillMaxSize().onSizeChanged { content = it }) }
                isVisible = true
            }
        }
        val full = ui { BorderlessFullscreen(window) }
        fun state() = ui { full.measure() }!!.let { (outer, inner, monitor) -> "Fenster $outer, innen ${inner.size}, Inhalt $content, Monitor $monitor" }
        fun reached(condition: () -> Boolean): Boolean {
            val until = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < until) { if (ui(condition)) return true; Thread.sleep(50) }
            return false
        }
        fun contentIs(size: Dimension) = content.width == size.width && content.height == size.height
        try {
            for (maximized in listOf(false, true, false)) {
                val what = if (maximized) "maximiert" else "Fenster"
                ui { window.extendedState = if (maximized) Frame.MAXIMIZED_BOTH else Frame.NORMAL }
                if (!reached { full.measure()!!.let { (_, inner, _) -> inner.width > 0 && contentIs(inner.size) } }) return "FEHLER $what: Inhalt füllt das Fenster nicht: ${state()}"
                Thread.sleep(500)
                val before = ui { full.measure() }!!
                if (!ui { full.enter() }) return "FEHLER $what: Vollbild nicht angenommen"
                if (!reached { full.measure()!!.let { (outer, inner, monitor) -> outer == monitor && inner.size == monitor.size && contentIs(monitor.size) } })
                    return "FEHLER $what: Vollbild füllt den Monitor nicht: ${state()}"
                Thread.sleep(500)
                if (!ui { full.leave() }) return "FEHLER $what: Vollbild nicht verlassen"
                if (!reached { full.measure()!!.let { (outer, inner, _) -> outer == before.first && inner.size == before.second.size && contentIs(inner.size) } })
                    return "FEHLER $what: nicht wie vorher (${before.first}, innen ${before.second.size}): ${state()}"
                if (ui { window.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH } != maximized) return "FEHLER $what: danach maximiert=${!maximized}"
            }
            return "OK"
        } finally {
            ui { window.dispose() }
        }
    }

    private fun resource(name: String): File {
        val file = File.createTempFile("dna-tv-", "-$name")
        SelfTest::class.java.getResourceAsStream("/selftest/$name")!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }
}
