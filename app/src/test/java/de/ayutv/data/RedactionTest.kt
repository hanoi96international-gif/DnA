package de.ayutv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactionTest {
    @Test
    fun nothingLeadsBackToUserOrProvider() {
        Redaction.name("line.anbieter-eins.tv", "Anbieter 1")
        Redaction.name("203.0.113.77", "Proxy 1")
        val log = "Öffne http://max:geheim@line.anbieter-eins.tv:8080/live/maxuser/pw1234/1234.ts?token=abc nach 3 s"
        assertEquals("Öffne http://Anbieter 1/… nach 3 s", Redaction.apply(log))
        assertEquals("Failed to connect to Anbieter 1/IP", Redaction.apply("Failed to connect to line.anbieter-eins.tv/198.51.100.4:8080"))
        assertEquals("Unable to resolve host \"Anbieter 1\": No address", Redaction.apply("Unable to resolve host \"Line.Anbieter-Eins.tv\": No address"))
        assertEquals("Proxy 1 nicht erreichbar", Redaction.apply("203.0.113.77:1080 nicht erreichbar"))
        // Nie angemeldete Server (Weiterleitung, Bilder) bekommen eine Nummer, immer dieselbe.
        val a = Redaction.apply("→ https://cdn7.unbekannt.xyz/x und cdn7.unbekannt.xyz:8443")
        assertTrue(a, Regex("""→ https://(Server \d+)/… und \1""").matches(a))
        Redaction.saw("fremd.beispielserver.zz")
        assertTrue(Redaction.apply("Ziel fremd.beispielserver.zz antwortet nicht").matches(Regex("""Ziel Server \d+ antwortet nicht""")))
        for (ip in listOf("2001:db8:85a3::8a2e:370:7334", "2001:db8:0:0:1:0:0:1", "2a02::1")) assertEquals("über IP hinaus", Redaction.apply("über $ip hinaus"))
        assertEquals("WLAN Kennung", Redaction.apply("WLAN a4:2b:b0:c1:d2:e3"))
        // Nicht 127.0.0.1: So heißen in anderen Tests die Proxys, und die Namen gelten für den ganzen Prozess.
        assertEquals("Heimnetz und Gerät", Redaction.apply("192.168.178.40:8096 und 127.0.0.77"))
        assertEquals("socks5://Proxy 1/…", Redaction.apply("socks5://name:wort@203.0.113.77:1080"))
        assertEquals("Archiv /timeshift/…", Redaction.apply("Archiv /timeshift/wer/geheim/30/2026-10-29:07-36/102.ts"))
    }

    /** Eine Liste kann Hunderte Server nennen. Auch danach bleibt kein Name lesbar, und der eigene Anbieter heißt weiter so. */
    @Test
    fun hundredsOfServersMakeNoNameReadable() {
        Redaction.name("anbieter.beispielserver.zz", "Anbieter 1")
        repeat(1_000) { Redaction.saw("s$it.beispielserver.zz") }
        Redaction.saw("spaet.beispielserver.zz")
        val late = Redaction.apply("Ziel spaet.beispielserver.zz antwortet nicht")
        assertTrue(late, late.matches(Regex("""Ziel Server \d+ antwortet nicht""")))
        assertEquals("Ziel Anbieter 1 antwortet nicht", Redaction.apply("Ziel anbieter.beispielserver.zz antwortet nicht"))
    }

    /** Übersprungen wird nur, was nichts finden kann: Beide Wege ergeben für jeden Text dasselbe. */
    @Test
    fun skippingAPatternNeverChangesTheResult() {
        val parts = listOf(
            "http://", "https://", "socks5://", "://", "/", "//", ":", "::", "=", " = ", ": ", ".", "..", "-", "_", "@", "\"", "'", " ", "\n", ",", "&", "?", "…", "%wlan0",
            "live", "movie", "/live/", "/movie/a/b/", "password", "Passwort", "PASS", "pwd", "username", "User", "token", "api_key", "apikey", "Key", "auth",
            "Authorization", "monkey", "maxuser", "geheim", "a4", "2b", "b0", "c1", "fe80", "2001", "db8", "192.168.178.20", "203.0.113.9", "10", "255", "256", "1", "7",
            "cdn.beispiel.xyz", "beispiel.tv", "laptop-vorname", "fritz.box", "host \"", "Heimnetz", "IP", "Gerät", "api.deepl.com", "de.ayutv.player", "ayu.apk",
            "abcdefghijklmnopqrstuvwxyz", "0123456789", "ABCDEF", "ä", "ß", "\u00a0", "13:06:22", "50.0", "fps", "a4-2b-b0-c1-d2-e3", "a4:2b:b0:c1:d2:e3",
        )
        val random = java.util.Random(751)
        var changed = 0
        repeat(60_000) {
            val text = (0..random.nextInt(9)).joinToString("") { parts[random.nextInt(parts.size)] }
            val all = Redaction.hide(text, emptyList(), everything = true)
            assertEquals(text, all, Redaction.apply(text))
            if (all != text) changed++
        }
        // Sonst verglichen wir nur Texte, in denen es gar nichts zu verbergen gibt.
        assertTrue("$changed", changed > 15_000)
        // Bis 0.75.1 blieben diese beiden stehen: Ohne Punkt, Doppelpunkt und Schrägstrich wurde gar nicht erst gesucht.
        assertEquals("WLAN Kennung verbunden", Redaction.apply("WLAN a4-2b-b0-c1-d2-e3 verbunden"))
        Redaction.name("laptop-vorname", "Heimnetz")
        assertEquals("Unable to resolve host \"Heimnetz\"", Redaction.apply("Unable to resolve host \"laptop-vorname\""))
    }

    /** Geräte im Heimnetz heißen oft nach ihrem Besitzer. */
    @Test
    fun deviceNamesInTheHomeNetworkDisappear() {
        for ((line, hidden) in listOf(
            "http://laptop-vorname:8096/liste.m3u lädt" to "http://Heimnetz/… lädt",
            "Unable to resolve host \"laptop-vorname\": No address" to "Unable to resolve host \"Heimnetz\": No address",
            "Failed to connect to Laptop-Vorname.fritz.box/192.168.178.20:8096" to "Failed to connect to Heimnetz/Heimnetz",
            "failed to connect to laptop-vorname/192.168.178.20 (port 8096)" to "failed to connect to Heimnetz/Heimnetz (port 8096)",
        )) {
            assertEquals(hidden, Redaction.apply(line))
            assertEquals(hidden, Redaction.apply(hidden))
        }
        // Eine Playlist oder ein Proxy im Heimnetz behält ihren Namen, ein Anbieter mit der Endung „.box“ gehört nicht dazu.
        Redaction.name("raspberry", "Proxy 2")
        assertEquals("Failed to connect to Proxy 2/Heimnetz", Redaction.apply("Failed to connect to raspberry/192.168.178.21:1080"))
        assertTrue(Redaction.apply("line.anbieter.box antwortet nicht").matches(Regex("""Server \d+ antwortet nicht""")))
    }

    /** Beim Merken und im Bericht: Zweimal bearbeitet ist wie einmal. */
    @Test
    fun secondPassChangesNothing() {
        Redaction.name("line.anbieter-eins.tv", "Anbieter 1 (Streams)")
        Redaction.name("203.0.113.77", "Proxy 1")
        for (line in listOf(
            "Öffne http://max:geheim@line.anbieter-eins.tv:8080/live/maxuser/pw1234/1234.ts?token=abc nach 3 s, dann https://cdn9.fremd.xyz/a/b",
            "socks5://name:wort@203.0.113.77:1080 und line.anbieter-eins.tv/198.51.100.4:8080",
            "Mail an someone@irgendwo.de, password=geheim, WLAN a4:2b:b0:c1:d2:e3, http://192.168.178.40:8095/#471100",
        )) Redaction.apply(line).let { once -> assertEquals(once, Redaction.apply(once)) }
    }

    @Test
    fun credentialsDisappear() {
        assertEquals("player_api password=*** username=***", Redaction.apply("player_api password=geheim username=max"))
        assertEquals("Api-Key: ***", Redaction.apply("Api-Key: s3cr3tValue"))
        assertEquals("Mail an ***@***", Redaction.apply("Mail an someone@irgendwo.de"))
        assertFalse(Redaction.apply("Schlüssel " + "a1b2c3d4e5".repeat(4)).contains("a1b2c3"))
        assertFalse(Redaction.apply("Kennung " + "a1b2c3d4e5".repeat(4)).contains("a1b2c3"))
    }

    /** Ein Bericht muss brauchbar bleiben: Klassen, Dateien, Zeiten, Versionen und öffentliche Dienste stehen weiter da. */
    @Test
    fun usefulLinesStay() {
        for (line in listOf(
            "E/AyuPlayer: Source error HttpDataSourceException: Response code: 403 at de.ayutv.player.PlayerActivity.onPlayerError",
            "at de.ayutv.player.PlayerActivity.onCreate(PlayerActivity.kt:591)",
            "Caused by: java.net.SocketTimeoutException: Read timed out",
            "25.12. 13:06:22 Bildrate 50,00 Hz, Version 0.74.9 (208), Ton +120 ms",
            "vlc 3.0.21, libffmpeg.so 7.1-1.5.11, epg.xml.gz geladen",
            "TV-Guide epgshare01.online 312 Sender, api.opensubtitles.com HTTP 429",
            "Decoder OMX.MTK.VIDEO.DECODER.AVC, 1920x1080@50",
            "de.ayutv.data.security.Vault, com.squareup.okhttp3, androidx.media3.common.PlaybackException",
            "de.ayutv.ui.home und okhttp3.internal, Live/Aufnahme, 12/25 Bilder",
        )) assertEquals(line, Redaction.apply(line))
        assertEquals("verschlüsselt (Cloudflare)", Redaction.apply("verschlüsselt (1.1.1.1)"))
    }

    @Test
    fun ownSecretsDisappearEverywhere() {
        assertEquals("Selbst*** ok für ***", Redaction.apply("Selbsttest ok für maxuser", listOf("test", "maxuser")))
        // Kurze Werte (unter 4 Zeichen) würden zu viel unkenntlich machen
        assertEquals("Selbsttest ok", Redaction.apply("Selbsttest ok", listOf("ok", " ", "")))
        Redaction.secrets = listOf("Sommer2026")
        try {
            assertEquals("Anmeldung *** abgelehnt", Redaction.apply("Anmeldung Sommer2026 abgelehnt"))
        } finally {
            Redaction.secrets = emptyList()
        }
    }

    @Test
    fun crashReportOfTheSystemHidesTheServer() {
        Redaction.name("line.anbieter-eins.tv", "Anbieter 1")
        val error = IllegalStateException("Laden", java.io.IOException("Failed to connect to line.anbieter-eins.tv/198.51.100.4:80"))
        val clean = Redaction.clean(error)
        assertEquals("java.lang.IllegalStateException: Laden", clean.message)
        assertEquals("java.io.IOException: Failed to connect to Anbieter 1/IP", clean.cause!!.message)
        assertEquals(error.stackTrace.first(), clean.stackTrace.first())
    }
}
