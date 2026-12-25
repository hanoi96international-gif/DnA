package de.ayutv.desktop

import de.ayutv.data.parse.Hid

import de.ayutv.data.setup.LocalLink
import de.ayutv.desktop.data.FireTvLink
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.remote.TvCast
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class TvCastTest {
    @Test
    fun fireTvAddressGetsPort() {
        assertEquals("http://192.168.178.40:8096", FireTvLink.normalize("192.168.178.40"))
        assertEquals("http://192.168.178.40:8096", FireTvLink.normalize("http://192.168.178.40:8096/"))
        assertEquals("http://192.168.178.40:8096", FireTvLink.normalize("http://192.168.178.40:8096/#471100"))
    }

    /** Mit der PIN einmal koppeln, danach mit dem eigenen Schlüssel – auch wenn der Fire TV inzwischen eine andere PIN hat. */
    @Test
    fun playsOnFireTvPairedWithPin() = runBlocking {
        var received = ""
        FakeFireTv { r -> received = r.path + "\n" + r.text; LocalLink.Answer(200, "ok") }.use { tv ->
            val http = okhttp3.OkHttpClient()
            val store = Store(Files.createTempDirectory("dna-cast").toFile())
            val link = FireTvLink(store, http)
            assertFalse(link.ready)
            store.updateUser { it.copy(syncAddress = "http://127.0.0.1:${tv.port}", syncPin = tv.pin) }
            assertTrue(link.ready)
            val cast = TvCast(http, link)
            val url = "http://p.tv/live/anna/geheim/1.ts"
            assertNull(cast.playOnFireTv(live = true, url = url, title = Hid.s("FwU4DQcmeCi3"), key = "1:c:1", positionMs = 0, userAgent = "DnA-TV/Windows"))
            assertTrue(received, received.startsWith("/play\n") && received.contains("\"url\":\"$url\"") && received.contains("\"live\":true"))
            assertFalse("Zugangsdaten lesbar im Netz", listOf("geheim", "anna", "p.tv", tv.pin).any { it in tv.wire })
            // Die PIN steht nirgends mehr, der eigene Schlüssel gilt weiter (auch nach einem Neustart).
            assertEquals("", store.user.value.syncPin)
            tv.pin = "999999"
            assertNull(TvCast(http, FireTvLink(Store(store.dir), http)).playOnFireTv(true, url, "x", "", 0, null))
            // Auf dem Fire TV getrennt: Der Schlüssel gilt nicht mehr, und der PC sagt es.
            tv.devices.clear()
            assertTrue(TvCast(http, FireTvLink(store, http)).playOnFireTv(true, url, "x", "", 0, null) != null)
            // Falsche PIN: nicht immer wieder versuchen (der Fire TV wechselt sonst seine).
            store.updateUser { it.copy(syncPin = "111111") }
            assertTrue(TvCast(http, FireTvLink(store, http)).playOnFireTv(true, url, "x", "", 0, null)!!.contains("PIN"))
            assertEquals("", store.user.value.syncPin)
        }
    }
}
