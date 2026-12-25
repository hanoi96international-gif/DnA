package de.ayutv.data.setup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.Scriptable
import java.io.IOException
import java.security.SecureRandom

/** Verschlüsselte Verbindung im Heimnetz: App ↔ App und Browser-Skript ↔ App. */
class LocalLinkTest {
    /** Fernseher im Test; [wire] merkt sich alles, was über das Netz ging. */
    private class Tv(var pin: String = "471100") {
        val failures = mutableListOf<String>()
        var saved = ""
        val devices = LocalLink.Devices({ saved }, { saved = it })
        var server = newServer()
        val wire = mutableListOf<ByteArray>()
        var tamper: (path: String, bytes: ByteArray) -> ByteArray = { _, b -> b }
        var hellos = 0

        fun newServer() = LocalLink.Server({ if (it == LocalLink.PIN) pin.toByteArray() else devices.secret(it) }, { failures += it })

        fun send(path: String, body: ByteArray): LocalLink.Answer {
            if (path == LocalLink.HELLO) hellos++
            wire += body
            val endpoint = LinkEndpoint(server, "<html></html>", "") { r ->
                when (r.path) {
                    "/pair" -> LocalLink.Answer(200, devices.add(r.text))
                    "/fehlt" -> LocalLink.Answer(404, "nichts da")
                    else -> LocalLink.Answer(200, "${r.name}|${r.path}|".toByteArray() + r.body)
                }
            }
            val reply = runBlocking { endpoint.answer("POST", path, body) {} }
            wire += reply.bytes
            return LocalLink.Answer(reply.code, tamper(path, reply.bytes))
        }

