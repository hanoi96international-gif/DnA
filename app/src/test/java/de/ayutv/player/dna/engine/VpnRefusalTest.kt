package de.ayutv.player.dna.engine

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyConfig
import de.ayutv.data.net.ProxyHop
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyRoute
import de.ayutv.data.net.ProxyType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Foto 30.12. mit 0.80.4: Die Proxys ruhen, und der Anbieter lehnt die Adresse des VPN-Servers ab. 37× „HTTP 511“, dazu nur „Stream hängt“. */
class VpnRefusalTest {
    private val chain = ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "fr.example", port = 1080, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.HTTP, "at.example", 8080))
    private val sender = "http://anbieter.example/live/a/b/1.ts"

    @Before fun vpn() {
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override fun isUp() = true
            override fun awaitUp(timeoutMs: Long) = true
            override fun covers(local: InetAddress?) = true
            override fun source(target: InetAddress): InetAddress? = null
            override val problem = "VPN ist aus"
        }
        ProviderTls.onlyEncrypted = true
        AppProxy.configure(chain, emptySet())
        VpnRefusal.forget()
    }

    @After fun reset() {
        AppProxy.gate = null
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        AppProxy.configure(ProxyConfig(), emptySet())
        VpnRefusal.forget()
    }

    @Test
    fun onlyWhileTheProxiesRestAndCouldHelp() {
        assertEquals(511, VpnRefusal.code("Stream nicht erreichbar (HTTP 511)", sender))
        assertEquals(403, VpnRefusal.code("HTTP 403", sender))
        assertNull("Den Sender gibt es nicht", VpnRefusal.code("HTTP 404", sender))
        assertNull("Heimnetz", VpnRefusal.code("HTTP 511", "http://192.168.178.20/1.ts"))
        assertNull(VpnRefusal.code("HTTP 511", null))
        AppProxy.configure(chain.copy(streams = false), emptySet())
        assertNull("Videos gehen ohnehin nie über den Proxy", VpnRefusal.code("HTTP 511", sender))
        AppProxy.configure(chain.copy(evenOpen = true), emptySet())
        assertNull("Es liegt nicht am VPN", VpnRefusal.code("HTTP 511", sender))
        AppProxy.configure(ProxyConfig(), emptySet())
        assertNull("kein Proxy", VpnRefusal.code("HTTP 511", sender))
    }

    @Test
    fun aBusyLoginIsNotMistakenForIt() {
        assertFalse(VpnRefusal.certain("HTTP 511", sender, 1))
        assertTrue(VpnRefusal.certain("HTTP 511", sender, 2))
        assertTrue("der nächste Sender von dort: gleich", VpnRefusal.certain("HTTP 511", sender.replace("1.ts", "2.ts"), 1))
        VpnRefusal.delivered(sender)
        assertFalse("dort kommt über das VPN etwas an", VpnRefusal.certain("HTTP 403", sender, 4))
        assertTrue("und jetzt lange nichts mehr", VpnRefusal.certain("HTTP 403", sender, 6))
        // Andere Einstellung, anderer Weg.
        AppProxy.configure(chain.copy(second = chain.second.copy(port = 8081)), emptySet())
        assertFalse(VpnRefusal.certain("HTTP 403", sender, 2))
        assertTrue(VpnRefusal.certain("HTTP 403", sender, 3))
    }

    @Test
    fun theOfferSaysWhatChanges() {
        assertEquals("Dein Anbieter lehnt deinen VPN-Server ab (HTTP 511)", VpnRefusal.reason(511))
        assertTrue(VpnRefusal.explain(false), "verschlüsselt über deine Proxys. Das Video holt der VPN-Server selbst" in VpnRefusal.explain(false) && "„An“" !in VpnRefusal.explain(false))
        assertTrue(VpnRefusal.explain(true), "steht danach auf „An“" in VpnRefusal.explain(true))
        AppProxy.configure(chain.copy(route = ProxyRoute.FIRST), emptySet())
        assertTrue(VpnRefusal.explain(false), "verschlüsselt über deinen Proxy. " in VpnRefusal.explain(false))
    }

    /** Die Aufzeichnung verbindet sonst selbst immer weiter, und der Player erfährt nichts davon. */
    @Test
    fun theRecordingTellsThePlayerInsteadOfTryingForever() {
        val (stopped, tries) = record(511)
        assertEquals(listOf("HTTP 511"), stopped)
        assertEquals(2, tries)
    }

    /** Ohne ruhende Proxys gibt es nichts anzubieten: weiter versuchen wie bisher, nur nicht im Sekundentakt. */
    @Test
    fun withoutProxiesItKeepsTrying() {
        AppProxy.configure(ProxyConfig(), emptySet())
        val (stopped, tries) = record(511)
        assertTrue("$stopped", stopped.isEmpty())
        assertEquals(2, tries)
    }

    private fun record(code: Int): Pair<List<String>, Int> {
        val tries = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor {
            tries.incrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(code).message("nein").body("".toResponseBody()).build()
        }.build()
        val dir = Files.createTempDirectory("shift").toFile()
        val stopped = CopyOnWriteArrayList<String>()
        LiveTimeshift(sender, http, null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000, pollMs = 50, clock = { System.nanoTime() / 1_000_000 },
            onStopped = { stopped += it }).use { Thread.sleep(2_600) }
        dir.deleteRecursively()
        return stopped.toList() to tries.get()
    }

    @Test
    fun aFilmSaysItToo() {
        val tries = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor {
            tries.incrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(511).message("nein").body("".toResponseBody()).build()
        }.build()
        val film = "http://anbieter.example/movie/a/b/1.mkv"
        val error = runCatching { HttpByteSource(http, film, null).connect() }.exceptionOrNull()
        assertEquals(511, VpnRefusal.code(error?.message, film))
        assertEquals(2, tries.get())
    }
}
