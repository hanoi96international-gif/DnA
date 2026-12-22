package de.ayutv.player.dna.engine

import de.ayutv.data.net.HttpRangeSource
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread

class HttpByteSourceTest {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    /** Verbindungen, die aus Sicht des Anbieters offen sind. */
    private val open = AtomicInteger()

    init {
        // Großer Film: Kopf, dann Daten, bis der Client auflegt.
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    open.incrementAndGet()
                    runCatching {
                        client.use {
                            val input = it.getInputStream().bufferedReader()
                            while (input.readLine().isNotEmpty()) Unit
                            val out = it.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000000000\r\n\r\n".toByteArray())
                            val block = ByteArray(64 * 1024)
                            while (true) out.write(block)
                        }
                    }
                    open.decrementAndGet()
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    /** Wie Android: Auf dem Oberflächen-Thread ([ui]) ist Lesen aus dem Netz verboten (NetworkOnMainThreadException). */
    private class AndroidSockets(private val ui: Thread) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (Thread.currentThread() === ui) throw IllegalStateException("NetworkOnMainThread")
                    return super.read(b, off, len)
                }
            }
        }

        override fun createSocket(host: String?, port: Int) = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int) = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
    }

    /** [start] liest auf einem eigenen Thread an; was es liefert, schließt danach der Oberflächen-Thread. */
    private fun closedFromTheUi(start: (OkHttpClient, String) -> () -> Unit) {
        val http = OkHttpClient.Builder().socketFactory(AndroidSockets(Thread.currentThread())).build()
        var close: () -> Unit = {}
        thread { close = start(http, "http://127.0.0.1:${server.localPort}/film.mkv") }.join()
        assertEquals(1, open.get())
        close()
        val until = System.currentTimeMillis() + 3_000
        while ((open.get() > 0 || http.connectionPool.connectionCount() > 0) && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals("beim Anbieter noch offen", 0, open.get())
        assertEquals("im Vorrat liegen geblieben", 0, http.connectionPool.connectionCount())
    }

    private fun reading(http: OkHttpClient, url: String) = HttpByteSource(http, url, null).apply {
        connect()
        read(ByteArray(1024), 0, 1024)
    }

    /** „A resource failed to call response.body().close()“: bei jedem verlassenen Film blieb eine Verbindung liegen. */
    @Test
    fun leavingTheFilmFreesTheConnection() = closedFromTheUi { http, url -> reading(http, url)::close }

    @Test
    fun seekingFreesTheConnection() = closedFromTheUi { http, url -> reading(http, url)::abort }

    /** Übertragung eines Films zum Fernseher beendet: Die Verbindung blieb beim Anbieter offen, der nächste Sender wurde abgelehnt. */
    @Test
    fun endingACastFreesTheConnection() = closedFromTheUi { http, url ->
        HttpRangeSource(http, url, null).apply { read(ByteArray(1024), 1024) }::close
    }
}