        fun client(secret: String = pin) = LocalLink.Client(LocalLink.PIN, secret.toByteArray(), ::send)
    }

    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)

    @Test
    fun rightPinConnectsAndNothingReadableTravels() {
        val tv = Tv()
        val client = tv.client()
        assertEquals("pin|/suche|Geheime Sucheä", client.call("/suche", "Geheime Sucheä").text)
        val big = ByteArray(300_000).also { SecureRandom().nextBytes(it) }
        assertArrayEquals("pin|/groß|".toByteArray() + big, client.call("/groß", big).bytes)
        assertEquals(404, client.call("/fehlt").code)
        assertEquals("nur einmal verbunden", 1, tv.hellos)
        for (bytes in tv.wire) for (secret in listOf("471100", "Geheim", "/suche", "nichts da")) assertFalse(secret, bytes.has(secret))
    }

    @Test
    fun wrongPinIsRefusedAndCounted() {
        val tv = Tv()
        assertThrows(LocalLink.WrongSecret::class.java) { tv.client("471101").call("/info") }
        assertEquals(listOf("pin"), tv.failures)
        // Danach geht es mit der richtigen weiter.
        assertEquals(200, tv.client().call("/info").code)
    }

    /** Ein untergeschobener Fernseher kennt die PIN nicht: Das Handy merkt es, ehe es etwas schickt. */
    @Test
    fun fakeTvIsNoticed() {
        val tv = Tv()
        tv.tamper = { path, b -> if (path == LocalLink.PROOF) "AAAA".toByteArray() else b }
        assertThrows(LocalLink.WrongSecret::class.java) { tv.client().call("/sync", "privat") }
        assertEquals("nichts gesendet", 2, tv.wire.size / 2)
        val zero = Tv()
        // B = 0 oder Vielfaches von N ließe das Geheimnis erraten.
        zero.tamper = { path, b -> if (path == LocalLink.HELLO) (String(b).substringBeforeLast('.') + ".AAAA").toByteArray() else b }
        assertThrows(IOException::class.java) { zero.client().call("/sync") }
        assertEquals(400, Tv().send(LocalLink.HELLO, "pin.AAAA".toByteArray()).code)
    }

    @Test
    fun changedAndRepeatedMessagesAreRefused() {
        val tv = Tv()
        val client = tv.client()
        client.call("/key?k=ok")
        val frame = tv.wire[tv.wire.size - 2]
        assertEquals("noch einmal dieselbe Taste", LocalLink.EXPIRED, tv.send(LocalLink.DATA, frame).code)
        for (at in listOf(0, 20, 26, frame.size - 1)) {
            val changed = frame.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertEquals("Stelle $at", LocalLink.EXPIRED, tv.send(LocalLink.DATA, changed).code)
        }
        assertEquals(LocalLink.EXPIRED, tv.send(LocalLink.DATA, ByteArray(3)).code)
        // Veränderte Antwort
        tv.tamper = { path, b -> if (path == LocalLink.DATA) b.copyOf().also { it[9] = (it[9].toInt() xor 1).toByte() } else b }
        assertThrows(IOException::class.java) { client.call("/info") }
        // Antwort auf eine andere Anfrage
        var old: ByteArray? = null
        tv.tamper = { path, b -> if (path == LocalLink.DATA) old ?: b.also { old = it } else b }
        client.call("/info")
        assertThrows(IOException::class.java) { client.call("/info") }
    }

    /** Ein Beweis gilt nur für einen Anlauf: Raten geht nicht mehrfach auf dieselbe Rechnung. */
    @Test
    fun oneGuessPerHandshake() {
        val tv = Tv()
        assertThrows(LocalLink.WrongSecret::class.java) { tv.client("000000").call("/info") }
        val proof = tv.wire[2]
        assertEquals(LocalLink.EXPIRED, tv.send(LocalLink.PROOF, proof).code)
    }

    @Test
    fun reconnectsAfterRestartOfTheTv() {
        val tv = Tv()
        val client = tv.client()
        client.call("/info")
        tv.server = tv.newServer()
        assertEquals(200, client.call("/info").code)
        assertEquals(2, tv.hellos)
        // Neue PIN: Die alte Verbindung endet, die alte PIN gilt nicht mehr.
        tv.pin = "123456"
        tv.server.forget()
        assertThrows(LocalLink.WrongSecret::class.java) { client.call("/info") }
    }

    @Test
    fun pairedDeviceNeedsNoPinAnyMore() {
        val tv = Tv()
        val (id, key) = LocalLink.Devices.parse(tv.client().call("/pair", "Mein\tHandy\n").text)!!
        assertEquals(listOf("MeinHandy"), tv.devices.names)
        assertFalse("PIN liegt nirgends", "471100" in tv.saved)
        tv.pin = "999999"
        tv.server = tv.newServer()
        val device = LocalLink.Client(id, key, tv::send)
        assertEquals("$id|/info|", device.call("/info").text)
        // Zwei Handys desselben Modells heißen gleich: Beide bleiben gekoppelt, statt sich abwechselnd zu trennen.
        val again = LocalLink.Devices.parse(tv.devices.add("MeinHandy"))!!
        tv.devices.add("PC")
        assertEquals(listOf("MeinHandy (2×)", "PC"), tv.devices.names)
        assertEquals("$id|/info|", device.call("/info").text)
        // Immer wieder neu gekoppelt: sammelt sich trotzdem nicht an, das älteste fällt weg.
        repeat(2) { tv.devices.add("MeinHandy") }
        assertEquals(listOf("PC", "MeinHandy (3×)"), tv.devices.names)
        assertNull(tv.devices.secret(id))
        assertArrayEquals(again.second, tv.devices.secret(again.first))
        tv.server.forget()
        assertThrows(LocalLink.NotPaired::class.java) { device.call("/info") }
        repeat(30) { tv.devices.add("Gerät $it") }
        assertEquals(12, tv.devices.names.size)
        tv.devices.clear()
        assertTrue(tv.devices.names.isEmpty())
        assertNull(LocalLink.Devices.parse("ok"))
    }

    @Test
    fun oldAppsAreToldToUpdate() {
        val tv = Tv()
        assertEquals(LocalLink.OLD, tv.send("/s", "salz.iv.daten".toByteArray()).code)
        // Neue App, alter Fernseher
        val client = LocalLink.Client(LocalLink.PIN, "1234".toByteArray()) { _, _ -> LocalLink.Answer(403, "PIN falsch") }
        assertTrue(assertThrows(IOException::class.java) { client.call("/info") }.message!!.contains("aktualisieren"))
    }

    @Test
    fun pageHoldsNothingPrivateAndOnlyItsOwnScriptRuns() = runBlocking {
        val tv = Tv()
        val page = LinkPage.html("Titel", "", "<p>x</p>", "Dna.call('/info')")
        val endpoint = LinkEndpoint(tv.server, page, "Dna.call('/info')") { LocalLink.Answer(200, "") }
        val reply = endpoint.answer("GET", "/", ByteArray(0)) {}
        val html = reply.bytes.toString(Charsets.UTF_8)
        assertFalse("471100" in html)
        val script = html.substringAfter("<script>").substringBeforeLast("</script>")
        val hash = java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(script.toByteArray()))
        assertTrue(reply.headers.getValue("Content-Security-Policy").contains("script-src 'sha256-$hash'"))
        // Kein zweites Skript-Ende mitten im Skript, sonst bräche die Seite dort ab.
        assertFalse("</" in script)
        for (path in listOf("/471100", "/471100/key?k=ok", "/info", "/report")) assertEquals(path, 404, endpoint.answer("GET", path, ByteArray(0)) {}.code)
        assertEquals(404, endpoint.answer("POST", "/471100/play", ByteArray(0)) {}.code)
    }

    /** Das Skript der Browser-Seite spricht mit derselben Gegenstelle wie die App. */
    @Test
    fun browserScriptSpeaksTheSameLanguage() {
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            val scope = cx.initStandardObjects()
            cx.evaluateString(scope, LinkPage.crypto, "seite", 1, null)
            fun js(code: String): Any? = cx.evaluateString(scope, code, "test", 1, null)
            fun bytes(b: ByteArray): Scriptable =
                cx.newObject(scope, "Uint8Array", arrayOf(cx.newArray(scope, b.map { (it.toInt() and 0xFF) as Any }.toTypedArray())))
            fun back(o: Any?): ByteArray = Context.toString((js("(function(b){return DnaLink.b64(b)})") as Function).call(cx, scope, scope, arrayOf(o)))
                .let { java.util.Base64.getUrlDecoder().decode(it) }
            fun fn(name: String) = js(name) as Function
            fun Scriptable.get(name: String): Any? = get(name, this)
            fun Scriptable.run(name: String, vararg args: Any?): Any? = (get(name) as Function).call(cx, scope, this, arrayOf(*args))

            for (n in listOf(0, 1, 55, 56, 63, 64, 65, 119, 120, 1000)) {
                val data = ByteArray(n) { (it * 7 + n).toByte() }
                assertArrayEquals("SHA $n", java.security.MessageDigest.getInstance("SHA-256").digest(data), back(fn("DnaLink.sha").call(cx, scope, scope, arrayOf(bytes(data)))))
            }
            val random = SecureRandom()
            val rnd = object : org.mozilla.javascript.BaseFunction() {
                override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<Any?>): Any =
                    bytes(ByteArray(Context.toNumber(args[0]).toInt()).also(random::nextBytes))
            }
            val tv = Tv()
            fun connect(pin: String): Pair<Scriptable, LocalLink.Answer> {
                val start = fn("DnaLink.begin").call(cx, scope, scope, arrayOf("pin", bytes(pin.toByteArray()), rnd)) as Scriptable
                val hello = tv.send(LocalLink.HELLO, Context.toString(start.get("hello")).toByteArray())
                assertEquals(200, hello.code)
                val link = start.run("answer", hello.text) as Scriptable
                return link to tv.send(LocalLink.PROOF, Context.toString(link.get("proof")).toByteArray())
            }
            repeat(3) {
                val (link, proof) = connect("471100")
                assertEquals(200, proof.code)
                assertEquals("Fernseher bewiesen", true, link.run("check", proof.text))
                assertEquals(false, link.run("check", "AAAA"))
                for (text in listOf("", "Käse 📺 & Brot", "x".repeat(5_000))) {
                    val message = link.run("seal", "/suche?q=ä", bytes(text.toByteArray())) as Scriptable
                    val raw = tv.send(LocalLink.DATA, back(message.get("frame")))
                    assertEquals(200, raw.code)
                    val answer = link.run("open", message.get("n"), bytes(raw.bytes)) as Scriptable
                    assertEquals(200, Context.toNumber(answer.get("code")).toInt())
                    assertEquals("pin|/suche?q=ä|$text", back(answer.get("bytes")).toString(Charsets.UTF_8))
                    val broken = raw.bytes.copyOf().also { it[10] = (it[10].toInt() xor 4).toByte() }
                    assertNull("verfälscht", link.run("open", message.get("n"), bytes(broken)))
                    assertNull("andere Nummer", link.run("open", 77, bytes(raw.bytes)))
                }
            }
            assertEquals(LocalLink.WRONG, connect("471109").second.code)
            assertNotNull(tv.failures.singleOrNull())
        } finally {
            Context.exit()
        }
    }
}
