package de.ayutv.data.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Verschlüsselte Namensauflösung (DNS über HTTPS): Bevor DnA-TV einen Server anspricht, fragt es dessen Adresse
 * verschlüsselt bei Cloudflare bzw. Google ab statt im Klartext beim Router bzw. Internetanbieter. Wer die Leitung
 * mitliest, sieht so nicht mehr, welche Server (IPTV-Anbieter, Untertitel, TV-Guide) DnA-TV anspricht.
 *
 * Gefragt wird direkt über die IP-Adresse des Dienstes (kein Henne-Ei-Problem). Antwortet keiner (gesperrt, kein
 * Internet), gilt wie bisher die normale Namensauflösung – es geht nie schlechter als vorher (danach höchstens 5 Minuten lang
 * gleich normal, damit nicht jeder Name erneut wartet; im Hintergrund sieht die App nach, ob es wieder geht). Mit „Nur verschlüsselt“
 * fragt sie nie offen ([mustEncrypt]): Bis 0.80.2 verriet sie auch dann den Namen des Anbieters, sobald kein Dienst antwortete. Ist ein VPN
 * verlangt, geht auch sie nur hindurch ([TunnelDns]). Abgelaufene Einträge gelten sofort weiter und werden im
 * Hintergrund erneuert, damit Umschalten nie auf eine Abfrage wartet. Namen im Heimnetz ([AppProxy.isHomeName]) fragt
 * DnA-TV wie bisher beim Router. Ergebnisse werden so lange gemerkt, wie der Dienst es erlaubt (höchstens eine Stunde).
 */
object SecureDns : Dns {
    /** Einstellung „Verschlüsselte Namensauflösung“ (Standard: an). */
    @Volatile var enabled = true
    /** Fragt die App verschlüsselt? „Nur verschlüsselt“ gilt auch für Namen, selbst wenn [enabled] aus ist. */
    val active: Boolean get() = enabled || ProviderTls.onlyEncrypted

    /** Der Name des VPN-Servers zählt nicht: Seine Adresse steht ohnehin auf jedem Paket, und ohne sie gäbe es gar kein VPN. */
    private fun mustEncrypt(hostname: String) = ProviderTls.onlyEncrypted && hostname != allowed

    /** Das Gerät selbst (Router, Internetanbieter), lesbar. Für Tests austauschbar. */
    @Volatile internal var plain: Dns = Dns.SYSTEM

