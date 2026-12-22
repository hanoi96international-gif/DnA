package de.ayutv.data.net

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * LG webOS live über die eigene Liste: Das Handy holt das erste Stück, bevor der Fernseher geöffnet wird. Der Fernseher
 * bekommt so sofort eine Liste mit einem spielbaren Teil (vorher wartete er bis 15 s und bekam über den Proxy oft eine leere).
 */
class DlnaLiveWindowTest {
    /** Anbieter, der jedes Stück langsam liefert (wie über den Proxy der App): 300 KB in [segmentMs]. */
    private fun provider(segmentMs: Long): ServerSocket {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            var seq = 100
            val started = System.currentTimeMillis()
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        val path = line.split(" ")[1]
                        val out = sock.getOutputStream()
                        if (path.endsWith(".m3u8")) {
                            val now = 100 + ((System.currentTimeMillis() - started) / 6000).toInt()
                            val body = buildString {
                                append("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:${now - 2}\n")
                                for (k in now - 2..now) append("#EXTINF:6.0,\n/seg/$k.ts\n")
                            }.toByteArray()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(body)
                        } else {
                            val size = 300_000
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
                            val chunk = size / 20
                            repeat(20) { out.write(ByteArray(chunk)); out.flush(); Thread.sleep(segmentMs / 20) }
                        }
                        out.flush()
                    }
                }
            }
        }
        return server
    }

    @Test
    fun windowIsReadyBeforeTvIsOpenedEvenWithSlowFirstSegment() {
        val server = provider(segmentMs = 3_000)
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val base = "http://127.0.0.1:${server.localPort}"
        DlnaRelay(client, "$base/live/index.m3u8", null, live = true, InetAddress.getLoopbackAddress(), hlsToTv = true).use { relay ->
            assertTrue(relay.liveWindow)
            val t0 = System.currentTimeMillis()
            relay.prepareWindow()
            while (!relay.windowReady && System.currentTimeMillis() - t0 < 45_000) Thread.sleep(200)
            val waited = System.currentTimeMillis() - t0
            assertTrue("nicht bereit", relay.windowReady)
            // Jetzt erst „öffnet“ der Fernseher: Liste kommt sofort und enthält Teile.
            val t1 = System.currentTimeMillis()
            val list = client.newCall(Request.Builder().url(relay.url.replace("stream.m3u8", "live.m3u8")).build()).execute().use { it.body.string() }
            val listMs = System.currentTimeMillis() - t1
            assertTrue(list.contains("/part/"))
            assertTrue("Liste kam erst nach $listMs ms", listMs < 2_000)
            // Das Stück selbst
            val part = list.lines().first { it.contains("/part/") }
            val bytes = client.newCall(Request.Builder().url(part).build()).execute().use { it.body.bytes() }
            assertTrue(bytes.size == 300_000)
        }
        server.close()
    }

    /** Anbieter mit Stücken von 1 s: 3 s normal, dann [outageMs] Aussetzer, danach alles Aufgelaufene ([burst] Stücke) auf einmal. */
    private fun burstingProvider(started: Long, outageMs: Long, burst: Int): ServerSocket {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val path = sock.getInputStream().bufferedReader().readLine()?.split(" ")?.get(1) ?: return@use
                        val t = System.currentTimeMillis() - started
                        val newest = 3 + when {
                            t < 3_000 -> t / 1000
                            t < 3_000 + outageMs -> 3
                            else -> 3 + burst + (t - 3_000 - outageMs) / 1000
                        }.toInt()
                        val body = if (path.endsWith(".m3u8")) buildString {
                            val first = maxOf(0, newest - burst - 5)
                            append("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
                            for (k in first..newest) append("#EXTINF:1.0,\n/seg/$k.ts\n")
                        }.toByteArray() else ByteArray(20_000)
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }
        return server
    }

    /**
     * Nach einem Aussetzer liefert der Anbieter das Aufgelaufene auf einmal. Früher ging alles sofort in die Liste, der
     * Fernseher sprang an deren Ende, und der Takt wartete trotzdem die übersprungene Zeit ab: rund 16 s Standbild, dann
     * von vorn. Hier spielt ein Fernseher mit höchstens 3 s Puffer mit und zählt, wie lange er steht.
     */
    @Test
    fun burstAfterOutageDoesNotStarveTheTv() {
        val started = System.currentTimeMillis()
        val outage = 3_000L
        val server = burstingProvider(started, outage, burst = 30)
        val client = OkHttpClient()
        fun text(url: String) = client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
        DlnaRelay(client, "http://127.0.0.1:${server.localPort}/live/index.m3u8", null, live = true, InetAddress.getLoopbackAddress(), hlsToTv = true).use { relay ->
            relay.prepareWindow()
            while (!relay.windowReady && System.currentTimeMillis() - started < 10_000) Thread.sleep(50)
            var last = -1L
            var buffered = 0.0
            var stalled = 0L
            var clock = System.currentTimeMillis()
            // Gezählt wird erst, wenn der Anbieter wieder liefert (die Lücke davor kann niemand füllen).
            val countFrom = started + 3_000 + outage + 2_500
            while (System.currentTimeMillis() < countFrom + 12_000) {
                if (buffered < 3) {
                    val lines = text(relay.url.replace("stream.m3u8", "live.m3u8")).lines()
                    val parts = lines.indices.filter { lines[it].contains("/part/") }.map { lines[it].substringAfter("/part/").substringBefore('.').toLong() to it }
                    parts.firstOrNull { it.first > last }?.let { (seq, at) ->
                        text(lines[at])
                        last = seq
                        buffered += lines[at - 1].substringAfter("#EXTINF:").substringBefore(',').toDouble()
                    }
                }
                Thread.sleep(100)
                val now = System.currentTimeMillis()
                val passed = now - clock
                clock = now
                if (buffered * 1000 < passed && now > countFrom) stalled += passed
                buffered = maxOf(0.0, buffered - passed / 1000.0)
            }
            assertTrue("Fernseher stand $stalled ms", stalled < 2_000)
        }
        server.close()
    }
}
