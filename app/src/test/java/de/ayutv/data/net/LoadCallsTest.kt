package de.ayutv.data.net

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LoadCallsTest {
    private val asked = AtomicInteger()
    /** Schickt den Anfang der Antwort und dann nichts mehr. */
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).also { server ->
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching {
                val socket = server.accept()
                socket.getInputStream().read(ByteArray(4_096))
                asked.incrementAndGet()
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n#EXTM3U\n".toByteArray())
            }
        }
    }

    @After fun close() = server.close()

    private val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/liste.m3u").build()

    /** Liest auf einem eigenen Faden und sagt, wenn der Anfang da ist. */
    private fun reading(client: OkHttpClient): FutureTask<String> {
        val begun = java.util.concurrent.CountDownLatch(1)
        val task = FutureTask {
            client.newCall(request).execute().use { response ->
                val source = response.body.source()
                source.readUtf8Line()
                begun.countDown()
                source.readUtf8()
            }
        }
        thread(isDaemon = true) { task.run() }
        assertTrue(begun.await(5, TimeUnit.SECONDS))
        return task
    }

    @Test
    fun aDownloadThatHangsEndsAtOnce() {
        var stopped = false
        val calls = LoadCalls { stopped }
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).addInterceptor(calls).build()
        val download = reading(client)
        stopped = true
        calls.cancelAll()
        val failure = runCatching { download.get(2, TimeUnit.SECONDS) }.exceptionOrNull()
        assertTrue("$failure", failure is ExecutionException)
        // Und danach geht nichts Neues mehr hinaus.
        assertEquals("Laden abgebrochen", runCatching { client.newCall(request).execute() }.exceptionOrNull()?.message)
        assertEquals(1, asked.get())
    }

    /** Warum es diese Klasse gibt: OkHttp bricht so einen Abruf nicht ab. Wird das eines Tages anders, kann sie weg. */
    @Test
    fun theDispatcherAloneDoesNotEndIt() {
        val dispatcher = Dispatcher()
        val download = reading(OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).dispatcher(dispatcher).build())
        dispatcher.cancelAll()
        assertTrue(runCatching { download.get(1, TimeUnit.SECONDS) }.exceptionOrNull() is TimeoutException)
    }
}
