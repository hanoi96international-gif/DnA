package de.ayutv.player.dna.engine

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Live-TS neu verbinden (DnaReader): Ein IPTV-Server trennt, beim Neuverbinden kommen die letzten Sekunden noch einmal
 * (Zeitstempel laufen weiter) → nahtlos, nichts doppelt. Beginnt der Strom von vorn (Zeitsprung) → lückenlos weiter
 * ab einem Schlüsselbild.
 */
class LiveReconnectTest {
    private val file = javaClass.getResourceAsStream("/dna/h264_aac.ts")!!.readBytes()

    private class Collect(private val stopAfter: Int, val connections: AtomicInteger) : DnaReader.Sink {
        val samples = ArrayList<Sample>()
        val done = CountDownLatch(1)
        @Volatile var last = 0L
        override fun alive(gen: Int) = connections.get() <= stopAfter
        override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = Unit
        override fun onTracks(tracks: List<Track>) = Unit
        @Synchronized override fun onSample(sample: Sample, gen: Int) {
            if (sample.track.codec.kind == Kind.TEXT) return
            samples += sample
            last = maxOf(last, sample.timeUs + sample.durationUs)
        }
        override fun onEnded(gen: Int) = Unit
        override fun onError(message: String, fatal: Boolean) { done.countDown() }
        override fun onInfo(text: String) = Unit
        override fun onReconnect() = Unit
        override fun awaitRoom(gen: Int, limitUs: Long) = Unit
        override val lastMediaUs: Long get() = last
    }

    /** Erste Verbindung: ganze Datei; zweite: ab [secondFrom] (Bytes); dann ist Schluss. */
    private fun run(secondFrom: Int): List<Sample> {
        val connections = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val sink = Collect(stopAfter = 2, connections)
        server.createContext("/live.ts") { ex ->
            val n = connections.incrementAndGet()
            val body = when (n) {
                1 -> file
                2 -> file.copyOfRange(secondFrom - secondFrom % 188, file.size)
                else -> ByteArray(0)
            }
            ex.sendResponseHeaders(200, body.size.toLong().coerceAtLeast(1))
            ex.responseBody.use { if (body.isNotEmpty()) it.write(body) else it.write(0) }
            if (n >= 3) sink.done.countDown()
        }
        server.start()
        try {
            val reader = DnaReader(OkHttpClient(), DnaReader.Config(), sink)
            reader.open("http://127.0.0.1:${server.address.port}/live.ts", null, null, live = true)
            reader.start(1, 0, true) { _, block -> block() }
            sink.done.await(20, TimeUnit.SECONDS)
            reader.stop()
        } finally {
            server.stop(0)
        }
        return synchronized(sink) { sink.samples.toList() }
    }

    @Test
    fun overlapAfterReconnectIsDroppedAndTimeContinues() {
        val single = run(secondFrom = file.size).filter { it.track.codec.kind == Kind.VIDEO }.size
        // Zweite Verbindung wiederholt die letzten ~40 % (wie der Puffer eines IPTV-Servers).
        val samples = run(secondFrom = file.size * 6 / 10)
        val video = samples.filter { it.track.codec.kind == Kind.VIDEO }
        val audio = samples.filter { it.track.codec.kind == Kind.AUDIO }
        assertEquals("Bild doppelt", video.map { it.timeUs }.toSet().size, video.size)
        assertEquals("alle Bilder genau einmal", single, video.size)
        val audioTimes = audio.map { it.timeUs }
        assertTrue("Ton läuft zurück", audioTimes.zipWithNext().all { (a, b) -> b > a })
        // Zeit läuft weiter, nicht doppelt so lang.
        assertTrue("Medienzeit ${video.maxOf { it.timeUs }}", video.maxOf { it.timeUs } < 2_200_000)
    }

    @Test
    fun restartFromBeginningContinuesAfterLastFromKeyframe() {
        val samples = run(secondFrom = 0)
        val video = samples.filter { it.track.codec.kind == Kind.VIDEO }
        val firstPassEnd = video.take(video.size / 2).maxOf { it.timeUs }
        val second = video.drop(video.size / 2)
        assertTrue("zweiter Durchgang beginnt mit Schlüsselbild", second.first().keyframe)
        assertTrue("Zeit springt zurück: ${second.minOf { it.timeUs }} ≤ $firstPassEnd", second.minOf { it.timeUs } > firstPassEnd)
        assertEquals(video.map { it.timeUs }.toSet().size, video.size)
    }

