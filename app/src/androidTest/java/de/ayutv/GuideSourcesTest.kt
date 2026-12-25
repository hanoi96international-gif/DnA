package de.ayutv

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.parse.EpgSources
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Welche freie Quelle liefert welchem Sender das Programm? Rückmeldung vom 25.12.2026: Der TV-Guide der nummerierten Fußball-Sender
 * stimmt nicht mehr. In der Winterpause steht dort „Sendepause“; bis 0.74.8 zog die App solche Sender deshalb von Quelle zu Quelle.
 */
@RunWith(AndroidJUnit4::class)
class GuideSourcesTest {
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val publicDir = File(app.cacheDir, "epg-public")
    private val list = File(app.filesDir, "tvguide.m3u")
    private val hour = 3_600_000L
    private val now = System.currentTimeMillis()
    private var playlist = 0L

    private val time = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }

    private class Show(val title: String, val fromH: Int, val toH: Int)

    /** Eine freie Quelle, wie sie die App sonst lädt: EPG-Sender (Kennung) → Sendungen. */
    private fun source(url: String, vararg channels: Pair<String, List<Show>>) {
        publicDir.mkdirs()
        File(publicDir, EpgSources.cacheName(url)).writeText(buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv>")
            for ((id, _) in channels) append("<channel id=\"$id\"><display-name>${id.substringBeforeLast('.').replace('.', ' ')}</display-name></channel>")
            for ((id, shows) in channels) for (s in shows) {
                append("<programme start=\"${time.format(Date(now + s.fromH * hour))}\" stop=\"${time.format(Date(now + s.toH * hour))}\" channel=\"$id\"><title>${s.title}</title></programme>")
            }
            append("</tv>")
        })
    }

    private val pause = listOf(Show("Sendepause", -2, 100))
    private fun matches(name: String) = listOf(Show("Bundesliga: $name", -1, 3), Show("Bundesliga: $name (Wdh.)", 3, 30))

    @Before
    fun setUp() = runBlocking {
        app.container.settings.update { it.copy(ownGuideOnly = true, internetGuide = true, countryChoiceDone = true) }
        // Übrige Quellen: lesbar, aber leer – der Test braucht kein Internet.
        for (url in EpgSources.PUBLIC) source(url)
    }

    @After
    fun tearDown() = runBlocking {
        if (playlist != 0L) app.container.playlists.delete(playlist)
        publicDir.deleteRecursively()
        list.delete()
        app.container.settings.update { it.copy(ownGuideOnly = false, internetGuide = false) }
    }

    @Test
    fun everyChannelGetsItsOwnProgramme() = runBlocking {
        val db = app.container.db
        val german = EpgSources.PUBLIC.filter { EpgSources.label(it).endsWith("DE") || "germany" in it }
        val austria = EpgSources.PUBLIC.first { EpgSources.label(it).endsWith("AT") }
        source(
            german[0],
            "Fussball.Kanal.1.de" to matches("Dortmund - Leipzig"),
            "Fussball.Kanal.2.de" to pause,
            "Fussball.Kanal.3.de" to pause,
            "Fussball.Kanal.4.de" to listOf(Show("Sendepause", -2, 50), Show("Bundesliga: Mainz - Bremen", 50, 52)),
            "Fussball.Kanal.5.de" to matches("Köln - Freiburg"),
            "Allgemein.de" to listOf(Show("Deutsches Programm", -2, 100)),
            "Nachrichten.de" to listOf(Show("Nachrichten", -2, 100)),
            // Zwei Einträge für denselben Sender, einer ohne Sendungen: Beide Schreibweisen bekommen das Programm.
            "Doppelt.TV.de" to emptyList(),
            "Doppelt.de" to listOf(Show("Volles Programm", -2, 100)),
        )
        source(
            german[1],
            "Fussball.Kanal.2.de" to listOf(Show("MotoGP: Großer Preis von Valencia", -2, 100)),
            "Fussball.Kanal.3.de" to matches("Stuttgart - Augsburg"),
            "Fussball.Kanal.4.de" to matches("Falsch - Veraltet"),
        )
        source(
            austria,
            "Fussball.Kanal.2.at" to matches("Salzburg - Wien"),
            "Fussball.Kanal.4.at" to matches("Graz - Linz"),
            "Fussball.Kanal.6.at" to matches("Wien - Graz"),
            "Allgemein.at" to listOf(Show("Österreichisches Programm", -2, 100)),
        )
        val channels = listOf(
            "" to "DE: FUSSBALL KANAL 1 HD", "Nachrichten.de" to "DE: FUSSBALL KANAL 2 HD", "" to "DE: FUSSBALL KANAL 2 4K",
            "" to "DE: FUSSBALL KANAL 3 HD", "Fussball.Kanal.4.at" to "DE: FUSSBALL KANAL 4 HD", "" to "DE: FUSSBALL KANAL 5 HD",
            "" to "DE: FUSSBALL KANAL 6 HD", "" to "DE: ALLGEMEIN HD", "" to "AT: ALLGEMEIN HD", "" to "TR: ALLGEMEIN HD",
            "" to "DE: DOPPELT HD", "" to "DE: DOPPELT TV HD",
        )
        list.writeText(channels.withIndex().joinToString("", "#EXTM3U\n") { (i, c) ->
            "#EXTINF:-1 tvg-id=\"${c.first}\" group-title=\"T\",${c.second}\nhttp://localhost/$i\n"
        })
        playlist = app.container.playlists.add(PlaylistEntity(name = "Quellen", type = PlaylistType.M3U, url = "file://${list.path}", epgUrl = null))
        app.container.playlists.sync(playlist, withEpg = false)
        val keys = db.channels().refs(playlist).associate { it.name to it.key }
        // Bis 0.74.8 nach einem einzigen Treffer für immer umgehängt.
        app.container.epgOverrides.set(keys.getValue("DE: FUSSBALL KANAL 1 HD"), "Fussball.Kanal.5.de")
        // Der Strom von Kanal 5 zeigt laut zwei verschiedenen Sendungen das Programm von Kanal 1.
        app.container.epgOverrides.learn(keys.getValue("DE: FUSSBALL KANAL 5 HD"), "Fussball.Kanal.1.de", "Ulm - Kiel")
        app.container.epgOverrides.learn(keys.getValue("DE: FUSSBALL KANAL 5 HD"), "Fussball.Kanal.1.de", "Dortmund - Leipzig")

        suspend fun guide(): Map<String, String> = db.channels().forEpg(playlist).associate { c ->
            c.name to (c.epgId?.let { db.programmes().upcoming(it, now, 1).firstOrNull()?.title } ?: "–")
        }
        val expected = linkedMapOf(
            "DE: FUSSBALL KANAL 1 HD" to "Bundesliga: Dortmund - Leipzig",
            // Sendepause stimmt: Die zweite Quelle zeigt eine andere Sportart, die dritte gehört zu einem anderen Land.
            "DE: FUSSBALL KANAL 2 HD" to "Sendepause",
            "DE: FUSSBALL KANAL 2 4K" to "Sendepause",
            // Tagelang nichts, die zweite deutsche Quelle kennt ein Spiel.
            "DE: FUSSBALL KANAL 3 HD" to "Bundesliga: Stuttgart - Augsburg",
            // Übermorgen ein Spiel: Die erste Quelle wird gepflegt und gilt.
            "DE: FUSSBALL KANAL 4 HD" to "Sendepause",
            "DE: FUSSBALL KANAL 5 HD" to "Bundesliga: Dortmund - Leipzig",
            // Kennt keine deutsche Quelle: besser das des Nachbarlands als keines.
            "DE: FUSSBALL KANAL 6 HD" to "Bundesliga: Wien - Graz",
            "DE: ALLGEMEIN HD" to "Deutsches Programm",
            "AT: ALLGEMEIN HD" to "Österreichisches Programm",
            // Gleicher Name, anderes Land, andere Sprache: kein fremdes Programm.
            "TR: ALLGEMEIN HD" to "–",
            "DE: DOPPELT HD" to "Volles Programm",
            "DE: DOPPELT TV HD" to "Volles Programm",
        )
        // Zweimal: Beim zweiten Einlesen steht in der Datenbank schon die Zuordnung vom ersten Mal.
        repeat(2) { round ->
            app.container.playlists.syncEpg(playlist)
            val found = guide()
            Log.i("AyuQuellen", "Durchgang ${round + 1}: $found")
            for ((name, title) in expected) assertEquals("$name (Durchgang ${round + 1})", title, found[name])
        }
    }
}
