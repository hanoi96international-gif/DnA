package de.ayutv

import de.ayutv.data.parse.Hid

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.repo.XtreamClient
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Rundgang über die ganze App auf einem echten (emulierten) Android-TV-Gerät.
 * Die CI stellt unter 10.0.2.2:8000 eine Playlist, ein EPG und Testvideos bereit
 * (1080p50 H.264 TS, 4K HEVC TS, HLS, MKV mit englischen Untertiteln).
 * Ergebnisse: Screenshots und results.txt im externen App-Verzeichnis.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTourTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    // Interner Speicher: die CI holt ihn per "run-as" ab (zuverlässiger als Android/data unter Scoped Storage).
    private val out = File(app.filesDir, "ci").apply { deleteRecursively(); mkdirs() }
    private val results = StringBuilder()

    private companion object {
        /** So viele der letzten Entscheidungen behält ein Abschnitt, rund 40 s bei 50 Bildern je Sekunde. */
        const val DECISIONS = 4_000
    }

    private fun log(line: String) {
        results.append(line).append('\n')
        File(out, "results.txt").writeText(results.toString())
        android.util.Log.i("AyuTour", line)
    }

    private fun shot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val scaled = Bitmap.createScaledBitmap(bitmap, 960, 540, true)
        File(out, "$name.jpg").outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) }
    }

    private fun key(code: Int, times: Int = 1) = repeat(times) {
        instrumentation.sendKeyDownUpSync(code)
        Thread.sleep(350)
    }

    /** Player und Activity-Zustand nur auf dem Main-Thread lesen (ExoPlayer prüft das). */
    private fun <T> ActivityScenario<PlayerActivity>.read(block: (PlayerActivity) -> T): T {
        var value: T? = null
        onActivity { value = block(it) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** Jeder Abschnitt läuft für sich: ein Fehler wird protokolliert, der Rundgang geht weiter. */
    private var failures = 0

    private val watch = HangWatch(File(out, "haenger.txt"), ::log)
    private fun section(name: String, block: () -> Unit) {
        // Jede Entscheidung, welches Bild gezeigt oder ausgelassen wird, mit ihrer Zeit: Nur damit lässt sich ein roter Abschnitt am Rechner nachrechnen
        // (dna_engine am 01.01.: 134 Bilder aus dem Decoder, 93 gezeigt, und warum, stand nirgends).
        val decisions = java.util.concurrent.LinkedBlockingDeque<String>(DECISIONS)
        de.ayutv.player.dna.engine.LateSkip.notes = { while (!decisions.offerLast(it)) decisions.pollFirst() }
        try {
            watch.enter(name)
            // Der Testserver schickt Dateien, und die sind gleich zu Ende: Das merkt sich die App als Ersatzfilm. Dieselben Filme gibt es hier unter
            // mehreren Adressen, jeder weitere Sender damit ging erst nach 7 s auf, und der Sender-Check maß ihn manchmal gar nicht.
            de.ayutv.player.dna.engine.SenderCheck.forget()
            block()
        } catch (t: Throwable) {
            failures++
            log("FEHLER in $name: ${t.javaClass.simpleName}: ${t.message}")
            android.util.Log.e("AyuTour", "Fehler in $name", t)
            decisions.chunked(50).forEach { log("$name Bilder: ${it.joinToString("; ")}") }
        } finally {
            de.ayutv.player.dna.engine.LateSkip.notes = null
            watch.leave()
        }
    }

    /**
     * Startet den Player. Beendet das Testframework gerade noch die vorige Activity, kann der neue
     * Start in derselben Task mit abgeräumt werden; dann einmal sauber neu starten.
     */
    private fun launchPlayer(intent: android.content.Intent): ActivityScenario<PlayerActivity> {
        Thread.sleep(1_500)
        repeat(2) {
            val scenario = ActivityScenario.launch<PlayerActivity>(intent)
            if (scenario.state == androidx.lifecycle.Lifecycle.State.RESUMED) return scenario
            log("player start state=${scenario.state}, neuer Versuch")
            scenario.close()
            Thread.sleep(2_000)
        }
        return ActivityScenario.launch(intent)
    }

    /** Übersetzer-Prozess beenden, damit er beim nächsten Aufruf frisch startet (z. B. mit anderem Rechenkern). */
    private fun killTranslator() {
        de.ayutv.data.repo.Translators.remote.release()
        Thread.sleep(500)
        val am = app.getSystemService(android.app.ActivityManager::class.java)
        am.runningAppProcesses.orEmpty().filter { it.processName.endsWith(":mt") }.forEach { android.os.Process.killProcess(it.pid) }
        Thread.sleep(1_500)
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun focusedText(): String = instrumentation.focusedText()

    /** Wie der Browser des Handys: mit der PIN verbinden, danach ist alles verschlüsselt. */
    private fun setupLink(server: de.ayutv.data.setup.PhoneSetupServer, pin: String = server.state.value.pin!!): de.ayutv.data.setup.LocalLink.Client {
        val address = server.state.value.address!!
        // So lange wartet auch der Browser des iPhones. Die Sicherung rechnet den Schlüssel in 600.000 Runden: auf dem gebremsten Gerät
        // zusammen mit dem Einspielen am 26.12. einmal 23 s, einmal über die 30 s hinaus, die die App selbst auf Server wartet.
        val http = app.container.http.newBuilder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build()
        return de.ayutv.data.setup.LocalLink.Client(de.ayutv.data.setup.LocalLink.PIN, pin.toByteArray()) { path, body ->
            http.newCall(okhttp3.Request.Builder().url(address + path).post(body.toRequestBody("application/octet-stream".toMediaTypeOrNull())).build())
                .execute().use { de.ayutv.data.setup.LocalLink.Answer(it.code, it.body.bytes()) }
        }
    }

    @Test
    fun tour() {
        val container = app.container
        val base = "http://10.0.2.2:8000"

        // 0. Nach dem Upgrade von der Vorversion: Datenbank muss migriert sein (nicht gelöscht/abgestürzt)
        section("upgrade") {
            val version = container.db.openHelper.readableDatabase.version
            val existing = runBlocking { container.db.playlists().all() }
            val dbFile = app.getDatabasePath("ayu.db")
            val encrypted = dbFile.exists() && !de.ayutv.data.db.EncryptedOpenHelperFactory.isPlain(dbFile)
            log("db_version=$version playlists_before=${existing.size} encrypted=$encrypted")
            assertTrue("Datenbank ist nicht verschlüsselt", encrypted)
            assertTrue("Datenbank auf Version $version statt ${de.ayutv.data.db.AyuDatabase.VERSION}", version == de.ayutv.data.db.AyuDatabase.VERSION)
            // In der Vorversion angelegte eigene Daten müssen das Update überstehen (siehe ci/run-device-tour.sh).
            val seeded = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("upgradeSeeded") == "true"
            val db = container.db
            val group = runBlocking { db.customGroups().groups() }.firstOrNull { it.name == "Upgrade-Test" }
            val items = runBlocking { db.customGroups().allItems() }.filter { it.groupId == group?.id }
            val favorite = "99:c:1" in runBlocking { db.favorites().keys() }
            val hidden = runBlocking { db.hiddenGroups().all() }.any { it.playlistId == 99L && it.name == "Upgrade-Test" }
            log("upgrade_data seeded=$seeded custom_group=${group != null} items=${items.size} favorite=$favorite hidden=$hidden")
            if (seeded) {
                assertTrue("Eigene Gruppe nach dem Update verschwunden", group != null && items.size == 1)
                assertTrue("Favorit nach dem Update verschwunden", favorite)
                assertTrue("Ausgeblendete Gruppe nach dem Update wieder sichtbar", hidden)
            }
            // Aufräumen, damit der Rest des Rundgangs mit eigenen Daten startet.
            runBlocking {
                group?.let { db.customGroups().deleteItems(it.id); db.customGroups().deleteGroup(it.id) }
                db.favorites().remove("99:c:1")
                db.hiddenGroups().show(99L, de.ayutv.data.db.GroupKind.LIVE, listOf("Upgrade-Test"))
            }
        }

        // 0b. Textmuster auf Android prüfen (Android nutzt eine andere Regex-Engine als der PC)
        section("regex") {
            val plain = de.ayutv.data.parse.Srt.plainText("<i>Hallo</i> {\\an8}Welt")
            val (title, year) = de.ayutv.data.parse.OpenSubtitlesParsing.cleanTitle("DE - Der Film [4K] (Director's Cut) 2020")
            log("regex: plain=$plain title=$title year=$year")
            assertTrue("Srt.plainText: $plain", plain == "Hallo Welt")
            val key = de.ayutv.data.parse.EpgMatcher.analyse(Hid.s("OCoEUXQFXAPjSxEgBWgHGl4dgil1TqCZ4Lej6uNSBg8iRiEmSg=="), isId = false)
            val keyOk = key.strong == Hid.s("NwU4XiQ5ZS6hfCoKJF44P3A78g==") && key.country == "de"
            log("regex: epg_key_ok=$keyOk")
            assertTrue("EPG-Abgleich auf Android", keyOk)
        }
        // Die Abschnitte unten prüfen den TV-Guide des Testservers; das freie EPG aus dem Internet erst am Ende.
        // Der Testserver liefert den TV-Guide wie ein Anbieter: ihn hier ausdrücklich zulassen (Standard ist „nur eigener“).
        // Alles läuft über den DNA Player mit der eigenen DNA Engine.
        runBlocking {
            container.settings.update {
                it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true)
            }
        }

        // 1. Playlist + EPG importieren
        val started = System.currentTimeMillis()
        runBlocking {
            val id = container.playlists.add(
                PlaylistEntity(name = "CI-Test", type = PlaylistType.M3U, url = "$base/playlist.m3u", epgUrl = "$base/epg.xml")
            )
            container.playlists.sync(id)
        }
        val channels = runBlocking { container.content.zapList(null, false) }
        val programmes = runBlocking { container.db.programmes().observeCount().first() }
        log("import_ms=${System.currentTimeMillis() - started} channels=${channels.size} programmes=$programmes sync=${container.playlists.state.value}")
        assertTrue("Keine Sender importiert", channels.isNotEmpty())

        // 1b. Xtream-Codes-Anbieter (simuliert): Login, Import, Serien-Episoden
        val wrongLogin = runBlocking { container.playlists.verifyXtream(base, "ayu", "falsch") }
        val login = runBlocking { container.playlists.verifyXtream(base, "ayu", "test") }
        val xtreamStarted = System.currentTimeMillis()
        runBlocking {
            val id = container.playlists.add(
                PlaylistEntity(name = "Xtream-Test", type = PlaylistType.XTREAM, url = XtreamClient.normalizeServer(base), username = "ayu", password = "test")
            )
            container.playlists.sync(id)
        }
        val allChannels = runBlocking { container.content.zapList(null, false) }
        val movies = runBlocking { container.db.vod().search("", 50) }
        val seriesList = runBlocking { container.db.series().search("", 50) }
        val episodes = seriesList.firstOrNull()?.let { runBlocking { container.content.episodes(it) } }.orEmpty()
        log(
            "xtream: wrong_login_rejected=${wrongLogin != null} login=${login ?: "ok"} import_ms=${System.currentTimeMillis() - xtreamStarted} " +
                "channels_total=${allChannels.size} movies=${movies.size} series=${seriesList.size} episodes=${episodes.size} " +
                "sync=${container.playlists.state.value}"
        )

        // 1b2. Denselben Zugang noch einmal eingeben (z. B. per Handy, anders geschrieben): keine zweite Playlist.
        section("same_account") {
            val before = runBlocking { container.db.playlists().all() }
            val again = runBlocking {
                container.playlists.add(
                    PlaylistEntity(name = "Xtream", type = PlaylistType.XTREAM, url = XtreamClient.normalizeServer(base.uppercase().replace("HTTP://", "http://") + "/"), username = "ayu", password = "test")
                )
            }
            val after = runBlocking { container.db.playlists().all() }
            val original = before.first { it.name == "Xtream-Test" }
            log("same_account: original=${original.id} again=$again before=${before.size} after=${after.size}")
            assertTrue("Gleicher Zugang als neue Playlist angelegt", again == original.id && after.size == before.size)
            assertTrue("Name der vorhandenen Playlist überschrieben", after.first { it.id == original.id }.name == "Xtream-Test")
        }

        // 1b3. Abgleich als Kopie: Eigene Gruppe geht hier verloren, der Stand des anderen Geräts bringt sie zurück.
        section("sync_groups") {
            val db = container.db
            val key = channels.first().key
            val sync = de.ayutv.data.remote.DeviceSync(container)
            runBlocking {
                val id = db.customGroups().insert(de.ayutv.data.db.CustomGroupEntity(name = "Sync-Test", position = db.customGroups().maxGroupPosition() + 1))
                db.customGroups().addItem(de.ayutv.data.db.CustomGroupItemEntity(id, key, 0))
                val other = sync.export()
                db.customGroups().deleteItems(id)
                db.customGroups().deleteGroup(id)
                val result = sync.import(other)
                val back = db.customGroups().groups().firstOrNull { it.name == "Sync-Test" }
                val items = back?.let { g -> db.customGroups().allItems().filter { it.groupId == g.id }.map { it.key } }
                log("sync_groups: result=${result.text} back=${back != null} items=$items")
                back?.let { db.customGroups().deleteItems(it.id); db.customGroups().deleteGroup(it.id) }
                assertTrue("Eigene Gruppe kam per Abgleich nicht zurück", items == listOf(key))
                assertTrue("Abgleich zählt die Gruppe nicht", result.groups == 1)
            }
        }

        // 1c. Sport: ein Bundesliga-Spiel im TV-Guide erscheint in der Sport-Übersicht, Verein folgen setzt die Erinnerung.
        section("sport") {
            val channel = channels.firstOrNull { it.epgId == "hd.test" } ?: error("Testsender fehlt")
            val now = System.currentTimeMillis()
            runBlocking {
                container.db.programmes().insertAll(
                    listOf(
                        de.ayutv.data.db.ProgrammeEntity(
                            playlistId = channel.playlistId, channelEpgId = "hd.test", start = now + 3_600_000, stop = now + 10_800_000,
                            title = "Fußball: Bundesliga", description = null, category = "Fußball",
                            subtitle = "Borussia Dortmund – Eintracht Frankfurt, 7. Spieltag", icon = null, flags = 0,
                        )
                    )
                )
            }
            val events = runBlocking { container.content.sportEvents(hours = 6) }
            val reminders = runBlocking { container.content.teamReminders(setOf("Eintracht Frankfurt")) }
            val variants = runBlocking { container.content.variantsOf(channel) }
            log("sport: events=${events.map { de.ayutv.data.parse.ProgrammeText.headline(it.programme.title, it.programme.subtitle) }} reminders=${reminders.map { it.title }} variants=${variants.map { it.name }}")
            assertTrue("Spiel fehlt in der Sport-Übersicht", events.any { it.programme.subtitle?.contains("Dortmund") == true })
            // Die Erinnerung gilt der besten Fassung unter allen Sendern mit diesem Programm (nicht unbedingt diesem).
            // (auch aus einer anderen Playlist: der Xtream-Testsender hat dieselbe EPG-Kennung).
            val remindedChannels = runBlocking { reminders.mapNotNull { container.content.channel(it.channelKey) } }
            log("sport_reminder_channels=${remindedChannels.map { "${it.name}/${it.epgId}" }}")
            assertTrue("Keine Erinnerung für den Verein", remindedChannels.any { it.epgId == "hd.test" })
            // Wappen für die Anzeigetafel aus dem Netz (OpenLigaDB, sonst TheSportsDB): vorab holen, damit das
            // Bildschirmfoto der Sport-Übersicht sie zeigt. Ohne Netz im Testgerät nur protokollieren.
            val crests = runBlocking { listOf("Borussia Dortmund", "Eintracht Frankfurt", "Arsenal").associateWith { container.crests.of(it) } }
            log("sport_crests: ${crests.count { it.value != null }} von ${crests.size} gefunden")
            log("sport_headline: ${de.ayutv.data.parse.ProgrammeText.display("Fußball: Bundesliga", "Borussia Dortmund – Eintracht Frankfurt, 7. Spieltag", null, "Fußball", now, now + 7_200_000)}")
        }

        // 2. Oberfläche per Fernbedienung durchgehen
        section("ui") { ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(4_000)
            shot("01_home")
            // OK auf einem Bereich der Leiste geht gleich hinein; ◀ führt zurück in die Leiste.
            // [photo] = false: Bereich nur aufrufen (der Reiter „Apps“ zeigt Namen fremder Apps – kein Bildschirmfoto).
            fun next(name: String, photo: Boolean = true) {
                key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                if (photo) shot(name)
            }
            key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
            shot("02_live")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(800)
            shot("03_live_focus")
            next("04_guide")
            next("04b_sport")
            next("05_movies")
            next("05b_series")
            next("06_search")
            next("06b_apps", photo = false)
            next("07_settings")
        } }

        // Mini-Vorschau in Live TV: Die Senderliste muss sichtbar bleiben, während der ausgewählte Sender klein mitläuft
        // (früher ließ die Vorschau die ganze Liste verschwinden).
        section("live_preview") {
            runBlocking { container.settings.update { it.copy(livePreview = true) } }
            ActivityScenario.launch(MainActivity::class.java).use {
                Thread.sleep(3_000)
                key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(5_000)
                shot("03b_live_preview")
                fun visible(text: String): Boolean {
                    var found = false
                    fun walk(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                        if (node == null || depth > 60 || found) return
                        if ((node.text?.toString() ?: node.contentDescription?.toString())?.contains(text) == true && node.isVisibleToUser) found = true
                        for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
                    }
                    walk(instrumentation.uiAutomation.rootInActiveWindow, 0)
                    return found
                }
                // Welche Gruppe gerade offen ist, ist egal: Es müssen mehrere Sender der Liste zu sehen sein.
                val names = runBlocking { container.db.channels().all() }.map { it.name }.distinct().take(80)
                val shown = names.count { visible(it) }
                log("live_preview: sichtbare Sender=$shown preview=${runBlocking { container.settings.current() }.livePreview}")
                assertTrue("Senderliste verschwindet bei der Mini-Vorschau", shown >= 2)
            }
            runBlocking { container.settings.update { it.copy(livePreview = false) } }
        }

        // Einstellungen → Playlists: Name und Knöpfe müssen sichtbar sein. Früher standen alle Knöpfe neben dem Namen;
        // auf 960 dp Breite blieb dem Namen keine Breite, die Zeile wurde riesig hoch und die Seite wirkte leer.
        section("settings_playlists") { ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(3_000)
            key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
            key(KeyEvent.KEYCODE_DPAD_DOWN, 10)
            key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(2_000)
            shot("07c_settings_playlists")
            val first = runBlocking { container.db.playlists().all() }.first().name
            val height = app.resources.displayMetrics.heightPixels
            // Den Element-Baum selbst durchlaufen: Die Textsuche der Bedienungshilfe durchsucht Compose nicht.
            // Texte, die genau so lauten; Compose baut die Daten erst auf, wenn jemand fragt (daher kurz wiederholen).
            fun bounds(text: String): List<android.graphics.Rect> {
                val found = ArrayList<android.graphics.Rect>()
                fun walk(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                    if (node == null || depth > 60) return
                    if (node.text?.toString() == text || node.contentDescription?.toString() == text) {
                        found += android.graphics.Rect().also { node.getBoundsInScreen(it) }
                    }
                    for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
                }
                walk(instrumentation.uiAutomation.rootInActiveWindow, 0)
                return found
            }
            var name = emptyList<android.graphics.Rect>()
            var groups = emptyList<android.graphics.Rect>()
            waitFor(8_000) {
                name = bounds(first)
                groups = bounds("Gruppen").filter { it.top in 0 until height }
                name.isNotEmpty() && groups.isNotEmpty()
            }
            log("settings_playlists: first=$first name=$name groups=${groups.size} height=$height")
            assertTrue("Playlist-Name „$first“ ohne Platz: $name", name.any { it.width() >= 80 && it.height() in 1..200 })
            assertTrue("Knopf „Gruppen“ nicht auf dem Bildschirm", groups.isNotEmpty())
        } }

        // Wie auf dem Fire TV Stick 4K (weniger Bewegung): Bereiche ohne Überblendung, Seitenleiste ohne Feder,
        // Hintergrund kleiner gezeichnet. Bedienung und Fokus müssen genauso funktionieren.
        section("ui_reduced") {
            de.ayutv.ui.UiPerformance.force(true)
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    Thread.sleep(3_000)
                    shot("01r_home_reduced")
                    key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_000)
                    key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(600)
                    // TV-Guide: ◀ auf der ersten Sendung führt in die Seitenleiste (nicht in die Vergangenheit).
                    key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                    key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_000)
                    shot("04r_guide_reduced")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(400)
                    key(KeyEvent.KEYCODE_DPAD_LEFT); Thread.sleep(600)
                    shot("04r_guide_left")
                    log("ui_reduced: reduced=${de.ayutv.ui.UiPerformance.reduced} ${de.ayutv.ui.UiPerformance.summary()}")
                }
            } finally {
                de.ayutv.ui.UiPerformance.force(false)
            }
        }

        // Dieselben Seiten wie oben („ui“) mit den sparsamen Zeilen: Sie müssen genauso aussehen und sich genauso bedienen lassen.
        section("ui_reduced_pages") {
            de.ayutv.ui.UiPerformance.force(true)
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    Thread.sleep(3_000)
                    key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                    shot("02r_live_reduced")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(800)
                    shot("03r_live_focus_reduced")
                    fun next(name: String, photo: Boolean = true) {
                        key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                        key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                        if (photo) shot(name)
                    }
                    next("04r_guide", photo = false)
                    next("04br_sport_reduced")
                    next("05r_movies_reduced")
                    next("05br_series_reduced")
                    next("06r_search_reduced")
                    // Das gewählte Suchfeld muss rot umrandet sein (rechts neben der Seitenleiste ist sonst nichts so rot).
                    val red = instrumentation.uiAutomation.takeScreenshot().let { picture ->
                        val copy = picture.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        (copy.width / 12 until copy.width).sumOf { x ->
                            (0 until copy.height).count { y ->
                                val c = copy.getPixel(x, y)
                                android.graphics.Color.red(c) > 200 && android.graphics.Color.green(c) < 90 && android.graphics.Color.blue(c) < 90
                            }
                        }
                    }
                    log("ui_reduced_pages: Suchfeld, rote Punkte: $red")
                    assertTrue("Gewähltes Suchfeld ist nicht umrandet ($red rote Punkte)", red > 1_000)
                    next("06br_apps", photo = false)
                    next("07r_settings_reduced")
                }
            } finally {
                de.ayutv.ui.UiPerformance.force(false)
            }
        }

        // Ein Tastendruck in einer Liste zeichnet auf schwachen Geräten höchstens ein paar Bilder. Bis 0.74.4 baute die Bibliothek
        // die alte und die neue Zeile rund neun Bilder lang neu auf (Kurzbericht 24.12.: Start und Live-TV ruckeln).
        section("ui_row_frames") {
            fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).let { fd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString().trim() }
            }
            val scale = shell("settings get global animator_duration_scale")
            // Der Rundgang läuft ohne Animationen; hier zählen sie gerade.
            shell("settings put global animator_duration_scale 1")
            de.ayutv.ui.UiPerformance.force(true)
            val frames = java.util.concurrent.atomic.AtomicInteger()
            val listener = android.view.Window.OnFrameMetricsAvailableListener { _, _, dropped -> frames.addAndGet(1 + dropped) }
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    Thread.sleep(3_000)
                    key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                    Thread.sleep(1_500)
                    scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(it.mainLooper)) }
                    Thread.sleep(1_000)
                    val idle = frames.getAndSet(0)
                    repeat(2) {
                        key(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(700)
                        key(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(700)
                    }
                    val drawn = frames.get()
                    shot("01r_nav_focus")
                    log("ui_row_frames: $drawn Bilder für 4 Tasten (ohne Taste $idle in 1 s)")
                    assertTrue("kein Bild für 4 Tasten: Die Seitenleiste reagiert nicht", drawn >= 4)
                    assertTrue("$drawn Bilder für 4 Tasten", drawn <= 20 + 3 * idle)
                }
            } finally {
                de.ayutv.ui.UiPerformance.force(false)
                shell(if (scale.isEmpty() || scale == "null") "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $scale")
            }
        }

        // Senderliste auf dem schwachen Stick: Ein Tastendruck ändert die Markierung und danach einmal die Infospalte. Titel und Partien
        // dürfen dafür nicht in der Oberfläche entstehen (Kurzbericht 24.12., 11:53: über 0,2 s je Sport-Sendung).
        section("ui_live_frames") {
            de.ayutv.ui.UiPerformance.force(true)
            de.ayutv.ui.UiPerformance.forceGlide(false)
            val frames = java.util.concurrent.atomic.AtomicInteger()
            val listener = android.view.Window.OnFrameMetricsAvailableListener { _, _, dropped -> frames.addAndGet(1 + dropped) }
            val onMain = java.util.concurrent.atomic.AtomicInteger()
            val hint = de.ayutv.data.parse.ProgrammeText.scheduleHint
            de.ayutv.data.parse.ProgrammeText.scheduleHint = { title, subtitle, description, start, stop ->
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMain.incrementAndGet()
                hint?.invoke(title, subtitle, description, start, stop)
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    Thread.sleep(3_000)
                    key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(2_500)
                    scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(it.mainLooper)) }
                    Thread.sleep(1_000)
                    val idle = frames.getAndSet(0)
                    repeat(2) {
                        key(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(700)
                        key(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(700)
                    }
                    val drawn = frames.get()
                    shot("02r_live_keys")
                    log("ui_live_frames: $drawn Bilder für 4 Tasten (ohne Taste $idle in 1 s), Partien im Hauptthread bestimmt: ${onMain.get()}")
                    assertTrue("kein Bild für 4 Tasten: Die Senderliste reagiert nicht", drawn >= 4)
                    assertTrue("$drawn Bilder für 4 Tasten", drawn <= 32 + 3 * idle)
                    assertEquals("Partien im Hauptthread bestimmt", 0, onMain.get())
                }
            } finally {
                de.ayutv.data.parse.ProgrammeText.scheduleHint = hint
                de.ayutv.ui.UiPerformance.forceGlide(true)
                de.ayutv.ui.UiPerformance.force(false)
            }
        }

        // Player öffnen und nach verschieden langer Zeit verlassen, so wie auf dem Fernseher (die Menüs bleiben sichtbar, bis er steht;
        // er schließt, sobald sie stehen). Er muss immer schließen – auch wenn er noch gar nichts geladen hatte.
        section("player_handover") {
            PlayerActivity.handoverForTest = true
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    Thread.sleep(2_500)
                    val channel = channels.first { "/movie/" !in it.url }
                    val menus = container.foreground?.get() as? MainActivity ?: error("Menüs nicht vorn")
                    for (stayMs in listOf(0L, 200L, 600L, 1_200L, 2_500L, 7_000L)) {
                        instrumentation.runOnMainSync { PlayerActivity.startLive(menus, channel.key, null) }
                        assertTrue("Player öffnet nicht", waitFor(10_000) { container.foreground?.get() is PlayerActivity })
                        val player = container.foreground?.get() as PlayerActivity
                        Thread.sleep(stayMs)
                        val from = android.os.SystemClock.elapsedRealtime()
                        instrumentation.runOnMainSync { player.finish() }
                        val closed = waitFor(12_000) { player.isFinishing && container.foreground?.get() === menus }
                        val ms = android.os.SystemClock.elapsedRealtime() - from
                        // Vor dem ersten Bild verlassen: Danach soll kein Decoder mehr entstehen (höchstens einer, der gerade begonnen hat).
                        val after = de.ayutv.player.dna.engine.DnaEngineCore.journal().takeLastWhile { "Player wird verlassen" !in it }
                        log("player_handover: nach $stayMs ms verlassen, zu=$closed in $ms ms, danach angelegte Decoder: ${after.count { " Video: " in it }}")
                        assertTrue("Player nach $stayMs ms verlassen: schließt nicht", closed)
                        assertTrue("Player nach $stayMs ms verlassen: schließt erst nach $ms ms", ms < 9_000)
                    }
                    // Zweimal schnell OK: nur ein Player, und nach „Zurück“ sind wieder die Menüs vorn.
                    fun players(): Int {
                        var count = 0
                        instrumentation.runOnMainSync {
                            val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                            count = androidx.test.runner.lifecycle.Stage.entries.filter { it != androidx.test.runner.lifecycle.Stage.DESTROYED }
                                .flatMap { monitor.getActivitiesInStage(it) }.filterIsInstance<PlayerActivity>().count { !it.isFinishing }
                        }
                        return count
                    }
                    instrumentation.runOnMainSync { repeat(3) { PlayerActivity.startLive(menus, channel.key, null) } }
                    assertTrue("Player öffnet nicht", waitFor(10_000) { container.foreground?.get() is PlayerActivity })
                    Thread.sleep(3_000)
                    val open = players()
                    instrumentation.runOnMainSync { (container.foreground?.get() as? PlayerActivity)?.finish() }
                    val menusBack = waitFor(12_000) { container.foreground?.get() === menus }
                    log("player_handover: dreimal OK, offene Player=$open danach Menüs=$menusBack")
                    assertTrue("Mehrere Player offen: $open, Menüs danach vorn: $menusBack", open == 1 && menusBack)
                    // Und die Menüs lassen sich danach bedienen.
                    key(KeyEvent.KEYCODE_DPAD_LEFT, 4); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                    shot("08_after_handover")
                    de.ayutv.player.dna.engine.DnaEngineCore.journal().filter { "Seitenwechsel" in it }.takeLast(8)
                        .forEach { log("player_handover: $it") }
                    assertTrue("Menüs nach dem Player nicht mehr vorn", container.foreground?.get() === menus)
                }
            } finally {
                PlayerActivity.handoverForTest = false
            }
        }

        // 3. Live: Start, Zappen, Senderliste, Menü
        val live = channels.filter { "/movie/" !in it.url }
        live.forEachIndexed { index, channel -> section("live[$index]") {
            launchPlayer(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                Thread.sleep(8_000)
                val stats = scenario.read { it.stats }
                log(
                    "live[$index] ${channel.name}: ready=$ready startup_ms=${stats.startupMs} ${stats.width}x${stats.height} " +
                        "fps=${stats.frameRate} codec=${stats.videoCodec} decoder=${stats.decoder} dropped=${stats.droppedFrames} " +
                        "hdr=${stats.hdr} audio=${stats.audioCodec}/${stats.audioChannels}ch audio_decoder=${stats.audioDecoder} " +
                        "message=${scenario.read { it.message }}"
                )
                shot("1${index}_live_${channel.name.filter(Char::isLetterOrDigit)}")
                if (index == 0) {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(500); key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(800)
                    shot("1${index}_live_info_tech")
                    // Zweimal umschalten: über den 4K-Sender (im Emulator nicht dekodierbar) zum nächsten.
                    // Prüft auch, dass sich der Player nach einem Formatfehler wieder fängt.
                    key(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(3_000)
                    log("zap1 now=${scenario.read { it.current?.name }} message=${scenario.read { it.message }}")
                    key(KeyEvent.KEYCODE_DPAD_UP)
                    val zapReady = waitFor(15_000) {
                        scenario.read { it.player?.playbackState == Player.STATE_READY && it.stats.startupMs > 0 }
                    }
                    log("zap: ready=$zapReady startup_ms=${scenario.read { it.stats.startupMs }} now=${scenario.read { it.current?.name }}")
                    // Schnell dreimal: Anzeige läuft mit, umgeschaltet wird einmal, auf den dritten Sender.
                    val before = scenario.read { act -> act.channels.indexOfFirst { it.key == act.current?.key } }
                    repeat(3) { key(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(150) }
                    val burstReady = waitFor(15_000) {
                        scenario.read { act ->
                            act.player?.currentMediaItem?.localConfiguration?.uri?.toString()?.let { uri ->
                                act.current?.url?.let { uri.startsWith(it.substringBeforeLast('.')) }
                            } == true && act.player?.playbackState == Player.STATE_READY
                        }
                    }
                    val after = scenario.read { act -> act.channels.indexOfFirst { it.key == act.current?.key } }
                    val size = scenario.read { it.channels.size }
                    log("zap_burst: ready=$burstReady moved=${(after - before + size) % size} expected=${3 % size} now=${scenario.read { it.current?.name }}")
                    // ◀ springt zum vorherigen Sender und wieder zurück
                    section("back_zap") {
                    val burstChannel = scenario.read { it.current?.key }
                    val previous = scenario.read { it.previousChannel?.key }
                    key(KeyEvent.KEYCODE_DPAD_LEFT)
                    val backReady = waitFor(15_000) { scenario.read { it.current?.key == previous && it.player?.playbackState == Player.STATE_READY } }
                    key(KeyEvent.KEYCODE_DPAD_LEFT)
                    val returned = waitFor(15_000) { scenario.read { it.current?.key == burstChannel } }
                    log("back_zap: previous=${previous != null} back=$backReady returned=$returned")
                    assertTrue("Zurück-Zappen: previous=$previous back=$backReady returned=$returned", previous != null && backReady && returned)
                    }
                    key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_200)
                    shot("1${index}_live_channel_list")
                    key(KeyEvent.KEYCODE_BACK); Thread.sleep(500)
                    key(KeyEvent.KEYCODE_MENU); Thread.sleep(1_000)
                    shot("1${index}_live_menu")
                    key(KeyEvent.KEYCODE_BACK); Thread.sleep(600)
                    // Zurück ohne offenes Menü: links die Senderliste, das Bild läuft klein weiter; ein Sender (hier der
                    // gerade laufende) geht wieder ins Vollbild.
                    section("live_mini") {
                        key(KeyEvent.KEYCODE_BACK)
                        val mini = waitFor(3_000) { scenario.read { it.miniVideo && it.overlay == de.ayutv.player.Overlay.CHANNELS } }
                        val playing = scenario.read { it.player?.isPlaying == true || it.player?.playbackState == Player.STATE_BUFFERING }
                        Thread.sleep(800)
                        shot("1${index}_live_mini")
                        key(KeyEvent.KEYCODE_DPAD_CENTER)
                        val full = waitFor(5_000) { scenario.read { !it.miniVideo && it.overlay == de.ayutv.player.Overlay.NONE } }
                        log("live_mini: mini=$mini playing=$playing full=$full finishing=${scenario.read { it.isFinishing }}")
                        assertTrue("Mini-Bild: mini=$mini playing=$playing full=$full", mini && full && !scenario.read { it.isFinishing })
                    }
                }
            }
        } }

        // 2a. Live anhalten und zurückspulen (Zeitversatz aus dem Zwischenspeicher)
        // „Wackelige Leitung“ liefert wie ein echter Sender in Echtzeit und trennt alle 15 s: auch die Aufnahme muss neu verbinden.
        (channels.firstOrNull { it.name == "Wackelige Leitung" } ?: live.firstOrNull())?.let { channel -> section("timeshift") {
            launchPlayer(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                // Genug Vorlauf, damit 10 s zurück nicht am Anfang des Speichers anstoßen
                val recorded = waitFor(35_000) { scenario.read { it.rewindableMs } > 16_000 }
                log("timeshift ${channel.name}: ready=$ready rewindable_ms=${scenario.read { it.rewindableMs }}")
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                val paused = waitFor(5_000) { scenario.read { it.timeshifted && it.player?.playWhenReady == false } }
                Thread.sleep(6_000)
                shot("1t_timeshift_paused")
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                val resumed = waitFor(15_000) { scenario.read { it.player?.isPlaying == true && it.timeshifted } }
                Thread.sleep(2_000)
                val behind = scenario.read { it.behindLiveMs }
                key(KeyEvent.KEYCODE_MEDIA_REWIND)
                val rewound = waitFor(15_000) { scenario.read { it.player?.isPlaying == true && it.behindLiveMs > behind + 5_000 } }
                val behindAfterRewind = scenario.read { it.behindLiveMs }
                shot("1t_timeshift_rewound")
                repeat(4) { key(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD); Thread.sleep(1_500) }
                val live = waitFor(15_000) { scenario.read { !it.timeshifted && it.player?.playbackState == Player.STATE_READY } }
                log(
                    "timeshift: recorded=$recorded paused=$paused resumed=$resumed behind_ms=$behind rewound=$rewound " +
                        "behind_after_rewind_ms=$behindAfterRewind back_to_live=$live message=${scenario.read { it.message }}"
                )
                assertTrue("Zeitversatz: recorded=$recorded paused=$paused resumed=$resumed rewound=$rewound live=$live",
                    recorded && paused && resumed && behind >= 4_000 && rewound && live)
            }
        } }

        // 2b. Archiv (Catch-up): Xtream-Sender mit Archiv, vergangene Sendung abspielen
        section("catchup") {
            val archived = runBlocking { container.content.zapList(null, false) }.firstOrNull { it.catchupDays > 0 }
                ?: error("Kein Sender mit Archiv importiert")
            val now = System.currentTimeMillis()
            val programme = de.ayutv.data.db.ProgrammeEntity(
                playlistId = archived.playlistId, channelEpgId = archived.epgId ?: "x",
                start = now - 3_600_000L, stop = now - 1_800_000L, title = "Archiv-Test", description = null, category = null,
            )
            val url = runBlocking { container.content.catchupUrl(archived, programme) } ?: error("Keine Archiv-Adresse")
            val intent = PlayerActivity.vodIntent(
                app,
                VodRequest("catchup:test", HistoryKind.CATCHUP, programme.title, archived.name, null, url),
            )
            launchPlayer(intent).use { scenario ->
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                log("catchup: channel=${archived.name} days=${archived.catchupDays} url=${url.substringAfter("8000")} ready=$ready")
                assertTrue("Archiv spielt nicht ab", ready && "/timeshift/" in url)
            }
        }

        // 2c. Erinnerung setzen, auslösen (Benachrichtigung) und wieder entfernen
        section("reminder") {
            val channel = runBlocking { container.content.zapList(null, false) }.first()
            val reminder = de.ayutv.data.reminders.Reminder(channel.key, channel.name, Hid.s("EA8mSCcldDKifA=="), System.currentTimeMillis() + 3_600_000L)
            val set = runBlocking { container.reminders.toggle(reminder) }
            val stored = runBlocking { container.reminders.isSet(reminder.channelKey, reminder.start) }
            instrumentation.runOnMainSync {
                de.ayutv.data.reminders.ReminderReceiver().onReceive(
                    app,
                    android.content.Intent(app, de.ayutv.data.reminders.ReminderReceiver::class.java)
                        .setAction(de.ayutv.data.reminders.Reminders.ACTION_REMIND)
                        .putExtra(de.ayutv.data.reminders.Reminders.EXTRA_CHANNEL, reminder.channelKey)
                        .putExtra(de.ayutv.data.reminders.Reminders.EXTRA_CHANNEL_NAME, reminder.channelName)
                        .putExtra(de.ayutv.data.reminders.Reminders.EXTRA_TITLE, reminder.title),
                )
            }
            val removed = !runBlocking { container.reminders.toggle(reminder) }
            // Von Hand gelöscht: Der Stichwort-Alarm trägt sie beim nächsten Laden nicht wieder ein.
            val back = runBlocking { container.reminders.ensure(listOf(reminder)) }.size
            log("reminder: set=$set stored=$stored removed=$removed back=$back")
            assertEquals("Eine gelöschte Erinnerung kam zurück", 0, back)
            assertTrue("Erinnerung funktioniert nicht", set && stored && removed)
        }

        // 2d. Kindersicherung: Gruppe sperren → verschwindet; mit PIN entsperren → wieder da
        section("parental") {
            val parental = container.parental
            val ciPlaylist = runBlocking { container.db.playlists().all() }.first { it.name == "CI-Test" }
            val group = de.ayutv.data.parental.ParentalControl.LockedGroup(ciPlaylist.id, de.ayutv.data.db.GroupKind.LIVE, "Test Ton")
            val before = runBlocking { container.content.zapList(null, false) }.size
            val wrong: Boolean
            val locked: Int
            val unlocked: Int
            runBlocking {
                parental.setPin("1234")
                parental.toggleLocked(group)
                parental.lock()
                locked = container.content.zapList(null, false).size
                wrong = parental.unlock("0000")
                parental.unlock("1234")
                unlocked = container.content.zapList(null, false).size
                parental.toggleLocked(group)
                parental.removePin("1234")
            }
            log("parental: before=$before locked=$locked wrong_pin_accepted=$wrong unlocked=$unlocked")
            assertTrue("Kindersicherung wirkt nicht", locked < before && !wrong && unlocked == before)
        }

        // 3a. Bildwiederholrate anpassen + Tunneling eingeschaltet: darf nie hängen oder sich neu starten
        channels.firstOrNull { it.name == "HD Test 50fps" }?.let { hd -> section("afr_tunneling") {
            runBlocking { container.settings.update { it.copy(matchFrameRate = true, tunneling = true) } }
            try {
                launchPlayer(PlayerActivity.liveIntent(app, hd.key, null)).use { scenario ->
                    waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                    var playing = 0
                    val messages = mutableSetOf<String>()
                    repeat(30) {
                        Thread.sleep(1_000)
                        if (scenario.read { it.player?.isPlaying } == true) playing++
                        scenario.read { it.message }?.let(messages::add)
                    }
                    val stats = scenario.read { it.stats }
                    log("afr_tunneling: playing_s=$playing fps=${stats.frameRate} measured=${stats.frameRateMeasured} messages=$messages")
                    assertTrue("Mit Bildwiederholrate/Tunneling nur $playing von 30 s gelaufen", playing >= 27)
                }
            } finally {
                runBlocking { container.settings.update { it.copy(matchFrameRate = false, tunneling = false) } }
            }
        } }

        // 3b. Wackelige Leitung: Server liefert in Echtzeit und trennt alle 15 s. Das Bild muss weiterlaufen.
        channels.firstOrNull { it.name == "Wackelige Leitung" }?.let { flaky -> section("flaky") {
            launchPlayer(PlayerActivity.liveIntent(app, flaky.key, null)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                // Gezählt wird, in wie vielen der 50 Sekunden das Bild tatsächlich lief.
                var playing = 0
                var buffering = 0
                repeat(50) {
                    Thread.sleep(1_000)
                    when {
                        scenario.read { it.player?.isPlaying } == true -> playing++
                        scenario.read { it.player?.playbackState } == Player.STATE_BUFFERING -> buffering++
                    }
                }
                log("flaky: playing_s=$playing buffering_s=$buffering cushion=${scenario.read { it.cushionActive }} drops=${scenario.read { it.dropInfo }} message=${scenario.read { it.message }}")
                assertTrue("Live-Stream hängt bei Verbindungsabbrüchen ($playing von 50 s gelaufen)", playing >= 45)
            }
        } }

        // Anbieter hängt (schickt 12 s nichts, Verbindung bleibt offen): selbst merken und neu verbinden,
        // ohne dass der Player mit einem Fehler neu startet („Verbindung wird wiederhergestellt“).
        channels.firstOrNull { it.name == "Hängende Leitung" }?.let { stall -> section("stall") {
            launchPlayer(PlayerActivity.liveIntent(app, stall.key, null)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                var playing = 0
                repeat(60) {
                    Thread.sleep(1_000)
                    if (scenario.read { it.player?.isPlaying } == true) playing++
                }
                val errors = scenario.read { it.playerErrors }
                log("stall: playing_s=$playing errors=$errors drops=${scenario.read { it.dropInfo }} message=${scenario.read { it.message }}")
                assertTrue("Player startete $errors× mit Fehler neu statt selbst neu zu verbinden", errors == 0)
                assertTrue("Bild lief nur $playing von 60 s", playing >= 30)
            }
        } }

        // 4. Film: Untertitel standardmäßig aus, eingebettete englische Spur einschalten
        val movie = runBlocking { container.db.vod().search("", 5) }.firstOrNull()
        // Die App bringt keinerlei Zugangsdaten mit: ohne eigene Eingabe oder übertragene Sicherung ist kein
        // OpenSubtitles- oder DeepL-Schlüssel gesetzt. Danach aus, damit die Übersetzungstests nicht von Online-Treffern abhängen.
        section("opensubtitles") {
            val settings = runBlocking { container.settings.current() }
            if (settings.openSubtitlesApiKey.isBlank()) {
                log("opensubtitles: kein Schlüssel (die App enthält bewusst keinen)")
                assertTrue("Die App darf keinen DeepL-Schlüssel mitbringen", settings.deeplKey.isBlank())
            } else {
                val check = runBlocking { de.ayutv.data.setup.KeyCheck.run(container.http, settings) }
                val german = runBlocking { container.subtitles.countResults("Inception (2010)", "de", settings) }
                val english = runBlocking { container.subtitles.countResults("The Matrix (1999)", "en", settings) }
                log("opensubtitles: check=${check.map { "${it.ok}:${it.text}" }} inception_de=$german matrix_en=$english")
                assertTrue("OpenSubtitles-Schlüssel ungültig: $check", check.all { it.ok })
                assertTrue("OpenSubtitles findet nichts", german > 0 && english > 0)
            }
        }
        runBlocking { container.settings.update { it.copy(onlineSubtitles = false) } }

        if (movie != null) section("vod") {
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                log("vod launched state=${scenario.state}")
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                Thread.sleep(3_000)
                val textGroups = scenario.read { a -> a.tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT } }
                log("vod ${movie.name}: ready=$ready text_tracks=${textGroups.size} subtitles_off_by_default=${scenario.read { it.textDisabled }}")
                // Die Leiste läuft genau in dem Augenblick ab, in dem man das Menü öffnet: Es bleibt offen.
                val menuStays = scenario.read { a ->
                    a.showOverlay(de.ayutv.player.Overlay.CONTROLS)
                    val old = a.overlayToken
                    a.openTracks()
                    a.hideOverlay(de.ayutv.player.Overlay.CONTROLS, old)
                    val stays = a.overlay == de.ayutv.player.Overlay.TRACKS
                    a.hideOverlay(de.ayutv.player.Overlay.TRACKS, a.overlayToken)
                    stays && a.overlay == de.ayutv.player.Overlay.NONE
                }
                assertTrue("Ablaufende Leiste schließt das eben geöffnete Menü", menuStays)
                key(KeyEvent.KEYCODE_MENU); Thread.sleep(1_200)
                shot("20_vod_menu")
                // Zweistufiges Menü: OK auf „Untertitel“ öffnet die Unterseite, Zurück führt zur Übersicht, nochmal schließt.
                key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(900)
                val menuPage = scenario.read { it.menuPage }
                shot("20b_vod_menu_subtitles")
                key(KeyEvent.KEYCODE_BACK); Thread.sleep(600)
                val overview = scenario.read { it.menuPage == null && it.overlay == de.ayutv.player.Overlay.TRACKS }
                shot("20c_vod_menu_back")
                key(KeyEvent.KEYCODE_BACK); Thread.sleep(500)
                val closed = scenario.read { it.overlay != de.ayutv.player.Overlay.TRACKS }
                log("menu_pages: page=$menuPage overview=$overview closed=$closed")
                assertTrue("Player-Menü: page=$menuPage overview=$overview closed=$closed",
                    menuPage == de.ayutv.player.MenuPage.SUBTITLES && overview && closed)
                textGroups.firstOrNull()?.let { group -> scenario.onActivity { it.selectTrack(group, 0) } }
                Thread.sleep(4_000)
                log("vod subtitle_enabled=${!scenario.read { it.textDisabled }} dropped=${scenario.read { it.stats.droppedFrames }}")
                // Ton-Abgriff für die Ausrichtung geladener Untertitel am gesprochenen Ton: bekommt er den Ton?
                val heard = scenario.read { it.speechHeardSeconds }
                log("vod speech_tap heard_s=$heard")
                assertTrue("Ton-Abgriff bekommt keinen Ton (heard_s=$heard)", heard >= 2)
                shot("21_vod_subtitles")
                // Wie auf dem Fire TV: Indonesisch wählen, obwohl der Film nur englische Untertitel hat.
                // Erwartet: Live-Übersetzung der englischen Spur auf dem Gerät (Modell wird einmalig geladen).
                val englishLines = setOf("Hello, how are you?", "I told you we should never have come here.", "Where is my brother?",
                    "We have to leave before it gets dark.", "Thank you for everything.", "- Where is he?\n- I don't know.")
                fun translatedNow() = scenario.read { it.translatedCue }?.takeIf { it.isNotBlank() && it !in englishLines }
                scenario.onActivity { it.loadSubtitles("id") }
                var prerollMax = 0f
                val translated = waitFor(240_000) {
                    scenario.read { it.prerollProgress }?.let { prerollMax = maxOf(prerollMax, it) }
                    translatedNow() != null
                }
                log("translate_id preroll_max=$prerollMax playing=${scenario.read { it.player?.playWhenReady }}")
                log(
                    "translate_id: ok=$translated target=${scenario.read { it.liveTranslateTarget }} " +
                        "cue=${scenario.read { it.translatedCue }?.replace('\n', ' ')} statuses=${scenario.read { it.statusHistory.toList() }}"
                )
                shot("23_vod_translated_id")
                assertTrue("Übersetzung nach Indonesisch fehlgeschlagen", translated)
                scenario.onActivity { it.loadSubtitles("de") }
                Thread.sleep(2_000)
                val german = waitFor(240_000) { scenario.read { it.liveTranslateTarget } == "de" && translatedNow() != null }
                log("translate_de: target=${scenario.read { it.liveTranslateTarget }} cue=${scenario.read { it.translatedCue }?.replace('\n', ' ')}")
                shot("24_vod_translated_de")
                assertTrue("Übersetzung nach Deutsch fehlgeschlagen", german)
                key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(1_500)
                log("vod after_seek position_ms=${scenario.read { it.player?.currentPosition }} message=${scenario.read { it.message }}")
                shot("22_vod_seek")
            }
        }
        if (movie == null) log("vod: kein Film gefunden")

        // DeepL (hier ein Test-Server): Die gelesenen Zeilen gehen gebündelt in wenigen Anfragen raus, der Vorlauf ist kurz.
        if (movie != null) section("deepl_batch") {
            val server = FakeDeepL()
            de.ayutv.data.repo.Translators.deeplBase = server.url
            runBlocking { container.settings.update { it.copy(translationProvider = de.ayutv.data.TranslationProvider.DEEPL, deeplKey = "test:fx") } }
            try {
                val request = VodRequest(movie.key + "#deepl", HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
                launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                    waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                    val started = System.currentTimeMillis()
                    scenario.onActivity { it.loadSubtitles("tr") }
                    // Mit DeepL soll möglichst nie erst das Original und dann die Übersetzung erscheinen.
                    val originals = HashSet<String>()
                    var preroll = false
                    val shown = waitFor(60_000) {
                        if (scenario.read { it.prerollProgress } != null) preroll = true
                        val cue = scenario.read { it.translatedCue }
                        if (cue != null && !cue.startsWith("TR:")) originals += cue
                        cue?.startsWith("TR:") == true
                    }
                    val ms = System.currentTimeMillis() - started
                    val lines = server.texts.toList()
                    log("deepl_batch: shown=$shown ms=$ms requests=${server.requests} lines=${lines.size} preroll=$preroll originals=${originals.size} cue=${scenario.read { it.translatedCue }?.replace('\n', '/')}")
                    assertTrue("DeepL-Übersetzung nicht angezeigt", shown)
                    assertTrue("Zeilen nicht gebündelt (${server.requests} Anfragen für ${lines.size} Texte)", lines.size > server.requests)
                    // Weit gespult: Die Zeilen dort sind noch nicht gelesen – kurz anhalten, übersetzen, von selbst weiter. Das griff lange
                    // nicht, weil der Player beim Sprung die neue Stelle auch als alte meldete.
                    assertTrue("DeepL-Vorlauf endet nicht", waitFor(15_000) { scenario.read { it.player?.isPlaying == true && it.prerollProgress == null } })
                    val jumped = System.currentTimeMillis()
                    scenario.onActivity { it.player?.seekTo(600_000) }
                    val held = waitFor(5_000) { scenario.read { it.prerollProgress } != null }
                    val runs = waitFor(20_000) { scenario.read { it.player?.isPlaying == true && it.prerollProgress == null } }
                    val again = System.currentTimeMillis() - jumped
                    val cueThere = waitFor(20_000) { scenario.read { it.translatedCue }?.startsWith("TR:") == true }
                    val at = scenario.read { it.player?.currentPosition } ?: -1L
                    log("deepl_seek: held=$held runs=$runs ms=$again cue=$cueThere at=$at")
                    assertTrue("DeepL nach dem Spulen: angehalten=$held läuft=$runs nach $again ms, Zeile=$cueThere, Stelle $at", held && runs && again < 15_000 && cueThere && at >= 599_000)
                }
            } finally {
                de.ayutv.data.repo.Translators.deeplBase = null
                runBlocking { container.settings.update { it.copy(translationProvider = de.ayutv.data.TranslationProvider.ON_DEVICE, deeplKey = "") } }
                server.close()
            }
        }

        // 4b2. OpenSubtitles zuerst, schnell geprüft: Eine passende Datei (andere Fassung, 1,7 s versetzt) wird nach wenigen
        // vorausgelesenen Einblendungen ausgerichtet und bleibt. Eine Datei, die nicht passt, wird gegen die Übersetzung der
        // Spur (DeepL) getauscht. Zeiten der eingebetteten Spur wie in ci/make-test-media.sh.
        if (movie != null) section("subtitle_source") {
            fun ts(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
            var t = 1_000L
            val fitting = (0 until 220).map { i ->
                val gap = 2_000L + (i.toLong() * i * 7_919 + i.toLong() * 104_729) % 4_001
                de.ayutv.data.parse.SrtCue(ts(t + 1_700), ts(t + 1_700 + minOf(1_800L, gap - 200)), "Hallo Nummer $i").also { t += gap }
            }
            val noise = java.util.Random(5)
            var w = 4_000L
            val wrong = (0 until 220).map { i ->
                w += 1_500L + noise.nextInt(5_500)
                de.ayutv.data.parse.SrtCue(ts(w), ts(w + 1_200), "Falsch $i")
            }
            container.subtitles.saveTranslation(movie.key + "#quelle-ok", "de", fitting)
            container.subtitles.saveTranslation(movie.key + "#quelle-falsch", "de", wrong)
            val server = FakeDeepL()
            de.ayutv.data.repo.Translators.deeplBase = server.url
            runBlocking { container.settings.update { it.copy(translationProvider = de.ayutv.data.TranslationProvider.DEEPL, deeplKey = "test:fx") } }
            try {
                fun open(key: String, block: (ActivityScenario<PlayerActivity>) -> Unit) {
                    val request = VodRequest(key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
                    launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                        waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                        block(scenario)
                    }
                }
                open(movie.key + "#quelle-ok") { scenario ->
                    val started = System.currentTimeMillis()
                    scenario.onActivity { it.loadSubtitles("de") }
                    val synced = waitFor(30_000) { scenario.read { it.subtitleAutoSynced && it.subtitleTiming.offsetMs in -2_000L..-1_400L } }
                    val ms = System.currentTimeMillis() - started
                    Thread.sleep(20_000)
                    val (language, percent, live) = scenario.read { Triple(it.externalLanguage, it.matchPercent, it.liveTranslateTarget) }
                    scenario.onActivity { it.openTracks(de.ayutv.player.MenuPage.SUBTITLES) }
                    Thread.sleep(800)
                    shot("25_subtitle_source")
                    key(KeyEvent.KEYCODE_BACK)
                    log("subtitle_source fit: synced=$synced ms=$ms offset=${scenario.read { it.subtitleTiming.offsetMs }} percent=$percent external=$language live=$live")
                    assertTrue("Passende Datei nicht schnell ausgerichtet ($ms ms)", synced)
                    assertEquals("Passende Datei wurde getauscht", "de", language)
                }
                open(movie.key + "#quelle-falsch") { scenario ->
                    val started = System.currentTimeMillis()
                    scenario.onActivity { it.loadSubtitles("de") }
                    // Seit 0.61.3 urteilt die App erst mit genug eingebetteten Einblendungen (ohne sicheres Urteil doppelt
                    // so viele) – im langsamen Emulator dauert das länger als 90 s.
                    val switched = waitFor(180_000) {
                        scenario.read { it.liveTranslateTarget == "de" && it.externalLanguage == null && it.translatedCue?.startsWith("TR:") == true }
                    }
                    log(
                        "subtitle_source miss: switched=$switched ms=${System.currentTimeMillis() - started} auto=${scenario.read { it.autoSwitched }} " +
                            "status=${scenario.read { it.statusHistory.toList() }.takeLast(2)}"
                    )
                    val missMs = System.currentTimeMillis() - started
                    assertTrue("Unpassende Datei nicht gegen die Übersetzung getauscht", switched)
                    // Das Verzeichnis des Films nennt alle Einblendungen: Die Entscheidung fällt sofort (vorher nach gut einer Minute).
                    assertTrue("Unpassende Datei erst nach $missMs ms erkannt", missMs < 30_000)
                }
                // Beim nächsten Mal gleich die Übersetzung (für diesen Film entschieden).
                open(movie.key + "#quelle-falsch") { scenario ->
                    scenario.onActivity { it.loadSubtitles("de") }
                    val direct = waitFor(30_000) { scenario.read { it.liveTranslateTarget } == "de" }
                    log("subtitle_source remembered: direct=$direct external=${scenario.read { it.externalLanguage }}")
                    assertTrue("Entscheidung nicht gemerkt", direct && scenario.read { it.externalLanguage } == null)
                }
            } finally {
                de.ayutv.data.repo.Translators.deeplBase = null
                runBlocking { container.settings.update { it.copy(translationProvider = de.ayutv.data.TranslationProvider.ON_DEVICE, deeplKey = "") } }
                server.close()
            }
        }

        // 4c. Nachts vorbereiten: eingebettete Untertitel aus der ganzen Datei lesen und übersetzen. Beim Schauen
        // sind die Zeilen dann sofort da (gleiche Spur und Zeiten wie im Player), ohne Vorlauf.
        if (movie != null) section("embedded_prep") {
            val key = movie.key + "#nacht"
            val prep = de.ayutv.data.repo.EmbeddedPrep(app, container)
            val started = System.currentTimeMillis()
            // Wie nachts im PretranslateWorker: Übersetzer für die Ruhezeit (auf dem Gerät).
            val translator = de.ayutv.data.repo.Translators.background(runBlocking { container.settings.current() }, "de") ?: de.ayutv.data.repo.Translators.remote
            val outcome = runBlocking { prep.prepare(key, movie.url, "de", translator, { 3_600_000L }, { watch.progress(); true }) }
            val lines = prep.translations(key, "de")
            log("embedded_prep: outcome=$outcome lines=${lines.size} ms=${System.currentTimeMillis() - started} sample=${lines.values.take(3).map { it.replace('\n', '/') }}")
            assertEquals(de.ayutv.data.repo.EmbeddedPrep.Outcome.DONE, outcome)
            assertTrue("Keine vorbereiteten Zeilen", lines.size >= 5)
            val request = VodRequest(key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.loadSubtitles("de") }
                var paused = false
                val shown = waitFor(60_000) {
                    if (scenario.read { it.prerollProgress } != null) paused = true
                    scenario.read { it.translatedCue }?.let { cue -> cue in lines.values } == true
                }
                log("embedded_prep player: shown=$shown preroll=$paused cue=${scenario.read { it.translatedCue }?.replace('\n', '/')}")
                assertTrue("Vorbereitete Übersetzung wird beim Schauen nicht genutzt", shown)
                assertFalse("Vorlauf trotz fertiger Übersetzung", paused)
            }
        }

        // 4d. Geladene Untertitel einer anderen Fassung (2,5 s zu spät): automatisch an der eingebetteten
        // Spur ausrichten. Zeiten wie in ci/make-test-media.sh.
        if (movie != null) section("subtitle_sync") {
            fun ts(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
            var t = 1_000L
            val cues = (0 until 220).map { i ->
                val gap = 2_000L + (i.toLong() * i * 7_919 + i.toLong() * 104_729) % 4_001
                val start = t + 2_500
                t += gap
                de.ayutv.data.parse.SrtCue(ts(start), ts(start + minOf(1_800L, gap - 200)), "Bonjour numéro $i")
            }
            container.subtitles.saveTranslation(movie.key, "fr", cues)
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.showLoaded("fr") }
                val started = System.currentTimeMillis()
                val synced = waitFor(180_000) {
                    scenario.read { it.subtitleAutoSynced && it.subtitleTiming.offsetMs in -2_800L..-2_200L }
                }
                val syncMs = System.currentTimeMillis() - started
                val whole = waitFor(5_000) { scenario.read { it.alignedLines } >= 200 }
                Thread.sleep(1_000)
                shot("24_subtitle_sync")
                log(
                    "subtitle_sync: ok=$synced ms=$syncMs zeilen=${scenario.read { it.alignedLines }} timing=${scenario.read { it.subtitleTiming }} " +
                        "cue=${scenario.read { it.translatedCue }} statuses=${scenario.read { it.statusHistory.toList() }.takeLast(3)}"
                )
                assertTrue("Untertitel nicht automatisch ausgerichtet", synced)
                // Am Verzeichnis der Filmdatei: sofort und für den ganzen Film, nicht erst Zeile um Zeile beim Weiterlesen.
                assertTrue("Ausgerichtet erst nach $syncMs ms", syncMs < 10_000)
                assertTrue("Nur ${scenario.read { it.alignedLines }} Zeilen ausgerichtet statt des ganzen Films", whole)

                // Von Hand: Leiste öffnen, mit ▶ eine spätere Zeile wählen, OK „jetzt gesprochen“. Die Zeile muss sofort zu sehen sein.
                scenario.onActivity { it.openTracks(); it.openSyncPanel() }
                Thread.sleep(1_500)
                shot("24b_subtitle_manual")
                var steps = 0
                while ((scenario.read { it.syncCandidateStart } ?: 0L) <= 30_000 && steps++ < 40) {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); Thread.sleep(150)
                }
                val text = scenario.read { it.syncCue(it.syncCandidate) }
                checkNotNull(text) { "Keine Zeilen zum Ausrichten" }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                val anchored = waitFor(2_000) { scenario.read { it.translatedCue?.replace('\n', ' ') } == text }
                shot("24c_subtitle_manual_done")
                log("subtitle_manual: steps=$steps line=$text anchored=$anchored shift=${scenario.read { it.subtitleShiftLabel }} confirmed=${scenario.read { it.syncConfirmed }}")
                key(KeyEvent.KEYCODE_BACK)
                assertTrue("Ausrichten an einer Zeile wirkt nicht (${scenario.read { it.translatedCue }} statt $text)", anchored)
            }
        }

        // 4d2. Datei einer anderen Fassung, deren Versatz mitten im Film springt (2,5 s, nach Zeile 110 dann 6 s, wie nach
        // einer fehlenden Szene): Zeile für Zeile an der eingebetteten Spur ausrichten, auch hinter dem Sprung.
        if (movie != null) section("subtitle_elastic") {
            fun ts(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
            var t = 1_000L
            val embedded = ArrayList<Pair<Long, Long>>()
            val cues = (0 until 220).map { i ->
                val gap = 2_000L + (i.toLong() * i * 7_919 + i.toLong() * 104_729) % 4_001
                val end = t + minOf(1_800L, gap - 200)
                embedded += t to end
                val shift = if (i < 110) 2_500L else 6_000L
                de.ayutv.data.parse.SrtCue(ts(t + shift), ts(end + shift), "Hola número $i").also { t += gap }
            }
            val key = movie.key + "#elastisch"
            container.subtitles.saveTranslation(key, "es", cues)
            val request = VodRequest(key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                // Hinter den Sprung springen (Zeile 150), dort muss die Datei trotzdem passen.
                val target = embedded[150].first - 3_000
                scenario.onActivity { it.player?.seekTo(target); it.showLoaded("es") }
                val aligned = waitFor(90_000) { (scenario.read { it.matchPercent } ?: 0) >= 70 }
                // Gerade zu sehende eingebettete Zeile = Nummer der Zeile, die aus der Datei angezeigt werden muss.
                var checked = 0
                var right = 0
                repeat(20) {
                    val (position, cue) = scenario.read { (it.player?.currentPosition ?: 0L) to it.translatedCue }
                    val index = embedded.indexOfFirst { (start, end) -> position in (start + 200)..(end - 200) }
                    if (index >= 0 && cue != null) {
                        checked++
                        if (cue == "Hola número $index") right++
                    }
                    Thread.sleep(700)
                }
                shot("24d_subtitle_elastic")
                log("subtitle_elastic: aligned=$aligned percent=${scenario.read { it.matchPercent }} checked=$checked right=$right badge=${scenario.read { it.syncBadge }}")
                assertTrue("Zeilen-Abgleich nicht erreicht (${scenario.read { it.matchPercent }} %)", aligned)
                assertTrue("Hinter dem Sprung falsche Zeilen ($right von $checked)", checked >= 3 && right * 10 >= checked * 9)
            }
        }

        // 4e. Untertitel eines ganz anderen Films (zufällige Zeiten): als falsch erkennen und verwerfen.
        if (movie != null) section("wrong_subtitles") {
            val random = java.util.Random(11)
            var t = 2_000L
            val cues = (0 until 260).map { i ->
                val start = t
                t += 1_500L + random.nextInt(5_500)
                de.ayutv.data.parse.SrtCue(
                    "%02d:%02d:%02d,%03d".format(start / 3_600_000, start / 60_000 % 60, start / 1_000 % 60, start % 1_000),
                    "%02d:%02d:%02d,%03d".format((start + 1_200) / 3_600_000, (start + 1_200) / 60_000 % 60, (start + 1_200) / 1_000 % 60, (start + 1_200) % 1_000),
                    "Falscher Film $i",
                )
            }
            container.subtitles.saveTranslation(movie.key, "it", cues)
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.player?.seekTo(0) }
                // Die gespeicherte Datei lädt die App nach dem Start im Hintergrund: erst zeigen, wenn sie da ist (vorher
                // lieferte showLoaded false, es geschah nichts, und der Abschnitt wartete 7 Minuten vergeblich).
                val shown = waitFor(30_000) {
                    var ok = false
                    scenario.onActivity { ok = it.showLoaded("it") }
                    ok
                }
                assertTrue("Gespeicherte Untertitel nicht geladen", shown)
                val started = System.currentTimeMillis()
                // Verworfen wird sofort, denn das Verzeichnis des Films nennt alle Einblendungen seiner Spur. Ohne Verzeichnis nach
                // Filmzeit: 60 Einblendungen ohne gemeinsamen Takt (die 60. kommt hier bei 236 s). Gewartet wird darum bis 330 s Film.
                var filmMs = 0L
                val rejected = waitFor(900_000) {
                    scenario.read { a ->
                        filmMs = a.player?.currentPosition ?: 0L
                        a.statusHistory.any { PlayerActivity.SUBTITLES_REJECTED in it }
                    } || filmMs >= 330_000
                } && scenario.read { a -> a.statusHistory.any { PlayerActivity.SUBTITLES_REJECTED in it } }
                val rejectedMs = System.currentTimeMillis() - started
                log("wrong_subtitles: rejected=$rejected ms=$rejectedMs film_ms=$filmMs synced=${scenario.read { it.subtitleAutoSynced }} statuses=${scenario.read { it.statusHistory.toList() }.takeLast(3)}")
                // CI 29.11. (0.61.42): rejected=false, statuses=[] – woran es hing, stand nirgends (nur Warnungen im Logcat).
                if (!rejected) de.ayutv.data.repo.SubtitleJournal.excerpt(40, 10).forEach { log("wrong_subtitles journal: $it") }
                assertTrue("Falsche Untertitel nicht erkannt", rejected)
                assertTrue("Falsche Untertitel erst nach $rejectedMs ms erkannt", rejectedMs < 30_000)
                // Nur die falsche Datei darf nicht ausgerichtet worden sein. Was danach an ihre Stelle tritt (etwa eine
                // übersetzte Vorlage mit anderem Vorspann), wird zu Recht ausgerichtet – das ist kein Fehler.
                val history = scenario.read { it.statusHistory.toList() }
                val rejectedAt = history.indexOfFirst { PlayerActivity.SUBTITLES_REJECTED in it }
                val alignedBefore = history.take(rejectedAt.coerceAtLeast(0)).any { "angepasst" in it || "ausgerichtet" in it }
                assertTrue("Falsche Untertitel wurden 'ausgerichtet': $history", !alignedBefore)
            }
        }
        // 4e2. Spulen, während die Übersetzung den Film kurz anhält: Er läuft an der neuen Stelle weiter. Am 24.12. stand er nach einem
        // Sprung zurück bis zu 40 s – der Vorlauf wartete auf Zeilen der alten Stelle, die nicht mehr geladen wurden.
        if (movie != null) section("seek_in_preroll") {
            // Eigener Schlüssel: keine früher übersetzten Zeilen, sonst gibt es keinen Vorlauf.
            val request = VodRequest(movie.key + "#vorlauf", HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                assertTrue("Film startet nicht", waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
                scenario.onActivity { it.player?.seekTo(120_000) }
                assertTrue("Film läuft nach dem Spulen nicht", waitFor(20_000) { scenario.read { it.player?.isPlaying } == true })
                scenario.onActivity { it.loadSubtitles("de") }
                assertTrue("Übersetzung hält den Film nicht an: ${scenario.read { it.statusHistory.toList() }}",
                    waitFor(60_000) { scenario.read { it.prerollProgress != null && it.player?.playWhenReady == false } })
                val held = System.currentTimeMillis()
                scenario.onActivity { it.player?.seekTo(5_000) }
                val runs = waitFor(30_000) { scenario.read { it.player?.isPlaying == true && it.prerollProgress == null } }
                val ms = System.currentTimeMillis() - held
                val state = scenario.read { "zustand=${it.player?.playbackState} spielt=${it.player?.isPlaying} vorlauf=${it.prerollProgress} stelle=${it.player?.currentPosition}" }
                log("seek_in_preroll: runs=$runs nach_ms=$ms $state")
                assertTrue("Film steht nach dem Spulen im Vorlauf der Übersetzung ($ms ms, $state)", runs && ms < 15_000)
                // Angehalten und gespult: Das Bild der neuen Stelle steht, „lädt …“ darf nicht darüber liegen.
                scenario.onActivity { it.player?.playWhenReady = false }
                Thread.sleep(500)
                scenario.onActivity { it.player?.seekTo(60_000) }
                val picture = waitFor(20_000) { scenario.read { it.pausedPicture } == true }
                shot("23d_paused_seek")
                log("seek_paused: picture=$picture")
                assertTrue("Angehalten gespult: Das Bild der neuen Stelle fehlt", picture)
            }
        }
        // 4f. Schnell hin und her spulen: Bild und Ton müssen danach an derselben Stelle weiterlaufen. Am 23.12. lagen sie nach einem
        // Rücksprung 40 s bzw. 108 s auseinander, weil der alte Lese-Thread seine letzte Probe noch in den neuen Vorrat gab.
        if (movie != null) section("seek_storm") {
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, movie.poster, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                // Die Ton-Auswertung absichtlich langsam: So liegt der Sprung fast immer mitten in einer Probe.
                scenario.onActivity { a -> (a.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.audioSink = { _, _, _ -> Thread.sleep(5) } }
                val targets = longArrayOf(60_000, 2_000, 110_000, 5_000, 40_000, 0, 90_000, 1_000)
                var worstMs = 0L
                repeat(2) { round -> targets.forEachIndexed { i, target ->
                    scenario.onActivity { it.player?.seekTo(target) }
                    // Mal sofort weiter, mal erst mitten im Anlauf.
                    if (i % 4 != 3) return@forEachIndexed Thread.sleep(150L + 130L * ((i + round) % 5))
                    var state = ""
                    var apart = Long.MAX_VALUE
                    val together = waitFor(20_000) {
                        scenario.read { a ->
                            // Hier geht es um Bild und Ton: Hält die Übersetzung den Film erst nach dem letzten Sprung an (bis 40 s),
                            // weiter wie mit OK. Das Spulen mitten im Vorlauf prüft „seek_in_preroll“.
                            if (a.prerollProgress != null) { log("seek_storm: Vorlauf nach dem Spulen übersprungen"); a.endPreroll() }
                            val dna = a.player as? de.ayutv.player.dna.engine.DnaEnginePlayer
                            val shown = dna?.shownMs ?: -1L
                            val position = dna?.currentPosition ?: -1L
                            state = "ziel=$target bild=$shown uhr=$position zustand=${dna?.playbackState} angehalten=${dna?.playWhenReady == false} vorlauf=${a.prerollProgress}"
                            apart = kotlin.math.abs(shown - position)
                            shown >= 0 && dna?.playbackState == Player.STATE_READY && dna.isPlaying && apart < 3_000 && position - target in -2_500L..30_000L
                        }
                    }
                    // Und es muss dabei bleiben: Ein altes Tonstück verstellte die Uhr erst, wenn es an der Reihe war.
                    Thread.sleep(1_500)
                    val later = scenario.read { a -> (a.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.let { kotlin.math.abs(it.shownMs - it.currentPosition) } } ?: Long.MAX_VALUE
                    worstMs = maxOf(worstMs, minOf(apart, 999_999), minOf(later, 999_999))
                    if (!together || later >= 3_000) {
                        log("seek_storm: $state später_auseinander=$later")
                        de.ayutv.player.dna.engine.DnaEngineCore.journal().takeLast(25).forEach { log("seek_storm journal: $it") }
                    }
                    assertTrue("Nach dem Spulen laufen Bild und Ton auseinander ($state, später $later ms)", together && later < 3_000)
                } }
                log("seek_storm: ok worst_apart_ms=$worstMs")
            }
        }

        // 4g. Zurück aus einer Detailseite: Die Auswahl muss wieder auf dem Poster liegen, nicht in der Leiste links.
        section("back_focus") { ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(4_000)
            fun check(what: String, downs: Int) {
                key(KeyEvent.KEYCODE_DPAD_LEFT, 4)
                key(KeyEvent.KEYCODE_DPAD_UP, 9)
                key(KeyEvent.KEYCODE_DPAD_DOWN, downs); key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                val category = focusedText()
                // Kategorie öffnen: Der Fokus geht ins Raster.
                key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(1_500)
                val poster = focusedText()
                key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(2_500)
                val inside = focusedText()
                shot("45_back_focus_${what}_detail")
                key(KeyEvent.KEYCODE_BACK)
                var after = ""
                val back = waitFor(6_000) { focusedText().also { after = it } == poster && poster.isNotEmpty() }
                shot("46_back_focus_$what")
                log("back_focus $what: kategorie='$category' poster='$poster' detail='$inside' danach='$after'")
                assertTrue("$what: kein Poster ausgewählt ('$category' → '$poster')", poster.isNotEmpty() && poster != category)
                assertTrue("$what: Detailseite ohne Auswahl ('$inside')", inside.isNotEmpty() && inside != poster && inside !in de.ayutv.ui.Section.entries.map { it.label })
                assertTrue("$what: Auswahl nach Zurück auf '$after' statt '$poster'", back)
                key(KeyEvent.KEYCODE_BACK); Thread.sleep(800)
            }
            check("filme", de.ayutv.ui.Section.MOVIES.ordinal)
            check("serien", de.ayutv.ui.Section.SERIES.ordinal)
        } }

        // 5. Serienfolge über Xtream abspielen
        episodes.firstOrNull()?.let { (episode, url) -> section("episode") {
            val series = seriesList.first()
            val request = VodRequest("${series.key}:e:${episode.id}", HistoryKind.EPISODE, "${series.name} S1E1", episode.title, null, url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                Thread.sleep(2_000)
                log("episode ${episode.title}: ready=$ready message=${scenario.read { it.message }}")
                shot("30_episode")
                // Nächste Folge: in der letzten Minute Hinweis mit Countdown, eine andere Taste hält ihn an.
                Thread.sleep(5_000) // Steuerleiste blendet sich aus
                val next = waitFor(15_000) { scenario.read { it.nextEpisode } != null }
                scenario.onActivity { act -> act.player?.let { p -> p.seekTo((p.duration - 45_000).coerceAtLeast(p.duration / 2)) } }
                val countdown = waitFor(15_000) { scenario.read { it.nextCardVisible && it.nextCountdown in 1..60 } }
                val seconds = scenario.read { it.nextCountdown }
                shot("32_episode_next")
                key(KeyEvent.KEYCODE_DPAD_UP)
                val stopped = waitFor(3_000) { scenario.read { it.nextCountdown < 0 && it.nextCardVisible } }
                log(
                    "episode_extras: next=${scenario.read { it.nextEpisode?.episode?.title }} " +
                        "countdown=$countdown seconds=$seconds countdown_stopped=$stopped"
                )
                assertTrue("Serienextras: next=$next countdown=$countdown ($seconds s) stopped=$stopped", next && countdown && stopped)
            }
            // Ton an der Soundbar (hier erzwungen): Die App dekodiert ihn nebenbei selbst und wertet ihn vorausschauend aus.
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.forceAudioAhead(); it.player?.seekTo(1_000) }
                val heard = waitFor(30_000) { scenario.read { it.aheadSeconds } >= 10 }
                val position = scenario.read { it.player?.currentPosition } ?: 0L
                log("audio_ahead: heard=$heard seconds=${scenario.read { it.aheadSeconds }} position=${position / 1000}s")
                assertTrue("Ton nebenbei nicht ausgewertet", heard)
            }
        } }
        // 5. Tonformate, die Fire TV ohne AV-Receiver nicht selbst dekodiert: FFmpeg muss sie abspielen
        val audioTests = runBlocking { container.db.vod().search("Tontest", 20) }
        log("audio_tests=${audioTests.size}")
        audioTests.forEach { movie -> section("audio ${movie.name}") {
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, null, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                fun audio() = scenario.read { (it.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.audioStats() }
                val audioBefore = audio()
                val from = System.nanoTime()
                val start = scenario.read { it.player?.currentPosition } ?: 0L
                Thread.sleep(5_000)
                val position = scenario.read { it.player?.currentPosition } ?: 0L
                val windowMs = (System.nanoTime() - from) / 1_000_000
                val audioAfter = audio()
                val sound = if (audioBefore != null && audioAfter != null) audioAfter.since(audioBefore, windowMs) else null
                val stats = scenario.read { it.stats }
                val audioTracks = scenario.read { a -> a.tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.map { it.getTrackFormat(0).sampleMimeType } }
                log(
                    "audio ${movie.name}: ready=$ready advanced_ms=${position - start} audio=${stats.audioCodec}/${stats.audioChannels}ch " +
                        "decoder=${stats.audioDecoder} tracks=$audioTracks message=${scenario.read { it.message }} status=${scenario.read { it.subtitleStatus }} ton=$sound"
                )
                // Spielt die Tonausgabe des Emulators selbst langsamer als die echte Zeit, folgt die Uhr ihr zu Recht (siehe dna_engine).
                val plays = position - start >= 3_000 || sound?.clockFollowsSlowOutput(position - start, windowMs) == true
                assertTrue("${movie.name} spielt nicht (ready=$ready, ${position - start} ms in $windowMs ms; Ton: ${sound ?: "nicht messbar"})", ready && plays && stats.audioDecoder.isNotEmpty())
            }
        } }

        // 5b. Übersetzung auf dem Gerät (OPUS-MT): echtes Modell laden, Qualität und Tempo messen
        section("mt_on_device") {
            val translator = de.ayutv.data.repo.Translators.onDevice
            val progress = mutableListOf<String>()
            translator.onProgress = { progress += it }
            val sentences = listOf("Hello, how are you?", "I told you we should never have come here.", "- Where is he?\n- I don't know.")
            val loadStart = System.currentTimeMillis()
            val german = runBlocking { translator.translate(sentences.take(1), "de", "en") }
            val firstMs = System.currentTimeMillis() - loadStart
            val runStart = System.currentTimeMillis()
            val more = runBlocking { translator.translate(sentences, "de", "en") }
            val perSentence = (System.currentTimeMillis() - runStart) / sentences.size
            log("mt de: first_ms=$firstMs per_sentence_ms=$perSentence result=${more.joinToString(" | ") { it.replace('\n', '/') }} progress_events=${progress.size}")
            assertTrue("Keine deutsche Übersetzung: $german", german.single().contains("Hallo") || german.single().contains("geht"))
            // Sprache ohne eigenes Modell: über das Mehrsprachen-Modell mit Sprachkennung
            val polish = runBlocking { translator.translate(listOf("Thank you for everything."), "pl", "en") }
            log("mt pl (en-mul): ${polish.single()}")
            assertTrue("Keine polnische Übersetzung", polish.single().isNotBlank() && polish.single() != "Thank you for everything.")
            log("mt installed=${translator.installedPairs()} bytes=${translator.installedBytes()}")
        }

        // 5b'. Namen, die zugleich Wörter sind, bleiben Namen; kurze Zeilen bekommen den Satz davor als Zusammenhang
        section("mt_names") {
            val base = de.ayutv.data.repo.Translators.onDevice
            val lines = listOf("I told Will about the car.", "Where is Hope tonight?", "Will, come here!", "Have you seen Hope?")
            val names = de.ayutv.data.translate.TranslationNames.learn(lines)
            val plain = runBlocking { base.translate(lines, "de", "en") }
            val smart = runBlocking { de.ayutv.data.translate.SubtitleTranslator(base, names).translate(lines + "Yes, him.", "de", "en") }
            log("mt_names: names=$names plain=${plain.joinToString(" | ")} smart=${smart.joinToString(" | ") { it.replace('\n', '/') }}")
            assertTrue("Namen nicht erkannt: $names", names == setOf("Will", "Hope"))
            assertTrue("Namen übersetzt: $smart", smart[0].contains("Will") && smart[1].contains("Hope") && smart[2].contains("Will") && smart[3].contains("Hope"))
            assertTrue("Platzhalter sichtbar: $smart", smart.none { line -> listOf("Zorv", "Kelm").any { it in line } })
        }

        // 5c. Film ohne eingebettete Untertitel, aber mit (geladener) englischer Datei: vorausschauend übersetzen
        section("file_translation") {
            val movie = runBlocking { container.db.vod().search("Stummfilm", 5) }.firstOrNull() ?: error("Film ohne Untertitel fehlt")
            val english = listOf("Hello, how are you?", "Where is my brother?", "Thank you for everything.", "We have to leave before it gets dark.")
            val cues = (0 until 30).map { i ->
                val start = i * 4
                fun t(sec: Int) = "00:%02d:%02d,000".format(sec / 60, sec % 60)
                de.ayutv.data.parse.SrtCue(t(start), t(start + 3), english[i % english.size])
            }
            container.subtitles.saveTranslation(movie.key, "en", cues)
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, null, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.loadSubtitles("de") }
                val ok = waitFor(120_000) {
                    val cue = scenario.read { it.translatedCue }
                    cue != null && english.none { e -> cue == e } && cue.isNotBlank()
                }
                Thread.sleep(1_500)
                shot("25_file_translation_de")
                log("file_translation: ok=$ok cue=${scenario.read { it.translatedCue }?.replace('\n', '/')} target=${scenario.read { it.liveTranslateTarget }} statuses=${scenario.read { it.statusHistory.toList() }.takeLast(4)}")
                assertTrue("Datei-Übersetzung fehlgeschlagen", ok)
            }
        }

        // 5c2. Selbsttest aus den Einstellungen: Texterkennung und Übersetzung im Übersetzer-Prozess
        section("translator_selftest") {
            val result = runBlocking { de.ayutv.data.translate.TranslatorSelfTest.run("de") }
            de.ayutv.data.repo.Translators.remote.release()
            log("translator_selftest: ${result.replace("\n", " | ")}")
            assertTrue("Selbsttest fehlgeschlagen: $result", result.lines().filterNot { it.startsWith("Speicher") || it.startsWith("Prozessor") || it.startsWith("Rechenkern") }.all { "ok" in it })
        }

        // 5c3. Derselbe Selbsttest mit dem DnA-Rechenkern (reines Kotlin, wie auf 32-Bit-Geräten)
        section("translator_selftest_kern") {
            val override = File(app.filesDir, "mt_engine").apply { writeText("kern") }
            try {
                killTranslator()
                val result = runBlocking { de.ayutv.data.translate.TranslatorSelfTest.run("es") }
                de.ayutv.data.repo.Translators.remote.release()
                log("translator_selftest_kern: ${result.replace("\n", " | ")}")
                assertTrue("Rechenkern nicht verwendet: $result", "Rechenkern: DnA" in result)
                assertTrue("Selbsttest (Rechenkern) fehlgeschlagen: $result", result.lines().filterNot { it.startsWith("Speicher") || it.startsWith("Prozessor") || it.startsWith("Rechenkern") }.all { "ok" in it })
            } finally {
                override.delete()
                killTranslator()
            }
        }

        // 5d. Film nur mit Bild-Untertiteln (PGS wie auf Blu-ray): mitlesen, Texterkennung, Übersetzung mit Vorlauf
        section("bitmap_translation") {
            val movie = runBlocking { container.db.vod().search("Bilduntertitel", 5) }.firstOrNull() ?: error("PGS-Testfilm fehlt")
            val english = setOf("Where is my brother?", "Thank you for everything.", "We have to leave before it gets dark.",
                "Hello, how are you?", "I told you we should never have come here.")
            val request = VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, null, movie.url)
            launchPlayer(PlayerActivity.vodIntent(app, request)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                val textGroups = scenario.read { a -> a.tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT } }
                log("bitmap_translation tracks=${textGroups.map { g -> g.getTrackFormat(0).let { "${it.language}/${it.codecs}" } }}")
                scenario.onActivity { it.loadSubtitles("de") }
                val seen = mutableSetOf<String>()
                val ok = waitFor(240_000) {
                    val cue = scenario.read { it.translatedCue }
                    if (cue != null) seen += cue
                    cue != null && cue.isNotBlank() && cue !in english && cue.any(Char::isLetter)
                }
                Thread.sleep(1_500)
                shot("26_bitmap_translation_de")
                log(
                    "bitmap_translation: ok=$ok cue=${scenario.read { it.translatedCue }?.replace('\n', '/')} seen=${seen.take(5)} " +
                        "statuses=${scenario.read { it.statusHistory.toList() }.takeLast(4)}"
                )
                assertTrue("Bild-Untertitel nicht übersetzt", ok)
                // Der Testfilm ist nur gut 2 Minuten lang; dauerte die erste Übersetzung im Emulator lange, ist er fast zu Ende
                // (dann hieße „läuft nicht mehr“ nur „Film zu Ende“). Vorher an den Anfang.
                val nearEnd = scenario.read { a -> a.player?.let { it.duration > 0 && it.duration - it.currentPosition < 40_000 } == true }
                if (nearEnd) {
                    scenario.onActivity { it.player?.seekTo(0) }
                    waitFor(15_000) { scenario.read { it.player?.playbackState == Player.STATE_READY && it.player?.isPlaying == true } }
                }
                // Übersetzer-Prozess hart beenden (wie bei Speichermangel): Der Film muss weiterlaufen.
                val am = app.getSystemService(android.app.ActivityManager::class.java)
                val mt = am.runningAppProcesses.orEmpty().firstOrNull { it.processName.endsWith(":mt") }
                log("bitmap_translation mt_process=${mt?.processName} pid=${mt?.pid}")
                mt?.let { android.os.Process.killProcess(it.pid) }
                Thread.sleep(6_000)
                val alive = scenario.read { it.player?.playbackState == Player.STATE_READY && it.player?.isPlaying == true && !it.isFinishing }
                log("translator_killed: engine=${scenario.read { (it.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.engineState() }}")
                log("translator_killed: film_alive=$alive near_end_before=$nearEnd state=${scenario.read { it.player?.playbackState }} " +
                    "position=${scenario.read { it.player?.currentPosition }} status=${scenario.read { it.subtitleStatus }} statuses=${scenario.read { it.statusHistory.toList() }.takeLast(2)}")
                assertTrue("Film lief nach Ende des Übersetzers nicht weiter", alive)
                assertTrue("Übersetzer lief nicht im eigenen Prozess", mt != null)
                // Danach übersetzt er von selbst weiter (Neustart mit Zeit zum Modell-Laden), statt aufzugeben.
                val beforeKill = scenario.read { it.translatedCue }
                val resumed = waitFor(240_000) {
                    scenario.read {
                        it.liveTranslateTarget == "de" &&
                            it.translatedCue?.let { cue -> cue.isNotBlank() && cue != beforeKill && cue !in english && cue.any(Char::isLetter) } == true
                    }
                }
                log("translator_resumed: ok=$resumed status=${scenario.read { it.subtitleStatus }}")
                assertTrue("Übersetzung nach Neustart des Übersetzers nicht weitergelaufen", resumed)
            }
        }

        // 6. Belastung: großer Anbieter (3000 Sender, 36.000 EPG-Einträge als .xml.gz)
        section("big") {
            val bigStart = System.currentTimeMillis()
            runBlocking {
                val id = container.playlists.add(
                    PlaylistEntity(name = "Groß", type = PlaylistType.M3U, url = "$base/playlist_big.m3u", epgUrl = "$base/epg_big.xml.gz")
                )
                container.playlists.sync(id)
            }
            val total = runBlocking { container.content.zapList(null, false) }.size
            val epgCount = runBlocking { container.db.programmes().observeCount().first() }
            val nowStart = System.currentTimeMillis()
            val now = runBlocking { container.content.nowPlaying(container.content.zapList(null, false)) }
            log(
                "big: import_ms=${nowStart - bigStart} channels_total=$total programmes_total=$epgCount " +
                    "now_playing_all_ms=${System.currentTimeMillis() - nowStart} now_found=${now.size} sync=${container.playlists.state.value}"
            )
        }
        // Tasten, während so viele Sender noch laden: EarlyKeysTest (läuft bei den zufälligen Tasten).
        // Einrichtung per Handy: Seite erreichbar, Formular speichert Werte
        section("phone_setup") {
            val server = de.ayutv.data.setup.PhoneSetupServer(container)
            server.start()
            try {
                assertTrue("Keine Adresse", waitFor(5_000) { server.state.value.url != null })
                val url = server.state.value.address!!
                val link = setupLink(server)
                // Die Seite, die jeder im WLAN abrufen kann, verrät nichts; alles andere gibt es nur mit der PIN und verschlüsselt.
                val shell = container.http.newCall(okhttp3.Request.Builder().url("$url/").build()).execute().use { it.body.string() }
                assertTrue("Seite verrät die PIN", server.state.value.pin!! !in shell && "os_key" !in shell)
                for (path in listOf("/report.txt", "/backup", "/${server.state.value.pin}")) {
                    val code = container.http.newCall(okhttp3.Request.Builder().url("$url$path").build()).execute().use { it.code }
                    assertTrue("Ohne PIN lesbar: $path $code", code != 200)
                }
                assertTrue("Falsche PIN angenommen", runCatching { setupLink(server, "000000").call("/") }.exceptionOrNull() is de.ayutv.data.setup.LocalLink.WrongSecret)
                val page = link.call("/").let { it.code to it.text }
                val saved = link.call("/save", "os_user=ayu-ci").code
                val user = runBlocking { container.settings.current().openSubtitlesUser }
                log("phone_setup: url=$url get=${page.first} has_form=${"os_key" in page.second} post=$saved user=$user report=${server.state.value.lastSaved?.replace('\n', '|')}")
                assertTrue("Formular nicht gespeichert", page.first == 200 && saved == 200 && user == "ayu-ci")
                // Sicherung herunterladen und wieder einspielen: nichts doppelt, Favoriten bleiben
                val favoritesBefore = runBlocking { container.db.favorites().keys().size }
                val playlistsBefore = runBlocking { container.db.playlists().all().size }
                // Ohne (langes) Passwort gibt es keine Sicherung: Darin stehen die Zugangsdaten.
                assertEquals(400, link.call("/backup", "backup_password=kurz").code)
                val backupStarted = System.currentTimeMillis()
                val backup = link.call("/backup", "backup_password=ci-langes-wort").let { it.code to it.text }
                val restoreStarted = System.currentTimeMillis()
                val restored = link.call("/restore", "ci-langes-wort\n" + backup.second).code
                log("backup: Sicherung ${restoreStarted - backupStarted} ms, Einspielen ${System.currentTimeMillis() - restoreStarted} ms")
                val report = server.state.value.lastSaved.orEmpty()
                val playlistsAfter = runBlocking { container.db.playlists().all().size }
                val favoritesAfter = runBlocking { container.db.favorites().keys().size }
                log(
                    "backup: get=${backup.first} bytes=${backup.second.length} " +
                        "restore=$restored report=$report playlists=$playlistsBefore→$playlistsAfter favorites=$favoritesBefore→$favoritesAfter"
                )
                assertTrue("Sicherung: $report", backup.first == 200 && restored == 200 && report.startsWith("✓") &&
                    playlistsAfter == playlistsBefore && favoritesAfter == favoritesBefore)
                assertTrue("Sicherung lesbar", listOf("\"playlists\"", "\"password\"", "deepl_key", "proxy_password", "ayu-ci").none { it in backup.second })
                runBlocking { container.settings.update { it.copy(openSubtitlesUser = "") } }
            } finally {
                server.stop()
            }
        }

        // Suche zeigt alle Treffer (früher fest maximal 40)
        section("search_all") {
            val startedSearch = System.currentTimeMillis()
            val results = runBlocking { container.content.search("Sender") }
            log("search_all: channels=${results.channels.size} programmes=${results.programmes.size} ms=${System.currentTimeMillis() - startedSearch}")
            assertTrue("Suche begrenzt: ${results.channels.size}", results.channels.size >= 3000)
            // „Spuren löschen“ so lange aus: Die App ist hier nicht zu sehen, und fiel das Löschen genau zwischen diese Zeilen, war der
            // Suchverlauf zu Recht leer (gebremster Rundgang 26.12.). Dass es löscht, prüft TracesTest.
            val wipes = runBlocking { container.settings.current() }.wipeOnClose
            val history = runBlocking {
                container.settings.update { it.copy(wipeOnClose = false) }
                try {
                    // Läuft es gerade schon, erst zu Ende kommen lassen.
                    app.traces.sweep()
                    container.settings.rememberSearch("Nachrichten")
                    container.settings.rememberSearch("Sender")
                    container.settings.rememberSearch("nachrichten")
                    container.settings.searchHistory.first()
                } finally {
                    container.settings.update { it.copy(wipeOnClose = wipes) }
                }
            }
            log("search_history=$history")
            assertTrue("Suchverlauf falsch: $history", history.take(2) == listOf("nachrichten", "Sender"))
        }

        // Playlist ausschalten: verschwindet überall, Daten bleiben; wieder einschalten: alles wieder da
        section("playlist_toggle") {
            val big = runBlocking { container.db.playlists().all() }.first { it.name == "Groß" }
            val before = runBlocking { container.content.zapList(null, false) }.size
            runBlocking { container.playlists.setEnabled(big.id, false) }
            val off = runBlocking { container.content.zapList(null, false) }.size
            val searchOff = runBlocking { container.content.search("Sender") }.channels.size
            runBlocking { container.playlists.setEnabled(big.id, true) }
            val on = runBlocking { container.content.zapList(null, false) }.size
            log("playlist_toggle: before=$before off=$off search_off=$searchOff on=$on")
            assertTrue("Ausschalten wirkt nicht", off < before && searchOff == 0 && on == before)
        }
        // Eigene Gruppen und Sortieren: Sender aus der ausgeblendeten Gruppe des Anbieters bleiben in Favoriten und eigenen
        // Gruppen; Reihenfolge in eigener Gruppe, Favoriten und Gruppe des Anbieters lässt sich von Hand festlegen.
        section("custom_groups") {
            val content = container.content
            val all = runBlocking { container.db.channels().all() }
            val group = all.groupBy { it.groupTitle }.entries.first { it.value.size >= 3 }
            val (a, b, c) = group.value.take(3)
            val playlists = group.value.map { it.playlistId }.distinct()
            suspend fun showAgain() = playlists.forEach { content.setGroupsHidden(it, de.ayutv.data.db.GroupKind.LIVE, listOf(group.key), hidden = false) }
            val created = runBlocking { content.createGroup("Meine Sender", listOf(a.key)) }
            // Mehrfachauswahl: mehrere Sender auf einmal in die Gruppe und zu den Favoriten (schon enthaltene zählen nicht).
            val addedToGroup = runBlocking { content.addToGroup(created, listOf(a.key, b.key, c.key)) }
            runBlocking { content.addFavorites(listOf(a.key, c.key)) }
            assertEquals("Mehrfach in Gruppe aufgenommen", 2, addedToGroup)
            try {
                // Gruppe beim Anbieter ausblenden: verschwindet aus „Alle“, bleibt in Favoriten und eigener Gruppe.
                runBlocking { content.hideGroupEverywhere(de.ayutv.data.db.GroupKind.LIVE, group.key) }
                val inAll = runBlocking { content.zapList(null, false) }.any { it.key == a.key }
                val inCustom = runBlocking { content.zapList(created, false) }.map { it.key }
                val inFavorites = runBlocking { content.zapList(null, true) }.map { it.key }
                runBlocking { showAgain() }
                // Sortieren: eigene Gruppe umdrehen, Favoriten umdrehen, Gruppe des Anbieters umdrehen.
                runBlocking { content.saveOrder(created, favorites = false, keys = listOf(c.key, b.key, a.key)) }
                val customOrder = runBlocking { content.zapList(created, false) }.map { it.key }
                runBlocking { content.saveOrder(null, favorites = true, keys = listOf(c.key, a.key)) }
                val favoriteOrder = runBlocking { content.zapList(null, true) }.map { it.key }.filter { it == a.key || it == c.key }
                val original = runBlocking { container.db.channels().inGroup(group.key) }.map { it.key }
                runBlocking { content.saveOrder(group.key, favorites = false, keys = original.reversed()) }
                val providerOrder = runBlocking { container.db.channels().inGroup(group.key) }.map { it.key }
                val label = runBlocking { content.groupLabel(created) }
                log(
                    "custom_groups: hidden_in_all=$inAll custom=${inCustom.size} favorites_has=${a.key in inFavorites && c.key in inFavorites} " +
                        "custom_order_ok=${customOrder == listOf(c.key, b.key, a.key)} favorite_order_ok=${favoriteOrder == listOf(c.key, a.key)} " +
                        "provider_order_ok=${providerOrder == original.reversed()} label=$label"
                )
                assertFalse("Ausgeblendete Gruppe noch in „Alle“", inAll)
                assertTrue("Eigene Gruppe verliert Sender der ausgeblendeten Gruppe: $inCustom", inCustom.containsAll(listOf(a.key, b.key, c.key)))
                assertTrue("Favoriten verlieren Sender der ausgeblendeten Gruppe", a.key in inFavorites && c.key in inFavorites)
                assertEquals(listOf(c.key, b.key, a.key), customOrder)
                assertEquals(listOf(c.key, a.key), favoriteOrder)
                assertEquals(original.reversed(), providerOrder)
                assertEquals("📁 Meine Sender", label)
            } finally {
                runBlocking {
                    showAgain()
                    content.deleteGroup(created)
                    container.db.favorites().remove(a.key)
                    container.db.favorites().remove(c.key)
                    container.db.groupOrder().clear(group.key)
                }
            }
        }
        // Sender-Check: Auflösung ohne Dekodieren erkennen; eine kaputte Adresse gilt als „läuft nicht“
        section("channel_check") {
            val hd = live.firstOrNull { it.name == "HD Test 50fps" } ?: error("HD-Testsender fehlt")
            val check = de.ayutv.data.repo.ChannelCheck(app, container)
            val good = runBlocking { check.probe(hd) }
            val bad = runBlocking { check.probe(hd.copy(key = "kaputt", url = "http://10.0.2.2:8000/gibt-es-nicht.ts")) }
            log("channel_check: hd=${good.first}p in ${good.second} ms, kaputt=${bad.first}")
            assertTrue("Auflösung nicht erkannt: ${good.first} nach ${good.second} ms (0 = läuft nicht, -1 = Ersatzfilm)", good.first >= 720)
            assertTrue("Kaputte Adresse als laufend erkannt", bad.first == 0)
        }

        // Merkliste: Film merken, steht auf der Startseite, wieder entfernen
        section("watchlist") {
            val movie = runBlocking { container.db.vod().search("Film", 5) }.firstOrNull() ?: error("Film fehlt")
            val added = runBlocking { container.content.toggleFavorite(movie.key) }
            val listed = runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000) { container.content.watchlistMovies.first { list -> list.any { it.key == movie.key } } } } != null
            runBlocking { container.content.toggleFavorite(movie.key) }
            val removed = runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000) { container.content.watchlistMovies.first { list -> list.none { it.key == movie.key } } } } != null
            log("watchlist: added=$added listed=$listed removed=$removed")
            assertTrue("Merkliste: added=$added listed=$listed removed=$removed", added && listed && removed)
        }

        // Leitungs-Check: Testsender 10 s laden, Antwortzeit/Datenrate/Aussetzer und Puffer-Empfehlung
        section("line_check") {
            val hd = live.firstOrNull { it.name == "HD Test 50fps" } ?: error("HD-Testsender fehlt")
            val result = runBlocking { de.ayutv.data.repo.LineCheck(container.http).run(hd, de.ayutv.data.AppSettings.DEFAULT_USER_AGENT, seconds = 6) }
            log("line_check: ${result.summary} empfehlung=${result.recommendation}")
            assertTrue("Leitungs-Check ohne Daten: ${result.summary}", result.failed == null && result.kbps > 0)
        }
        // HLS: Datenrate des Senders aus Segmentgröße je Sekunde, nicht die Ladegeschwindigkeit eines Segments (die wäre
        // im Emulator Hunderte Mbit/s). Dazu der Fassungsvergleich über alle Playlists.
        section("hls_bitrate") {
            val hls = live.firstOrNull { it.name == "HLS Test" } ?: error("HLS-Testsender fehlt")
            val check = de.ayutv.data.repo.LineCheck(container.http)
            val kbps = runBlocking { check.hls(hls.url, de.ayutv.data.AppSettings.DEFAULT_USER_AGENT) }
            val lineRate = runBlocking { check.run(hls, de.ayutv.data.AppSettings.DEFAULT_USER_AGENT, seconds = 4) }
            val outcome = runBlocking {
                de.ayutv.data.repo.VariantCompare(container.db, check).run(hls, de.ayutv.data.AppSettings.DEFAULT_USER_AGENT, de.ayutv.data.LiveFormat.TS)
            }
            log("hls_bitrate: kbps=$kbps line_check=${lineRate.kbps} variants=${outcome.candidates.size} ${outcome.text()}")
            assertTrue("HLS-Datenrate unplausibel: $kbps", kbps != null && kbps in 50..30_000)
            assertTrue("Leitungs-Check bei HLS misst die Leitung statt der Datenrate: ${lineRate.kbps}", lineRate.kbps in 50..30_000)
        }
        // Spielpläne (OpenLigaDB, echtes Netz): nur protokollieren, das Ergebnis hängt vom Spieltag ab
        section("live_scores") {
            val matches = runBlocking { container.liveScores.current() }
            log("live_scores: matches=${matches.size} first=${matches.firstOrNull()?.let { "${it.pairing} ${it.score} finished=${it.finished}" }}")
        }

        // Fehlerbericht: per Handy-Seite abrufbar, ohne Zugangsdaten
        section("report") {
            val server = de.ayutv.data.setup.PhoneSetupServer(container)
            server.start()
            try {
                assertTrue("Keine Adresse", waitFor(5_000) { server.state.value.url != null })
                val (code, text) = setupLink(server).call("/report.txt").let { it.code to it.text }
                val passwords = runBlocking { container.db.playlists().all() }.mapNotNull { it.password }
                    .mapNotNull { runCatching { de.ayutv.data.security.Credentials.reveal(it) }.getOrDefault(it) }.filter { it.length >= 4 }
                val leaked = passwords.filter { it in text }
                log("report: code=$code bytes=${text.length} sections=${Regex("== (.+?) ==").findAll(text).map { it.groupValues[1] }.toList()} leaked=${leaked.size}")
                // Ruckel-Messung der Menüs: Bis hierher wurde die Oberfläche bedient, also müssen Bilder gezählt sein.
                val frames = text.lines().firstOrNull { it.startsWith("Menüs:") }.orEmpty()
                log("ui_frames: $frames reduced=${de.ayutv.ui.UiPerformance.reduced}")
                // Seit 0.45.8 getrennt: „Menüs: ruhig: 226 Bilder … · während Playlist/TV-Guide laden: …“
                assertTrue("Keine Bilder gemessen: $frames", Regex("""^Menüs: (ruhig|während[^:]*): \d+ Bilder""").containsMatchIn(frames))
                assertTrue("Bericht unvollständig", code == 200 && "Fehlerbericht" in text && "== Protokoll ==" in text && "== Playlists ==" in text)
                assertTrue("Passwort im Bericht", leaked.isEmpty() && !Regex("password=(?!\\*)").containsMatchIn(text))
                // Nichts führt zum Nutzer oder seinem Anbieter zurück: keine Server, keine IP-Adressen (auch nicht im Systemprotokoll).
                val hosts = runBlocking { container.db.playlists().all() }.flatMap { listOf(it.url, it.epgUrl) }
                    .mapNotNull { de.ayutv.data.net.AppProxy.hostOf(it) }.distinct()
                val traces = hosts.filter { it in text } + Regex("""(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])""").findAll(text).map { it.value }.distinct().take(5)
                log("report_traces: hosts=${hosts.size} found=${traces.size}")
                assertTrue("Adressen im Bericht: $traces", traces.isEmpty())
            } finally {
                server.stop()
            }
        }

        // Konferenz: zweites, kleines Bild, tauschen, schließen; Anstoß-Hinweis im Bild
        val pipMain = live.firstOrNull { it.name == "HD Test 50fps" }
        val pipSecond = live.firstOrNull { it.name == "HLS Test" }
        if (pipMain != null && pipSecond != null) section("pip") {
            val main = pipMain
            val second = pipSecond
            launchPlayer(PlayerActivity.liveIntent(app, main.key, null)).use { scenario ->
                waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                scenario.onActivity { it.startPip(second) }
                val pipReady = waitFor(20_000) { scenario.read { it.pipPlayer?.playbackState } == Player.STATE_READY }
                Thread.sleep(3_000)
                shot("40_pip")
                val pipFrames = scenario.read { it.pipPlayer?.videoSize?.let { f -> "${f.width}x${f.height}" } }
                key(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                val swapped = waitFor(15_000) { scenario.read { it.current?.key == second.key && it.pipChannel?.key == main.key } }
                container.dueReminder.value = de.ayutv.data.reminders.Reminder(main.key, main.name, "Testspiel A – B", System.currentTimeMillis() + 60_000)
                val shown = waitFor(3_000) { scenario.read { it.dueReminder != null } }
                shot("41_reminder_overlay")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                val switched = waitFor(10_000) { scenario.read { it.current?.key == main.key } }
                scenario.onActivity { it.closePip() }
                log("pip: ready=$pipReady format=$pipFrames swapped=$swapped reminder_shown=$shown switched=$switched message=${scenario.read { it.message }}")
                assertTrue("Kleines Bild läuft nicht", pipReady && swapped)
                assertTrue("Anstoß-Hinweis fehlt", shown && switched)
            }
        }

        // Handy übersetzt: Schnittstelle des Helfers (hier im selben Gerät) beantwortet die Übersetzung
        section("phone_helper") {
            val helper = de.ayutv.data.remote.TranslationHelperServer()
            val address = helper.start() ?: error("Helfer ohne Adresse")
            try {
                de.ayutv.data.translate.PhoneHelper.register(address, "CI")
                val before = de.ayutv.data.translate.PhoneHelper.served
                val result = runBlocking { de.ayutv.data.repo.Translators.withPhone.translate(listOf("Hello, how are you?", "Thank you."), "de", "en") }
                val served = de.ayutv.data.translate.PhoneHelper.served - before
                log("phone_helper: address=${address.substringBefore("/#")} served=$served helper_lines=${helper.state.value.lines} result=$result")
                assertTrue("Handy hat nicht übersetzt", served == 2 && helper.state.value.lines == 2 && result.first() != "Hello, how are you?")
                // Kein Schlüssel: abgewiesen
                val wrong = container.http.newCall(okhttp3.Request.Builder().url(address.substringBefore("/#") + "/translate")
                    .post("{}".toRequestBody("application/json".toMediaTypeOrNull())).build()).execute().use { it.code }
                assertTrue("Ohne Schlüssel angenommen: $wrong", wrong == 403)
            } finally {
                de.ayutv.data.translate.PhoneHelper.register(null, null)
                helper.stop()
            }
        }

        // „Gerät prüfen“ und Speicher: liefert alle Zeilen, Aufräumen läuft durch.
        section("device_check") {
            val text = runBlocking { de.ayutv.data.DeviceCheck.run(app, container) }
            val usage = de.ayutv.data.StorageCleaner.usage(app)
            val cleaned = de.ayutv.data.StorageCleaner.clean(app)
            log("device_check: ${text.replace('\n', '|')} usage=${usage.joinToString { "${it.label}=${it.bytes / 1_000_000}MB" }} cleaned=$cleaned")
            assertTrue("Gerät prüfen unvollständig: $text", listOf("Gerät:", "Speicher frei", "Menüs:", "Übersetzung", "Leitung", "OpenSubtitles").all { it in text })
        }

        // Proxy nur für DnA-TV: HTTP und SOCKS5 mit Anmeldung, falsches Passwort wird gemeldet, nie direkt ausweichen.
        section("proxy") {
            val proxy = TestProxy("dna", "geheim")
            try {
                fun apply(type: de.ayutv.data.net.ProxyType, password: String) {
                    runBlocking {
                        container.settings.update {
                            it.copy(proxyMode = de.ayutv.data.net.ProxyMode.ALL, proxyType = type, proxyHost = "127.0.0.1",
                                proxyPort = if (type == de.ayutv.data.net.ProxyType.HTTP) proxy.httpPort else proxy.socksPort,
                                proxyUser = "dna", proxyPassword = password)
                        }
                    }
                    waitFor(5_000) { de.ayutv.data.net.AppProxy.current.let { it.type == type && it.password == password } }
                }
                fun fetch(): String = runCatching {
                    container.http.newCall(okhttp3.Request.Builder().url("http://anbieter.example/ping").build()).execute()
                        .use { "${it.code} ${it.body.string()}" }
                }.getOrElse { "Fehler ${it.message}" }
                apply(de.ayutv.data.net.ProxyType.HTTP, "geheim")
                val http = fetch()
                apply(de.ayutv.data.net.ProxyType.SOCKS5, "geheim")
                val socks = fetch()
                apply(de.ayutv.data.net.ProxyType.HTTP, "falsch")
                val wrong = fetch()
                val reported = de.ayutv.data.net.AppProxy.recentFailure()
                log("proxy: http=$http socks=$socks wrong=$wrong reported=$reported seen=${proxy.seen}")
                assertEquals("200 http-proxy anbieter.example", http)
                assertEquals("200 socks-proxy anbieter.example", socks)
                assertTrue("Falsches Passwort nicht erkannt: $wrong", wrong.startsWith("407"))
                assertTrue("Falsches Passwort nicht gemeldet", reported.orEmpty().contains("Anmeldung"))
            } finally {
                runBlocking { container.settings.update { it.copy(proxyMode = de.ayutv.data.net.ProxyMode.OFF, proxyPassword = "") } }
                proxy.close()
            }
        }

        // Vom Handy auf den Fernseher: /play startet den Sender (Zuordnung über die Adresse, nicht den Schlüssel)
        section("play_on_tv") {
            container.remote.start()
            try {
                assertTrue("Fernbedienung ohne Adresse", waitFor(5_000) { container.remote.address != null })
                val channel = runBlocking { container.db.channels().all() }.first { it.name == "HLS Test" }
                val client = de.ayutv.data.remote.RemoteClient(app, container)
                val name = runBlocking { client.pair(container.remote.address!!, container.remote.pin) }
                // Ab hier gilt der eigene Schlüssel des Handys, die PIN braucht es nicht mehr.
                runBlocking { client.play(de.ayutv.data.remote.RemotePlay(true, channel.url, channel.name)) }
                val started = waitFor(10_000) { (container.foreground?.get() as? PlayerActivity)?.current?.key == channel.key }
                // Sender, den es hier nicht gibt (andere Playlist auf dem Handy): läuft direkt über die Adresse
                val foreign = channel.url + "?vom=handy"
                runBlocking { client.play(de.ayutv.data.remote.RemotePlay(true, foreign, "Vom Handy")) }
                // Der Player darf nur vom Hauptthread aus gelesen werden.
                val foreignPlays = waitFor(15_000) {
                    var ready = false
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        ready = (container.foreground?.get() as? PlayerActivity)?.let { it.current?.url == foreign && it.player?.playbackState == Player.STATE_READY } == true
                    }
                    ready
                }
                log("play_on_tv: tv=$name started=$started foreign=$foreignPlays")
                assertTrue("Sender startet nicht auf dem Fernseher", started)
                assertTrue("Fremder Sender startet nicht", foreignPlays)
            } finally {
                container.remote.stop()
                // Alle vom „Fernseher“ gestarteten Player wirklich beenden, bevor der nächste Abschnitt misst: Ein noch
                // laufender (oder durch CLEAR_TOP neu angelegter) Player spielte sonst neben dem nächsten weiter – zwei
                // Ströme teilten sich den Decoder des Emulators (Rundgang 15.11.: HLS-Strom neben dna_engine).
                waitFor(10_000) {
                    val activity = container.foreground?.get() as? PlayerActivity
                    activity?.runOnUiThread { activity.finish() }
                    activity == null
                }
                Thread.sleep(1_500)
            }
        }

        // DNA Player mit der eigenen DNA Engine (Standard auf jedem Gerät): eigener TS-Leser, MediaCodec, AudioTrack, Ton als
        // Takt, Zeitversatz im Ringspeicher des Geräts.
        fun dna(): PlayerActivity? = container.foreground?.get() as? PlayerActivity
        fun onMain(block: () -> Boolean): Boolean {
            var result = false
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { result = block() }
            return result
        }
        fun dnaEngine() = onMain { dna()?.player is de.ayutv.player.dna.engine.DnaEnginePlayer }
        fun dnaPicture() = onMain {
            dna()?.let { it.player is de.ayutv.player.dna.engine.DnaEnginePlayer && it.player?.playbackState == Player.STATE_READY && (it.player?.videoSize?.height ?: 0) > 0 } == true
        }
        fun engineInfo(): String {
            var text = ""
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = dna()?.let { "${it.engineLabel} state=${it.player?.playbackState} video=${it.player?.videoSize?.width}x${it.player?.videoSize?.height}" } ?: "kein Player"
            }
            return text
        }
        /** Messwerte des Tonwegs (siehe [de.ayutv.player.dna.engine.AudioStats]); null ohne PCM-Tonausgabe. */
        fun dnaAudio(): de.ayutv.player.dna.engine.AudioStats? {
            var stats: de.ayutv.player.dna.engine.AudioStats? = null
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                stats = (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.audioStats()
            }
            return stats
        }
        fun dnaStats(): Triple<Long, Int, Int> {
            var result = Triple(0L, 0, 0)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.let { result = Triple(it.currentPosition, it.renderedFrames, it.droppedFrames) }
            }
            return result
        }
        fun dnaDecoded(): Int {
            var frames = 0
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                frames = (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.decodedFrames ?: 0
            }
            return frames
        }
        fun dnaInfo(): String {
            var text = ""
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.lastInfo.orEmpty()
            }
            return text
        }
        fun dnaRewindable(): Long {
            var ms = 0L
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { ms = dna()?.rewindableMs ?: 0L }
            return ms
        }
        fun dnaBehind(): Long {
            var ms = 0L
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { ms = dna()?.behindLiveMs ?: 0L }
            return ms
        }
        val liveChannels = channels.filter { "/movie/" !in it.url }
        runBlocking { container.settings.update { it.copy(liveTimeshift = true) } }
        // HD mit 50 fps: Bild, laufende Uhr, flüssig; dann Zeitversatz: anhalten, weiter (genau dort), zurück, wieder live.
        liveChannels.firstOrNull { it.name == "HD Test 50fps" }?.let { hd -> section("dna_engine") {
            // Wie beim ersten Öffnen: Die Abschnitte davor belasten den Emulator, und was sie dabei über seinen Decoder herausfanden ([DecoderContest]), galt sonst auch hier
            // (Rundgang 02.01.: Es lief der eigene, mit 21 Bildern je Sekunde). Den Wechsel selbst prüft BetterDecoderTest.
            de.ayutv.player.dna.engine.DnaEngineCore.forgetContests()
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, hd.key, null))
            try {
                val engine = waitFor(10_000) { dnaEngine() }
                val video = waitFor(20_000) { dnaPicture() }
                // Erstes Bild ≠ läuft: Seit 0.61.9 wartet das Bild auf den Ton (gemeinsamer Start). Gemessen wird ab dann,
                // wenn die Wiedergabe wirklich läuft, und nach einer Sekunde Anlauf.
                waitFor(15_000) { scenario.read { it.player?.playbackState == Player.STATE_READY && it.player?.isPlaying == true } }
                Thread.sleep(1_000)
                val a0 = dnaAudio()
                val w0 = System.nanoTime()
                val (p0, r0, d0) = dnaStats()
                val c0 = dnaDecoded()
                val t0 = System.nanoTime()
                // Sein Tempo im Mittel über die Messung: Es schwankt darin zwischen 40 und 70 %. Bis 0.80.5 galt der letzte Wert für die ganzen fünf Sekunden.
                val speeds = ArrayList<Int>()
                while (System.nanoTime() - t0 < 5_000_000_000L) {
                    Thread.sleep(minOf(250L, 5_001 - (System.nanoTime() - t0) / 1_000_000))
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.let { speeds += minOf(it.decoderSpeedPercent, 100) }
                    }
                }
                val (p1, r1, d1) = dnaStats()
                val decoded = dnaDecoded() - c0
                val t1 = System.nanoTime()
                val a1 = dnaAudio()
                val audio = if (a0 != null && a1 != null) a1.since(a0, (System.nanoTime() - w0) / 1_000_000) else null
                shot("97_dna_engine_hd")
                val advanced = p1 - p0
                val windowMs = (t1 - t0) / 1_000_000
                val rendered = r1 - r0
                val dropped = d1 - d0
                val speed = if (speeds.isEmpty()) 100 else speeds.average().toInt()
                log("dna_engine: engine=$engine video=$video advanced_ms=$advanced rendered=$rendered dropped=$dropped decoded=$decoded decoder=$speed% rewindable=${dnaRewindable()} info=${dnaInfo()} ${engineInfo()}")
                // Immer ins Ergebnis: ob und wie das Bild aufgeholt hat (Ton-Halt, Auslassen). Rot war der Abschnitt am
                // 29./30.11. bei 100 % Decoder, weil der Halt nie kam – grün nur, wenn der Emulator gerade langsam war.
                de.ayutv.player.dna.engine.DnaEngineCore.journal()
                    .filter { "angehalten" in it || "aufgeholt" in it || "ohne Bezug" in it || "Schlüsselbild –" in it || "hinter der Uhr – weiter ab" in it || "Ton: " in it || "Ton-Uhr" in it }
                    .takeLast(14).forEach { log("dna_engine catch_up: $it") }
                // Tonweg im selben Fenster: Tempo der Tonausgabe, geschriebener Ton, Leerläufe, Wartezeiten, Halt der Engine.
                log("dna_engine audio: ${audio ?: "nicht messbar"}")
                assertTrue("DNA Player nutzt nicht die DNA Engine", engine)
                assertTrue("DNA Engine zeigt kein Bild", video)
                // Die Uhr folgt dem Ton. Spielt die Tonausgabe selbst langsamer als die echte Zeit (im Emulator unter Last:
                // Ton-Uhr 0,54–0,75 in den Rundgängen 22.11.–02.12.), folgt sie ihr zu Recht – Bild und Ton bleiben zusammen.
                // Das gilt nur, wenn die Engine nachweislich nicht bremste: Tonausgabe nie leergelaufen, kein Halt, kein
                // Puffern, normales Tempo, Uhr durchgehend am Ton – und die Uhr lief genau im Takt der Tonausgabe. Hält die
                // Engine an (Zeitlupe durch Halte, Rundgang 22.11.) oder liefert zu wenig Ton, bleibt es ein Fehler.
                val followsSlowOutput = audio?.clockFollowsSlowOutput(advanced, windowMs) == true
                if (followsSlowOutput) log("dna_engine: Tonausgabe spielt nur mit ${((audio?.slowOutput ?: 0.0) * 100).toInt()} % der echten Zeit – Uhr folgt ihr ($advanced ms in $windowMs ms)")
                assertTrue("Uhr der DNA Engine läuft nicht ($advanced ms in 5 s; Ton: ${audio ?: "nicht messbar"})",
                    advanced in 3_500..6_500 || followsSlowOutput)
                // 50 fps: in 5 s um die 250 Bilder. Geprüft wird die Engine, nicht das Tempo des Emulators: Sie muss
                // mindestens 60 % dessen zeigen, was der Decoder gerade schafft (der Software-Decoder des Emulators
                // schwankt je nach Last zwischen gut einem Drittel und voller Echtzeit), und nie unter 8 Bilder/s fallen.
                // Ein Engine-Fehler wie das frühere Springen zum Schlüsselbild (14 von 316 gezeigt) fällt so weiter auf.
                // Schafft der Decoder selbst keine 10 Bilder/s (gebremstes Gerät am 26.12.: 9 % Echtzeit, 9 Bilder/s), kann die Engine keine 8
                // zeigen. Dann zählt, was er wirklich herausgab: Auch davon müssen 60 % zu sehen sein, mindestens aber 3 je Sekunde.
                val expected = if (speed < 20) (decoded * 6 / 10).coerceIn(15, 40)
                else (250 * minOf(speed, 100) / 100 * 6 / 10).coerceAtLeast(40)
                if (rendered < expected) {
                    // Belege für die Ursache (Gründe fürs Verwerfen, Halt, Sprung zum Schlüsselbild, Uhr): Die Engine-Meldungen
                    // stehen sonst nicht im Logcat der CI – „84 gezeigt, 166 verworfen bei 100 % Decoder“ war nicht zu erklären.
                    var state = ""
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        state = runCatching { (dna()?.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.engineState() }.getOrNull().orEmpty()
                    }
                    log("dna_engine state: $state")
                    de.ayutv.player.dna.engine.DnaEngineCore.journal().takeLast(40).forEach { log("dna_engine journal: $it") }
                }
                assertTrue("DNA Engine zeigt zu wenige Bilder ($rendered in 5 s, $dropped verworfen, $decoded aus dem Decoder, $speed % Echtzeit, erwartet ≥ $expected)", rendered >= expected)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // Player immer wieder öffnen und mitten im Bild verlassen: Danach muss der Bild-Decoder jedes Mal frei sein. Auf dem Fire TV
        // des Nutzers hing er nach dem Verlassen, der nächste Sender war grün, dann das ganze Gerät (Kurzbericht 23.12. 23:20).
        liveChannels.firstOrNull { it.name == "HD Test 50fps" }?.let { hd -> section("dna_leave") {
            var slowest = 0L
            val left = ArrayList<java.lang.ref.WeakReference<PlayerActivity>>()
            for (round in 1..6) {
                val scenario = launchPlayer(PlayerActivity.liveIntent(app, hd.key, null))
                scenario.onActivity { left += java.lang.ref.WeakReference(it) }
                val picture = try {
                    waitFor(20_000) { dnaPicture() }.also { Thread.sleep(300L * round) }
                } finally {
                    runCatching { scenario.close() }
                }
                assertTrue("Runde $round: kein Bild", picture)
                val leftAt = System.nanoTime()
                val free = waitFor(3_000) { de.ayutv.player.dna.engine.DnaEngineCore.decoderReleaseMs() == 0L }
                slowest = maxOf(slowest, (System.nanoTime() - leftAt) / 1_000_000)
                assertTrue("Runde $round: Bild-Decoder nach dem Verlassen nicht frei", free)
            }
            val journal = de.ayutv.player.dna.engine.DnaEngineCore.journal()
            val stuck = journal.filter { "gab die Bildfläche in" in it || "kein neuer daneben" in it }
            val waits = journal.filter { "Bildfläche nach" in it }
            log("dna_leave: 6 Runden, Decoder frei spätestens $slowest ms danach, gewartet: ${waits.ifEmpty { listOf("nie über 200 ms") }}")
            assertTrue("Decoder ließ die Bildfläche nicht los: $stuck", stuck.isEmpty())
            // Geschlossene Player dürfen nicht im Speicher bleiben (bis 0.74.7 hielt sie der Wärme-Wächter fest). Die letzte Seite
            // darf Android noch eine Weile selbst halten.
            fun kept(): Int { Runtime.getRuntime().gc(); System.runFinalization(); return left.count { it.get() != null } }
            waitFor(30_000) { Thread.sleep(1_000); kept() <= 1 }
            val kept = kept()
            log("dna_leave: noch im Speicher $kept von ${left.size} geschlossenen Playern")
            assertTrue("$kept von ${left.size} geschlossenen Playern bleiben im Speicher", kept <= 1)
        } }
        // Hängt der Bild-Decoder in der Freigabe: erst die App neu starten und denselben Sender wieder öffnen. Hängt er dann wieder,
        // den Decoder sperren und selbst dekodieren – mit Bild, ohne je wieder einen Decoder des Geräts anzulegen. Den Prozess
        // wirklich beenden kann nur das Skript (sonst endete dieser Test mit), hier zählt, was der Player verlangt.
        liveChannels.firstOrNull { it.name == "HD Test 50fps" }?.let { hd -> section("dna_hang") {
            val restart = de.ayutv.player.AppRestart
            val core = de.ayutv.player.dna.engine.DnaEngineCore
            val open = restart.open
            val end = restart.end
            val asked = java.util.concurrent.LinkedBlockingQueue<android.content.Intent>()
            val ended = java.util.concurrent.atomic.AtomicInteger()
            // Die Decoder des Emulators rechnen selbst und können nicht hängen: hier zählen sie wie die eines Fire TV.
            core.emulatorCounts = true
            // Es geht um den Decoder des Geräts. Liefe gleich der eigene, weil er hier mehr schafft, bräuchte es gar keinen Neustart.
            core.contestsOff = true
            val ticket = core.decoderReleases.begin()
            try {
                restart.open = { _, intent -> asked.add(intent) }
                restart.end = { ended.incrementAndGet() }
                restart.mark(app, 0)
                de.ayutv.player.DecoderQuarantine.clear(app)
                Thread.sleep(4_500)
                fun play(key: String) = launchPlayer(PlayerActivity.liveIntent(app, key, null))
                // Ohne den zweiten Versuch von [launchPlayer]: Der Player schließt sich hier von selbst, das zählte sonst doppelt.
                fun restartAsked(): android.content.Intent? {
                    Thread.sleep(1_500)
                    val scenario = ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, hd.key, null))
                    try {
                        return asked.poll(20, java.util.concurrent.TimeUnit.SECONDS)
                    } finally {
                        runCatching { scenario.close() }
                    }
                }
                val first = restartAsked()
                assertEquals("de.ayutv.player.RestartActivity", first?.component?.className)
                assertEquals(hd.key, first?.getStringExtra("channel_key"))
                assertEquals(android.os.Process.myPid(), first?.getIntExtra(de.ayutv.player.RestartActivity.EXTRA_PID, 0))
                assertTrue("beim ersten Mal noch nicht sperren", !de.ayutv.player.DecoderQuarantine.active(app))
                val second = restartAsked()
                assertEquals("de.ayutv.player.RestartActivity", second?.component?.className)
                assertTrue("Decoder nach dem zweiten Hänger nicht gesperrt", de.ayutv.player.DecoderQuarantine.active(app))
                // Ab jetzt: Bild aus dem eigenen Decoder, kein Neustart mehr.
                val scenario = play(hd.key)
                try {
                    val picture = waitFor(30_000) { dnaPicture() && dnaStats().second > 20 }
                    val decoder = scenario.read { (it.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.videoDecoderName }
                    shot("98_dna_hang")
                    log("dna_hang: gesperrt, Bild $picture über $decoder, gezeigt ${dnaStats().second}, Meldung ${scenario.read { it.message }}")
                    assertTrue("Gesperrter Decoder: kein Bild (${engineInfo()} ${dnaInfo()})", picture)
                    assertEquals("FFmpeg-Software", decoder)
                    assertTrue("Neustart im Kreis", asked.isEmpty())
                } finally {
                    runCatching { scenario.close() }
                }
                // 4K schafft der eigene nicht: sagen, was hilft, statt den hängenden anzufassen.
                liveChannels.firstOrNull { it.name == "UHD Test HEVC" }?.let { uhd ->
                    val big = play(uhd.key)
                    try {
                        val told = waitFor(25_000) { big.read { it.message } == de.ayutv.player.RestartActivity.NO_4K_TEXT }
                        log("dna_hang: 4K gesperrt, Meldung ${big.read { it.message }}")
                        assertTrue("4K mit gesperrtem Decoder: ${big.read { it.message }}", told)
                        assertTrue("Neustart im Kreis", asked.isEmpty())
                    } finally {
                        runCatching { big.close() }
                    }
                }
                // App verlassen, während der Decoder hängt: Der Prozess endet von selbst, Android räumt den Decoder ab.
                assertTrue("Prozess endet nicht mit hängendem Decoder", waitFor(20_000) { ended.get() > 0 })
            } finally {
                core.decoderReleases.done(ticket)
                core.emulatorCounts = false
                core.contestsOff = false
                de.ayutv.player.DecoderQuarantine.clear(app)
                restart.open = open
                restart.end = end
                restart.mark(app, 0)
            }
        } }
        // Kinofilm mit 24 Bildern/s an 50 Hz: läuft mit 25, der Ton in gleicher Tonhöhe mit; passt das Display wieder, läuft er normal.
        for ((title, channels) in listOf("Testfilm" to 1, "Tontest TrueHD" to 6)) {
            val movie = runBlocking { container.db.vod().search(title, 5) }.firstOrNull() ?: continue
            section("film_pace $title") {
                val pace = de.ayutv.player.dna.engine.FilmPace
                pace.testDisplayHz = 50f
                val scenario = launchPlayer(PlayerActivity.vodIntent(app, VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, null, movie.url)))
                fun tempo() = scenario.read { (it.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.displayPace } ?: 0f
                /** So viel Film je echter Zeit, über [ms]. */
                fun measured(ms: Long): Double {
                    val from = dnaStats().first
                    val at = System.nanoTime()
                    Thread.sleep(ms)
                    val to = dnaStats().first
                    return (to - from) / ((System.nanoTime() - at) / 1e6)
                }
                try {
                    assertTrue("kein Bild", waitFor(30_000) { dnaPicture() && scenario.read { it.player?.isPlaying } == true })
                    val adapted = waitFor(8_000) { tempo() > 1.04f }
                    Thread.sleep(2_000)
                    val a0 = dnaAudio()
                    val fast = measured(10_000)
                    val fastAudio = a0?.let { dnaAudio()?.since(it, 10_000) }
                    shot("99_film_pace")
                    // Der Fernseher läuft plötzlich doch mit 60 Hz: zurück zum eigenen Tempo, ohne dass der Film stehen bleibt.
                    pace.testDisplayHz = 60f
                    val back = waitFor(8_000) { tempo() == 1f }
                    Thread.sleep(2_000)
                    val a1 = dnaAudio()
                    val normal = measured(6_000)
                    val normalAudio = a1?.let { dnaAudio()?.since(it, 6_000) }
                    // Kommt der Film nicht mit: Lief die Tonausgabe leer, nahm sie nichts an, oder hielt die Engine an?
                    log("film_pace $title: Ton angepasst ${fastAudio ?: "nicht messbar"}, danach ${normalAudio ?: "nicht messbar"}")
                    log("film_pace $title: ${channels}ch angepasst=$adapted gemessen=${"%.3f".format(fast)} zurück=$back danach=${"%.3f".format(normal)} ${engineInfo()} ${dnaInfo()}")
                    de.ayutv.player.dna.engine.DnaEngineCore.journal().filter { "Film: " in it || "fürs Tempo" in it || "Tonausgabe" in it || "Ton-Uhr" in it }.takeLast(8).forEach { log("film_pace: $it") }
                    assertTrue("Tempo nicht angepasst", adapted)
                    assertTrue("Tempo nicht zurückgenommen", back)
                    // Der Emulator hinkt unter Last hinterher; stehen bleiben oder davonlaufen darf der Film nicht.
                    // Spielt seine Tonausgabe nach einem Hänger selbst zu schnell, zählt das Tempo, auf das sie gestellt ist.
                    val own = fastAudio?.paceWithoutCatchUp(fast) ?: fast
                    val after = normalAudio?.paceWithoutCatchUp(normal) ?: normal
                    assertTrue("Film läuft mit $fast, ohne das Aufholen der Tonausgabe $own", own in 0.75..1.15)
                    assertTrue("Film läuft danach mit $normal, ohne das Aufholen der Tonausgabe $after", after in 0.7..1.12)
                } finally {
                    pace.testDisplayHz = 0f
                    runCatching { scenario.close() }
                }
            }
        }
        // Alte AVI-Filme: Bild aus dem eigenen Decoder, Ton, Spulen – auch ohne Verzeichnis (abgebrochener Download).
        val aviFilms = runBlocking { container.db.vod().search("Avitest", 20) }
        log("avi_films=${aviFilms.size}")
        aviFilms.forEach { movie -> section("avi ${movie.name}") {
            val scenario = launchPlayer(PlayerActivity.vodIntent(app, VodRequest(movie.key, HistoryKind.VOD, movie.name, movie.category, null, movie.url)))
            try {
                val picture = waitFor(25_000) { dnaPicture() && dnaStats().second > 10 }
                val start = dnaStats().first
                Thread.sleep(4_000)
                val advanced = dnaStats().first - start
                val stats = scenario.read { it.stats }
                val decoder = scenario.read { (it.player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.videoDecoderName }
                shot("99_avi")
                val duration = scenario.read { it.player?.duration } ?: 0L
                scenario.onActivity { it.player?.seekTo(20_000) }
                val shown = dnaStats().second
                val sought = waitFor(15_000) { dnaPicture() && dnaStats().first in 19_000..32_000 && dnaStats().second > shown + 10 }
                log("avi ${movie.name}: Bild $picture über $decoder, $advanced ms in 4 s, Ton ${stats.audioCodec} über ${stats.audioDecoder}, Dauer $duration, gespult $sought (${dnaStats().first} ms), " +
                    "${dnaStats().third} verworfen, Meldung ${scenario.read { it.message }}")
                assertTrue("${movie.name}: kein Bild (${dnaInfo()})", picture)
                assertTrue("${movie.name}: läuft nicht ($advanced ms in 4 s)", advanced >= 2_500)
                assertTrue("${movie.name}: kein Ton", stats.audioDecoder.isNotEmpty())
                assertTrue("${movie.name}: Dauer $duration", duration in 38_000..42_000)
                assertTrue("${movie.name}: Spulen (${dnaStats().first} ms)", sought)
                if ("Halbbilder" in movie.name) {
                    val halves = de.ayutv.player.dna.engine.DnaEngineCore.journal().lastOrNull { "Halbbilder, oberes zuerst" in it }
                    log("avi ${movie.name}: $halves")
                    assertTrue("${movie.name}: über $decoder nicht umgerechnet ($halves)", halves != null && "doppelt so vielen Bildern" in halves)
                }
            } finally {
                runCatching { scenario.close() }
            }
        } }
        liveChannels.firstOrNull { it.name == "HD Test 50fps" }?.let { hd -> section("dna_timeshift") {
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, hd.key, null))
            try {
                assertTrue("DNA Engine zeigt kein Bild", waitFor(20_000) { dnaPicture() })
                Thread.sleep(6_000)
                // Anhalten: Bild steht, Aufzeichnung läuft weiter.
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                Thread.sleep(4_000)
                val behindPaused = dnaBehind()
                // Weiter: genau dort, dahinter zurück.
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                val resumed = waitFor(10_000) { dnaPicture() && onMain { dna()?.player?.isPlaying == true } }
                Thread.sleep(2_000)
                val behindPlaying = dnaBehind()
                // Zurück gedrückt halten: Der Zwischenspeicher darf nicht für jede Wiederholung der Taste neu geöffnet werden (jedes Mal
                // ein neuer Bild-Decoder), sondern höchstens einmal sofort und einmal nach dem Loslassen.
                fun streams() = de.ayutv.player.dna.engine.DnaEngineCore.journal().filter { "Neuer Stream" in it }.toSet()
                val streamsBefore = streams()
                val downAt = android.os.SystemClock.uptimeMillis()
                for (n in 0..25) {
                    instrumentation.sendKeySync(KeyEvent(downAt, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_REWIND, n))
                    Thread.sleep(50)
                }
                instrumentation.sendKeySync(KeyEvent(downAt, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_REWIND, 0))
                Thread.sleep(1_500)
                val heldStreams = (streams() - streamsBefore).size
                val heldPicture = waitFor(10_000) { dnaPicture() && onMain { dna()?.player?.isPlaying == true } }
                val behindHeld = dnaBehind()
                log("dna_timeshift_hold: streams=$heldStreams picture=$heldPicture behind=$behindHeld rewindable=${dnaRewindable()}")
                // Wieder live.
                key(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                val live = waitFor(10_000) { dnaPicture() && dnaBehind() < 2_000 }
                shot("98_dna_timeshift")
                log("dna_timeshift: rewindable=${dnaRewindable()} behind_paused=$behindPaused resumed=$resumed behind_playing=$behindPlaying live=$live info=${dnaInfo()} ${engineInfo()}")
                assertTrue("Zeitversatz der DNA Engine nimmt nichts auf", dnaRewindable() > 3_000)
                assertTrue("Nach dem Anhalten nicht weiter", resumed)
                assertTrue("In der Pause wandert die Stelle nach vorn ($behindPaused ms hinter Live)", behindPaused >= 2_500)
                assertTrue("Weiter nach Pause nicht dort, wo angehalten ($behindPlaying ms hinter Live)", behindPlaying >= 2_500)
                assertTrue("Zurück gedrückt gehalten öffnete den Zwischenspeicher $heldStreams-mal neu", heldStreams in 1..3)
                assertTrue("Kein Bild nach gehaltenem Zurückspulen ($behindHeld ms hinter Live)", heldPicture && behindHeld > behindPlaying)
                assertTrue("Nicht zurück zu Live", live)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // Der Ton setzt beim Sender 20 s aus, das Bild kommt weiter: Es muss weiterlaufen, danach steigt der Ton wieder ein. Gibt es eine
        // zweite Tonspur, springt sie ein. Früher stand das Bild, bis der Player den Sender neu startete (Kurzbericht 24.12.).
        for ((name, away, back) in listOf(
            Triple("Ton setzt aus", "Bild läuft ohne Ton weiter", "Ton: wieder da"),
            Triple("Tonspur setzt aus", "liefert nichts mehr – weiter mit Spur", "liefert wieder"),
        )) liveChannels.firstOrNull { it.name == name }?.let { channel -> section("dna_audio_gap $name") {
            val before = de.ayutv.player.dna.engine.DnaEngineCore.journal().toSet()
            fun journal() = de.ayutv.player.dna.engine.DnaEngineCore.journal().filter { it !in before }
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, channel.key, null))
            try {
                assertTrue("kein Bild", waitFor(20_000) { dnaPicture() })
                waitFor(15_000) { onMain { dna()?.player?.isPlaying == true } }
                var last = dnaStats().first
                var movedAt = System.nanoTime()
                var worstMs = 0L
                val returned = waitFor(60_000) {
                    val now = dnaStats().first
                    if (now != last) {
                        last = now
                        movedAt = System.nanoTime()
                    } else worstMs = maxOf(worstMs, (System.nanoTime() - movedAt) / 1_000_000)
                    journal().any { back in it }
                }
                Thread.sleep(3_000)
                val lines = journal()
                val playing = onMain { dna()?.player?.isPlaying == true }
                log("dna_audio_gap $name: wieder_da=$returned bild_stand_ms=$worstMs laeuft=$playing ${engineInfo()}")
                lines.filter { "Ton" in it }.takeLast(12).forEach { log("dna_audio_gap $name: $it") }
                assertTrue("Aussetzer nicht erkannt", lines.any { away in it })
                assertTrue("Ton kam nicht zurück", returned)
                assertTrue("Bild stand $worstMs ms", worstMs < 2_500)
                assertTrue("läuft danach nicht", playing)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // Reißt die Verbindung ab, während die zweite Tonspur einspringt, läuft danach wieder die gewählte – nicht die Aushilfe.
        liveChannels.firstOrNull { it.name == "Tonspur setzt aus" }?.let { channel -> section("dna_audio_track_kept") {
            var before = de.ayutv.player.dna.engine.DnaEngineCore.journal().toSet()
            fun journal() = de.ayutv.player.dna.engine.DnaEngineCore.journal().filter { it !in before }
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, channel.key, null))
            try {
                assertTrue("zweite Spur springt nicht ein", waitFor(40_000) { journal().any { "weiter mit Spur" in it } })
                onMain { dna()?.player?.stop() != null }
                Thread.sleep(500)
                before = de.ayutv.player.dna.engine.DnaEngineCore.journal().toSet()
                onMain { dna()?.player?.run { prepare(); play() } != null }
                fun sound() = journal().firstOrNull { "Ton: AAC" in it || "Ton: MPEG_AUDIO" in it }
                waitFor(20_000) { sound() != null }
                log("dna_audio_track_kept: nach dem Neuverbinden ${sound()}")
                // Der Testserver schickt schneller als in Echtzeit, der Player steigt am Neuesten ein: Mal liegt das in der Lücke der gewählten Spur
                // (31.12.). Dann darf die Aushilfe noch einmal einspringen, aber gemeldet als Aushilfe, und nach der Lücke (20 s) ist Schluss damit.
                if (sound()?.contains("Ton: AAC") != true) {
                    assertTrue("nach dem Neuverbinden gilt die Aushilfe als gewählt: ${sound()}", journal().any { "liefert nichts mehr – weiter mit Spur" in it })
                    assertTrue("nach der Lücke läuft weiter die Aushilfe", waitFor(45_000) { journal().any { "Ton: AAC" in it } })
                    log("dna_audio_track_kept: in der Lücke eingestiegen, danach ${journal().last { "Ton: AAC" in it }}")
                }
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // HLS mit Ton in eigenen Listen: blieb bis 0.74.3 stumm.
        liveChannels.firstOrNull { it.name == "HLS Ton getrennt" }?.let { channel -> section("dna_hls_sound") {
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, channel.key, null))
            try {
                assertTrue("kein Bild", waitFor(20_000) { dnaPicture() })
                waitFor(15_000) { onMain { dna()?.player?.isPlaying == true } }
                Thread.sleep(1_000)
                val a0 = dnaAudio()
                val (p0, r0, _) = dnaStats()
                Thread.sleep(5_000)
                val a1 = dnaAudio()
                val (p1, r1, _) = dnaStats()
                var audio = emptyList<String>()
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    audio = dna()?.player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO }
                        ?.map { g -> "${g.getTrackFormat(0).language}/sel=${g.isSelected}" }.orEmpty()
                }
                log("dna_hls_sound: ton=$audio advanced_ms=${p1 - p0} rendered=${r1 - r0} audio=${if (a0 != null && a1 != null) a1.since(a0, 5_000) else "nicht messbar"} ${engineInfo()}")
                assertTrue("keine Tonspur: $audio", audio.any { it.endsWith("sel=true") })
                assertTrue("Ton läuft nicht", a0 != null && a1 != null && a1.writtenFrames - a0.writtenFrames > 48_000)
                assertTrue("Uhr steht (${p1 - p0} ms in 5 s)", p1 - p0 > 3_000)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // DVB-Untertitel im Live-TV (Bilduntertitel wie bei Sender/Sender): Spur erkannt, mit Wunschsprache eingeschaltet, im Bild.
        liveChannels.firstOrNull { it.name == "DVB Untertitel Test" }?.let { dvb -> section("dna_dvb_subtitles") {
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, dvb.key, null))
            try {
                assertTrue("DVB-Sender zeigt kein Bild", waitFor(20_000) { dnaPicture() })
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    dna()?.player?.let { p ->
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage("de").build()
                    }
                }
                var trackInfo = ""
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    trackInfo = dna()?.player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT }
                        ?.joinToString { g -> "${g.getTrackFormat(0).sampleMimeType}/${g.getTrackFormat(0).language}/sel=${g.isSelected}" }.orEmpty()
                }
                val shown = waitFor(20_000) { onMain { dna()?.player?.currentCues?.cues?.any { it.bitmap != null } == true } }
                Thread.sleep(500)
                shot("98b_dna_dvb_subtitles")
                log("dna_dvb_subtitles: tracks=$trackInfo shown=$shown info=${dnaInfo()} ${engineInfo()}")
                assertTrue("DVB-Untertitelspur fehlt: $trackInfo", trackInfo.contains("dvbsubs"))
                assertTrue("DVB-Untertitel nicht im Bild", shown)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }
        // 4K HEVC 10 Bit muss laufen – ohne Ausnahme. Im Emulator gibt es dafür nur den Software-Decoder (langsam, aber
        // ein laufendes Bild ist Pflicht); auf Handy und Fire TV nimmt die Engine den Hardware-Decoder.
        liveChannels.firstOrNull { it.name == "UHD Test HEVC" }?.let { uhd -> section("dna_engine_4k") {
            val scenario = launchPlayer(PlayerActivity.liveIntent(app, uhd.key, null))
            try {
                val shown = waitFor(45_000) { dnaPicture() }
                val a0 = dnaAudio()
                val w0 = System.nanoTime()
                val (p0, r0, _) = dnaStats()
                Thread.sleep(5_000)
                val (position, rendered, dropped) = dnaStats()
                val a1 = dnaAudio()
                shot("99_dna_engine_4k")
                log("dna_engine_4k: shown=$shown position_ms=$position advanced_ms=${position - p0} rendered=${rendered - r0} dropped=$dropped info=${dnaInfo()} ${engineInfo()}")
                // Zum Vergleich mit dem HD-Abschnitt (dort Bild-Decoder auf dem Host, hier in der App).
                log("dna_engine_4k audio: ${(if (a0 != null && a1 != null) a1.since(a0, (System.nanoTime() - w0) / 1_000_000) else null) ?: "nicht messbar"}")
                // Gerät ohne 4K-HEVC-Decoder, auf dem der eigene Software-Decoder bewusst aus ist (Fernseher-Sticks und
                // Geräte unter 2,5 GB Arbeitsspeicher, auch der Emulator): Erwartet ist eine klare Meldung statt eines Bildes.
                val noSoft = !de.ayutv.player.dna.engine.DnaEngineCore.softVideoSupported(HEVC_4K)
                if (!shown && noSoft && dnaInfo().let { "scheitern an" in it || "Kein Bild-Decoder" in it }) {
                    log("dna_engine_4k: kein 4K-Decoder, Software-Decoder aus – klare Meldung statt Bild")
                    return@section
                }
                assertTrue("4K: kein Bild (${dnaInfo()})", shown)
                assertTrue("4K: Bild steht (${rendered - r0} Bilder in 5 s)", rendered - r0 > 0)
                assertTrue("4K: Uhr steht (${position - p0} ms in 5 s)", position - p0 > 2_000)
            } finally {
                runCatching { scenario.close() }
                Thread.sleep(1_000)
            }
        } }

        // Aufnahmen und Downloads mit dem echten Dienst: Sender als Strom, als HLS und als HLS mit dem Ton in eigenen Teilen.
        section("recording") {
            val rec = container.recordings
            fun one(key: String) = rec.all.value.firstOrNull { it.channelKey == key || it.sourceKey == key }
            /** Bilder und Ton-Rahmen in der fertigen Datei; doppelte Bilder zählen als Fehler. */
            fun check(name: String, key: String, pictures: Int) {
                val r = one(key)
                val file = r?.let { rec.file(it) }
                assertTrue("$name: ${r?.state} ${r?.error}", r?.state == de.ayutv.data.record.Recording.State.DONE && file?.isFile == true)
                val times = ArrayList<Long>()
                var sound = 0
                de.ayutv.player.dna.engine.TsDemuxer(object : de.ayutv.player.dna.engine.TsDemuxer.Output {
                    override fun onTracks(tracks: List<de.ayutv.player.dna.engine.Track>) = Unit
                    override fun onSample(sample: de.ayutv.player.dna.engine.Sample) {
                        if (sample.track.codec.kind == de.ayutv.player.dna.engine.Kind.VIDEO) times += sample.timeUs else sound++
                    }
                }).run {
                    // Die Datei ist verschlüsselt: lesen wie der Player.
                    assertTrue("$name: Aufnahme liegt lesbar da", de.ayutv.data.security.SealedMedia.isSealed(file!!))
                    de.ayutv.player.dna.engine.FileByteSource(file).use { input ->
                        val buffer = ByteArray(188 * 1_000)
                        while (true) { val n = input.read(buffer, 0, buffer.size); if (n < 0) break; feed(buffer, 0, n) }
                    }
                    flush()
                }
                log("recording $name: ${file!!.length() / 1024} KB verschlüsselt, ${times.size} Bilder, $sound Ton-Rahmen, doppelt ${times.size - times.toSet().size}")
                assertTrue("$name: nur ${times.size} Bilder", times.size >= pictures)
                assertTrue("$name: Bilder doppelt", times.toSet().size == times.size)
                assertTrue("$name: ohne Ton ($sound)", sound > times.size / 2)
            }
            try {
                val now = System.currentTimeMillis()
                for ((name, url) in listOf("Strom" to "$base/flaky.ts", "HLS" to "$base/hls/index.m3u8", "HLS mit Ton getrennt" to "$base/hls_ton/master.m3u8")) {
                    val key = "tour:$name"
                    runBlocking { rec.toggleRecording(key, name, "Aufnahme $name", url, "test", now, now + 3_600_000, null) }
                    val running = waitFor(60_000) { one(key)?.let { rec.file(it).length() > 1_000_000 } == true }
                    assertTrue("$name: nimmt nicht auf (${one(key)?.state} ${one(key)?.error})", running)
                    Thread.sleep(3_000)
                    runBlocking { rec.end(one(key)!!) }
                    waitFor(90_000) { one(key)?.state == de.ayutv.data.record.Recording.State.DONE }
                    check(name, key, pictures = 100)
                }
                runBlocking { rec.download("tour:film", "Film als HLS", null, null, "$base/hls_ton/master.m3u8", "test") }
                waitFor(120_000) { one("tour:film")?.state != de.ayutv.data.record.Recording.State.RUNNING && one("tour:film")?.state != de.ayutv.data.record.Recording.State.SCHEDULED }
                check("Download", "tour:film", pictures = 1_490)
                // Und der Player spielt ihn ab.
                val film = one("tour:film")!!
                val scenario = launchPlayer(
                    PlayerActivity.vodIntent(app, de.ayutv.player.VodRequest("tour:film", de.ayutv.data.db.HistoryKind.VOD, film.title, null, null, android.net.Uri.fromFile(rec.file(film)).toString())),
                )
                try {
                    assertTrue("Download spielt nicht", waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
                    val length = scenario.read { it.player?.duration ?: 0 }
                    log("recording Download: Länge laut Player $length ms")
                    assertTrue("Länge $length ms statt 60 s", length in 57_000..63_000)
                } finally {
                    runCatching { scenario.close() }
                }
            } finally {
                runBlocking { rec.all.value.filter { it.channelKey?.startsWith("tour:") == true || it.sourceKey == "tour:film" }.forEach { rec.delete(it) } }
            }
        }

        // Speicher des Geräts voll: Der Verlauf lässt sich nicht schreiben. Das Bild muss weiterlaufen, auch nach dem Umschalten
        // (bis 0.74.6 endete damit die ganze App). Die Datenbank meldet den Fehler hier auf Kommando.
        section("storage_full") {
            val db = container.db.openHelper.writableDatabase
            fun failed() = BackgroundErrors.recent().count { "disk is full" in it }
            val before = failed()
            for (event in listOf("INSERT", "UPDATE")) {
                db.execSQL("CREATE TRIGGER voll_$event BEFORE $event ON history BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END")
            }
            try {
                launchPlayer(PlayerActivity.liveIntent(app, live.first { "4K" !in it.name && "UHD" !in it.name }.key, null)).use { scenario ->
                    val ready = waitFor(25_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY }
                    val noted = waitFor(5_000) { failed() > before }
                    val first = scenario.read { it.current?.key }
                    val afterFirst = failed()
                    key(KeyEvent.KEYCODE_DPAD_UP)
                    val zapped = waitFor(15_000) { scenario.read { it.current?.key } != first }
                    val notedAgain = waitFor(10_000) { failed() > afterFirst }
                    log("storage_full: ready=$ready gemeldet=$noted umgeschaltet=$zapped wieder_gemeldet=$notedAgain ${BackgroundErrors.recent().lastOrNull()}")
                    assertTrue("Speicher voll: ready=$ready gemeldet=$noted umgeschaltet=$zapped", ready && noted && zapped && notedAgain)
                    assertTrue("Player beendet", !scenario.read { it.isFinishing })
                }
            } finally {
                for (event in listOf("INSERT", "UPDATE")) db.execSQL("DROP TRIGGER IF EXISTS voll_$event")
            }
        }

        // Der 4K-Test aus den Einstellungen: läuft durch und meldet ein Ergebnis mit Bild (im Emulator in Software, also
        // eher „nicht flüssig“ – auf Geräten mit 4K-Decoder „flüssig“).
        section("uhd_selftest") {
            de.ayutv.data.security.Vault.prefs(app, "selftest").edit().clear().commit()
            de.ayutv.player.UhdSelfTest.start(app)
            val done = waitFor(90_000) { de.ayutv.player.UhdSelfTest.lastResult(app) != null }
            val result = de.ayutv.player.UhdSelfTest.lastResult(app)
            shot("99b_uhd_selftest")
            log("uhd_selftest: done=$done result=$result")
            Thread.sleep(9_000)
            assertTrue("4K-Test ohne Ergebnis", done)
            // Ohne 4K-Decoder und ohne erlaubten Software-Decoder: ein klares „✗ … scheitern an …“ ist das richtige Ergebnis.
            val noSoft = !de.ayutv.player.dna.engine.DnaEngineCore.softVideoSupported(HEVC_4K)
            val clearNo = noSoft && result?.startsWith("✗") == true && ("scheitern an" in result || "Kein Bild-Decoder" in result)
            assertTrue("4K-Test: $result", result?.startsWith("✗") == false || clearNo)
        }

        log("done failures=$failures")
        assertTrue("$failures Abschnitte fehlgeschlagen", failures == 0)
    }
}

