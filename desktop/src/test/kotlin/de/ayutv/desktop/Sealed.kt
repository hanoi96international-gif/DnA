package de.ayutv.desktop

import de.ayutv.data.security.SealedStore
import de.ayutv.data.setup.LinkEndpoint
import de.ayutv.data.setup.LocalLink
import de.ayutv.desktop.data.WindowsVault
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress

/** Inhalt einer verschlüsselten Datei der App (auch der Kopien daneben). */
fun File.opened(): String = SealedStore.files.seal.open(WindowsVault.logicalName(name), readBytes())!!.toString(Charsets.UTF_8)

/** [text] so ablegen, wie es die App selbst täte. */
fun File.sealWith(text: String) = writeBytes(SealedStore.files.seal.seal(WindowsVault.logicalName(name), text.toByteArray()))

/** Nachgebauter Fire TV mit PIN und gekoppelten Geräten; [wire] merkt sich alles, was über das Netz ging. */
class FakeFireTv(var pin: String = "471100", val answer: (LocalLink.Server.Request) -> LocalLink.Answer) : AutoCloseable {
    private var saved = ""
    val devices = LocalLink.Devices({ saved }, { saved = it })
    val wire = StringBuilder()
    private val link = LocalLink.Server({ if (it == LocalLink.PIN) pin.toByteArray() else devices.secret(it) }, {})
    private val endpoint = LinkEndpoint(link, "<html></html>", "") { r -> if (r.path == "/pair") LocalLink.Answer(200, devices.add(r.text)) else answer(r) }
    private val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val port: Int get() = server.address.port

    init {
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes()
            val reply = runBlocking { endpoint.answer(ex.requestMethod, ex.requestURI.path, body) {} }
            synchronized(wire) { wire.append(ex.requestURI).append(String(body, Charsets.ISO_8859_1)).append(String(reply.bytes, Charsets.ISO_8859_1)) }
            ex.sendResponseHeaders(reply.code, if (reply.bytes.isEmpty()) -1 else reply.bytes.size.toLong())
            ex.responseBody.use { if (reply.bytes.isNotEmpty()) it.write(reply.bytes) }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}
