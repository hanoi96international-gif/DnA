package de.ayutv.player.dna.engine

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Aufzeichnung des laufenden Senders gegen einen echten Server – alle Zeiten auf ein Zehntel verkürzt. */
class LiveTimeshiftTest {
    /** Nimmt Verbindungen an; [serve] schreibt auf die Verbindung (Nummer ab 1), danach bleibt sie offen und still. */
    private class Provider(private val serve: (Int, Socket) -> Unit) : AutoCloseable {
        val connections = CopyOnWriteArrayList<Socket>()
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url get() = "http://127.0.0.1:${server.localPort}/live.ts"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    connections += socket
                    val number = connections.size
                    thread(isDaemon = true) { runCatching { socket.getInputStream().read(ByteArray(8192)); serve(number, socket) } }
                }
            }
        }

        override fun close() {
            server.close()
            connections.forEach { runCatching { it.close() } }
        }
    }

    private fun Socket.answer() = getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
    private fun Socket.section(packets: Int = 200) = getOutputStream().write(ByteArray(packets * 188) { if (it % 188 == 0) 0x47 else 0 })

    private fun record(provider: Provider, ms: Long, reserveMs: Long): List<String> {
        val drops = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("shift").toFile()
        LiveTimeshift(
            provider.url, OkHttpClient(), null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000,
            silence = LiveSilence(baseMs = 600, maxMs = 1_500, enoughMs = 600, pauseMs = 250, steadyMs = 1_000, slackMs = 150),
            answerMs = 600, pollMs = 50, clock = { System.nanoTime() / 1_000_000 },
        ).use { shift ->
            shift.onDrop = { drops += it }
            shift.reserveMs = { reserveMs }
            Thread.sleep(ms)
        }
        dir.deleteRecursively()
        return drops
    }

    /** Alle 10 s ein Abschnitt (hier 1 s): Die eine Verbindung bleibt bestehen. */
    @Test
    fun sectionsKeepOneConnection() {
        Provider { _, socket ->
            socket.answer()
            while (true) { socket.section(); Thread.sleep(1_000) }
        }.use { provider ->
            assertEquals(emptyList<String>(), record(provider, 4_500, reserveMs = 1_200))
            assertEquals(1, provider.connections.size)
        }
    }

    /** Nach dem Schwall kommt nichts mehr: Die Aufzeichnung verbindet neu und meldet es als Stille. */
    @Test
    fun silentConnectionIsReplaced() {
        Provider { number, socket ->
            socket.answer()
            socket.section()
            if (number == 2) while (true) { Thread.sleep(100); socket.section(20) }
        }.use { provider ->
            assertEquals(listOf("Zeitüberschreitung (keine Daten)"), record(provider, 3_000, reserveMs = 1_200))
            assertEquals(2, provider.connections.size)
        }
    }

    /** Der Anbieter nimmt an, antwortet aber nicht: nach 6 s (hier 0,6 s) neu, nicht erst nach der langen Geduld. */
    @Test
    fun missingAnswerIsNotWaitedFor() {
        Provider { number, socket ->
            if (number == 2) { socket.answer(); while (true) { socket.section(20); Thread.sleep(100) } }
        }.use { provider ->
            assertEquals(listOf("Zeitüberschreitung (keine Daten)"), record(provider, 1_400, reserveMs = 1_200))
            assertEquals(2, provider.connections.size)
        }
    }

    /** Kurzbericht 24.12.: Der Anbieter schickt nur einen kurzen Ersatzfilm und legt auf. Nicht alle 1–2 s wiederkommen. */
    @Test
    fun endedConnectionsAreNotRetriedEverySecond() {
        Provider { _, socket -> socket.answer(); socket.section(); socket.close() }.use { provider ->
            val drops = record(provider, 9_000, reserveMs = 20_000)
            assertTrue("zu selten gemeldet: $drops", drops.size >= 3)
            assertTrue("andere Meldung: $drops", drops.all { it == "Anbieter hat die Verbindung beendet" })
            assertTrue("${provider.connections.size} Verbindungen in 9 s", provider.connections.size <= 4)
        }
    }

    /** Reicht der Vorrat nicht, zählt jede Sekunde: so schnell wie bisher neu verbinden. */
    @Test
    fun endedConnectionsAreRetriedQuicklyWithoutReserve() {
        Provider { number, socket ->
            socket.answer()
            socket.section()
            if (number < 4) socket.close() else while (true) { Thread.sleep(100); socket.section(20) }
        }.use { provider ->
            record(provider, 3_500, reserveMs = 1_000)
            assertEquals(4, provider.connections.size)
        }
    }
}
