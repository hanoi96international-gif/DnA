package de.ayutv.desktop.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.ayutv.data.setup.LinkEndpoint
import de.ayutv.data.setup.LinkPage
import de.ayutv.data.setup.LocalLink
import de.ayutv.desktop.data.Store
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.Window
import de.ayutv.desktop.input.RemoteButton
import de.ayutv.desktop.input.RemoteInput
import java.awt.event.KeyEvent
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.util.concurrent.Executors
import javax.swing.SwingUtilities

/**
 * Handy als Fernbedienung: kleine Webseite im Heimnetz (http://<PC>:8096), keine App nötig. Nur mit der PIN, und alles zwischen
 * Handy und PC ist verschlüsselt ([LocalLink]).
 * Tasten gehen direkt an das DnA-TV-Fenster (nicht an andere Programme), Sender lassen sich suchen und starten.
 */
class PhoneRemote(
    private val store: Store,
    private val input: RemoteInput,
    private val onPlay: (String) -> Unit,
    /** Text vom Handy (ganzer Inhalt des Eingabefelds) für das gerade ausgewählte Feld am PC; [submit] = Enter. */
    private val onText: (text: String, submit: Boolean) -> Unit = { _, _ -> },
) {
    private var server: HttpServer? = null
    @Volatile var window: Window? = null

    val running: Boolean get() = server != null

    /** Adresse für das Handy (null = aus oder kein Netz). */
    fun address(): String? {
        if (server == null) return null
        val ip = localAddress() ?: return null
        return "http://$ip:$PORT"
    }

    fun pin(): String = store.user.value.remotePin.takeIf { it.length >= 6 } ?: newPin()

    private val failures = java.util.concurrent.atomic.AtomicInteger()

    private fun newPin(): String {
        failures.set(0)
        val fresh = java.security.SecureRandom().nextInt(100_000, 1_000_000).toString()
        store.updateUser { it.copy(remotePin = fresh) }
        return fresh
    }

    @Synchronized
    fun start() {
        if (server != null) return
        val http = HttpServer.create(InetSocketAddress(PORT), 0)
        http.executor = Executors.newFixedThreadPool(2) { r -> Thread(r, "phone-remote").apply { isDaemon = true } }
        http.createContext("/") { exchange -> runCatching { handle(exchange) }.onFailure { exchange.close() } }
        http.start()
        server = http
    }

    @Synchronized
    fun stop() {
        server?.stop(0)
        server = null
    }

    private val link = LocalLink.Server(
        secret = { name -> if (name == LocalLink.PIN) pin().toByteArray() else null },
        // Durchprobieren lohnt nicht: Nach wenigen falschen Versuchen gilt eine neue PIN (wie auf dem Fire TV).
        failed = { if (failures.incrementAndGet() > MAX_FAILURES) newPin() },
    )
    private val endpoint = LinkEndpoint(link, LinkPage.html("DnA-TV Fernbedienung", STYLE, BODY, SCRIPT), SCRIPT) { request ->
        failures.set(0)
        dispatch(request)
    }

    private fun handle(exchange: HttpExchange) {
        // Nur Geräte aus dem eigenen Netz, auch wenn der PC noch an anderen Netzen hängt.
        val from = exchange.remoteAddress.address
        if (!from.isLoopbackAddress && !from.isSiteLocalAddress && !from.isLinkLocalAddress) return exchange.close()
        val length = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: 0
        if (length > MAX_BODY) return exchange.close()
        val body = exchange.requestBody.readNBytes(MAX_BODY)
        // Das Symbol der Seite fragt jeder Browser von selbst ab.
        val reply = if (exchange.requestURI.path == "/favicon.ico") LinkEndpoint.Reply(404, "text/plain", ByteArray(0))
            else runBlocking { endpoint.answer(exchange.requestMethod, exchange.requestURI.path, body) { delay(1_000) } }
        exchange.responseHeaders.add("Content-Type", reply.type)
        for ((name, value) in reply.headers) exchange.responseHeaders.add(name, value)
        exchange.sendResponseHeaders(reply.code, if (reply.bytes.isEmpty()) -1 else reply.bytes.size.toLong())
        if (reply.bytes.isEmpty()) exchange.close() else exchange.responseBody.use { it.write(reply.bytes) }
    }

    /** Eine (entschlüsselte) Anfrage der Seite. */
    private fun dispatch(request: LocalLink.Server.Request): LocalLink.Answer {
        val query = request.path.substringAfter('?', "").split('&').filter { '=' in it }
            .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val ok = LocalLink.Answer(200, "")
        when (request.path.substringBefore('?')) {
            "/key" -> {
                val name = query["k"]
                val button = BUTTONS[name]
                val code = KEYS[name]
                when {
                    // Tasten wie auf der Fire-TV-Fernbedienung gehen denselben Weg wie die echte Fernbedienung.
                    button != null -> input.tap(button)
                    code != null -> press(code)
                    else -> return LocalLink.Answer(400, "unbekannte Taste")
                }
                return ok
            }
            "/channels" -> {
                val q = query["q"].orEmpty().lowercase()
                val list = store.listedChannels().filter { q.isEmpty() || it.name.lowercase().contains(q) }.take(60)
                return LocalLink.Answer(200, JsonArray(list.map { c -> buildJsonObject { put("key", c.key); put("name", c.name); put("group", c.group) } }).toString())
            }
            "/text" -> {
                val text = query["t"].orEmpty().take(200)
                val submit = query["enter"] == "1"
                SwingUtilities.invokeLater { onText(text, submit) }
                return ok
            }
            "/play" -> {
                val key = query["key"] ?: return LocalLink.Answer(400, "kein Sender")
                SwingUtilities.invokeLater { window?.toFront(); onPlay(key) }
                return ok
            }
            else -> return LocalLink.Answer(404, "")
        }
    }

    /** Taste an das DnA-TV-Fenster schicken (gedrückt und losgelassen). */
    private fun press(code: Int) = SwingUtilities.invokeLater {
        val w = window ?: return@invokeLater
        val target = w.mostRecentFocusOwner ?: w
        val now = System.currentTimeMillis()
        target.dispatchEvent(KeyEvent(target, KeyEvent.KEY_PRESSED, now, 0, code, KeyEvent.CHAR_UNDEFINED))
        target.dispatchEvent(KeyEvent(target, KeyEvent.KEY_RELEASED, now + 30, 0, code, KeyEvent.CHAR_UNDEFINED))
    }

    companion object {
        const val PORT = 8096
        /** So viele falsche PINs hintereinander, dann gilt eine neue. */
        const val MAX_FAILURES = 5
        private const val MAX_BODY = 64 * 1024

        private val BUTTONS = mapOf(
            "up" to RemoteButton.UP, "down" to RemoteButton.DOWN, "left" to RemoteButton.LEFT, "right" to RemoteButton.RIGHT,
            "ok" to RemoteButton.OK, "back" to RemoteButton.BACK, "home" to RemoteButton.HOME, "menu" to RemoteButton.MENU,
            "play" to RemoteButton.PLAY_PAUSE, "rew" to RemoteButton.REWIND, "ff" to RemoteButton.FAST_FORWARD,
            "chup" to RemoteButton.CHANNEL_UP, "chdown" to RemoteButton.CHANNEL_DOWN, "info" to RemoteButton.INFO,
            "next" to RemoteButton.NEXT,
        )

        /** Was es auf der Fire-TV-Fernbedienung nicht gibt: als PC-Taste. */
        private val KEYS = mapOf(
            "volup" to KeyEvent.VK_PLUS, "voldown" to KeyEvent.VK_MINUS, "mute" to KeyEvent.VK_M,
            "full" to KeyEvent.VK_F11, "subs" to KeyEvent.VK_L, "audio" to KeyEvent.VK_T,
        )

        /** Adresse des PCs im Heimnetz (192.168.x bevorzugt). */
        fun localAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { it.hostAddress }
                .sortedBy { if (it.startsWith("192.168.")) 0 else 1 }
                .firstOrNull()
        }.getOrNull()

        private const val STYLE = """
:root{color-scheme:dark}body{margin:0;background:#0B0F14;color:#F2F5F8;font:16px system-ui,sans-serif;padding:16px;max-width:440px;margin:auto}
h1{font-size:20px;margin:4px 0 14px}.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:10px}
button{background:#1E2631;color:#F2F5F8;border:0;border-radius:14px;font-size:20px;padding:18px 0;touch-action:manipulation}
button:active{background:#235F8E}.ok{background:#235F8E;font-weight:600}.row{display:grid;grid-template-columns:repeat(4,1fr);gap:10px;margin-top:10px}
.small{font-size:15px}input{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #1E2631;background:#151B23;color:#F2F5F8;font-size:16px;margin-top:18px}
li{list-style:none;padding:12px;border-bottom:1px solid #1E2631}ul{padding:0;margin:6px 0}li small{color:#9AA7B4;display:block}
"""

        private const val BODY = """
<h1>DnA-TV Fernbedienung</h1>
<div class="grid">
<button class="small" data-k=back>↩ Zurück</button><button class="small" data-k=home>⌂ Home</button><button class="small" data-k=menu>☰ Menü</button>
<span></span><button data-k=up>▲</button><span></span>
<button data-k=left>◀</button><button class="ok" data-k=ok>OK</button><button data-k=right>▶</button>
<button class="small" data-k=chup>Sender +</button><button data-k=down>▼</button><button class="small" data-k=chdown>Sender −</button>
</div>
<div class="row">
<button data-k=rew>⏪</button><button data-k=play>⏯</button><button data-k=ff>⏩</button><button class="small" data-k=info>Info</button>
</div>
<div class="row"><button data-k=voldown>🔉</button><button data-k=volup>🔊</button><button data-k=mute>🔇</button><button class="small" data-k=full>⛶</button>
</div>
<div class="row">
<button class="small" data-k=subs>UT</button><button class="small" data-k=audio>Ton</button><button class="small" data-k=next>⏭</button><span></span>
</div>
<input id="q" placeholder="Text eingeben / suchen …" enterkeyhint="search" autocomplete="off">
<p id="m" style="color:#9AA7B4;font-size:13px;margin:6px 2px">Erscheint am PC im ausgewählten Feld (sonst in der Suche). Darunter: passende Sender zum Antippen.</p>
<ul id="list"></ul>
"""

        private const val SCRIPT = """
(function(){
var q=document.getElementById('q'),list=document.getElementById('list'),typing,searching;
function say(e){document.getElementById('m').textContent=e.message}
function call(path){return Dna.call(path).catch(say)}
function send(enter){clearTimeout(typing);call('/text?t='+encodeURIComponent(q.value)+(enter?'&enter=1':''))}
document.querySelectorAll('button[data-k]').forEach(function(b){b.addEventListener('click',function(){
  call('/key?k='+b.dataset.k);if(navigator.vibrate)navigator.vibrate(15)
})});
function find(){call('/channels?q='+encodeURIComponent(q.value)).then(function(a){
  if(!a)return;list.textContent='';JSON.parse(Dna.text(a)).forEach(function(c){
    var li=document.createElement('li'),g=document.createElement('small');li.textContent=c.name;g.textContent=c.group;li.appendChild(g);
    li.addEventListener('click',function(){call('/play?key='+encodeURIComponent(c.key))});list.appendChild(li)
  })
})}
q.addEventListener('input',function(){
  clearTimeout(typing);typing=setTimeout(function(){send(false)},120);clearTimeout(searching);searching=setTimeout(find,250)
});
q.addEventListener('keydown',function(e){if(e.key==='Enter'){send(true);q.blur()}});
Dna.call('/channels?q=%20').catch(say)
})();
"""
    }
}
