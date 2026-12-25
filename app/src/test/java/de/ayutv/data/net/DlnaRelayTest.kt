package de.ayutv.data.net

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress

/** Weiterleitung zum Fernseher gegen einen kleinen Anbieter-Server im Test. */
class DlnaRelayTest {
    private val provider = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val base get() = "http://127.0.0.1:${provider.address.port}"
    private val client = OkHttpClient()
    private var seenAgent: String? = null
    private val movie = ByteArray(100_000) { (it % 251).toByte() }

    init {
        // Live-Strom (TS): verlangt die Kennung der App, sonst 403 (wie manche Anbieter).
        provider.createContext("/live/u/p/381.ts") { ex ->
            seenAgent = ex.requestHeaders.getFirst("User-Agent")
            if (seenAgent != "DnA-Agent") { ex.sendResponseHeaders(403, -1); ex.close(); return@createContext }
            ex.responseHeaders.add("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(ByteArray(4_000) { 0x47 }) }
        }
        // Film mit Byte-Bereichen.
        provider.createContext("/movie/u/p/9.mp4") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            if (range != null) {
                val from = range.removePrefix("bytes=").substringBefore('-').toInt()
                ex.responseHeaders.add("Content-Range", "bytes $from-${movie.size - 1}/${movie.size}")
                ex.sendResponseHeaders(206, (movie.size - from).toLong())
                ex.responseBody.use { it.write(movie, from, movie.size - from) }
            } else {
                ex.sendResponseHeaders(200, movie.size.toLong())
                ex.responseBody.use { it.write(movie) }
            }
        }
        // HLS: Hauptliste → Fassung → drei Segmente, abgeschlossen.
        provider.createContext("/hls/master.m3u8") { ex ->
            val text = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=5000000\nhigh.m3u8\n"
            ex.sendResponseHeaders(200, 0); ex.responseBody.use { it.write(text.toByteArray()) }
        }
        provider.createContext("/hls/high.m3u8") { ex ->
            val text = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nseg1.ts\n#EXTINF:2,\nseg2.ts\n#EXTINF:2,\nseg3.ts\n#EXT-X-ENDLIST\n"
            ex.sendResponseHeaders(200, 0); ex.responseBody.use { it.write(text.toByteArray()) }
        }
        provider.createContext("/hls/") { ex ->
            val name = ex.requestURI.path.substringAfterLast('/')
            val n = name.removePrefix("seg").removeSuffix(".ts").toIntOrNull()
            if (n == null) { ex.sendResponseHeaders(404, -1); ex.close(); return@createContext }
            ex.sendResponseHeaders(200, 0); ex.responseBody.use { it.write(ByteArray(1_000) { n.toByte() }) }
        }
        provider.start()
    }

    @After
    fun stop() = provider.stop(0)

    @Test
    fun liveStreamWithAppAgent() {
        DlnaRelay(client, "$base/live/u/p/381.ts", "DnA-Agent", live = true, InetAddress.getLoopbackAddress()).use { relay ->
            assertTrue(relay.url.endsWith("/stream.ts"))
            client.newCall(Request.Builder().url(relay.url).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("video/mp2t", r.header("Content-Type"))
                assertEquals("Streaming", r.header("transferMode.dlna.org"))
                assertTrue(r.header("contentFeatures.dlna.org")!!.startsWith("DLNA.ORG_OP=00"))
                assertEquals(4_000, r.body.bytes().size)
            }
            assertEquals("DnA-Agent", seenAgent)
        }
    }

    @Test
    fun movieWithRanges() {
        DlnaRelay(client, "$base/movie/u/p/9.mp4", null, live = false, InetAddress.getLoopbackAddress()).use { relay ->
            assertEquals("video/mp4", relay.mime)
            client.newCall(Request.Builder().url(relay.url).header("Range", "bytes=1000-").build()).execute().use { r ->
                assertEquals(206, r.code)
                assertEquals("bytes 1000-99999/100000", r.header("Content-Range"))
                assertArrayEquals(movie.copyOfRange(1000, movie.size), r.body.bytes())
            }
            // HEAD ohne Abruf beim Anbieter.
            client.newCall(Request.Builder().url(relay.url).head().build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("bytes", r.header("Accept-Ranges"))
            }
        }
    }