    private data class Entry(val addresses: List<InetAddress>, val until: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    /** Name des VPN-Servers. */
    @Volatile internal var allowed: String? = null

    /** Zuletzt benutzter Weg, für Stream-Info und Fehlerbericht. */
    @Volatile var lastPath: String = "–"
        private set

    /** Für Tests austauschbar. */
    @Volatile internal var resolvers = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve",
        "https://1.0.0.1/dns-query",
        "https://8.8.4.4/resolve",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                chain.request().tag(String::class.java)?.let { AppProxy.checkGate(it, chain.connection()?.socket()) }
                chain.proceed(chain.request())
            }
            .build()
    }

    /** Alles außer dem Namen des VPN-Servers: nur durch das VPN, wenn eines verlangt ist. */
    private val guarded: OkHttpClient by lazy { client.newBuilder().socketFactory(AppProxy.sockets).build() }

    /** Seit wann kein Dienst antwortet (0: sie antworten). Dann wird die verschlüsselte Abfrage eine Weile übersprungen. */
    @Volatile private var downSince = 0L
    /** Wann frühestens wieder nachgesehen wird, ob einer antwortet. */
    @Volatile private var checkAt = 0L
    private val refreshing = ConcurrentHashMap.newKeySet<String>()
    private val refresher by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "SecureDns").apply { isDaemon = true } }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        // Ohne den Tunnel erfährt niemand, wonach die App sucht (nur der VPN-Server selbst darf vorher gesucht werden).
        if (hostname != allowed && !isLocal(hostname)) AppProxy.requireGate(hostname)
        val only = mustEncrypt(hostname)
        if (isLocal(hostname)) return Dns.SYSTEM.lookup(hostname)
        if (!enabled && !only && !inside(hostname)) return plain.lookup(hostname)
        val now = System.currentTimeMillis()
        val cached = cache[hostname]
        if (cached != null && cached.until > now) return cached.addresses
        // Abgelaufen, aber noch frisch genug: sofort die bekannte Adresse nehmen und im Hintergrund neu fragen.
        // So kostet das Umschalten nie eine Abfrage (Sender, Logos, TV-Guide).
        if (cached != null && now - cached.until < STALE_MS) {
            later(hostname) { resolve(hostname) }
            return cached.addresses
        }
        resolve(hostname)?.let { return it }
        // Inzwischen kann „Nur verschlüsselt“ angegangen sein.
        if (!only && !mustEncrypt(hostname)) return plain.lookup(hostname)
        // Eine alte Adresse stimmt meistens noch, und lesbar gefragt wird nie.
        if (cached != null) return cached.addresses
        throw java.net.UnknownHostException("$hostname: verschlüsselt keine Adresse gefunden, und offen fragt die App mit „Nur verschlüsselt“ nicht")
    }

    private fun later(hostname: String, ask: () -> Unit) {
        if (refreshing.add(hostname)) refresher.execute { try { runCatching(ask) } finally { refreshing.remove(hostname) } }
    }

    /** Darf nur durch das VPN gefragt werden? */
    private fun inside(hostname: String) = hostname != allowed && AppProxy.gate?.holds == true

    /** Abfragen und merken; null = das Gerät fragen (nie, wenn ein VPN verlangt ist). */
    private fun resolve(hostname: String): List<InetAddress>? {
        if (enabled || mustEncrypt(hostname)) encrypted(hostname)?.let { return it }
        // „Durchgehend“: Auch hinter dem VPN wäre die Frage lesbar.
        if (!inside(hostname) || ProviderTls.strict) return null
        // Bis hierher vergehen bis zu neun Sekunden, wenn gerade das VPN ausfällt.
        AppProxy.requireGate(hostname)
        val (addresses, ttl) = TunnelDns.lookup(hostname, AppProxy.gate?.nameServers.orEmpty())
        cache[hostname] = Entry(addresses, System.currentTimeMillis() + ttl.coerceIn(60, 3_600) * 1000L)
        lastPath = if (enabled) "durch das VPN (verschlüsselt nicht erreichbar)" else "durch das VPN"
        return addresses
    }

    private fun encrypted(hostname: String): List<InetAddress>? {
        val now = System.currentTimeMillis()
        // Antwortete zuletzt keiner (gesperrt, Netz ohne Internet), nicht bei jedem Namen erneut warten.
        val only = mustEncrypt(hostname)
        if (downSince != 0L && now - downSince in 0 until if (only) RETRY_MS else DOWN_MS) {
            // War nur das WLAN kurz weg, fragte die App sonst noch minutenlang lesbar.
            if (now >= checkAt) {
                checkAt = now + checkMs
                later(hostname) { ask(hostname) }
            }
            lastPath = if (only) NOT_ASKED else "normal (verschlüsselt nicht erreichbar)"
            return null
        }
        return ask(hostname)
    }

    private fun ask(hostname: String): List<InetAddress>? {
        var reached = false
        val only = mustEncrypt(hostname)
        // Nur eine IPv6-Adresse: Sonst sagte das erst die gewöhnliche Abfrage.
        search@ for (type in if (only) listOf("A", "AAAA") else listOf("A")) for (resolver in resolvers) {
            if (type != "A" && !reached) break@search
            val answer = runCatching { query(resolver, hostname, type) }.getOrNull() ?: continue
            reached = true
            downSince = 0
            // Den Namen gibt es nicht: Das wissen die anderen genauso.
            if (answer === NO_SUCH_NAME) break@search
            val (addresses, ttl) = answer
            if (addresses.isEmpty()) continue
            val resolved = addresses.map { InetAddress.getByAddress(hostname, InetAddress.getByName(it).address) }
            cache[hostname] = Entry(resolved, System.currentTimeMillis() + ttl.coerceIn(60, 3_600) * 1000L)
            lastPath = "verschlüsselt (${resolver.substringAfter("://").substringBefore('/')})"
            return resolved
        }
        // Kein Dienst erreichbar: 5 Minuten lang gleich normal fragen (mit „Nur verschlüsselt“: gleich wieder versuchen). Nur keine IPv4-Adresse:
        // einfach normal.
        if (!reached) {
            downSince = System.currentTimeMillis()
            checkAt = System.currentTimeMillis() + checkMs
        }
        lastPath = if (only) NOT_ASKED else if (reached) "normal (keine IPv4-Adresse verschlüsselt)" else "normal (verschlüsselt nicht erreichbar)"
        return null
    }

    private const val STALE_MS = 6 * 60 * 60 * 1000L
    private const val DOWN_MS = 5 * 60 * 1000L
    private const val RETRY_MS = 3_000L
    private const val NOT_ASKED = "verschlüsselt keine Antwort, offen nicht gefragt"
    /** Für Tests austauschbar. */
    @Volatile internal var checkMs = 30_000L

    private fun query(resolver: String, hostname: String, type: String): Pair<List<String>, Int>? {
        val url = "$resolver?name=${java.net.URLEncoder.encode(hostname, "UTF-8")}&type=$type"
        val request = Request.Builder().url(url).header("Accept", "application/dns-json").apply { if (hostname != allowed) tag(String::class.java, hostname) }.build()
        return (if (hostname == allowed) client else guarded).newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else parseAnswer(response.body.textUpTo(), type)
        }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Der Dienst hat geantwortet: Diesen Namen gibt es nicht. Früher galt er dann als „nicht erreichbar“, und alle Namen gingen fünf Minuten lang lesbar hinaus. */
    internal val NO_SUCH_NAME: Pair<List<String>, Int> = emptyList<String>() to 0

    /** JSON-Antwort (Cloudflare/Google): Adressen der Art [type] („A“: IPv4, „AAAA“: IPv6) und kürzeste Gültigkeit. null = keine Antwort dieses Dienstes. Öffentlich für Tests. */
    fun parseAnswer(body: String, type: String = "A"): Pair<List<String>, Int>? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        when (runCatching { root["Status"]?.jsonPrimitive?.intOrNull }.getOrNull()) {
            0 -> Unit
            3 -> return NO_SUCH_NAME
            null -> return null
            // Der Namensdienst dieses Servers ist gestört. Vielleicht weiß es ein anderer.
            else -> return emptyList<String>() to 0
        }
        val answers = (root["Answer"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { it["type"]?.jsonPrimitive?.intOrNull == if (type == "A") 1 else 28 }
        val addresses = answers.mapNotNull { it["data"]?.jsonPrimitive?.contentOrNull?.takeIf { ip -> if (type == "A") isIpv4(ip) else isIpv6(ip) } }
        val ttl = answers.mapNotNull { it["TTL"]?.jsonPrimitive?.intOrNull }.minOrNull() ?: 300
        return addresses to ttl
    }

    private fun isIpv4(text: String) = IPV4_TEXT.matches(text)

    /** Nur Zeichen einer Adresse: Sonst fragte [InetAddress.getByName] das Gerät. */
    private fun isIpv6(text: String) = text.count { it == ':' } >= 2 && text.all { it in "0123456789abcdefABCDEF:." }

    /** Namen im Heimnetz und IP-Adressen: nicht nach außen fragen. Öffentlich für Tests. */
    fun isLocal(hostname: String): Boolean = ':' in hostname || isIpv4(hostname) || AppProxy.isHomeName(hostname)
}

