package de.ayutv

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.AppSettings
import de.ayutv.data.db.FavoriteEntity
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.security.Vault
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.securePrefs
import de.ayutv.data.security.writeSealed
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Was DnA-TV auf dem Gerät ablegt, darf niemand lesen können, der an die Dateien kommt (USB-Debugging, Sicherung, ausgebauter
 * Speicher) – auch nicht das, was frühere Versionen lesbar geschrieben haben. Und trotzdem darf beim Update nichts verloren gehen.
 *
 * Mit `-e schritt anlegen` und danach `-e schritt pruefen` läuft er über ein echtes Update von 0.74.9 hinweg, mit `-e schritt verlieren`
 * und danach `-e schritt verloren` über den Verlust des Schlüssels.
 */
class DataAtRestTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AyuApp
    private val container get() = app.container
    private fun log(text: String) = android.util.Log.i("AyuTresor", text)

    @Test
    fun oldDataIsKeptAndNothingIsReadable() {
        val step = InstrumentationRegistry.getArguments().getString("schritt")
        if (step == "verlieren") return loseKey()
        if (step == "verloren") startedWithoutKey()
        if (step != "pruefen") plant()
        if (step == "anlegen") return
        try {
            // In einem Zug (ohne Neustart der App dazwischen) selbst anstoßen, was sonst beim Start läuft.
            if (step == null || step == "verloren") {
                Vault.protectLeftovers(app, System.currentTimeMillis() + 1)
                de.ayutv.data.security.SealedStore.files.hideNames(File(app.filesDir, "subtitles"))
            }
            check()
        } finally {
            runBlocking {
                container.settings.update { it.copy(openSubtitlesUser = "", followedTeams = emptySet(), proxyHost = "", wipeOnClose = true) }
                container.db.playlists().byId(PLAYLIST)?.let { container.db.playlists().delete(it.id) }
                container.db.favorites().remove("$PLAYLIST:c:1")
            }
        }
    }

    private val lostSubtitle = File(app.filesDir, "subtitles/verloren.srt")
    private val lostRecording = File(app.getExternalFilesDir(null) ?: app.filesDir, "recordings/verloren.ts")

    /** Der Schlüsselspeicher des Geräts hat den Schlüssel nicht mehr (von Android zurückgesetzt). Weiter in einem neuen Prozess. */
    private fun loseKey() {
        runBlocking {
            container.db.playlists().insert(PlaylistEntity(id = PLAYLIST, name = "Klartextliste", type = PlaylistType.M3U, url = "http://$SERVER/l.m3u"))
            container.settings.update { it.copy(openSubtitlesUser = "${WORD}nutzer") }
        }
        lostSubtitle.apply { parentFile?.mkdirs() }.writeSealed("$WORD verloren")
        lostRecording.apply { parentFile?.mkdirs() }.let { de.ayutv.data.security.SealedMedia.writer(it) }.use { it.write(ByteArray(300_000)) }
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("dna_tv_credentials")
        log("Schlüssel gelöscht")
    }

    /** Die App geht leer auf, statt abzustürzen, und was nie wieder jemand öffnen kann, belegt keinen Platz. */
    private fun startedWithoutKey() {
        runBlocking {
            assertEquals(emptyList<String>(), container.db.playlists().all().map { it.name })
            assertEquals("", container.settings.current().openSubtitlesUser)
        }
        fun left() = listOf(lostSubtitle, lostRecording).filter { it.exists() } +
            File(app.applicationInfo.dataDir, "databases").listFiles().orEmpty().filter { ".unlesbar" in it.name }
        val until = System.currentTimeMillis() + 60_000
        while (left().isNotEmpty() && System.currentTimeMillis() < until) Thread.sleep(500)
        assertTrue("Liegt noch da: ${left()}", left().isEmpty())
        log("neuer Schlüssel, Unlesbares ist weg")
    }

    /** Alles so, wie es 0.74.9 hinterließ; dazu Werte über die App selbst. */
    private fun plant() {
        // Sonst räumt „Spuren löschen“ (offen aus einem früheren Test) mitten in diesem hier auf. In 0.74.9 gab es das noch nicht.
        if (runCatching { AppSettings::class.java.getDeclaredField("wipeOnClose") }.isSuccess) runBlocking { container.settings.update { it.with("wipeOnClose" to false) } }
        for (name in FILES) File(app.filesDir, name).apply { parentFile?.mkdirs() }.writeText("$WORD aus $name\n")
        File(app.cacheDir, "epg-status").mkdirs()
        File(app.cacheDir, "epg-status/$PLAYLIST.txt").writeText("$WORD Sender")
        File(app.cacheDir, "import").mkdirs()
        File(app.cacheDir, "import/xtream-$PLAYLIST-live.json").writeText("""{"username":"$WORD"}""")
        for (name in PREFS) app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putString("wert", "$WORD in $name").commit()
        runBlocking {
            container.db.playlists().insert(
                PlaylistEntity(id = PLAYLIST, name = "Klartextliste", type = PlaylistType.XTREAM, url = "http://$SERVER:8080", username = "${WORD}name", password = "${WORD}wort"),
            )
            container.db.favorites().add(FavoriteEntity("$PLAYLIST:c:1", 1))
            container.settings.update { it.with("openSubtitlesUser" to "${WORD}nutzer", "followedTeams" to setOf("Klartextverein"), "proxyHost" to "${WORD}proxy.example") }
            container.settings.rememberSearch("${WORD}suche")
        }
        log("angelegt")
    }

    /** Wie `copy`, aber auch in einer älteren App: Dort hat `copy` weniger Felder, und der Aufruf fände es nicht. */
    private fun AppSettings.with(vararg values: Pair<String, Any>): AppSettings {
        val copy = AppSettings::class.java.declaredMethods.first { it.name == "copy\$default" }
        val same = copy.parameterTypes.mapIndexed { i, type ->
            when {
                i == 0 -> this
                type == Boolean::class.java -> false
                type == Int::class.java -> -1
                type == Long::class.java -> 0L
                type == Float::class.java -> 0f
                else -> null
            }
        }
        val fresh = copy.invoke(null, *same.toTypedArray()) as AppSettings
        for ((name, value) in values) AppSettings::class.java.getDeclaredField(name).apply { isAccessible = true }.set(fresh, value)
        return fresh
    }

    private fun check() {
        // Das Aufräumen nach einem Update läuft neben der Oberfläche.
        val until = System.currentTimeMillis() + 60_000
        var readable = readable()
        while (readable.isNotEmpty() && System.currentTimeMillis() < until) { Thread.sleep(1_000); readable = readable() }
        log("lesbar: $readable")
        assertTrue("Noch lesbar: $readable", readable.isEmpty())

        // Und alles ist noch da.
        runBlocking {
            val s = container.settings.current()
            assertEquals("${WORD}nutzer", s.openSubtitlesUser)
            assertEquals(setOf("Klartextverein"), s.followedTeams)
            assertTrue("${WORD}suche" in container.settings.searchHistory.first())
            val playlist = container.db.playlists().byId(PLAYLIST)!!
            assertEquals("${WORD}name", playlist.username)
            assertTrue("$PLAYLIST:c:1" in container.db.favorites().keys())
        }
        for (name in PREFS) assertEquals("$WORD in $name", app.securePrefs(name).getString("wert", null))
        for (name in KEPT) assertTrue(name, File(app.filesDir, name).readSealed().startsWith("$WORD aus $name"))
        val subtitles = File(app.filesDir, "subtitles").listFiles().orEmpty().mapNotNull { runCatching { it.readSealed() }.getOrNull() }
        assertTrue("Untertitel verloren", subtitles.any { it.startsWith("$WORD aus subtitles") })

        // Systemprotokoll: Server, Name und Passwort stehen auch in Fehlermeldungen nicht darin.
        runBlocking { de.ayutv.data.Diagnostics.registerNames(container) }
        Log.w("AyuTresor", "Probe", java.io.IOException("Failed to connect to $SERVER/203.0.113.9:8080 (http://$SERVER:8080/live/${WORD}name/${WORD}wort/1.ts)"))
        Thread.sleep(500)
        val lines = ProcessBuilder("logcat", "-d", "-t", "2000", "AyuTresor:V", "*:S").start().inputStream.bufferedReader().readLines()
        assertTrue("Probe fehlt", lines.any { "Probe" in it })
        val traces = lines.filter { l -> listOf(SERVER, "${WORD}name", "${WORD}wort", "203.0.113").any { it in l } }
        assertTrue("Im Systemprotokoll: $traces", traces.isEmpty())
        // Und im Bericht auch nicht.
        val report = runBlocking { de.ayutv.data.Diagnostics.build(app, container, short = true) }
        assertTrue("Im Bericht", listOf(SERVER, "${WORD}name", "${WORD}wort", "Klartextliste").none { it in report })
        log("geprüft: ${files().size} Dateien")
    }

    private fun files(): List<File> =
        listOfNotNull(File(app.applicationInfo.dataDir), app.getExternalFilesDir(null), app.externalCacheDir).flatMap { root -> root.walk().filter { it.isFile }.toList() }

    /** Dateien, in deren Inhalt oder Namen das Kennwort steht (auch als UTF-16). */
    private fun readable(): List<String> = files().filter { file ->
        WORD in file.name.lowercase() || runCatching {
            val text = file.readBytes().toString(Charsets.ISO_8859_1).lowercase()
            WORD in text || WORD.toByteArray(Charsets.UTF_16LE).toString(Charsets.ISO_8859_1) in text
        }.getOrDefault(false)
    }.map { it.path.substringAfter(app.packageName) }

    private companion object {
        const val WORD = "klartext"
        const val SERVER = "klartextserver.invalid"
        const val PLAYLIST = 987L
        /** Namen, die der Rest der Tests nicht öffnet (die App liest alte Werte nur beim ersten Öffnen). */
        val PREFS = listOf("translation_names", "pretranslate", "multiview", "selftest")
        /** Bleiben erhalten (verschlüsselt). */
        val KEPT = listOf("last_selftest.txt", "cast_session.txt")
        val FILES = KEPT + listOf("player_session.txt", "last_crash_report.txt", "decoder_hang.txt", "watch_log.tsv", "subtitles/klartext_film.de.srt", "player_session.txt.neu")
    }
}