/** Wie der 4K-Testsender: HEVC in 3840×2160. */
private val HEVC_4K = de.ayutv.player.dna.engine.VideoConfig("video/hevc", 3840, 2160, null, null)

/**
 * Kleiner Proxy für den Gerätetest: HTTP (Basic-Anmeldung) und SOCKS5 (Benutzer/Passwort). Statt weiterzuleiten
 * antwortet er selbst mit Art und Ziel, so ist sicher, dass die Anfrage über ihn lief.
 */
private class TestProxy(private val user: String, private val password: String) : AutoCloseable {
    private val http = java.net.ServerSocket(0)
    private val socks = java.net.ServerSocket(0)
    val httpPort get() = http.localPort
    val socksPort get() = socks.localPort
    val seen: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    init {
        kotlin.concurrent.thread(isDaemon = true) { serve(http, ::handleHttp) }
        kotlin.concurrent.thread(isDaemon = true) { serve(socks, ::handleSocks) }
    }

    private fun serve(server: java.net.ServerSocket, handle: (java.net.Socket) -> Unit) {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            kotlin.concurrent.thread(isDaemon = true) { client.use { runCatching { handle(it) }.onFailure { e -> seen += "Fehler ${e.message}" } } }
        }
    }

    private fun readHead(input: java.io.InputStream): List<String> {
        val lines = ArrayList<String>()
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) {
                val text = line.toString().trimEnd('\r')
                if (text.isEmpty()) break
                lines += text
                line.clear()
            } else line.append(b.toChar())
        }
        return lines
    }

    private fun reply(out: java.io.OutputStream, code: String, body: String, extra: String = "") {
        out.write("HTTP/1.1 $code\r\n${extra}Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
        out.flush()
    }

    private fun handleHttp(socket: java.net.Socket) {
        val head = readHead(socket.getInputStream())
        val target = head.firstOrNull()?.split(' ')?.getOrNull(1).orEmpty()
        val auth = head.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
        val expected = "Basic " + android.util.Base64.encodeToString("$user:$password".toByteArray(), android.util.Base64.NO_WRAP)
        seen += "http $target auth=${auth != null}"
        if (auth != expected) reply(socket.getOutputStream(), "407 Proxy Authentication Required", "", "Proxy-Authenticate: Basic realm=\"t\"\r\n")
        else reply(socket.getOutputStream(), "200 OK", "http-proxy " + android.net.Uri.parse(target).host)
    }

    private fun handleSocks(socket: java.net.Socket) {
        val input = java.io.DataInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        check(input.readUnsignedByte() == 5) { "kein SOCKS5" }
        val methods = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        if (2.toByte() !in methods) {
            seen += "socks ohne Anmeldung angeboten: ${methods.toList()}"
            out.write(byteArrayOf(5, 0xFF.toByte())); return
        }
        out.write(byteArrayOf(5, 2))
        check(input.readUnsignedByte() == 1)
        val name = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
        val pass = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
        val ok = name == user && pass == password
        out.write(byteArrayOf(1, if (ok) 0 else 1))
        if (!ok) return
        check(input.readUnsignedByte() == 5)
        input.readUnsignedByte(); input.readUnsignedByte()
        val host = when (input.readUnsignedByte()) {
            1 -> ByteArray(4).also { input.readFully(it) }.joinToString(".") { (it.toInt() and 0xFF).toString() }
            3 -> String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
            else -> ByteArray(16).also { input.readFully(it) }.toString()
        }
        input.readUnsignedShort()
        seen += "socks $host"
        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        readHead(input)
        reply(out, "200 OK", "socks-proxy $host")
    }

    override fun close() {
        http.close()
        socks.close()
    }
}

