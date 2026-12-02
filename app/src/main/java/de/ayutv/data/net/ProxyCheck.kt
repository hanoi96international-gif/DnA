package de.ayutv.data.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** „Proxy testen“: Mit welcher IP und aus welchem Land sieht das Internet den Stick, direkt und über den Proxy? */
object ProxyCheck {
    data class Seen(val ip: String, val country: String)

    /**
     * [proxied] = wie das Internet DnA-TV über den eingestellten Weg sieht (bei einer Kette: der Ausgang von Proxy 2),
     * [first] = nur über Proxy 1 (nur bei einer Kette geprüft, zum Vergleich).
     */
    data class Result(
        val direct: Seen?,
        val proxied: Seen?,
        val error: String?,
        val atMs: Long = System.currentTimeMillis(),
        val chain: Boolean = false,
        val first: Seen? = null,
        val firstError: String? = null,
        /** Kette eingeschaltet, Proxy 2 aber unvollständig (läuft nur über Proxy 1). */
        val secondMissing: Boolean = false,
    ) {
        val ok: Boolean get() = proxied != null

        /** Zeitpunkt der Prüfung, z. B. „21.11. 12:52“ (der Proxy kann seinen Ausgang seitdem gewechselt haben). */
        fun timeLabel(): String = java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMANY).format(java.util.Date(atMs))

        fun summary(): String = buildString {
            append("Direkt: ").append(direct?.let { "${it.country} · ${it.ip}" } ?: "nicht ermittelt")
            if (chain) {
                append("\nÜber Proxy 1: ")
                append(first?.let { "${it.country} · ${it.ip}" } ?: "geht nicht – ${firstError ?: "keine Antwort"}")
                append("\nÜber Proxy 1 → Proxy 2: ")
            } else {
                append("\nÜber den Proxy: ")
            }
            append(proxied?.let { "${it.country} · ${it.ip}" } ?: "geht nicht – ${error ?: "keine Antwort"}")
            if (direct != null && proxied != null && direct.ip == proxied.ip) {
                append(if (chain) "\nAchtung: gleiche IP wie direkt, die Kette wirkt nicht." else "\nAchtung: gleiche IP wie direkt, der Proxy wirkt nicht.")
            } else if (chain && first != null && proxied != null && first.ip == proxied.ip) {
                append("\nAchtung: gleiche IP wie über Proxy 1 – Proxy 2 wirkt nicht.")
            } else if (chain && proxied != null) {
                append("\nDer Anbieter sieht nur die IP von Proxy 2.")
            }
            if (secondMissing) append("\nProxy 2: Adresse und Port fehlen – es läuft nur über Proxy 1.")
        }
    }

    /** Letztes Ergebnis (für die Anzeige im Player, ohne jedes Mal neu zu fragen). */
    @Volatile var last: Result? = null
        private set

    /** Dienste, die die eigene IP und das Land zurückgeben (der erste, der antwortet, zählt). */
    private val SERVICES = listOf("https://ipwho.is/", "https://api.country.is/")

    suspend fun run(http: OkHttpClient, config: ProxyConfig): Result = withContext(Dispatchers.IO) {
        fun quick() = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
        val direct = runCatching { lookup(quick().proxy(Proxy.NO_PROXY).build()) }.getOrNull()
        // Auch bei ausgeschaltetem Proxy testbar (vor dem Einschalten), solange Adresse und Port da sind.
        if (!config.complete) return@withContext Result(direct, null, "Adresse und Port eintragen").also { last = it }
        fun check(c: ProxyConfig): Pair<Seen?, String?> = withProxiedClient(quick(), c) { client, why ->
            runCatching { lookup(client) }.fold({ Pair<Seen?, String?>(it, null) }, { Pair<Seen?, String?>(null, why(it)) })
        }
        if (!config.chainComplete) {
            val (seen, error) = check(config)
            return@withContext Result(direct, seen, error, secondMissing = config.secondMissing).also { last = it }
        }
        // Kette: einmal nur über Proxy 1, dann über beide – zeigt, ob Proxy 2 wirklich den Ausgang macht.
        val (first, firstError) = check(config.copy(chain = false))
        val (seen, error) = check(config)
        Result(direct, seen, error, chain = true, first = first, firstError = firstError).also { last = it }
    }

    /**
     * Client über den eingetragenen Proxy bzw. die Kette (Proxy 1 → Proxy 2), mit deren Anmeldung (auch für den
     * Speedtest). [block] bekommt dazu die passende Erklärung für Fehler: Bei der Kette nennt sie das gescheiterte Glied.
     */
    fun <T> withProxiedClient(base: OkHttpClient.Builder, config: ProxyConfig, block: (OkHttpClient, (Throwable) -> String) -> T): T {
        if (!config.chainComplete) return block(singleClient(base, config), ::explain)
        // Eigener Eingang mit genau diesen (vielleicht noch nicht gespeicherten) Angaben, danach wieder zu.
        val relay = ProxyChain.Relay({ config.hops })
        return try {
            block(base.proxy(relay.proxy).build()) { e -> relay.lastError ?: explain(e) }
        } finally {
            relay.close()
        }
    }

    /** Client über einen einzelnen Proxy, mit der gerade eingetragenen Anmeldung. */
    private fun singleClient(base: OkHttpClient.Builder, config: ProxyConfig): OkHttpClient =
        base.proxy(config.toProxy()).proxyAuthenticator { _, response ->
            // Eigene Anmeldung für den Test: die gerade eingetragenen Zugangsdaten, nicht die gespeicherten.
            if (response.code != 407 || config.user.isEmpty() || response.request.header("Proxy-Authorization") != null &&
                response.challenges().none { it.scheme == "OkHttp-Preemptive" }
            ) null
            else response.request.newBuilder().header("Proxy-Authorization", okhttp3.Credentials.basic(config.user, config.password)).build()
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
