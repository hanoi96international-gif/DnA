package de.ayutv

import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.DeviceVpn
import de.ayutv.data.net.VpnGuard
import de.ayutv.data.record.Recording
import de.ayutv.data.security.SealedMedia
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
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
    private var playlist = 0L
    /** Adresse nur für Beispiele: Im Internet antwortet sie nie, wohl aber das Test-VPN. */
    private val outside = "http://203.0.113.50/"

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().readText()
    private fun vpn(action: String) = shell("am start -n de.ayutv.test/de.ayutv.testvpn.SwitchActivity -a $action")
    private fun change(block: (de.ayutv.data.AppSettings) -> de.ayutv.data.AppSettings) = runBlocking { container.settings.update(block) }
    private fun get(url: String = outside) = container.http.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }

    private fun waitFor(what: String, seconds: Int = 15, done: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!done()) {
            if (System.currentTimeMillis() >= until) org.junit.Assert.fail("$what (${DeviceVpn.describe()}), zu sehen: ${screen()}")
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
        // Ein Bericht über einen früheren Lauf läge sonst als Fenster über der Startseite.
        CrashReport.takePending(app)
        change { it.copy(tunnelOn = false, proxyMode = de.ayutv.data.net.ProxyMode.OFF, vpnGuard = VpnGuard.OFF, countryChoiceDone = true) }
        Thread.sleep(500)
        change { it.copy(vpnGuard = VpnGuard.AUTO) }
        waitFor("Einstellung gilt") { AppProxy.configured && !DeviceVpn.required }
        // Ohne Playlist käme statt der Startseite die Einrichtung.
        playlist = runBlocking { container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null)) }
    }

    @After
    fun tidy() {
        runBlocking { container.playlists.delete(playlist) }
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
            waitFor("Hinweis auf der Startseite", 30) { screen().let { s -> "Dein VPN ist aus" in s && "Test-VPN öffnen" in s && "Ohne VPN weiter" in s } }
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

    /** Das VPN fällt mitten im Film länger aus: Der Player wartet und setzt ohne Tastendruck fort, sobald es wieder da ist. */
    @Test
    fun playbackContinuesByItselfWhenTheVpnIsBack() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        val film = VodRequest("vpn-test", de.ayutv.data.db.HistoryKind.VOD, "VPN-Test", null, null, outside + "film.mkv")
        var text: String? = null
        // Nur der Film zählt: Nach der Rückkehr des VPN fragt auch der Abgleich der Playlist nach.
        fun asked() = shell("logcat -d -s TestVpn").lines().count { "Anfrage 203.0.113.50 /film.mkv" in it }
        try {
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, film)).use { player ->
                // Auch nach langem Warten kein Aufgeben. Gleich nach dem Start der App wartet sie bis zu 60 s auf das VPN.
                waitFor("Player sagt Bescheid: $text", 90) { player.onActivity { text = it.message }; text == PlayerActivity.GATE_CLOSED_TEXT }
                Thread.sleep(5_000)
                player.onActivity { assertEquals(PlayerActivity.GATE_CLOSED_TEXT, it.message); assertFalse("aufgegeben", it.fatalError) }
                val before = asked()
                vpn("AN")
                waitFor("wieder da") { DeviceVpn.active.value }
                waitFor("Film geht von selbst weiter", 20) { asked() > before }
                player.onActivity { assertTrue("${it.message}", it.message != PlayerActivity.GATE_CLOSED_TEXT) }
            }
        } finally {
            runBlocking { container.db.history().clear() }
        }
    }

    /** Ohne VPN geben Aufnahme und Download nicht auf, und danach holen beide sofort Daten. */
    @Test
    fun recordingAndDownloadWaitForTheVpn() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        val recordings = container.recordings
        fun mine() = recordings.all.value.filter { it.title == "VPN-Test" }
        fun film() = mine().single { it.kind == Recording.Kind.DOWNLOAD }
        fun show() = mine().single { it.kind == Recording.Kind.RECORDING }
        fun waiting() = shell("logcat -d -v pid").lines().count { "VPN weg, warte darauf" in it }
        try {
            val before = waiting()
            runBlocking {
                recordings.download("vpn-test", "VPN-Test", null, null, outside + "film.mkv", "Test")
                recordings.toggleRecording("vpn-sender", "Sender", "VPN-Test", outside + "sender.ts", "Test", System.currentTimeMillis(), System.currentTimeMillis() + 600_000, null)
            }
            waitFor("beide warten: ${mine()}", 100) { waiting() >= before + 2 }
            assertEquals("${mine()}", listOf(Recording.State.RUNNING, Recording.State.RUNNING), listOf(film().state, show().state))
            vpn("AN")
            waitFor("wieder da") { DeviceVpn.active.value }
            waitFor("Download fertig", 10) { film().state == Recording.State.DONE }
            assertEquals("10.9.0.2".length.toLong(), film().bytes)
            waitFor("Aufnahme bekommt Daten", 10) { SealedMedia.length(recordings.file(show())) > 0 }
            assertEquals(Recording.State.RUNNING, show().state)
        } finally {
            runBlocking { mine().forEach { recordings.delete(it) } }
        }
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