    /** „Nur verschlüsselt“ sperrt den Sender: Das erfährt der Player gleich, nicht erst nach acht Versuchen – so lange wartete er nie. */
    @Test
    fun aBlockedChannelIsNotTriedEightTimes() {
        val reason = "Server (IP) kann kein HTTPS, und „Nur verschlüsselt“ steht auf „Durchgehend“ (Einstellungen → Netz & Daten)"
        val tries = AtomicInteger()
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sink = object : DnaReader.Sink by Collect(stopAfter = 1, AtomicInteger()) {
            override fun onError(message: String, fatal: Boolean) { if (fatal) errors += message }
        }
        val reader = DnaReader(OkHttpClient.Builder().addInterceptor { tries.incrementAndGet(); throw java.io.IOException(reason) }.build(), DnaReader.Config(), sink)
        reader.open("http://anbieter.example/live/a/b/1.ts", null, null, live = true)
        reader.start(1, 0, true) { _, block -> block() }
        val until = System.nanoTime() + 2_000_000_000
        while (errors.isEmpty() && System.nanoTime() < until) Thread.sleep(20)
        reader.stop()
        assertEquals(reason, de.ayutv.data.net.ProviderTls.blocked(errors.firstOrNull()))
        assertEquals(1, tries.get())
    }

    /**
     * Anbieter mit nur einer erlaubten Verbindung: Eine zweite lehnt er mit HTTP 460 ab, auch noch [releaseMs] nachdem die
     * erste zu ist (Kurzbericht 12.12.: RTL – 28× „HTTP 460“ in unter einer Minute, der Sender kam nie).
     */
    private inner class OneConnectionProvider(private val releaseMs: Long) : AutoCloseable {
        private val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        private var current: java.net.Socket? = null
        private var releasedAt = 0L
        /** Neue Anfrage, während die App die vorige Verbindung noch offen hielt. */
        val overlaps = AtomicInteger()
        val refused = AtomicInteger()
        val accepted = AtomicInteger()

        fun url(channel: String) = "http://127.0.0.1:${server.localPort}/live/$channel.ts"

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    kotlin.concurrent.thread(isDaemon = true) { runCatching { socket.use(::handle) } }
                }
            }
        }

        private fun hungUp(socket: java.net.Socket): Boolean = try {
            socket.soTimeout = 200
            socket.getInputStream().read() < 0
        } catch (e: java.net.SocketTimeoutException) {
            false
        } catch (e: java.io.IOException) {
            true
        }

        @Synchronized private fun admit(socket: java.net.Socket): Boolean {
            current?.let { old ->
                if (!hungUp(old)) overlaps.incrementAndGet() else {
                    current = null
                    releasedAt = System.currentTimeMillis()
                }
            }
            if (current != null || System.currentTimeMillis() - releasedAt < releaseMs) return false
            current = socket
            return true
        }

        private fun handle(socket: java.net.Socket) {
            val input = socket.getInputStream()
            var ends = 0
            while (ends < 2) when (input.read()) {
                -1 -> return
                '\n'.code -> ends++
                '\r'.code -> Unit
                else -> ends = 0
            }
            val out = socket.getOutputStream()
            if (!admit(socket)) {
                refused.incrementAndGet()
                out.write("HTTP/1.1 460 Limit\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            accepted.incrementAndGet()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(file)
            // Danach Füllpakete: Die Verbindung bleibt offen, wie bei einem laufenden Sender.
            val filler = ByteArray(188) { if (it == 0) 0x47 else if (it == 1) 0x1F else if (it == 2) 0xFF.toByte() else if (it == 3) 0x10 else 0 }
            while (true) {
                out.write(filler)
                Thread.sleep(50)
            }
        }

        override fun close() = server.close()
    }

    @Test
    fun zappingWithOnlyOneAllowedConnectionArrives() {
        val samples = AtomicInteger()
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val generation = AtomicInteger()
        val sink = object : DnaReader.Sink {
            override fun alive(gen: Int) = gen == generation.get()
            override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = Unit
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample, gen: Int) { if (gen == generation.get()) samples.incrementAndGet() }
            override fun onEnded(gen: Int) = Unit
            override fun onError(message: String, fatal: Boolean) { if (fatal) errors += message }
            override fun onInfo(text: String) = Unit
            override fun onReconnect() = Unit
            override fun awaitRoom(gen: Int, limitUs: Long) = Unit
            override val lastMediaUs: Long get() = 0L
        }
        OneConnectionProvider(releaseMs = 2_000).use { provider ->
            val reader = DnaReader(OkHttpClient(), DnaReader.Config(), sink)
            fun zapTo(channel: String): Boolean {
                val gen = generation.incrementAndGet()
                samples.set(0)
                reader.open(provider.url(channel), null, null, live = true)
                reader.start(gen, 0, true) { _, block -> block() }
                val until = System.currentTimeMillis() + 15_000
                while (samples.get() < 20 && System.currentTimeMillis() < until) Thread.sleep(20)
                return samples.get() >= 20
            }
            assertTrue("erster Sender", zapTo("eins"))
            assertTrue("RTL kommt nicht: $errors", zapTo("rtl"))
            assertTrue("dritter Sender: $errors", zapTo("drei"))
            reader.stop()
            reader.close()
            assertEquals("vorige Verbindung war beim Umschalten noch offen", 0, provider.overlaps.get())
            assertEquals(3, provider.accepted.get())
            // Zwei Ablehnungen je Umschalten (sofort, nach 1,5 s), dann ist die alte frei – kein Dauerfeuer.
            assertTrue("${provider.refused.get()} Ablehnungen", provider.refused.get() in 2..4)
            assertEquals(emptyList<String>(), errors.toList())
        }
    }
}