    @Test
    fun hlsStitchedToTs() {
        DlnaRelay(client, "$base/hls/master.m3u8", null, live = true, InetAddress.getLoopbackAddress()).use { relay ->
            assertEquals("video/mp2t", relay.mime)
            client.newCall(Request.Builder().url(relay.url).build()).execute().use { r ->
                val bytes = r.body.bytes()
                assertEquals(3_000, bytes.size)
                assertEquals(1, bytes[0].toInt()); assertEquals(3, bytes[2_999].toInt())
            }
        }
    }

    /** Ton in eigenen Teilen (hier fMP4): Der Fernseher bekommt Bild und Ton in einem Strom. */
    @Test
    fun hlsWithSoundApart() {
        provider.createContext("/teile/") { ex ->
            val data = javaClass.getResourceAsStream("/dna/hls/mp4/" + ex.requestURI.path.substringAfterLast('/'))?.readBytes()
            ex.sendResponseHeaders(if (data == null) 404 else 200, if (data == null) -1 else data.size.toLong())
            data?.let(ex.responseBody::write)
            ex.close()
        }
        DlnaRelay(client, "$base/teile/master.m3u8", null, live = true, InetAddress.getLoopbackAddress()).use { relay ->
            client.newCall(Request.Builder().url(relay.url).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("video/mp2t", r.header("Content-Type"))
                val kinds = HashMap<de.ayutv.player.dna.engine.Kind, Int>()
                de.ayutv.player.dna.engine.TsDemuxer(object : de.ayutv.player.dna.engine.TsDemuxer.Output {
                    override fun onTracks(tracks: List<de.ayutv.player.dna.engine.Track>) = Unit
                    override fun onSample(sample: de.ayutv.player.dna.engine.Sample) { kinds.merge(sample.track.codec.kind, 1, Int::plus) }
                }).run {
                    val bytes = r.body.bytes()
                    feed(bytes, 0, bytes.size)
                    flush()
                }
                assertEquals(300, kinds[de.ayutv.player.dna.engine.Kind.VIDEO])
                assertTrue("$kinds", kinds[de.ayutv.player.dna.engine.Kind.AUDIO]!! > 550)
            }
        }
        // Nicht zu finden: eine Absage mit Grund statt endlosem Warten.
        DlnaRelay(client, "$base/teile/fehlt.m3u8", null, live = true, InetAddress.getLoopbackAddress()).use { relay ->
            client.newCall(Request.Builder().url(relay.url).build()).execute().use { r -> assertEquals(502, r.code) }
        }
    }

