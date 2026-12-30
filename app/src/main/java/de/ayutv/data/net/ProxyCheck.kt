package de.ayutv.data.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * „Proxy testen“: Mit welcher IP und aus welchem Land sieht das Internet den Stick – direkt und über jeden Proxy-Weg?
 * Bei der Kette wird Proxy 1 allein und dann Proxy 1 → Proxy 2 geprüft; Proxy 2 allein dagegen nie (er sähe sonst die
 * eigene IP, die er bei der Kette nicht kennen soll).
 */
object ProxyCheck {
    data class Seen(val ip: String, val country: String) {
        /** „Germany (DE) · 1.2.3.4“ – nur dort, wo ausdrücklich nach der Adresse gefragt wurde. */
        val label: String get() = "$country · $ip"
    }

    /**
     * Ein geprüfter Weg: [label] „Proxy 1“, „Proxy 2“ oder „Proxy 1 → Proxy 2“, [hops] Anzahl der Proxys, [key] erkennt
     * genau diese Proxys wieder (Art, Adresse, Port, Benutzer – kein Passwort).
     */
    data class Way(val label: String, val key: String, val hops: Int, val seen: Seen?, val error: String?)

    data class Result(
        val direct: Seen?,
        /** Geprüfte Wege, der eingestellte zuletzt (bei der Kette davor Proxy 1 allein). */
        val ways: List<Way>,
        /** Weg unvollständig eingetragen (dann wurde über keinen Proxy geprüft). */
        val problem: String? = null,
        val atMs: Long = System.currentTimeMillis(),
        /** Direkt absichtlich nicht gefragt: Alles läuft über den Proxy, auch dieser Dienst soll die eigene Adresse nicht sehen. */
        val directHidden: Boolean = false,
        /** Je Proxy, der nur offen spricht: Kann er auch HTTPS? Leer: nicht gefragt. */
        val secure: List<ProxyChain.Door> = emptyList(),
    ) {
        /** Der eingestellte Weg. */
        val main: Way? get() = ways.lastOrNull()

        /** Wie das Internet DnA-TV über den eingestellten Weg sieht (bei der Kette: der Ausgang von Proxy 2). */
        val proxied: Seen? get() = main?.seen
        val error: String? get() = problem ?: main?.error
        val ok: Boolean get() = proxied != null

        fun way(key: String): Way? = ways.firstOrNull { it.key == key }

        /** Zeitpunkt der Prüfung, z. B. „21.11. 12:52“ (der Proxy kann seinen Ausgang seitdem gewechselt haben). */
        fun timeLabel(): String = java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMANY).format(java.util.Date(atMs))

        fun summary(): String = (listOf(overview()) + secure.map { it.text }).joinToString("\n")

        /** Port für HTTPS bei „Proxy 1“ bzw. „Proxy 2“, null: Dort bleibt alles, wie es ist. */
        fun securePort(proxy: Int): Int? = secure.firstOrNull { it.proxy == "Proxy $proxy" }?.port
        val canSecure: Boolean get() = secure.any { it.port != null }

