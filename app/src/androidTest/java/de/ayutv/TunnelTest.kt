package de.ayutv

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyType
import de.ayutv.data.net.SecureTunnel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException

/**
 * VPN-Tunnel gegen einen echten WireGuard-Server (ci/tunnel-server auf dem Rechner des Emulators): Geht wirklich alles hindurch, und
 * geht ohne ihn wirklich nichts hinaus?
 */
class TunnelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as AyuApp
    private val container get() = app.container
    /** Steuerung des Testservers: liegt im „Heimnetz“, läuft also nie durch den Tunnel. */
    private val control = "http://10.0.2.2:8090"
    private fun log(text: String) = android.util.Log.i("AyuTunnelTest", text)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText()

    private fun vpn(action: String) = shell("am start -n de.ayutv.test/de.ayutv.testvpn.SwitchActivity -a $action")
    private fun get(url: String, http: OkHttpClient = container.http) = http.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    private fun seen() = get("$control/seen")
    private fun change(block: (de.ayutv.data.AppSettings) -> de.ayutv.data.AppSettings) = runBlocking { container.settings.update(block) }

    private fun waitFor(what: String, seconds: Int = 20, done: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!done()) {
            assertTrue("$what (${SecureTunnel.state.value}, ${SecureTunnel.detail})", System.currentTimeMillis() < until)
            Thread.sleep(100)
        }
    }

    @Test
    fun everythingUsesTheTunnelAndNothingGoesWithoutIt() {
        val file = runCatching { get("$control/client.conf") }.getOrNull()
        assumeTrue("Kein WireGuard-Server auf dem Rechner", file != null)
        seen() // was vor diesem Test ankam
        try {
            // Eingeschaltet, aber noch nicht erlaubt: sperren statt offen senden.
            shell("appops set ${app.packageName} ACTIVATE_VPN ignore")
            change { it.copy(tunnelOn = true, tunnelConfig = file!!) }
            waitFor("Sperre") { SecureTunnel.required }
            if (SecureTunnel.permission(app) != null) {
                waitFor("Erlaubnis fehlt") { SecureTunnel.state.value == SecureTunnel.State.PERMISSION }
                val blocked = runCatching { get("http://203.0.113.50/ohne") }.exceptionOrNull()
                assertTrue("$blocked", blocked is IOException)
                assertTrue(de.ayutv.data.net.AppProxy.recentFailure().orEmpty(), "VPN-Tunnel" in de.ayutv.data.net.AppProxy.recentFailure().orEmpty())
            }
            assertEquals("", seen())

            shell("appops set ${app.packageName} ACTIVATE_VPN allow")
            val start = System.currentTimeMillis()
            SecureTunnel.retry()
            waitFor("Tunnel steht") { SecureTunnel.state.value == SecureTunnel.State.UP }
            log("steht nach ${System.currentTimeMillis() - start} ms")
            assertEquals("Der Server sieht nicht die Adresse aus dem Tunnel", "10.2.0.2", get("http://203.0.113.50/direkt"))
            // Auch die Namensauflösung, und das Heimnetz bleibt daneben erreichbar.
            assertEquals("10.2.0.2", get("http://anbieter.example/name"))
            seen().let { assertTrue(it, "web 10.2.0.2 203.0.113.50/direkt" in it && "dns anbieter.example" in it && "web 10.2.0.2 anbieter.example/name" in it) }
            // Videos mit „direkt statt Proxy“ nehmen einen eigenen Client: ebenfalls durch den Tunnel.
            assertEquals("10.2.0.2", get("http://203.0.113.50/video", container.http.newBuilder().proxy(java.net.Proxy.NO_PROXY).build()))

            // Der Proxy sieht den VPN-Server statt der eigenen Adresse.
            change { it.copy(proxyMode = ProxyMode.ALL, proxyType = ProxyType.SOCKS5, proxyHost = "203.0.113.51", proxyPort = 1080) }
            waitFor("Proxy gilt") { de.ayutv.data.net.AppProxy.current.active }
            get("http://sender.example/proxy")
            seen().let { assertTrue(it, "socks 10.2.0.2 sender.example" in it && "dns sender.example" !in it) }
            change { it.copy(proxyMode = ProxyMode.OFF, proxyHost = "", proxyPort = 0) }
            waitFor("Proxy aus") { !de.ayutv.data.net.AppProxy.current.active }

            val began = System.nanoTime()
            val bytes = container.http.newCall(Request.Builder().url("http://203.0.113.50/big").build()).execute().use { it.body.bytes().size }
            log("Durchsatz ${bytes * 8L * 1000 / (System.nanoTime() - began)} Mbit/s")

            // Server weg: Die Anfrage scheitert, sie geht nicht am Tunnel vorbei.
            get("$control/down")
            val quick = container.http.newBuilder().callTimeout(4, java.util.concurrent.TimeUnit.SECONDS).build()
            quick.connectionPool.evictAll()
            assertTrue(runCatching { get("http://203.0.113.50/weg", quick) }.isFailure)
            get("$control/up")
            waitFor("Server wieder da", 40) { runCatching { get("http://203.0.113.50/wieder", quick) }.getOrNull() == "10.2.0.2" }

            // Eine andere VPN-App übernimmt: Ihr VPN gilt, der Tunnel verdrängt es nicht wieder. Ist es aus, kommt er von selbst zurück.
            shell("appops set de.ayutv.test ACTIVATE_VPN allow")
            vpn("AN")
            waitFor("anderes VPN gilt") { SecureTunnel.state.value == SecureTunnel.State.OTHER }
            repeat(3) {
                assertEquals("nicht durch das andere VPN", "10.9.0.2", get("http://203.0.113.50/anderes", quick))
                SecureTunnel.retry()
                Thread.sleep(1_500)
            }
            vpn("AUS")
            waitFor("wieder verbunden", 30) { SecureTunnel.state.value == SecureTunnel.State.UP }
            assertEquals("10.2.0.2", get("http://203.0.113.50/zurueck"))
            assertFalse("anderes" in seen())

            // Bericht: Stand ja, Schlüssel und Server nein.
            val report = runBlocking { de.ayutv.data.Diagnostics.registerNames(container); de.ayutv.data.Diagnostics.build(app, container, short = true) }
            assertTrue("VPN-Tunnel: An" in report)
            assertTrue(file!!.lines().filter { "=" in it }.map { it.substringAfter("= ") }.filter { it.length > 20 }.none { it in report })
        } finally {
            vpn("AUS")
            change { it.copy(tunnelOn = false, tunnelConfig = "", proxyMode = ProxyMode.OFF, proxyHost = "", proxyPort = 0) }
            waitFor("aus") { SecureTunnel.state.value == SecureTunnel.State.OFF }
            assertNull(app.getSystemService(android.net.ConnectivityManager::class.java).run { getNetworkCapabilities(activeNetwork) }
                ?.takeIf { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) })
        }
    }
}
