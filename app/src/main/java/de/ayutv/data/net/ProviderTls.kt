package de.ayutv.data.net

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/**
 * HTTPS zum IPTV-Anbieter, wo er es kann. Fast alle Playlists nennen „http://“-Adressen: Benutzername, Passwort und jeder
 * angesehene Sender gehen dann lesbar über die Leitung – für den Internetanbieter, im WLAN und für den Betreiber des Proxys.
 * Viele Server beherrschen HTTPS trotzdem. Das findet die App selbst heraus und nimmt dann diesen Weg.
 *
 * Ablauf je Server (Name und Port aus der Playlist):
 * 1. Verbindungsprobe auf den üblichen Ports, ohne Zugangsdaten ([probe]).
 * 2. Die nächste echte Anfrage geht über HTTPS. Kommt eine brauchbare Antwort, bleibt es dabei; kommt keine, wird dieselbe
 *    Anfrage sofort wie bisher gestellt und HTTPS erst am nächsten Tag wieder versucht. Listen und Videos werden getrennt
 *    beurteilt: Mancher Anbieter liefert nur die Listen über HTTPS.
 * 3. Leitet der Anbieter auf einen anderen Server um (Lastverteiler), gilt für den dasselbe ([redirects]).
 *
 * Zertifikate: Ein gültiges ist Pflicht für alle Dienste der App. Nur Server, die sonst gar nicht verschlüsselt würden, dürfen
 * ein selbst ausgestelltes haben. Dessen Schlüssel merkt sich die App; ein anderer fällt danach auf ([Trust]). Das schützt nicht so
 * gut wie ein gültiges Zertifikat, aber immer besser als Klartext.
 *
 * [onlyEncrypted]: Unverschlüsselt geht gar nichts mehr hinaus, es sei denn, der Weg selbst ist es ([pathEncrypted]: VPN-Tunnel).
 */
object ProviderTls : Interceptor {
    /** Merkt sich das Gelernte über einen Neustart hinweg (verschlüsselt abgelegt). */
    interface Memory {
        fun all(): Map<String, String>
        fun put(key: String, value: String?)
    }

    /** [port] mit TLS; [pin] = Schlüssel eines selbst ausgestellten Zertifikats, null = gültiges. */
    data class Tls(val port: Int, val pin: String?)

    @Volatile var onlyEncrypted = false
    /** Ist der Weg ohnehin verschlüsselt (VPN-Tunnel, HTTPS-Proxy)? */
    @Volatile var pathEncrypted: () -> Boolean = { false }