/** Antwortet wie DeepL: jede Zeile wird zu „TR:<Zeile>“. Zählt Anfragen und Texte. */
internal class FakeDeepL : AutoCloseable {
    private val socket = java.net.ServerSocket(0)
    val url get() = "http://127.0.0.1:${socket.localPort}"
    @Volatile var requests = 0
    val texts: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    init {
        kotlin.concurrent.thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    client.use { c ->
                        runCatching {
                            val input = java.io.DataInputStream(c.getInputStream())
                            val head = ArrayList<String>()
                            val line = StringBuilder()
                            while (true) {
                                val b = input.read()
                                if (b < 0) break
                                if (b == '\n'.code) {
                                    val text = line.toString().trimEnd('\r')
                                    if (text.isEmpty()) break
                                    head += text
                                    line.clear()
                                } else line.append(b.toChar())
                            }
                            val length = head.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                            val body = ByteArray(length).also { input.readFully(it) }.toString(Charsets.UTF_8)
                            val json = org.json.JSONObject(body)
                            val list = json.getJSONArray("text")
                            requests++
                            val out = org.json.JSONArray()
                            for (i in 0 until list.length()) {
                                texts += list.getString(i)
                                out.put(org.json.JSONObject().put("text", "TR:" + list.getString(i)))
                            }
                            val payload = org.json.JSONObject().put("translations", out).toString().toByteArray()
                            c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray() + payload)
                        }
                    }
                }
            }
        }
    }

    override fun close() = socket.close()
}
