package de.ayutv

import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.DeviceVpn
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyType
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

    private fun waitFor(what: String, seconds: Int = 15, state: () -> Any = { "" }, done: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!done()) {
            if (System.currentTimeMillis() >= until) org.junit.Assert.fail("$what ${state()} (${DeviceVpn.describe()}), zu sehen: ${screen()}")
            Thread.sleep(100)
        }
    }

    /** Den Knopf mit dieser Aufschrift drücken. */
    private fun press(label: String) {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            if (node.text?.toString() == label) return generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        assertTrue("Knopf „$label“", find(inst.uiAutomation.rootInActiveWindow)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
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
        // Ein VPN vom letzten Versuch gälte sonst als das des Nutzers.
        vpn("AUS")
        waitFor("noch kein VPN") { !DeviceVpn.active.value }
        // Ein Bericht über einen früheren Lauf läge sonst als Fenster über der Startseite.
        CrashReport.takePending(app)
        change { it.copy(tunnelOn = false, proxyMode = ProxyMode.OFF, vpnGuard = VpnGuard.OFF, countryChoiceDone = true) }
        Thread.sleep(500)
        change { it.copy(vpnGuard = VpnGuard.AUTO) }
        waitFor("Einstellung gilt") { AppProxy.configured && !DeviceVpn.required }
        // Ohne Playlist käme statt der Startseite die Einrichtung.
        playlist = runBlocking { container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null)) }
    }

    @After
    fun tidy() {
        runBlocking { container.playlists.delete(playlist) }
        // Gleich darf wieder alles ohne VPN hinaus. Was die App noch nebenbei bei den Servern dieses Versuchs nachfragt, stünde sonst im
        // Mitschnitt der Leitung, als wäre es am VPN vorbeigegangen.
        waitFor("Proben im Hintergrund fertig", 60) { de.ayutv.data.net.ProviderTls.idle }
        android.util.Log.i("AyuVpnTest", "Sperre aus")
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
        // Und kommt der Ausfall genau zwischen Prüfung und Verbinden: Die Adresse des WLANs darf nie Absender sein (0.75.2, Mitschnitt 26.12.).
        assertEquals("Absender ohne VPN", null, DeviceVpn.source(java.net.InetAddress.getByName("203.0.113.60")))
        waitFor("Hinweis", 30) { "VPN ist aus" in DeviceVpn.blocking.value.orEmpty() }
        // Lange weg: sofort Bescheid statt jedes Mal zu warten.
        val again = System.currentTimeMillis()
        assertTrue(runCatching { get() }.isFailure)
        assertTrue("wartet zu lange", System.currentTimeMillis() - again < 3_000)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("Hinweis auf der Startseite", 30) { screen().let { s -> "Dein VPN ist aus" in s && "Test-VPN öffnen" in s && "Dieses Mal ohne VPN" in s } }
            inst.uiAutomation.takeScreenshot()?.let { shot -> java.io.File(app.getExternalFilesDir(null), "vpn.png").outputStream().use { o -> shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, o) } }
        }

        // Kommt es während des Wartens wieder, geht dieselbe Anfrage durch.
        vpn("AN")
        waitFor("wieder da") { DeviceVpn.active.value }
        assertEquals("10.9.0.2", get())
        waitFor("Hinweis weg") { DeviceVpn.blocking.value == null }
        val report = runBlocking { de.ayutv.data.Diagnostics.build(app, container, short = true) }
        assertTrue(report.lines().firstOrNull { "VPN des Geräts" in it }.orEmpty(), "VPN des Geräts: läuft" in report)
    }

    /** „Dieses Mal ohne VPN“ gilt nur, bis es wieder läuft: Der nächste Ausfall sperrt wieder, ohne dass jemand daran denken muss. */
    @Test
    fun withoutVpnOnlyThisTime() {
        vpn("AN")
        waitFor("gemerkt") { DeviceVpn.required }
        vpn("AUS")
        waitFor("Hinweis", 40) { DeviceVpn.blocking.value != null }
        assertFalse("nicht gesperrt", AppProxy.gateOpen())
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("Knopf auf der Startseite", 30) { "Dieses Mal ohne VPN" in screen() }
            press("Dieses Mal ohne VPN")
            waitFor("frei") { AppProxy.gateOpen() }
            waitFor("Hinweis weg") { DeviceVpn.blocking.value == null && "Dieses Mal ohne VPN" !in screen() }
        }
        assertEquals("Einstellung verstellt", VpnGuard.AUTO, runBlocking { container.settings.current() }.vpnGuard)
        vpn("AN")
        waitFor("wieder Pflicht") { DeviceVpn.required }
        assertEquals("10.9.0.2", get())
        vpn("AUS")
        waitFor("Ausfall bemerkt") { !DeviceVpn.active.value }
        assertTrue("nächster Ausfall sperrt nicht mehr", DeviceVpn.required && !AppProxy.gateOpen())
    }

    /** Das VPN fällt mitten im Film länger aus: Der Player wartet und setzt ohne Tastendruck fort, sobald es wieder da ist. */
    @Test
    fun playbackContinuesByItselfWhenTheVpnIsBack() = playbackContinues("Anfrage 203.0.113.50 /film.mkv")

    /** Dasselbe mit einem Proxy hinter dem VPN: Der ist dann auch nicht zu erreichen, schuld ist aber das VPN. */
    @Test
    fun playbackContinuesBehindAProxyToo() {
        proxy("203.0.113.51")
        try {
            playbackContinues("Anfrage 203.0.113.51 /film.mkv")
        } finally {
            proxy(null)
        }
    }

    /** SOCKS5-Proxy mit Anmeldung (das Test-VPN spielt ihn mit), null = keiner. */
    private fun proxy(host: String?) {
        val on = host != null
        change { it.copy(
            proxyMode = if (on) ProxyMode.ALL else ProxyMode.OFF, proxyType = ProxyType.SOCKS5, proxyHost = host.orEmpty(), proxyPort = if (on) 1080 else 0,
            proxyUser = if (on) "benutzer" else "", proxyPassword = if (on) "passwort" else "",
        ) }
        waitFor("Proxy gilt") { AppProxy.current.active == on }
    }

    private fun playbackContinues(request: String) {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        val film = VodRequest("vpn-test", de.ayutv.data.db.HistoryKind.VOD, "VPN-Test", null, null, outside + "film.mkv")
        var text: String? = null
        // Nur der Film zählt: Nach der Rückkehr des VPN fragt auch der Abgleich der Playlist nach.
        fun asked() = shell("logcat -d -s TestVpn").lines().count { request in it }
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
        fun waiting() = shell("logcat -d -s Recording").lines().count { "VPN weg, warte darauf" in it }
        try {
            val before = waiting()
            runBlocking {
                recordings.download("vpn-test", "VPN-Test", null, null, outside + "film.mkv", "Test")
                recordings.toggleRecording("vpn-sender", "Sender", "VPN-Test", outside + "sender.ts", "Test", System.currentTimeMillis(), System.currentTimeMillis() + 600_000, null)
            }
            waitFor("beide warten", 100, { "${waiting() - before}: ${mine()}" }) { waiting() >= before + 2 }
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

    /**
     * Der Augenblick des Ausfalls: Das VPN ist schon weg, Android hat es der App nur noch nicht gesagt, und eine Anfrage ist gerade unterwegs.
     * Genau dann baut der Player neu auf. Weder direkt noch über den Proxy darf davon etwas am VPN vorbei. (Auf GitHub schneidet dazu
     * ci/run-security.sh die echte Leitung mit.)
     */
    @Test
    fun nothingLeavesInTheMomentOfTheDrop() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        try {
            burst("direkt")
            proxy("203.0.113.61")
            burst("über den Proxy")
        } finally {
            proxy(null)
        }
    }

    private fun burst(way: String) {
        val answers = java.util.concurrent.atomic.AtomicInteger()
        val beside = java.util.concurrent.ConcurrentSkipListSet<String>()
        val calls = java.util.concurrent.ConcurrentLinkedQueue<okhttp3.Call>()
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val http = container.http.newBuilder().connectionPool(okhttp3.ConnectionPool()).build()
        val threads = listOf("kurz", "kurz", "langsam").map { path ->
            kotlin.concurrent.thread {
                while (!stop.get()) runCatching {
                    val call = http.newCall(Request.Builder().url("http://203.0.113.60/$path").build()).also(calls::add)
                    call.execute().use { if (it.body.string() == "10.9.0.2") answers.incrementAndGet() }
                }
            }
        } + kotlin.concurrent.thread { while (!stop.get()) beside += besideTheVpn() }
        try {
            repeat(3) {
                // Beim zweiten Mal übernimmt ein neuer Tunnel den laufenden, wie wenn die VPN-App den Server wechselt.
                repeat(2) { round ->
                    val before = answers.get()
                    vpn("AN")
                    val since = System.currentTimeMillis()
                    waitFor("$way: Anfragen gehen durch das VPN", 20) { answers.get() > before + 2 }
                    if (round == 1) android.util.Log.i("AyuVpnTest", "$way: weiter ${System.currentTimeMillis() - since} ms nach dem Wechsel")
                }
                vpn("AUS")
                waitFor("aus") { !DeviceVpn.active.value }
                Thread.sleep(700)
            }
        } finally {
            stop.set(true)
            // Wer gerade auf das VPN wartet, käme sonst erst nach zwanzig Sekunden zurück.
            vpn("AN")
            runCatching { waitFor("an") { DeviceVpn.active.value } }
            calls.forEach { it.cancel() }
            threads.forEach { it.join(25_000) }
        }
        android.util.Log.i("AyuVpnTest", "$way: ${answers.get()} Antworten durch das VPN, daneben $beside")
        assertTrue("$way am VPN vorbei: $beside", beside.isEmpty())
    }

    /**
     * Geht die verschlüsselte Namensabfrage nicht, fragt die App durch das VPN, nie über das Gerät: Dieses VPN bringt keinen Namensdienst mit,
     * Android fragte den im Heimnetz. (Auf der echten Leitung sieht der Mitschnitt nach, siehe ci/run-security.sh.)
     */
    @Test
    fun namesAreOnlyAskedInsideTheVpn() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        vpn("AN")
        waitFor("an") { DeviceVpn.active.value }
        assertEquals("10.9.0.2", get("http://line.anbieter.example/"))
    }

    /** Verbindungen zu den Beispieladressen dieses Versuchs, die nicht von der Adresse des VPN (10.9.0.2) ausgehen. */
    private fun besideTheVpn(): List<String> = shell("cat /proc/net/tcp /proc/net/tcp6").lines().map { it.trim().split(' ') }
        .filter { it.size > 3 && Regex("3[CD]7100CB:.*").matches(it[2].takeLast(13)) && it[1].takeLast(13).take(8) != "0200090A" }
        .map { "${it[1].takeLast(13)} > ${it[2].takeLast(13)}" }

    /** Auch wo „direkt“ eingestellt ist und niemand einen Namen suchen muss: Ohne VPN geht nicht einmal der Verbindungsaufbau hinaus. */
    @Test
    fun directConnectionsNeedTheVpnToo() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        val direct = container.http.newBuilder().proxy(java.net.Proxy.NO_PROXY).build()
        fun ask() = direct.newCall(Request.Builder().url(outside).build()).execute().use { it.body.string() }
        runCatching { ask() } // wartet kurz auf das VPN
        val start = System.currentTimeMillis()
        val error = runCatching { ask() }.exceptionOrNull()
        assertTrue("$error", "VPN ist aus" in error?.message.orEmpty())
        assertTrue("hat es draußen versucht", System.currentTimeMillis() - start < 3_000)
        vpn("AN")
        waitFor("wieder da") { DeviceVpn.active.value }
        assertEquals("10.9.0.2", ask())
    }

    /**
     * Eine VPN-App baut ab und sofort wieder auf: Android 11 meldet dann oft weiter ein VPN, leitet aber alles daran vorbei. Hinaus darf davon
     * nichts, und der Nutzer erfährt, was zu tun ist. Verbindet er neu, geht es von selbst weiter.
     */
    @Test
    fun aHastyReconnectNeverOpensTheDoor() {
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        fun ask() = runCatching { get("http://203.0.113.60/kurz") }
        vpn("AN")
        waitFor("an", 20) { ask().getOrNull() == "10.9.0.2" }
        var astray = 0
        for (i in 1..5) {
            vpn("HASTIG.AN")
            Thread.sleep(2_000)
            val answer = ask()
            assertTrue("am VPN vorbei: ${besideTheVpn()}", besideTheVpn().isEmpty())
            if (answer.isSuccess) { assertEquals("10.9.0.2", answer.getOrNull()); continue }
            astray = i
            assertTrue(AppProxy.recentFailure().orEmpty(), "leitet aber nichts weiter" in AppProxy.recentFailure().orEmpty())
            assertTrue(DeviceVpn.describe(), "leitet aber nichts weiter" in DeviceVpn.describe())
            waitFor("Hinweis für die Startseite", 25) { "leitet aber nichts weiter" in DeviceVpn.blocking.value.orEmpty() }
            break
        }
        android.util.Log.i("AyuVpnTest", if (astray > 0) "nach $astray hastigen Aufbauten: VPN gemeldet, aber ohne Weg" else "Android kam jedes Mal mit")
        vpn("AUS")
        waitFor("aus") { !DeviceVpn.active.value }
        vpn("AN")
        waitFor("neu verbunden", 20) { ask().getOrNull() == "10.9.0.2" }
        waitFor("Hinweis weg") { DeviceVpn.blocking.value == null }
    }

    /** Fernseher und Handy im Heimnetz bleiben erreichbar, mit und ohne VPN, und ein Serverwechsel des VPN stört nicht. */
    @Test
    fun theHomeNetworkStaysReachable() {
        // Der Rechner, auf dem der Emulator läuft (dort wartet immer adb).
        fun home() = java.net.Socket().use { it.connect(java.net.InetSocketAddress("10.0.2.2", 5037), 3_000); it.localAddress.hostAddress }
        fun myself() = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { s -> java.net.Socket("127.0.0.1", s.localPort).use { it.isConnected } }
        val without = home()
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        repeat(2) {
            vpn("HEIMNETZ.AN")
            waitFor("an, durch das VPN", 20) { runCatching { get() }.getOrNull() == "10.9.0.2" }
            assertEquals(without, home())
            assertTrue(myself())
        }
        vpn("AUS")
        waitFor("aus") { !DeviceVpn.active.value }
        assertEquals(without, home())
        assertTrue(myself())
        assertTrue(runCatching { get() }.isFailure)
        assertTrue("VPN ist aus" in AppProxy.recentFailure().orEmpty())
    }

    /** Ein Werbeblocker gibt sich als VPN aus, leitet aber nur Namensabfragen um: „Automatisch“ darf davon nicht zur Sperre werden. */
    @Test
    fun anAdBlockerIsNotAVpn() {
        vpn("NUR_NAMEN.AN")
        waitFor("Android meldet ein VPN") { DeviceVpn.active.value }
        Thread.sleep(7_000)
        assertFalse(DeviceVpn.required)
        AppProxy.requireGate("203.0.113.50")
        // Wer „Immer“ gewählt hat, ist damit nicht geschützt: gesperrt.
        change { it.copy(vpnGuard = VpnGuard.ON) }
        waitFor("Sperre") { DeviceVpn.required }
        assertFalse(DeviceVpn.isUp())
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
