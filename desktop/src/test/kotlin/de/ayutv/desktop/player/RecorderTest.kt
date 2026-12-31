package de.ayutv.desktop.player

import com.sun.net.httpserver.HttpServer
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.ProxyConfig
import de.ayutv.desktop.data.Recording
import de.ayutv.player.dna.engine.Kind
import de.ayutv.player.dna.engine.Sample
import de.ayutv.player.dna.engine.Track
import de.ayutv.player.dna.engine.TsDemuxer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors

class RecorderTest {
    /** Ein Sender, der endlos sendet. */
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            runCatching { exchange.responseBody.use { out -> while (true) { out.write(ByteArray(1880) { 0x47 }); out.flush(); Thread.sleep(10) } } }
        }
        start()
    }
    init {
        // Kein Proxy: Ohne diese Angabe wartet die erste Verbindung 5 s auf die Einstellungen.
        AppProxy.configure(ProxyConfig(), emptySet())
    }

    private val dir = Files.createTempDirectory("dna-aufnahme").toFile()
    private val recorder = Recorder(dir)
    private val url = "http://127.0.0.1:${server.address.port}/kanal.ts"

    @After
    fun close() {
        recorder.release()
        server.stop(0)
    }

    private fun recording(stop: Long, file: File = File(dir, "a.ts")) =
        Recording(id = 7, channelKey = "1:c:1", channelName = "Kanal", title = "Sendung", start = 0, stop = stop, file = file.absolutePath)

    private fun waitFor(what: String, ms: Long = 8_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            assertTrue(what, System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }

    /** Niemand stoppt die Aufnahme (Profil gewechselt): Sie endet trotzdem mit der Sendung und füllt nicht die Platte. */
    @Test
    fun endsByItself() {
        val r = recording(stop = System.currentTimeMillis() - Recorder.AFTER_END_MS + 4_000)
        recorder.start(r, url, "test")
        waitFor("nimmt nicht auf") { File(r.file).length() > 0 }
        assertTrue(recorder.busy)
        waitFor("läuft weiter") { !recorder.isRunning(7) }
        val size = File(r.file).length()
        Thread.sleep(300)
        assertEquals(size, File(r.file).length())
        assertFalse(recorder.busy)
    }

    /** Ordner nicht beschreibbar: gilt nicht als laufend, der nächste Durchlauf versucht es noch einmal. */
    @Test
    fun unwritableFileIsNotRunning() {
        val r = recording(stop = System.currentTimeMillis() + 60_000, file = dir)
        recorder.start(r, url, "test")
        waitFor("gilt als laufend") { !recorder.isRunning(7) }
    }

    /** Bilder und Ton-Rahmen in der Datei (die Aufnahme legt sie erst nach dem Start an). */
    private fun content(file: File): Pair<List<Long>, List<Long>> {
        if (!file.isFile) return emptyList<Long>() to emptyList()
        val pictures = ArrayList<Long>()
        val sound = ArrayList<Long>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { (if (sample.track.codec.kind == Kind.VIDEO) pictures else sound).add(sample.timeUs) }
        }).run { val data = file.readBytes(); feed(data, 0, data.size); flush() }
        return pictures to sound
    }

    private fun serve(path: String, answer: (String, Int) -> ByteArray?) {
        val asked = java.util.concurrent.ConcurrentHashMap<String, Int>()
        server.createContext(path) { ex ->
            val name = ex.requestURI.path.substringAfterLast('/')
            val data = answer(name, asked.merge(name, 1, Int::plus)!!)
            ex.sendResponseHeaders(if (data == null) 404 else 200, if (data == null) -1 else data.size.toLong())
            data?.let(ex.responseBody::write)
            ex.close()
        }
    }

    /** Öffentliche Sender schicken den Ton in eigenen Teilen: Die Aufnahme war bis 0.74.6 stumm. */
    @Test
    fun hlsWithSoundApart() {
        val data = File("../app/src/test/resources/dna/hls/mp4")
        serve("/teile/") { name, _ -> File(data, name).takeIf { it.isFile }?.readBytes() }
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        recorder.start(r, url.replace("kanal.ts", "teile/master.m3u8"), "test")
        waitFor("nimmt nicht auf") { content(File(r.file)).first.size == 300 }
        recorder.stop(7)
        val (pictures, sound) = content(File(r.file))
        assertEquals(300, pictures.toSet().size)
        assertTrue("${sound.size} Ton-Rahmen", sound.toSet().size > 550 && sound.toSet().size == sound.size)
    }

    /** Nach einem Abbruch schickt der Anbieter die letzten Sekunden noch einmal: In der Datei stehen sie nur einmal. */
    @Test
    fun reconnectRepeatsNothing() {
        val data = File("../app/src/test/resources/dna/hls/ts")
        val parts = (0..2).map { File(data, "bild_$it.ts").readBytes() }
        serve("/live/") { _, n -> if (n == 1) parts[0] + parts[1] else if (n == 2) parts[1] + parts[2] else null }
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        recorder.start(r, url.replace("kanal.ts", "live/1.ts"), "test")
        waitFor("verbindet nicht neu") { File(r.file).isFile && File(r.file).length() > (parts[0].size + parts[1].size + parts[2].size) * 9 / 10 }
        Thread.sleep(300)
        recorder.stop(7)
        val pictures = content(File(r.file)).first
        assertEquals("doppelte Bilder", pictures.toSet().size, pictures.size)
        assertTrue("${pictures.size} Bilder", pictures.size >= 298)
    }

    private fun other(name: String) = de.ayutv.player.RecordVersions.Version(name, url.replace("kanal.ts", "$name/2.ts"), "test")

    /** Den gewählten Sender gibt es gerade nicht: Bis 0.80.5 fragte die Aufnahme bis zum Ende der Sendung nur ihn, und die Datei blieb leer. */
    @Test
    fun takesTheOtherVersionWhenNothingComes() {
        val part = File("../app/src/test/resources/dna/hls/ts/bild_0.ts").readBytes()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        serve("/weg/") { name, _ -> asked += name; null }
        serve("/leer/") { name, _ -> asked += name; ByteArray(0) }
        serve("/gut/") { name, n -> asked += name; part.takeIf { n == 1 } }
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        recorder.start(r, url.replace("kanal.ts", "weg/1.ts"), "test") { listOf(other("leer"), other("gut")) }
        waitFor("bleibt leer: $asked", 12_000) { content(File(r.file)).first.size >= 99 }
        recorder.stop(7)
        assertTrue("$asked", asked.count { it == "1.ts" } == 2)
    }

    /** Fällt er mitten in der Sendung länger aus, geht es mit der anderen Fassung weiter, und die Uhr der Datei läuft durch. */
    @Test
    fun goesOnWithTheOtherVersion() {
        val parts = (0..2).map { File("../app/src/test/resources/dna/hls/ts/bild_$it.ts").readBytes() }
        serve("/kurz/") { _, n -> (parts[1] + parts[2]).takeIf { n == 1 } }
        serve("/lang/") { _, n -> (parts[0] + parts[1]).takeIf { n == 1 } }
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        recorder.start(r, url.replace("kanal.ts", "kurz/1.ts"), "test") { listOf(other("lang")) }
        waitFor("nimmt nicht auf") { content(File(r.file)).first.size >= 195 }
        waitFor("wechselt nicht", 20_000) { content(File(r.file)).first.size >= 390 }
        recorder.stop(7)
        val pictures = content(File(r.file)).first
        assertEquals("Die Uhr springt zurück", pictures.size, pictures.toSet().size)
        // 25 Bilder je Sekunde: An der Nahtstelle fehlt nichts, und es entsteht keine Lücke.
        val steps = pictures.sorted().zipWithNext { x, y -> y - x }
        assertTrue("größter Schritt ${steps.max()} µs", steps.max() <= 120_000)
    }

    /** Laufwerk voll: gar nicht erst anfangen, statt endlos neu zu verbinden (das kostet beim Anbieter eine Leitung). */
    @Test
    fun fullDriveDoesNotRecord() {
        val full = Recorder(dir, minFreeBytes = Long.MAX_VALUE)
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        assertFalse(full.start(r, url, "test"))
        assertFalse(full.busy)
        assertFalse(File(r.file).exists())
        assertTrue(recorder.start(r, url, "test"))
    }

    @Test
    fun stoppedByHand() {
        val r = recording(stop = System.currentTimeMillis() + 60_000)
        recorder.start(r, url, "test")
        waitFor("nimmt nicht auf") { File(r.file).length() > 0 }
        recorder.stop(7)
        assertFalse(recorder.isRunning(7))
    }

    @Test
    fun fileNamesWithoutForbiddenCharacters() {
        val name = recorder.fileFor("Kanal", "Teil 1: Anfang?\nZeile\t2", 0).name
        assertTrue(name, name.none { it in ":?\n\t" } && name.endsWith(".ts"))
    }
}