        private fun overview(): String = buildString {
            append("Direkt: ").append(direct?.label ?: if (directHidden) "nicht gefragt (alles läuft über den Proxy)" else "nicht ermittelt")
            problem?.let { append("\n").append(it) }
            ways.forEach { w -> append("\nÜber ${w.label}: ").append(w.seen?.label ?: "geht nicht – ${w.error ?: "keine Antwort"}") }
            val main = main ?: return@buildString
            val seen = main.seen ?: return@buildString
            val first = ways.firstOrNull()?.takeIf { main.hops > 1 && it !== main }?.seen
            when {
                direct != null && seen.ip == direct.ip ->
                    append("\nAchtung: über ${main.label} gleiche IP wie direkt – ${if (main.hops > 1) "die Kette" else "der Proxy"} wirkt nicht.")
                first != null && first.ip == seen.ip -> append("\nAchtung: gleiche IP wie über Proxy 1 allein – Proxy 2 wirkt nicht.")
                main.hops > 1 -> append("\nDer Anbieter sieht nur die IP von Proxy 2, Proxy 2 nur die von Proxy 1.")
                else -> append("\nDer Anbieter sieht nur die IP von ${main.label}.")
            }
        }
    }

    /** Steht unter „Proxys auf HTTPS umstellen“. */
    const val SECURE_TEXT = "Der Proxy verschlüsselt dann alles, was er vom Anbieter bekommt, sofort beim Empfang und bis zu dir. Art und Port werden eingetragen, danach prüft die App noch einmal."

    /** Letztes Ergebnis (für die Anzeige im Player, ohne jedes Mal neu zu fragen). */
    @Volatile var last: Result? = null
        private set

    /** Dienste, die die eigene IP und das Land zurückgeben (der erste, der antwortet, zählt). */
    private val SERVICES = listOf("https://ipwho.is/", "https://api.country.is/")

    /** Kennung eines Wegs (ohne Passwort): gleiche Proxys = gleiche Kennung. */
    fun key(hops: List<ProxyHop>): String = hops.joinToString(" > ") { "${it.type}|${it.host.trim().lowercase()}|${it.port}|${it.user}" }

    /**
     * Was geprüft wird: der eingestellte Weg, bei der Kette davor Proxy 1 allein (zeigt, ob Proxy 2 wirklich den Ausgang
     * macht). Paare aus Name und Proxys.
     */
    fun plan(config: ProxyConfig): List<Pair<String, List<ProxyHop>>> {
        val hops = config.hops
        return if (hops.size > 1) listOf(config.names.first() to hops.take(1), config.label to hops) else listOf(config.label to hops)
    }

    /** [askSecure]: auch suchen, ob Proxys, die nur offen sprechen, HTTPS könnten. [askDirect]: auch ohne Proxy fragen – dabei sieht der Dienst die eigene Adresse. Nie, solange alles über den Proxy läuft. */
    suspend fun run(http: OkHttpClient, config: ProxyConfig, askDirect: Boolean = !AppProxy.hidesAddress, askSecure: Boolean = false): Result = withContext(Dispatchers.IO) {
        fun quick() = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
        val direct = if (askDirect) runCatching { lookup(quick().proxy(Proxy.NO_PROXY).build()) }.getOrNull() else null
        // Auch bei ausgeschaltetem Proxy testbar (vor dem Einschalten), solange der Weg vollständig eingetragen ist.
        (config.missing ?: AppProxy.notTried(config))?.let { return@withContext Result(direct, emptyList(), it, directHidden = !askDirect).also { r -> last = r } }
        val ways = plan(config).map { (label, hops) ->
            withProxiedClient(quick(), hops) { client, why ->
                runCatching { lookup(client) }.fold({ Way(label, key(hops), hops.size, it, null) }, { Way(label, key(hops), hops.size, null, withHint(why(it), hops)) })
            }
        }
        // Nur wenn der Weg steht: Sonst läge es an etwas anderem.
        val open = if (askSecure && ways.last().seen != null) config.hops.indices.filter { config.hops[it].type != ProxyType.HTTPS } else emptyList()
        val secure = open.map { async { ProxyChain.secureDoor(config.hops.take(it + 1), SERVICES.first().toHttpUrl().host) } }.awaitAll()
        Result(direct, ways, directHidden = !askDirect, secure = secure).also { last = it }
    }

    /** [error] und dazu, falls die eingestellte Art nicht passt, welche der Proxy auf diesem Port versteht. */
    private fun withHint(error: String, hops: List<ProxyHop>): String {
        val can = ProxyChain.kinds(hops).takeIf { it.isNotEmpty() && hops.last().type !in it } ?: return error
        return "$error. Auf diesem Port versteht er ${can.joinToString(" und ") { it.label }}: Stelle die Art darauf um"
    }

    /** Muss vor der Anzeige im Player neu geprüft werden (noch nie, gescheitert oder andere Proxys eingestellt)? */
    fun stale(config: ProxyConfig): Boolean = last?.way(key(config.hops))?.seen == null

    /**
     * Weg für die Stream-Info, z. B. „Proxy 1 (SOCKS5 · Netherlands (NL)) → Proxy 2 (HTTP · Germany (DE))“, ohne Adressen: Die
     * Stream-Info landet auf Fotos und in Berichten. Das Land je Proxy stammt aus der letzten Prüfung genau dieser Proxys: bei Proxy 1 sein Ausgang (das
     * sieht Proxy 2), bei Proxy 2 der Ausgang der Kette (das sieht der Anbieter). Wann geprüft: [checkedAt].
     */
    fun path(config: ProxyConfig, result: Result? = last): String {
        val hops = config.hops
        return hops.indices.joinToString(" → ") { i ->
            val seen = result?.way(key(hops.take(i + 1)))?.seen
            config.names[i] + " (" + hops[i].type.label + (seen?.let { " · ${it.country}" } ?: "") + ")"
        }
    }

    /**
     * Weg einer Verbindung zu [host] (Stream-Info, Protokoll): „direkt“ – mit Grund, wenn der Proxy an, aber unvollständig
     * eingetragen ist – oder „über Proxy 1 (…) → Proxy 2 (…) → Anbieter · geprüft 21.11. 12:52“.
     */
    fun routeText(host: String?, url: String? = null): String {
        val config = AppProxy.current
        if (AppProxy.resting) return "VPN-Server → Anbieter (${config.label} ${if (config.chained) "ruhen" else "ruht"}: „Nur verschlüsselt“)"
        if (!AppProxy.proxies(host)) return "direkt" + (config.missing?.takeIf { config.mode != ProxyMode.OFF }?.let { " ($it)" } ?: "")
        if (ProviderTls.fetchedByVpn(url)) return "Abruf über ${path(config)}, Video: VPN-Server → Anbieter" + (checkedAt(config)?.let { " · geprüft $it" } ?: "")
        return "über ${path(config)} → Anbieter" + (checkedAt(config)?.let { " · geprüft $it" } ?: "")
    }

    /** Zeit der Prüfung genau dieser Proxys („21.11. 12:52“), null = noch nicht (erfolgreich) geprüft. */
    fun checkedAt(config: ProxyConfig, result: Result? = last): String? =
        result?.takeIf { it.way(key(config.hops))?.seen != null }?.timeLabel()

    /** Client über die eingestellten Proxys (auch für den Speedtest); siehe [withProxiedClient]. */
    fun <T> withProxiedClient(base: OkHttpClient.Builder, config: ProxyConfig, block: (OkHttpClient, (Throwable) -> String) -> T): T =
        withProxiedClient(base, config.hops, block)

    /**
     * Client über diese Proxys, mit genau den eingetragenen (vielleicht noch nicht gespeicherten) Anmeldungen. [block]
     * bekommt dazu die passende Erklärung für Fehler: Bei der Kette nennt sie das gescheiterte Glied.
     *
     * Ein HTTP-Proxy geht wie im Betrieb direkt über OkHttp. Kette und SOCKS5 laufen über einen eigenen, kurzlebigen Eingang
     * ([ProxyChain.Relay]): Java fragt SOCKS-Zugangsdaten sonst nur systemweit ab, also die gespeicherten statt der gerade
     * eingetragenen, und ob ein VPN da sein muss, fragt es gar nicht.
     */
    fun <T> withProxiedClient(base: OkHttpClient.Builder, hops: List<ProxyHop>, block: (OkHttpClient, (Throwable) -> String) -> T): T {
        val hop = hops.singleOrNull()
        if (hop?.type == ProxyType.HTTP) return block(singleClient(base, hop), ::explain)
        val relay = ProxyChain.Relay({ hops })
        return try {
            block(base.proxy(relay.proxy).build()) { e -> relay.lastError ?: explain(e) }
        } finally {
            relay.close()
        }
    }

    /** Client über einen einzelnen Proxy, mit der gerade eingetragenen Anmeldung. */
    private fun singleClient(base: OkHttpClient.Builder, hop: ProxyHop): OkHttpClient =
        base.proxy(hop.toProxy()).proxyAuthenticator { _, response ->
            // Eigene Anmeldung für den Test: die gerade eingetragenen Zugangsdaten, nicht die gespeicherten.
            if (response.code != 407 || hop.user.isEmpty() || response.request.header("Proxy-Authorization") != null &&
                response.challenges().none { it.scheme == "OkHttp-Preemptive" }
            ) null
            else response.request.newBuilder().header("Proxy-Authorization", okhttp3.Credentials.basic(hop.user, hop.password)).build()
        }.build()

    private fun lookup(client: OkHttpClient): Seen {
        var last: Throwable? = null
        for (url in SERVICES) {
            try {
                client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { response ->
                    if (response.code == 407) throw ProxyAuthException()
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    return parse(response.body.string()) ?: error("unbekannte Antwort")
                }
            } catch (e: ProxyAuthException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("keine Antwort")
    }

    /** ipwho.is: {ip, country, country_code}; country.is: {ip, country (Kürzel)}. */
    fun parse(body: String): Seen? = runCatching {
        val json = Json.parseToJsonElement(body) as JsonObject
        val ip = json["ip"]?.jsonPrimitive?.content ?: return null
        val code = json["country_code"]?.jsonPrimitive?.content
        val country = json["country"]?.jsonPrimitive?.content
        val label = when {
            code != null && country != null && country != code -> "$country ($code)"
            else -> country ?: code ?: "?"
        }
        Seen(ip, label)
    }.getOrNull()

    private class ProxyAuthException : java.io.IOException("Anmeldung abgelehnt")

    fun explain(e: Throwable): String {
        val chain = generateSequence(e) { it.cause }.toList()
        return when {
            chain.any { it is ProxyChain.ChainException } -> chain.first { it is ProxyChain.ChainException }.message.orEmpty()
            chain.any { it is ProxyAuthException || it.message?.contains("authenticate with proxy", ignoreCase = true) == true } -> "Anmeldung abgelehnt (Benutzer oder Passwort falsch)"
            chain.any { it.message?.contains("SOCKS", ignoreCase = true) == true && it.message?.contains("auth", ignoreCase = true) == true } ->
                "Anmeldung abgelehnt (Benutzer oder Passwort falsch)"
            chain.any { it is java.net.UnknownHostException } -> "Proxy-Adresse unbekannt"
            chain.any { it is java.net.ConnectException } -> "Proxy nicht erreichbar (Adresse oder Port falsch?)"
            chain.any { it is java.net.SocketTimeoutException } -> "Proxy antwortet nicht"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