    /** HLS für den LG: Die Weiterleitung holt nur Adressen aus ihren eigenen Listen, keine, die sich ein Gerät im Netz ausdenkt. */
    @Test
    fun onlyAddressesFromTheOwnPlaylist() {
        DlnaRelay(client, "$base/hls/master.m3u8", null, live = false, InetAddress.getLoopbackAddress(), hlsToTv = true).use { relay ->
            fun get(url: String) = client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.bytes() }
            fun links(url: String) = String(get(url).second).lines().filter { it.startsWith("http") }
            // Hauptliste → Stückliste → Stücke: alles, was die App selbst herausgibt, kommt an.
            var next = links(relay.url)
            val handedOut = StringBuilder(String(get(relay.url).second))
            while (next.first().endsWith(".m3u8")) { handedOut.append(String(get(next.first()).second)); next = links(next.first()) }
            // Im Heimnetz liest jeder mit: In den Listen steht nichts vom Anbieter, nur die Endung bleibt.
            assertTrue(handedOut.toString(), next.first().endsWith(".ts") && listOf("127.0.0.1:${provider.address.port}", "master", "high", "seg1").none { it in handedOut })
            val (code, body) = get(next.first())
            assertEquals(200, code)
            assertEquals(1, body[0].toInt())
            // Ohne oder mit falscher Prüfsumme: nichts.
            val root = relay.url.substringBefore("/stream")
            val foreign = java.net.URLEncoder.encode("$base/live/u/p/381.ts", "UTF-8")
            for (path in listOf("seg/$foreign", "seg/", "shadow/$foreign", "seg/000000000000000000000000.ts", "seg/$base/live/u/p/381.ts")) {
                assertEquals(path, 404, get("$root/$path").first)
            }
            // Wer nur Adresse und Port kennt, bekommt gar nichts: Jede Übertragung hat einen eigenen, zufälligen Anfang.
            val open = "http://127.0.0.1:" + relay.url.substringAfterLast(":").substringBefore('/')
            for (path in listOf("/", "/stream.m3u8", "/full.m3u8", "/falsch/stream.m3u8")) assertEquals(path, 404, get(open + path).first)
        }
    }

    /** Chromecast: bekommt nur die Adresse des Handys, spielt Listen als Liste und darf sie als Browser auch lesen. */
    @Test
    fun chromecastNeverSeesTheProvider() {
        val here = InetAddress.getLoopbackAddress()
        fun media(path: String, live: Boolean) = de.ayutv.player.cast.Cast.Media("$base$path", "Titel", null, live, 0)
        val film = de.ayutv.player.cast.Cast.relay(client, media("/movie/u/p/9.mp4", false), null, here)
        val live = de.ayutv.player.cast.Cast.relay(client, media("/hls/master.m3u8", true), null, here)
        val stream = de.ayutv.player.cast.Cast.relay(client, media("/live/u/p/381.ts", true), "DnA-Agent", here)
        try {
            assertTrue(film.url, film.url.endsWith("/stream.mp4") && live.url.endsWith("/stream.m3u8") && stream.url.endsWith("/stream.m3u8"))
            assertTrue(listOf(film, live, stream).none { it.url.contains(":${provider.address.port}") || it.url.contains("/u/p/") })
            client.newCall(Request.Builder().url(film.url).header("Range", "bytes=1000-").header("Origin", "https://www.gstatic.com").build()).execute().use { r ->
                assertEquals(206, r.code)
                assertEquals("*", r.header("Access-Control-Allow-Origin"))
                assertEquals(movie[1000], r.body.bytes()[0])
            }
            client.newCall(Request.Builder().url(live.url).method("OPTIONS", null).build()).execute().use { r ->
                assertEquals(204, r.code)
                assertTrue(r.header("Access-Control-Allow-Methods").orEmpty().contains("GET"))
            }
        } finally {
            listOf(film, live, stream).forEach { it.close() }
        }
    }

    @Test
    fun providerRefusesShowsReason() {
        DlnaRelay(client, "$base/live/u/p/381.ts", "Fremd", live = true, InetAddress.getLoopbackAddress()).use { relay ->
            client.newCall(Request.Builder().url(relay.url).build()).execute().use { r -> assertEquals(502, r.code) }
            assertEquals("Anbieter antwortet mit 403", relay.lastError)
        }
    }

    @Test
    fun hlsParsing() {
        val enc = DlnaRelay.Hls.parse("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:2,\na.ts\n", "http://x/p.m3u8")
        assertTrue(enc.unsupported!!.contains("Verschlüsselt"))
        val ok = DlnaRelay.Hls.parse("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n/a/b.ts\n", "http://x/p/q.m3u8")
        assertNull(ok.unsupported)
        assertEquals(listOf("http://x/a/b.ts"), ok.segments)
        assertEquals(4, ok.targetSeconds)
        assertTrue(ok.live)
    }

    /**
     * Übertragung beendet, während der Anbieter gerade nichts schickt: Die Verbindung zu ihm muss sofort weg sein. Bei nur einer
     * erlaubten Verbindung wurde das Weiterschauen in der App sonst bis zu 20 s lang abgelehnt.
     */
    @Test
    fun closingDropsTheProviderConnection() {
        for (path in listOf("/hls/index.m3u8", "/live/u/p/5.ts")) {
            val connected = java.util.concurrent.CountDownLatch(1)
            val dropped = java.util.concurrent.CountDownLatch(1)
            java.net.ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { silent ->
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        silent.accept().use { s ->
                            connected.countDown()
                            // Anfrage lesen, nie antworten; das Ende der Verbindung beendet das Lesen.
                            while (s.getInputStream().read() >= 0) Unit
                        }
                    }
                    dropped.countDown()
                }
                val relay = DlnaRelay(client, "http://127.0.0.1:${silent.localPort}$path", "DnA-Agent", live = true, InetAddress.getLoopbackAddress())
                val tv = kotlin.concurrent.thread(isDaemon = true) { runCatching { client.newCall(Request.Builder().url(relay.url).build()).execute().close() } }
                assertTrue("$path: keine Verbindung zum Anbieter", connected.await(10, java.util.concurrent.TimeUnit.SECONDS))
                Thread.sleep(300)
                relay.close()
                assertTrue("$path: Verbindung zum Anbieter bleibt offen", dropped.await(3, java.util.concurrent.TimeUnit.SECONDS))
                tv.join(3_000)
            }
        }
    }
}