/**
 * Gewöhnliche Namensabfrage (RFC 1035), aber über eine Verbindung, die das VPN nicht verlassen kann. Android selbst fragte daran vorbei, wenn
 * das VPN keinen Namensdienst mitbringt oder gerade neu verbindet: Router und Internetanbieter sähen, welchen Server die App sucht.
 */
internal object TunnelDns {
    /** Falls das VPN keinen mitbringt. Auch sie werden nur durch das VPN gefragt. */
    private val PUBLIC = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(9, 9, 9, 9)).map(InetAddress::getByAddress)

    /** Für Tests austauschbar. */
    @Volatile internal var port = 53

    /** Die IPv4-Adressen von [host] und wie viele Sekunden sie gelten. */
    fun lookup(host: String, servers: List<InetAddress>): Pair<List<InetAddress>, Int> {
        var failure: Exception? = null
        for (server in (servers.filterIsInstance<java.net.Inet4Address>() + PUBLIC).distinct().take(3)) try {
            return AppProxy.datagrams(java.net.InetSocketAddress(server, port)).use { ask(it, host) }
        } catch (e: java.net.UnknownHostException) {
            throw e // Den Namen gibt es nicht: Auch die anderen kennen ihn nicht.
        } catch (e: Exception) {
            failure = e
        }
        throw java.net.UnknownHostException(host).apply { initCause(failure) }
    }

    /** Ein Paket kann verloren gehen: zweimal fragen. */
    private fun ask(socket: java.net.DatagramSocket, host: String): Pair<List<InetAddress>, Int> {
        val id = kotlin.random.Random.nextInt(0x10000)
        val question = question(id, host)
        val packet = java.net.DatagramPacket(ByteArray(1_500), 1_500)
        socket.soTimeout = 1_500
        var last: java.io.IOException? = null
        repeat(2) {
            try {
                socket.send(java.net.DatagramPacket(question, question.size))
                packet.length = packet.data.size
                socket.receive(packet)
                return answer(id, host, packet.data.copyOf(packet.length))
            } catch (e: java.net.SocketTimeoutException) {
                last = e
            }
        }
        throw last!!
    }

    private fun question(id: Int, host: String): ByteArray {
        val name = java.net.IDN.toASCII(host.trimEnd('.')).split('.')
        return java.nio.ByteBuffer.allocate(12 + name.sumOf { it.length + 1 } + 5).apply {
            putShort(id.toShort()).putShort(0x0100).putShort(1).putShort(0).putShort(0).putShort(0)
            name.forEach { part -> put(part.length.toByte()).put(part.toByteArray(Charsets.US_ASCII)) }
            put(0).putShort(1).putShort(1)
        }.array()
    }

    /** Öffentlich für Tests. */
    internal fun answer(id: Int, host: String, message: ByteArray): Pair<List<InetAddress>, Int> {
        val m = java.nio.ByteBuffer.wrap(message)
        fun number() = m.short.toInt() and 0xffff
        fun skipName() {
            while (true) {
                val length = m.get().toInt() and 0xff
                if (length == 0) return
                if (length >= 0xc0) { m.get(); return }
                m.position(m.position() + length)
            }
        }
        if (number() != id) throw java.io.IOException("Antwort auf eine andere Frage")
        val flags = number()
        if (flags and 15 == 3) throw java.net.UnknownHostException(host)
        if (flags and 0x8000 == 0 || flags and 15 != 0) throw java.io.IOException("Namensdienst meldet Fehler ${flags and 15}")
        val questions = number()
        val answers = number()
        m.position(12)
        repeat(questions) { skipName(); m.int }
        val found = ArrayList<InetAddress>()
        var ttl = 3_600
        repeat(answers) {
            skipName()
            val type = number()
            number()
            val seconds = m.int
            val data = ByteArray(number()).also(m::get)
            if (type == 1 && data.size == 4) { found += InetAddress.getByAddress(host, data); ttl = minOf(ttl, seconds) }
        }
        if (found.isEmpty()) throw java.net.UnknownHostException(host)
        return found to ttl
    }
}

