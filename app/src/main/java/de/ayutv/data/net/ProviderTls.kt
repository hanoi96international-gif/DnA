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
 *    Anfrage sofort wie bisher gestellt und HTTPS erst am nächsten Tag wieder versucht. Listen, Bilder und Videos werden getrennt
 *    beurteilt: Mancher Anbieter liefert nur die Listen über HTTPS. Bleibt auf einem bewährten Weg ein Video aus, zeigt der Vergleich
 *    ohne HTTPS, woran es liegt ([mayCompare]).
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
    /** So lange ohne Antwort, dass es beim Wegschalten nicht nur Ungeduld war. Für Tests kürzer. */
    @Volatile internal var silentMs = 4_000L
    /** Ist der Weg ohnehin verschlüsselt (VPN-Tunnel, HTTPS-Proxy)? */
    @Volatile var pathEncrypted: () -> Boolean = { false }

    @Volatile private var memory: Memory? = null
    private val found = ConcurrentHashMap<String, Tls>()
    /** Server → bis wann HTTPS nicht versucht wird. Schlüssel: „server:port“ (keine Verbindung) oder „server:port art“ (keine brauchbare Antwort). */
    private val refused = ConcurrentHashMap<String, Long>()
    /** Wege, auf denen schon etwas Brauchbares kam. true: nachweislich ein Video – dann ist ein Nein des Servers ein echtes Nein. */
    private val proven = ConcurrentHashMap<String, Boolean>()
    private val failures = ConcurrentHashMap<String, Int>()
    /** Wege, auf denen mehrmals nichts kam, bis der Nutzer wegschaltete: Die nächste Anfrage vergleicht. */
    private val doubted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Vergleiche ohne HTTPS, die nichts brachten, je Weg, siehe [mayCompare]. */
    private val vain = ConcurrentHashMap<String, Vain>()
    private class Vain { val since = System.currentTimeMillis(); val paths: MutableSet<String> = ConcurrentHashMap.newKeySet() }
    /** Probe ohne Erfolg. Ob der Server kein HTTPS kann oder nur gerade kein Netz da ist, zeigt erst die nächste Antwort. */
    private val noTls: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hints = ConcurrentHashMap<String, Int>()
    private val probing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val background by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "ProviderTls").apply { isDaemon = true } } }
    @Volatile private var client: OkHttpClient? = null

    /** Versuch einer Anfrage: Welche HTTPS-Wege hat sie benutzt, und welche zum Vergleich ausgelassen? */
    private class Attempt(val path: String) {
        val used: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val skipped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /** Einmal beim Start: [http] (über ihn läuft auch die Probe, also über Proxy und Tunnel) und das Gemerkte. */
    fun start(http: OkHttpClient, memory: Memory) {
        client = http
        this.memory = memory
        for ((key, value) in runCatching { memory.all() }.getOrDefault(emptyMap())) {
            val parts = value.split(' ')
            when (parts[0]) {
                "tls" -> parts.getOrNull(1)?.toIntOrNull()?.let { found[key] = Tls(it, parts.getOrNull(2)) }
                "ok" -> proven[key] = parts.getOrNull(1) == MEDIA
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
        val keys = found.keys + refused.keys + proven.keys
        found.clear(); refused.clear(); proven.clear(); failures.clear(); noTls.clear(); doubted.clear(); vain.clear()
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
        val kind = kindOf(request.url)
        val path = request.url.encodedPath
        var last: IOException? = null
        // Wege, die in dieser Anfrage nicht gingen, und wie bewährt sie bis dahin waren. Geht es unverschlüsselt auch nicht, lag es nicht an ihnen.
        val blamed = LinkedHashMap<String, Boolean?>()
        fun blame(ways: Collection<String>) = ways.forEach { way ->
            blamed[way] = proven[way]
            refuse(way, if (proven.containsKey(way)) HOUR else DAY)
        }
        fun acquit() {
            for ((way, before) in blamed) {
                refused.remove(way)
                if (before != null) prove(way, before) else memory?.put(way, null)
                vain.compute(way) { _, old -> old?.takeIf { now() - it.since < HOUR } ?: Vain() }!!.paths += path
            }
            blamed.clear()
        }
        repeat(MAX_TRIES) {
            val attempt = Attempt(path)
            val start = now()
            val url = secure(request.url, attempt)
            if (!url.isHttps) try {
                refusePlain(url)
            } catch (e: IOException) {
                // „Nur verschlüsselt“: Ob es am HTTPS lag, bleibt offen. Sonst hieße es nach einem Aussetzer einen Tag lang „kann kein HTTPS“.
                acquit()
                throw last ?: e
            }
            val response = try {
                chain.proceed(request.newBuilder().url(url).tag(Attempt::class.java, attempt).build())
            } catch (e: IOException) {
                val fresh = attempt.used.filterNot(proven::containsKey)
                if (chain.call().isCanceled()) {
                    acquit()
                    // Weggeschaltet, während HTTPS schwieg: Geschieht das mehrmals nacheinander, vergleicht die nächste Anfrage. Sonst liefe hier
                    // womöglich nie ein Sender an, denn bis zum Ende wartet niemand.
                    if (now() - start > silentMs && !AppProxy.gateClosed)
                        doubted += attempt.used.filter { failures.merge(it, 1, Int::plus)!! >= if (proven.containsKey(it)) MAX_FAILURES else 2 }
                    throw e
                }
                // Ist nur das VPN gerade weg, sagt das nichts über HTTPS.
                val broken = if (AppProxy.stoppedByGate(url.toString()) || AppProxy.gateClosed) emptyList() else fresh.ifEmpty { failedAgain(attempt.used, path) }
                if (broken.isEmpty()) {
                    acquit()
                    noTls -= keyOf(request.url)
                    throw e
                }
                blame(broken)
                last = e
                return@repeat
            }
            // Der Server ist da, nur eben ohne HTTPS.
            if (!url.isHttps && noTls.remove(keyOf(url))) refuse(keyOf(url), DAY)
            blame(attempt.skipped)
            val fresh = attempt.used.filterNot(proven::containsKey)
            val good = usable(response, kind)
            val broken = when {
                good || response.code in NO_VERDICT -> emptyList()
                fresh.isNotEmpty() -> fresh
                // Ob über diesen Weg überhaupt Videos kommen, ist noch offen (bis 0.75.0 galt schon ein Senderlogo als Beweis).
                kind == MEDIA -> attempt.used.filter { proven[it] == false && mayCompare(it, path) }
                else -> emptyList()
            }
            if (broken.isEmpty()) {
                attempt.used.forEach(failures::remove)
                if (!good) acquit()
                val type = response.header("Content-Type").orEmpty().lowercase()
                // Ein Bild ohne Endung in der Adresse beweist nichts über Videos.
                if (good && !(kind == MEDIA && type.startsWith("image/"))) {
                    val video = kind == MEDIA && VIDEO_TYPES.any(type::contains)
                    attempt.used.filter { proven[it].let { known -> known == null || video && !known } }.forEach { prove(it, video) }
                }
                return response
            }
            response.close()
            blame(broken)
        }
        acquit()
        throw last ?: IOException("Keine brauchbare Antwort vom Server")
    }

    /**
     * Über einen bewährten Weg kommt nichts. Gibt es den Sender nicht, oder liefert der Anbieter ihn nur ohne HTTPS? Das zeigt nur ein
     * Vergleich – je Sender einmal, und bringt er bei mehreren nichts, eine Stunde lang keiner mehr: Sonst ginge jede tote Adresse auch noch
     * lesbar hinaus.
     */
    private fun mayCompare(way: String, path: String): Boolean =
        !onlyEncrypted && vain[way]?.takeIf { now() - it.since < HOUR }?.let { path !in it.paths && it.paths.size < MAX_COMPARES } != false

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
        if (use in doubted && mayCompare(use, attempt.path)) {
            doubted -= use
            failures -= use
            attempt.skipped += use
            return url
        }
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

    /** Ein bestätigter Weg scheitert. Erst beim dritten Mal in Folge ist es vielleicht nicht mehr das Netz: eine Stunde wie früher, falls es so geht. */
    private fun failedAgain(used: Set<String>, path: String): List<String> =
        used.filter { failures.merge(it, 1, Int::plus)!! >= MAX_FAILURES && mayCompare(it, path) }.onEach(failures::remove)

    private fun prove(use: String, video: Boolean) {
        proven[use] = video
        memory?.put(use, if (video) "ok $MEDIA" else "ok")
    }

    private fun refuse(key: String, ms: Long) {
        val until = now() + ms
        refused[key] = until
        proven.remove(key)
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
                AppProxy.trying(host, port) { trial ->
                    try {
                        probe.newCall(Request.Builder().url(HttpUrl.Builder().scheme("https").host(host).port(port).build()).head().build()).execute().close()
                    } catch (e: IOException) {
                        // Ohne VPN, Netz oder Proxy sagt das nichts über den Server: beim nächsten Mal wieder fragen.
                        if (e is java.net.UnknownHostException || e is java.net.NoRouteToHostException || trial.wayBroken || AppProxy.gateClosed) return
                        throw e
                    }
                }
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

    /** Listen und Anmeldung (player_api.php, get.php, xmltv.php), Bilder oder alles andere (Videos). */
    private fun kindOf(url: HttpUrl): String = when (url.encodedPath.substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
        "php" -> LIST
        "png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "bmp" -> IMAGE
        else -> MEDIA
    }

    private const val LIST = "liste"
    private const val IMAGE = "bild"
    private const val MEDIA = "video"
    private val VIDEO_TYPES = listOf("video/", "audio/", "mpegurl", "octet-stream", "mp2t")
    /** Sagt nichts über den Weg: Anmeldung am Proxy, Stelle hinter dem Ende, zu viele Anfragen. */
    private val NO_VERDICT = setOf(407, 416, 429)
    private const val MAX_TRIES = 4
    private const val MAX_FAILURES = 3
    private const val MAX_COMPARES = 10
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
}
