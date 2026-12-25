package de.ayutv.desktop.remote

import de.ayutv.data.parse.Hid

import de.ayutv.data.setup.LocalLink
import de.ayutv.desktop.data.Channel
import de.ayutv.desktop.data.FireTvLink
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.PlaylistType
import de.ayutv.desktop.data.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import java.nio.file.Files

class PhoneRemoteTest {
    private val http = okhttp3.OkHttpClient()
    private val base = "http://127.0.0.1:${PhoneRemote.PORT}"

    private fun get(path: String) = http.newCall(okhttp3.Request.Builder().url(base + path).build()).execute().use { it.code to it.body.string() }

    /** Wie die Seite im Browser des Handys: mit der PIN anmelden, dann alles verschlüsselt. */
    private fun phone(pin: String) = LocalLink.Client(LocalLink.PIN, pin.toByteArray()) { path, body -> FireTvLink.post(http, base + path, body) }

    /** Eine PIN ist schnell durchprobiert: Nach wenigen falschen gilt eine neue. */
    @Test
    fun guessingThePinChangesIt() {
        val store = Store(Files.createTempDirectory("dna-pin").toFile())
        // Kurze PIN einer früheren Version: gilt nicht mehr.
        store.updateUser { it.copy(remotePin = "1234") }
        val remote = PhoneRemote(store, de.ayutv.desktop.input.RemoteInput(), onPlay = {})
        remote.start()
        try {
            val pin = remote.pin()
            assertEquals(6, pin.length)
            // Das Symbol der Seite und alte Adressen zählen nicht, und die richtige PIN setzt den Zähler zurück.
            repeat(PhoneRemote.MAX_FAILURES + 1) { assertEquals(404, get("/favicon.ico").first) }
            val wrong = if (pin == "111111") "222222" else "111111"
            assertThrows(LocalLink.WrongSecret::class.java) { phone(wrong).call("/channels?q=") }
            assertEquals(200, phone(pin).call("/channels?q=").code)
            repeat(PhoneRemote.MAX_FAILURES) { assertThrows(LocalLink.WrongSecret::class.java) { phone(wrong).call("/channels?q=") } }
            assertEquals(pin, remote.pin())
            assertThrows(LocalLink.WrongSecret::class.java) { phone(wrong).call("/channels?q=") }
            assertNotEquals(pin, remote.pin())
            assertThrows(LocalLink.WrongSecret::class.java) { phone(pin).call("/channels?q=") }
            assertEquals(200, phone(remote.pin()).call("/channels?q=").code)
        } finally {
            remote.stop()
        }
    }

    @Test
    fun obeysOnlyThePhoneWithThePin() {
        val store = Store(Files.createTempDirectory(Hid.s("IAAgACYzejW3bA==")).toFile())
        store.savePlaylist(Playlist(1, "P", PlaylistType.XTREAM, Hid.s("LBo1XW55OCI=")))
        store.setContent(1, Store.Content(listOf(Channel("1:c:1", 1, Hid.s("AA8yDREkZC6mKQwq"), Hid.s("ACs="), url = "u"), Channel("1:c:2", 1, Hid.s("HioH"), Hid.s("ACs="), url = "u"))))
        var played: String? = null
        var typed: Pair<String, Boolean>? = null
        val remote = PhoneRemote(store, de.ayutv.desktop.input.RemoteInput(), onPlay = { played = it }, onText = { t, enter -> typed = t to enter })
        remote.start()
        try {
            val (code, page) = get("/")
            assertEquals(200, code)
            // Die Seite selbst verrät nichts, und ohne Anmeldung gibt es keine Antwort.
            assertTrue(page.contains(Hid.s("AgszQzYzczOmZzEAJg==")))
            assertFalse(page, page.contains(remote.pin()) || page.contains("1:c:1"))
            for (path in listOf("/channels?q=", "/play?key=1:c:2", "/${remote.pin()}", "/${remote.pin()}/channels?q=")) assertNotEquals(200, get(path).first)
            val phone = phone(remote.pin())
            val json = phone.call(Hid.s("aw0pTDo4cjawNjVTJF8nInI=")).text
            assertTrue(json, json.contains("1:c:1") && !json.contains("1:c:2"))
            assertEquals(200, phone.call("/play?key=1:c:2").code)
            Thread.sleep(300)
            javax.swing.SwingUtilities.invokeAndWait {}
            assertEquals("1:c:2", played)
            assertEquals(400, phone.call("/key?k=quatsch").code)
            // Text vom Handy (Umlaute, Leerzeichen) kommt vollständig am PC an, Enter getrennt.
            assertEquals(200, phone.call("/text?t=" + URLEncoder.encode("Prüfung für später & mehr", "UTF-8") + "&enter=1").code)
            Thread.sleep(300)
            javax.swing.SwingUtilities.invokeAndWait {}
            assertEquals("Prüfung für später & mehr" to true, typed)
        } finally {
            remote.stop()
        }
    }
}