/**
 * Dienste, die HTTPS können, nie unverschlüsselt ansprechen: Eine `http://`-Adresse (etwa ein Poster von TMDB in der
 * Playlist) wird vor dem Senden auf `https://` umgestellt. Nur für bekannte Dienste – viele IPTV-Anbieter haben gar
 * kein HTTPS, dort bliebe der Stream sonst stehen.
 */
object HttpsUpgrade : Interceptor {
    private val HOSTS = listOf(
        "image.tmdb.org", "api.themoviedb.org", "www.themoviedb.org",
        "epgshare01.online", "open-epg.com", "i.mjh.nz", "api.openligadb.de",
        "github.com", "githubusercontent.com", "opensubtitles.com", "opensubtitles.org", "deepl.com",
        "upload.wikimedia.org", "i.imgur.com", "m.media-amazon.com",
    )

    /** Die verschlüsselte Adresse, wenn der Dienst HTTPS kann, sonst [url] unverändert. Öffentlich für Tests. */
    fun upgrade(url: HttpUrl): HttpUrl {
        if (url.scheme != "http") return url
        val host = url.host.lowercase()
        if (HOSTS.none { host == it || host.endsWith(".$it") }) return url
        return url.newBuilder().scheme("https").port(if (url.port == 80) 443 else url.port).build()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val secure = upgrade(request.url)
        val builder = if (secure == request.url) null else request.newBuilder().url(secure)
        // Wikimedia (Vereinswappen) lehnt Abrufe ohne aussagekräftige Kennung ab; ohne eigene gilt die von OkHttp.
        if (secure.host.endsWith("wikimedia.org") && request.header("User-Agent") == null) {
            return chain.proceed((builder ?: request.newBuilder()).header("User-Agent", WIKIMEDIA_AGENT).build())
        }
        return chain.proceed(builder?.build() ?: request)
    }

    private const val WIKIMEDIA_AGENT = "DnA-TV/1.0 (IPTV-Player; https://github.com/hanoi96international-gif/DnA)"
}

private val IPV4_TEXT = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