    @Volatile private var memory: Memory? = null
    private val found = ConcurrentHashMap<String, Tls>()
    /** Server → bis wann HTTPS nicht versucht wird. Schlüssel: „server:port“ (keine Verbindung) oder „server:port art“ (keine brauchbare Antwort). */
    private val refused = ConcurrentHashMap<String, Long>()
    private val proven: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val failures = ConcurrentHashMap<String, Int>()
    /** Probe ohne Erfolg. Ob der Server kein HTTPS kann oder nur gerade kein Netz da ist, zeigt erst die nächste Antwort. */
    private val noTls: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hints = ConcurrentHashMap<String, Int>()
    private val probing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val background by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "ProviderTls").apply { isDaemon = true } } }
    @Volatile private var client: OkHttpClient? = null

    /** Versuch einer Anfrage: Welche noch unbestätigten HTTPS-Wege hat sie benutzt? */
    private class Attempt { val used: MutableSet<String> = ConcurrentHashMap.newKeySet() }

    /** Einmal beim Start: [http] (über ihn läuft auch die Probe, also über Proxy und Tunnel) und das Gemerkte. */
    fun start(http: OkHttpClient, memory: Memory) {
        client = http
        this.memory = memory
        for ((key, value) in runCatching { memory.all() }.getOrDefault(emptyMap())) {
            val parts = value.split(' ')
            when (parts[0]) {
                "tls" -> parts.getOrNull(1)?.toIntOrNull()?.let { found[key] = Tls(it, parts.getOrNull(2)) }
                "ok" -> proven += key
                "nein" -> parts.getOrNull(1)?.toLongOrNull()?.let { refused[key] = it }
            }
        }
    }

    /** Der Anbieter nennt seinen HTTPS-Port selbst (Anmeldung bei Xtream). */
    fun hint(url: String, port: Int?) {
        val key = keyOf(url) ?: return
        if (port != null && port in 1..65535 && hints.put(key, port) != port && !found.containsKey(key)) {
            // Die Probe kannte ihn noch nicht: gleich noch einmal.
            refused.remove(key)
            noTls -= key
            later(key)
        }
    }

    /** Server neuer Playlists schon einmal prüfen, damit gleich die erste Anmeldung verschlüsselt ist. Wartet höchstens einige Sekunden. */
    fun learn(url: String) {
        val key = keyOf(url) ?: return
        if (!found.containsKey(key) && !isRefused(key)) probe(key)
    }

    /** Alles vergessen und neu prüfen (Einstellungen: „Verbindung zum Anbieter“). */
    fun forget() {
        val keys = found.keys + refused.keys + proven
        found.clear(); refused.clear(); proven.clear(); failures.clear(); noTls.clear()
        for (key in keys) memory?.put(key, null)
    }

    enum class State(val label: String) {
        ENCRYPTED("verschlüsselt (HTTPS)"),
        SELF_SIGNED("verschlüsselt (HTTPS, eigenes Zertifikat des Anbieters)"),
        LISTS_ONLY("nur Listen verschlüsselt, Videos nicht"),
        PLAIN("unverschlüsselt, der Anbieter kann kein HTTPS"),
        UNKNOWN("noch nicht geprüft"),
    }

    /** Wie die App gerade mit dem Server von [url] spricht. */
    fun state(url: String): State {
        if (url.startsWith("https://", ignoreCase = true)) return State.ENCRYPTED
        val key = keyOf(url) ?: return State.UNKNOWN
        val tls = found[key] ?: return if (isRefused(key)) State.PLAIN else State.UNKNOWN
        return when {
            isRefused("$key $LIST") && isRefused("$key $MEDIA") -> State.PLAIN
            isRefused("$key $MEDIA") -> State.LISTS_ONLY
            tls.pin != null -> State.SELF_SIGNED
            else -> State.ENCRYPTED
        }
    }

    // ------------------------------------------------------------------ Anfragen

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (AppProxy.isLocal(request.url.host)) return chain.proceed(request)
        if (request.url.scheme == "http") {
            val key = keyOf(request.url)
            if (!found.containsKey(key) && !isRefused(key)) {
                // Listen (sie tragen die Zugangsdaten, und nach ihnen richtet sich alles Weitere) warten beim ersten Mal auf die Probe,
                // Videos und spätere Wiederholungen nie.
                if (kindOf(request.url) == LIST && !refused.containsKey(key)) probe(key) else later(key)
            }
        }
        var last: IOException? = null
        // Wege, die in dieser Anfrage nicht gingen. Geht es unverschlüsselt auch nicht, lag es nicht an ihnen.
        val blamed = LinkedHashSet<String>()
        fun acquit() = blamed.forEach { refused.remove(it); memory?.put(it, null) }
        repeat(MAX_TRIES) {
            val attempt = Attempt()
            val url = secure(request.url, attempt)
            if (!url.isHttps) refusePlain(url)
            val response = try {
                chain.proceed(request.newBuilder().url(url).tag(Attempt::class.java, attempt).build())
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                val fresh = attempt.used.filter { it !in proven }
                val retry = if (fresh.isNotEmpty()) { fresh.forEach { refuse(it, DAY) }; blamed += fresh; true } else failedAgain(attempt.used)
                if (!retry) {
                    acquit()
                    noTls -= keyOf(request.url)
                    throw e
                }
                last = e
                return@repeat
            }
            // Der Server ist da, nur eben ohne HTTPS.
            if (!url.isHttps && noTls.remove(keyOf(url))) refuse(keyOf(url), DAY)
            val fresh = attempt.used.filter { it !in proven }
            if (fresh.isEmpty() || usable(response, kindOf(request.url))) {
                attempt.used.forEach { failures.remove(it) }
                fresh.forEach(::prove)
                if (blamed.isNotEmpty() && response.code !in 200..399) acquit()
                return response
            }
            response.close()
            fresh.forEach { refuse(it, DAY) }
            blamed += fresh
        }
        throw last ?: IOException("Keine brauchbare Antwort vom Server")
    }

    /**
     * Netzwerk-Interceptor: Umleitungen auf „http://“ gehen ebenfalls auf HTTPS, sobald der Zielserver es kann. Hier ist auch die
     * letzte Kontrolle, bevor etwas gesendet wird.
     */
    val redirects = Interceptor { chain ->
        val request = chain.request()
        if (!request.isHttps && !AppProxy.isLocal(request.url.host)) refusePlain(request.url)
        val response = chain.proceed(request)
        val target = if (response.isRedirect) response.header("Location")?.let(request.url::resolve) else null
        if (target == null || target.isHttps || AppProxy.isLocal(target.host)) return@Interceptor response
        val key = keyOf(target)
        if (!found.containsKey(key) && !isRefused(key)) later(key)
        val attempt = request.tag(Attempt::class.java) ?: return@Interceptor response
        val secure = secure(target, attempt)
        if (secure == target) response else response.newBuilder().header("Location", secure.toString()).build()
    }

    private fun refusePlain(url: HttpUrl) {
        if (onlyEncrypted && !pathEncrypted()) {
            throw IOException("${de.ayutv.data.Redaction.label(url.host)} kann kein HTTPS, und „Nur verschlüsselt“ ist an (Einstellungen → Netz & Daten)")
        }
    }

    private fun secure(url: HttpUrl, attempt: Attempt): HttpUrl {
        if (url.scheme != "http") return url
        val key = keyOf(url)
        val tls = found[key] ?: return url
        val use = "$key ${kindOf(url)}"
        if (isRefused(use)) return url
        attempt.used += use
        return url.newBuilder().scheme("https").port(tls.port).build()
    }

    /** Antwort des Anbieters selbst oder nur die Seite eines anderen Dienstes auf demselben Port? */
    private fun usable(response: Response, kind: String): Boolean {
        if (response.code !in 200..399) return false
        val html = response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)
        if (kind != LIST) return !html
        // Listen: Viele Server nennen auch JSON „text/html“, deshalb zählt der Anfang des Inhalts.
        val start = runCatching { response.peekBody(64).string() }.getOrDefault("").trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase()
        return start.isNotEmpty() && !start.startsWith("<!doctype") && !start.startsWith("<html")
    }

    /** Ein bestätigter Weg scheitert. Erst beim dritten Mal in Folge ist es nicht mehr das Netz: eine Stunde wie früher. */
    private fun failedAgain(used: Set<String>): Boolean {
        val broken = used.filter { failures.merge(it, 1, Int::plus)!! >= MAX_FAILURES }
        if (broken.isEmpty() || onlyEncrypted) return false
        broken.forEach { failures.remove(it); refuse(it, HOUR) }
        return true
    }

    private fun prove(use: String) {
        proven += use
        memory?.put(use, "ok")
    }

    private fun refuse(key: String, ms: Long) {
        val until = now() + ms
        refused[key] = until
        proven -= key
        memory?.put(key, "nein $until")
    }

    private fun isRefused(key: String): Boolean {
        return key in noTls || (refused[key] ?: return false) > now()
    }

    // ------------------------------------------------------------------ Probe

    private fun later(key: String) {
        if (client == null || !probing.add(key)) return
        background.execute { try { probe(key) } finally { probing -= key } }
    }

    /** TLS auf den üblichen Ports, ohne Zugangsdaten und ohne die Adresse des Senders. */
    private fun probe(key: String) = synchronized(this) {
        val http = client ?: return
        if (found.containsKey(key) || isRefused(key)) return
        val host = key.substringBeforeLast(':')
        val probe = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(false).retryOnConnectionFailure(false).build()
        val tried = HashSet<Int>()
        while (true) {
            // Nennt der Anbieter seinen Port erst, während die Probe schon läuft, kommt er gleich mit dran. Sonst gälte „kann kein HTTPS“
            // einen Tag lang, obwohl er es selbst gesagt hat.
            val port = listOfNotNull(hints[key], 443, 8443).firstOrNull(tried::add)
            if (port == null) {
                noTls += key
                if (hints[key].let { it == null || it in tried }) return
                noTls -= key
                continue
            }
            Trust.learning[host] = ""
            val pin = try {
                probe.newCall(Request.Builder().url(HttpUrl.Builder().scheme("https").host(host).port(port).build()).head().build()).execute().close()
                Trust.learning[host].orEmpty()
            } catch (_: IOException) {
                continue
            } finally {
                Trust.learning.remove(host)
            }
            val tls = Tls(port, pin.ifEmpty { null })
            found[key] = tls
            memory?.put(key, "tls $port" + (tls.pin?.let { " $it" } ?: ""))
            return
        }
    }

    // ------------------------------------------------------------------ Zertifikate

    /** Prüfung wie im System; nur für Server mit gemerktem eigenem Zertifikat gilt dessen Schlüssel. */
    object Trust : X509ExtendedTrustManager(), HostnameVerifier {
        /** Server, die gerade geprüft werden → Schlüssel ihres Zertifikats, falls es nicht gültig ist. */
        internal val learning = ConcurrentHashMap<String, String>()

        private val system: X509ExtendedTrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()

        val factory: javax.net.ssl.SSLSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@Trust), null) }.socketFactory

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) =
            check((socket as? SSLSocket)?.handshakeSession?.peerHost, chain) { system.checkServerTrusted(chain, authType, socket) }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) =
            check(engine.handshakeSession?.peerHost, chain) { system.checkServerTrusted(chain, authType, engine) }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = system.checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = system.checkClientTrusted(chain, authType, socket)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = system.checkClientTrusted(chain, authType, engine)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

        private fun check(host: String?, chain: Array<X509Certificate>, ask: () -> Unit) {
            try {
                ask()
            } catch (e: CertificateException) {
                if (host == null || !accepts(host, chain.first())) throw e
            }
        }

        override fun verify(host: String, session: javax.net.ssl.SSLSession): Boolean {
            if (okhttp3.internal.tls.OkHostnameVerifier.verify(host, session)) return true
            val certificate = runCatching { session.peerCertificates.first() as X509Certificate }.getOrNull() ?: return false
            return accepts(host, certificate)
        }

        private fun accepts(name: String, certificate: X509Certificate): Boolean {
            val host = name.lowercase()
            val pin = fingerprint(certificate)
            if (learning.computeIfPresent(host) { _, _ -> pin } != null) return true
            val known = found.entries.filter { it.key.substringBeforeLast(':') == host && it.value.pin != null }
            if (known.isEmpty()) return false
            if (known.any { it.value.pin == pin }) return true
            // Neues eigenes Zertifikat. Wer nur verschlüsselt verbinden will, soll das merken; sonst wäre der Ausweg Klartext, also neu merken.
            if (onlyEncrypted) return false
            for ((key, tls) in known) {
                found[key] = tls.copy(pin = pin)
                memory?.put(key, "tls ${tls.port} $pin")
            }
            return true
        }

        private fun fingerprint(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded).joinToString("") { "%02x".format(it) }
    }

    /** In einen Client einbauen: Umleitungen, Zertifikate und die Anfragen selbst. */
    fun OkHttpClient.Builder.withProviderTls(): OkHttpClient.Builder =
        sslSocketFactory(Trust.factory, Trust).hostnameVerifier(Trust).addInterceptor(this@ProviderTls).addNetworkInterceptor(redirects)

    private fun now() = System.currentTimeMillis()
    private fun keyOf(url: HttpUrl) = "${url.host.lowercase()}:${url.port}"
    private fun keyOf(url: String): String? {
        val text = url.trim()
        if (!text.startsWith("http://", ignoreCase = true)) return null
        return okhttp3.HttpUrl.Companion.run { text.toHttpUrlOrNull() }?.takeIf { !AppProxy.isLocal(it.host) }?.let(::keyOf)
    }

    /** Listen und Anmeldung (player_api.php, get.php, xmltv.php) oder alles andere (Videos, Bilder). */
    private fun kindOf(url: HttpUrl): String = if (url.encodedPath.endsWith(".php", ignoreCase = true)) LIST else MEDIA

    private const val LIST = "liste"
    private const val MEDIA = "video"
    private const val MAX_TRIES = 4
    private const val MAX_FAILURES = 3
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
}
