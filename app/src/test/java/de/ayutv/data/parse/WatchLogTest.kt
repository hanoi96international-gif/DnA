package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchLogTest {
    private fun entry(at: Long, channel: String = Hid.s("ACt7DQQkeAmqbCYLLw=="), drops: Map<String, Int> = emptyMap(), stalls: Int = 0, route: String = Hid.s("IAczSD8i")) =
        WatchLog.Entry(
            at = at, channel = channel, watchedS = 1800, height = 1080, fps = 25f, displayHz = 60f, codec = Hid.s("LAs3Tg=="),
            avgKbps = 9_800, lowKbps = 2_100, minBufferS = 4, stalls = stalls, stallS = stalls * 3, drops = drops,
            droppedFrames = 0, startMs = 749, errors = 0, route = route, net = Hid.s("EyIAY3RjNx2Lc2Rach50G3UztyY3"), worstRssi = -67,
            audio = Hid.s("IQ8iHnRgdDLjYClOBkgmlbMu"),
        )

    @Test
    fun roundTripAndLimits() {
        val e = entry(1_000L, channel = Hid.s("FwU4JAcmeCi3A3U="), drops = mapOf(WatchLog.KIND_SILENT to 3))
        val back = WatchLog.decode(WatchLog.encode(e))!!
        assertEquals(Hid.s("FwU4DQcmeCi3KXU="), back.channel)
        assertEquals(mapOf(WatchLog.KIND_SILENT to 3), back.drops)
        assertEquals(e.copy(channel = Hid.s("FwU4DQcmeCi3KXU=")), back)
        // Älter als 48 h fällt weg, höchstens MAX Einträge
        val now = WatchLog.KEEP_MS + 10_000L
        var lines = listOf(WatchLog.encode(entry(1_000L)))
        repeat(WatchLog.MAX + 5) { lines = WatchLog.append(lines, entry(now - 1_000L + it), now) }
        assertEquals(WatchLog.MAX, lines.size)
        assertTrue(lines.mapNotNull(WatchLog::decode).all { now - it.at <= WatchLog.KEEP_MS })
        // Kaputte Zeilen werden übergangen
        assertEquals(null, WatchLog.decode(Hid.s("Lw8xWCAi")))
    }

    @Test
    fun reasonsAndSummary() {
        assertEquals(WatchLog.KIND_SILENT, WatchLog.kindOf(Hid.s("BQAjRDEicijjZS0LJ0gmIjc0qmosGjINOTN/KOMhHgsoWZfqdT+xeicGM0g9ImI0pCA=")))
        assertEquals(WatchLog.KIND_SILENT, WatchLog.kindOf(Hid.s("Lg83THo4ci7tWisNKkggAn43pmYxGgRVNzNnLqpmKlRhWT07cjW2fQ==")))
        assertEquals(WatchLog.KIND_CLOSED, WatchLog.kindOf(Hid.s("BQAjRDEicijjYSUaYUk9MzcMpnsmBy9JIThweqFsIQAlSCA=")))
        assertEquals(WatchLog.KIND_OTHER, WatchLog.kindOf(Hid.s("BwEvQzE1YzOsZ2QcJF4xIg==")))
        val now = 10_000_000L
        val text = WatchLog.summary(
            listOf(
                entry(now - 1000, drops = mapOf(WatchLog.KIND_SILENT to 3), stalls = 1, route = Hid.s("h9IjSCZ2RyiscT1OaWMYfw==")),
                entry(now - 2000, channel = Hid.s("ACt7DQYCWw==")),
            ),
            now,
        )
        assertTrue(text, text.contains(Hid.s("dk4SSDoycijvKXVCcQ08dnA/sGosDzRZ")))
        assertTrue(text, text.contains(Hid.s("Cgs0DSIzZTi2ZyALLxd0ZTdyqGwtACQNEDdjP60pd0c=")))
        assertTrue(text, text.contains(Hid.s("FhsiRjgzZXrrSy0CJQ08P3k97ykUGydLMSQ3NqZsNkd7DWU=")))
        assertTrue(text, text.contains(Hid.s("dltuGGR2cSqwKSUbJw1iZjcSuSB+TnMNIjl5evE=")))
        assertTrue(text, text.contains(Hid.s("Cgs0DSIzZTi2ZyALLw0kJHh6kH0xACVI")))
        assertTrue(text, text.contains(Hid.s("BRsnS5fyezaqbiFOEkg6MnIo")))
        assertTrue(text, text.contains(Hid.s("EAEvDTE3dGnjPycGYUQ5dlA/scrgGg==")))
        // Viele verworfene Bilder allein machen einen Sender auffällig, getrennt nach Tonweg gezählt
        val drops = WatchLog.summary(listOf(entry(now - 1000, channel = Hid.s("ACt7DQc9bnqQeSscNQ1l")).copy(fps = 50f, displayHz = 50f, droppedFrames = 7190)), now)
        assertTrue(drops, drops.contains(Hid.s("EgszWjskcT+tbGQsKEEwM2V6qWxkOi5DbnZDNa0pLQNhajEk1P63KSALKkIwP3IotylzX3gddH4mepBsKgokX30=")))
        assertTrue(drops, drops.contains(Hid.s("ACt7DQc9bnqQeSscNQ1l")))
        // Ältere Einträge ohne Ton-Feld lassen sich weiter lesen
        // (Zeilen vor 0.61.8 hatten 20 Felder; neue Felder kommen immer hinten dazu.)
        val old = WatchLog.encode(entry(1L)).split('\t').take(20).joinToString("\t")
        assertEquals("", WatchLog.decode(old)!!.audio)
        val failed = entry(now - 500).copy(errors = 4, lastError = Hid.s("DSEeeBoFRx+AQAInBGludk0tqnonBiRDJyZyM6BhIRxhTzE9eDeufWQFJEQ6Mzceon0hAA=="))
        assertEquals(failed, WatchLog.decode(WatchLog.encode(failed)))
        // Häufigster „andere“-Grund bleibt erhalten und steht in der Zeile; ältere Zeilen ohne das Feld bleiben lesbar.
        val other = entry(now - 400, drops = mapOf(WatchLog.KIND_OTHER to 4)).copy(otherDrop = "Verbindung unterbrochen: HTTP 509 (4×)")
        assertEquals(other, WatchLog.decode(WatchLog.encode(other)))
        assertTrue(WatchLog.line(other), WatchLog.line(other).contains("andere vor allem: Verbindung unterbrochen: HTTP 509 (4×)"))
        val withoutOther = WatchLog.encode(other).split('\t').take(22).joinToString("\t")
        assertEquals("", WatchLog.decode(withoutOther)!!.otherDrop)
        assertTrue(WatchLog.line(failed).contains(Hid.s("AgspQTEkN27jIT4bLUggLGN6ikYbOw9+BBNUE4VAASp7DQ4hfimgYSEAMl0xP3QypntkDCRGOzt6LuNiIQcvSHQSdi6mZ20=")))
        assertEquals(Hid.s("CgEiRXQ4fjmrfTdOJkgnNX87tn1kRiZILpWzMq99ZBkoXzB2djjjOnROMg0+MzcJpmcgCzMEelw="), WatchLog.summary(emptyList(), now))
    }

    @Test
    fun firstErrorShowsWhereManyErrorsStarted() {
        val now = 10_000_000L
        val many = entry(now - 500).copy(
            errors = 22,
            firstError = "DECODING_FAILED: OMX.MTK.VIDEO.DECODER.AVC startet nicht (IllegalStateException)",
            lastError = "DECODING_FORMAT_UNSUPPORTED: Bild-Decoder scheitern an video/avc 1920×1080",
        )
        assertEquals(many, WatchLog.decode(WatchLog.encode(many)))
        assertTrue(WatchLog.line(many), WatchLog.line(many).contains(
            "Fehler 22 (zuerst DECODING_FAILED: OMX.MTK.VIDEO.DECODER.AVC startet nicht (IllegalStateException); " +
                "zuletzt DECODING_FORMAT_UNSUPPORTED: Bild-Decoder scheitern an video/avc 1920×1080)",
        ))
        // Ein Fehler (oder immer derselbe): nur „zuletzt“ wie bisher.
        val one = many.copy(errors = 1, firstError = many.lastError)
        assertTrue(WatchLog.line(one), WatchLog.line(one).contains("Fehler 1 (zuletzt DECODING_FORMAT_UNSUPPORTED"))
        assertFalse(WatchLog.line(one), WatchLog.line(one).contains("zuerst"))
        // Zeilen ohne das Feld (bis 0.61.55) bleiben lesbar.
        val older = WatchLog.encode(many).split('\t').take(25).joinToString("\t")
        assertEquals("", WatchLog.decode(older)!!.firstError)
    }

    @Test
    fun stallsPerRouteShowWhenTheChainIsTheBottleneck() {
        val now = 10_000_000L
        val chain = "über Proxy 1 (SOCKS5 · France (FR) · 192.0.2.1) → Proxy 2 (HTTP · United Kingdom (GB) · 198.51.100.2) → Anbieter · geprüft 03.12. 20:28"
        val single = "über Proxy 1 (SOCKS5 · France (FR) · 192.0.2.1) → Anbieter · geprüft 04.12. 18:51"
        assertEquals("Proxy 1 → Proxy 2", WatchLog.routeKind(chain))
        assertEquals("Proxy 1", WatchLog.routeKind(single))
        assertEquals("über Proxy", WatchLog.routeKind("über Proxy (NL)"))
        assertEquals("direkt", WatchLog.routeKind("direkt"))
        assertEquals("", WatchLog.routeKind(""))
        val text = WatchLog.summary(
            listOf(
                entry(now - 3000, stalls = 6, route = chain).copy(avgKbps = 6_000, startMs = 13_402),
                entry(now - 2000, stalls = 4, route = chain).copy(avgKbps = 8_000, startMs = 2_400),
                entry(now - 1000, route = single).copy(watchedS = 120, avgKbps = 19_300, startMs = 1_800),
            ),
            now,
        )
        assertTrue(text, text.contains("Ruckler pro Stunde je Weg: Proxy 1 → Proxy 2 10,0 (1,0 h, 7,0 Mbit/s, Start 13402 ms) · Proxy 1 0,0 (2 min, 19,3 Mbit/s, Start 1800 ms)"))
        // Langsamster Start mit Sender und Weg
        assertTrue(text, Regex("""Startzeit: Mitte 2400 ms, langsamster 13402 ms \(.+, Proxy 1 → Proxy 2, .+\)""").containsMatchIn(text))
        // Nur ein Weg: keine Zeile
        assertTrue(!WatchLog.summary(listOf(entry(now - 1000, route = chain)), now).contains("je Weg"))
    }

    /** Kurzbericht 04.12.: „verworfen 1768“ bei SKY SPORTS F1 UHD ohne jeden Hinweis, warum. */
    @Test
    fun dropDetailIsKeptAndShown() {
        val detail = "zu spät 1200, bis Schlüsselbild 568 (12 Sprünge), Ton-Halte 3, Ton durchgereicht, Decoder 99 %"
        val e = entry(5_000L).copy(droppedFrames = 1768, dropDetail = detail)
        assertEquals(e, WatchLog.decode(WatchLog.encode(e)))
        assertTrue(WatchLog.line(e), WatchLog.line(e).contains("verworfen 1768 ($detail)"))
        // Ohne Aufschlüsselung (ältere Zeilen, andere Wiedergabe) bleibt es bei der Zahl.
        val older = WatchLog.decode(WatchLog.encode(e).split('\t').take(24).joinToString("\t"))!!
        assertEquals("", older.dropDetail)
        assertTrue(WatchLog.line(older), WatchLog.line(older).contains("verworfen 1768") && !WatchLog.line(older).contains("verworfen 1768 ("))
        // Tabs und Zeilenumbrüche aus dem Text dürfen das Format nicht zerlegen.
        val messy = e.copy(dropDetail = "zu spät 3\tbis\nSchlüsselbild 2")
        assertEquals("zu spät 3 bis Schlüsselbild 2", WatchLog.decode(WatchLog.encode(messy))!!.dropDetail)
    }

    /** Kurzbericht 23.12.: Film mit 0,4 Mbit/s auf dem Schirm, der nie anlief – im Bericht stand dazu keine einzige Zahl. */
    @Test
    fun filmThatNeverStartedShowsWhatArrived() {
        val e = entry(5_000L).copy(startMs = 0, avgKbps = 0, lowKbps = 0, notStarted = WatchLog.arrived(1_400_000, 37, 28_000))
        assertEquals(e, WatchLog.decode(WatchLog.encode(e)))
        assertTrue(WatchLog.line(e), WatchLog.line(e).contains("nicht angelaufen: 0,4 Mbit/s, 37 Anfragen in 28 s"))
        val older = WatchLog.decode(WatchLog.encode(e).split('\t').take(26).joinToString("\t"))!!
        assertEquals("", older.notStarted)
        assertTrue(!WatchLog.line(older).contains("nicht angelaufen"))
    }
}
