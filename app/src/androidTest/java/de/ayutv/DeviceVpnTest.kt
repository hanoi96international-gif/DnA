package de.ayutv

import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.DeviceVpn
import de.ayutv.data.net.VpnGuard
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Auf dem Gerät läuft ein fremdes VPN (hier das kleine im Test-APK, beim Nutzer NordVPN oder CyberGhost). Fällt es aus, darf nichts mehr
 * mit der eigenen Adresse hinaus, und ist es wieder da, geht es von selbst weiter.
 */
class DeviceVpnTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as AyuApp
    private val container get() = app.container
    /** Adresse nur für Beispiele: Im Internet antwortet sie nie, wohl aber das Test-VPN. */
    private val outside = "http://203.0.113.50/"

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().readText()
    private fun vpn(action: String) = shell("am start -W -n de.ayutv.test/de.ayutv.testvpn.SwitchActivity -a $action")
    private fun change(block: (de.ayutv.data.AppSettings) -> de.ayutv.data.AppSettings) = runBlocking { container.settings.update(block) }
    private fun get(url: String = outside) = container.http.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }

    private fun waitFor(what: String, seconds: Int = 15, done: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!done()) {
            assertTrue("$what (${DeviceVpn.describe()})", System.currentTimeMillis() < until)
            Thread.sleep(100)
        }
    }

    private fun screen(): String {
        val out = StringBuilder()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            node.text?.let { out.append(it).append('\n') }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        walk(inst.uiAutomation.rootInActiveWindow)
        return out.toString()
    }

    @Before
    fun fresh() {
        shell("appops set de.ayutv.test ACTIVATE_VPN allow")
        change { it.copy(tunnelOn = false, proxyMode = de.ayutv.data.net.ProxyMode.OFF, vpnGuard = VpnGuard.OFF, countryChoiceDone = true) }
        Thread.sleep(500)
        change { it.copy(vpnGuard = VpnGuard.AUTO) }
        waitFor("Einstellung gilt") { AppProxy.configured && !DeviceVpn.required }
    }

    @After
    fun tidy() {
        vpn("AUS")
        change { it.copy(vpnGuard = VpnGuard.OFF) }
        Thread.sleep(500)
        change { it.copy(vpnGuard = VpnGuard.AUTO) }
    }

    @Test
    fun withoutTheVpnNothingLeavesTheDevice() {
        assertFalse("Ohne VPN gesperrt, obwohl hier nie eines lief", DeviceVpn.required)
        vpn("AN")
        waitFor("VPN erkannt") { DeviceVpn.active.value && DeviceVpn.foreign }
        assertEquals("nicht durch das VPN", "10.9.0.2", get())
        waitFor("gemerkt") { DeviceVpn.required }
        assertTrue("Test-VPN" in DeviceVpn.apps(app).map { it.first }.toString())

        vpn("AUS")
        waitFor("Ausfall bemerkt") { !DeviceVpn.active.value }
        val start = System.currentTimeMillis()
        val error = runCatching { get() }.exceptionOrNull()
        assertTrue("$error", error != null && "VPN ist aus" in AppProxy.recentFailure().orEmpty())
        assertTrue("wartet nicht auf die Rückkehr", System.currentTimeMillis() - start > 5_000)
        waitFor("Hinweis", 30) { DeviceVpn.blocking.value }
        // Lange weg: sofort Bescheid statt jedes Mal zu warten.
        val again = System.currentTimeMillis()
        assertTrue(runCatching { get() }.isFailure)
        assertTrue("wartet zu lange", System.currentTimeMillis() - again < 3_000)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("Hinweis auf der Startseite: ${screen()}", 30) { screen().let { s -> "Dein VPN ist aus" in s && "Test-VPN öffnen" in s && "Ohne VPN weiter" in s } }
            inst.uiAutomation.takeScreenshot()?.let { shot -> java.io.File(app.getExternalFilesDir(null), "vpn.png").outputStream().use { o -> shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, o) } }
        }

        // Kommt es während des Wartens wieder, geht dieselbe Anfrage durch.
        vpn("AN")
        waitFor("wieder da") { DeviceVpn.active.value }
        assertEquals("10.9.0.2", get())
        assertFalse(DeviceVpn.blocking.value)
        val report = runBlocking { de.ayutv.data.Diagnostics.build(app, container, short = true) }
        assertTrue(report.lines().firstOrNull { "VPN des Geräts" in it }.orEmpty(), "VPN des Geräts: läuft" in report)
    }

    /** Die VPN-App nimmt DnA-TV aus (Split-Tunneling): Das VPN läuft, aber nicht für uns. Das zählt nicht. */
    @Test
    fun aVpnThatLeavesThisAppOutDoesNotCount() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        vpn("OHNE_UNS.AN")
        Thread.sleep(3_000)
        assertFalse(DeviceVpn.active.value)
        assertTrue(runCatching { get() }.isFailure)
        assertTrue("VPN ist aus" in AppProxy.recentFailure().orEmpty())
    }
}
