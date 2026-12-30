package de.ayutv.player.dna.engine

import de.ayutv.data.net.HttpRangeSource
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Sender verlassen, Film spulen: Ein Thread liest noch, ein anderer macht Schluss. Geschlossen werden darf erst, wenn das Lesen vorbei ist,
 * sonst beschädigt OkHttp den Puffer-Vorrat aller Verbindungen ([SharedStream]).
 */
class CloseWhileReadingTest {
    /** Leitung eines Anbieters, der nach dem ersten Stück schweigt. Trennen beendet das Lesen, aber wie im Netz nicht im selben Augenblick. */
    private inner class Line(private val call: Call) : Source {
        private var first = true
        override fun read(sink: Buffer, byteCount: Long): Long {
            inside.incrementAndGet()
            try {
                if (first) {
                    first = false
                    sink.write(ByteArray(1024))
                    return 1024
                }
                waiting.countDown()
                while (!call.isCanceled()) Thread.sleep(1)
                Thread.sleep(80)
                throw IOException("Canceled")
            } finally {
                inside.decrementAndGet()
            }
        }

        override fun timeout() = Timeout.NONE
        override fun close() {
            if (inside.get() > 0) overlaps.incrementAndGet()
            closes.countDown()
        }
    }

    private val inside = AtomicInteger()
    private val overlaps = AtomicInteger()
    private val waiting = CountDownLatch(1)
    private val closes = CountDownLatch(1)

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val source = Line(chain.call()).buffer()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = -1L
            override fun source(): BufferedSource = source
        }).build()
    }.build()

    private fun closedOnlyAfterReading() {
        assertTrue("Die Antwort bleibt offen", closes.await(5, TimeUnit.SECONDS))
        assertEquals("geschlossen, während noch gelesen wurde", 0, overlaps.get())
    }

    private fun readUntilClosed(read: () -> Int) = thread(isDaemon = true) { runCatching { while (read() > 0) Unit } }

    @Test
    fun liveChannel() {
        val call = http.newCall(okhttp3.Request.Builder().url("http://tv.example/1.ts").build())
        val prefetch = NetworkPrefetch(call.execute().body.byteStream(), 100_000, call::cancel)
        waiting.await()
        val before = System.nanoTime()
        prefetch.close()
        assertTrue("Umschalten wartet nicht auf die alte Verbindung", System.nanoTime() - before < 60_000_000)
        closedOnlyAfterReading()
    }

    @Test
    fun film() {
        val source = HttpByteSource(http, "http://tv.example/film.mkv", null, retries = 0)
        val buffer = ByteArray(4096)
        readUntilClosed { source.read(buffer, 0, buffer.size) }
        waiting.await()
        source.close()
        closedOnlyAfterReading()
    }

    @Test
    fun filmForTheTelevision() {
        val source = HttpRangeSource(http, "http://tv.example/film.mkv", null)
        val buffer = ByteArray(300 * 1024)
        readUntilClosed { source.read(buffer, buffer.size) }
        waiting.await()
        source.close()
        closedOnlyAfterReading()
    }
}
