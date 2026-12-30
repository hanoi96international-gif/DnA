package de.ayutv.data.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Das offene Stück. Kann der Videoserver eines Anbieters kein HTTPS, ist ein Sender von dort bis zum VPN-Server lesbar, erst der verschlüsselt ihn.
 * Wegbekommen lässt sich das nur beim Anbieter, aber fast beliebig verkürzen: Steht der VPN-Server in derselben Stadt, geht der Sender nicht mehr lesbar
 * durch halb Europa. Dafür muss der Nutzer wissen, wo der Videoserver steht und welcher Standort seines VPNs der nächste ist. Beides steht hier.
 *
 * Gemessen wird, wie lange eine Verbindung zum Videoserver braucht, abzüglich der Strecke bis zum VPN-Server ([REFERENCES]). Gesendet wird dem
 * Videoserver dabei nichts. Wo eine Adresse liegt, sagt ein öffentliches Verzeichnis ([place]); gefragt wird es nur, solange der Nutzer in den
 * Einstellungen nachsieht, und über denselben Weg wie alles andere. Je Standort des VPNs bleibt die letzte Messung, damit er vergleichen kann.
 */
object OpenStretch {
    /** Ein Videoserver ohne HTTPS: [end] = „name:port“, und wo er laut Verzeichnis steht (leer = nicht bekannt). [at]: zuletzt gesehen. */
    @Serializable internal data class Server(val end: String, val city: String = "", val country: String = "", val operator: String = "", val at: Long = 0) {
        val place: String get() = listOf(city, country).filter { it.isNotEmpty() }.distinct().joinToString(", ")
    }

    /** Messung mit dem VPN-Standort [exit] (leer = nicht bekannt): je Server hin und zurück in Millisekunden. */
    @Serializable internal data class Run(val exit: String, val operator: String, val ms: List<Double>, val at: Long) {
        val mean: Double get() = ms.average()
        /** „Frankfurt am Main“, ohne Stadt das Land: So stehen die Standorte in den VPN-Apps. */
        val town: String get() = exit.substringBefore(", ")
        val label: String get() = ms.map { it.roundToInt() }.let { all -> if (all.min() == all.max()) "${all.min()} ms" else "${all.min()} bis ${all.max()} ms" }
    }

    /** Was über einen Anbieter bekannt ist; [runs]: die jüngste Messung zuerst, je Standort eine. */
    @Serializable internal data class Known(val servers: List<Server> = emptyList(), val runs: List<Run> = emptyList())

    /** Wo eine Adresse laut Verzeichnis liegt. */
    internal class Place(val city: String, val country: String, val operator: String) {
        val label: String get() = listOf(city, country).filter { it.isNotEmpty() }.distinct().joinToString(", ")
    }

    internal const val KEY = "strecke"
    /**
     * Diese Dienste antworten fast überall auf der Welt aus der Nachbarschaft: Eine Verbindung zu ihnen braucht so lange wie die bis zum VPN-Server. Die
     * App fragt sie ohnehin nach Servernamen ([SecureDns]).
     */
    private val REFERENCES = listOf("1.1.1.1:443", "8.8.8.8:443")
    private const val ROUNDS = 8
    private const val WAIT_MS = 3_000
    private const val BUDGET_MS = 15_000L
    /** Schneller antwortet niemand jenseits der eigenen Leitung: Da hat etwas auf dem Gerät selbst „verbunden“ gesagt, etwa das VPN. */
    private const val LOCAL_MS = 0.7
    /** Darunter stehen beide wohl in derselben Stadt. */
    private const val CLOSE_MS = 2.5
    /** Kleinere Unterschiede sind Zufall. */
    private const val NOISE_MS = 1.5
    private const val MAX_SERVERS = 3
    private const val MAX_RUNS = 8
    private const val DAY = 24 * 3_600_000L
    private val json = Json { ignoreUnknownKeys = true }
    private val known = ConcurrentHashMap<String, Known>()

    /** Für Tests austauschbar: verbindet und legt wieder auf. Wie viele Millisekunden, null = keine Verbindung. */
    @Volatile internal var connect: (host: String, port: Int, http: OkHttpClient) -> Double? = ::connectOnce
    @Volatile internal var directory = listOf("https://ipwho.is/", "https://api.country.is/")
    /** Kennt nur den eigenen Ausgang, hat dafür keine Grenze je Tag: Einen VPN-Server teilen sich viele, und die Verzeichnisse zählen je Adresse. */
    @Volatile internal var trace = "https://1.1.1.1/cdn-cgi/trace"

    internal fun restore(key: String, text: String) {
        runCatching { json.decodeFromString<Known>(text) }.getOrNull()?.let { known[key] = it }
    }

    internal fun forget() {
        for (key in known.keys) ProviderTls.keep("$key $KEY", null)
        known.clear()
    }

    /** Der Teil, hinter dem ein Sender lesbar ist. null: Es gibt keinen, oder er lässt sich so nicht messen. */
    private fun exitName(host: String): String? = when {
        AppProxy.proxies(host) -> "Proxy".takeIf { AppProxy.current.let { it.encrypted && !it.open && it.streams } && AppProxy.proxies(REFERENCES[0].substringBefore(':')) }
        ProviderTls.pathEncrypted() -> "VPN-Server"
        else -> null
    }

    private fun serversOf(url: String, streams: Collection<String>): List<String> {
        val now = ProviderTls.openServers(url, streams)
        val before = ProviderTls.serverOf(url)?.let(known::get)?.servers.orEmpty().filter { ProviderTls.now() - it.at in 0..14 * DAY && ProviderTls.stillOpen(it.end) }
        return (now + before.map { it.end }).distinct().take(MAX_SERVERS)
    }

    /** Kommen Videos von [url] über ein Stück, das nur der Standort des VPNs kürzer macht? */
    fun matters(url: String, streams: Collection<String> = emptyList()): Boolean =
        serversOf(url, streams).any { exitName(it.substringBeforeLast(':')) != null }

    /** Lohnt es sich, von selbst zu messen? Der Nutzer kann inzwischen einen anderen VPN-Standort gewählt haben. */
    fun due(url: String, streams: Collection<String> = emptyList()): Boolean =
        matters(url, streams) && ProviderTls.serverOf(url)?.let(known::get)?.runs?.firstOrNull()?.let { ProviderTls.now() - it.at in 0 until 10_000 } != true

    /**
     * Misst neu, einige Sekunden lang. null: fertig, sonst der Grund, warum nichts herauskam. [again]: auch wenn gerade erst gemessen wurde. Immer nur eine
     * Messung zugleich: Wer währenddessen die Seite verlässt und wiederkommt, bekommt das Ergebnis der laufenden.
     */
    @Synchronized fun measure(http: OkHttpClient, url: String, streams: Collection<String> = emptyList(), again: Boolean = true): String? {
        if (!again && !due(url, streams)) return null
        val key = ProviderTls.serverOf(url) ?: return NOTHING
        val ends = serversOf(url, streams).filter { exitName(it.substringBeforeLast(':')) != null }
        if (ends.isEmpty()) return NOTHING
        val exit = place(http, null)
        val times = times(http, ends)
        // Wechselt der Standort mittendrin, gehörte die Messung zu keinem von beiden.
        if (exit != null && place(http, null)?.let { it.country != exit.country || it.city.isNotEmpty() && exit.city.isNotEmpty() && it.city != exit.city } == true) return "Dein VPN hat gerade den Standort gewechselt. OK misst neu."
        val old = known[key] ?: Known()
        val now = ProviderTls.now()
        val servers = ends.map { end ->
            val before = old.servers.firstOrNull { it.end == end }
            if (before != null && before.place.isNotEmpty()) before.copy(at = now)
            else addressOf(http, end.substringBeforeLast(':'))?.let { place(http, it) }?.let { Server(end, it.city, it.country, it.operator, now) } ?: Server(end, at = now)
        }
        val measured = ends.mapNotNull(times::get)
        val run = if (measured.isEmpty()) null else Run(exit?.label.orEmpty(), exit?.operator.orEmpty(), measured, now)
        // Andere Videoserver als beim letzten Mal: Dann ist nichts mehr zu vergleichen.
        val same = old.servers.any { it.end in ends }
        val runs = if (run == null) old.runs else listOf(run) + old.runs.filter { same && it.exit.isNotEmpty() && it.exit != run.exit }
        val next = Known(servers, runs.take(MAX_RUNS))
        known[key] = next
        ProviderTls.keep("$key $KEY", json.encodeToString(Known.serializer(), next))
        return if (run != null) null else "Die Entfernung ließ sich gerade nicht messen. OK versucht es noch einmal."
    }

    /** Je Server die Zeit hinter dem VPN-Server, null oder fehlend = nicht zu messen. */
    private fun times(http: OkHttpClient, ends: List<String>): Map<String, Double> {
        val best = HashMap<String, Double>()
        val failed = HashMap<String, Int>()
        val until = System.nanoTime() + BUDGET_MS * 1_000_000
        // Abwechselnd und oft: Es zählt der kürzeste Wert, denn das WLAN kann nur etwas dazutun.
        repeat(ROUNDS) {
            for (target in REFERENCES + ends) {
                if (System.nanoTime() > until) return@repeat
                if ((failed[target] ?: 0) >= 2) continue
                val ms = connect(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt(), http)
                if (ms == null) failed.merge(target, 1, Int::plus) else best.merge(target, ms, ::minOf)
            }
        }
        val here = REFERENCES.mapNotNull(best::get).filter { it >= LOCAL_MS }.minOrNull() ?: return emptyMap()
        return ends.mapNotNull { end -> best[end]?.takeIf { it >= LOCAL_MS }?.let { end to (it - here).coerceAtLeast(0.0) } }.toMap()
    }

    private fun connectOnce(host: String, port: Int, http: OkHttpClient): Double? = try {
        // Den Namen vorher klären: Das soll nicht mitzählen. Der Name selbst geht mit, denn an ihm hängt, ob ein Proxy zuständig ist.
        val direct = !AppProxy.proxies(host)
        val addresses = if (direct && ProxyChain.literal(host) == null) http.dns.lookup(host) else emptyList()
        val start = System.nanoTime()
        AppProxy.reach(host, port, WAIT_MS) { addresses }.close()
        (System.nanoTime() - start) / 1e6
    } catch (_: java.io.IOException) {
        null
    }

    private fun addressOf(http: OkHttpClient, host: String): String? =
        if (ProxyChain.literal(host) != null) host.trim('[', ']')
        else runCatching { http.dns.lookup(host) }.getOrNull()?.let { all -> all.firstOrNull { it is java.net.Inet4Address } ?: all.firstOrNull() }?.hostAddress

    /** Wo liegt [ip] (null = der eigene Ausgang ins Internet)? null: Kein Verzeichnis antwortet. */
    private fun place(http: OkHttpClient, ip: String?): Place? {
        val quick = http.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
        fun ask(url: String): String? = runCatching {
            quick.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { if (it.isSuccessful) it.body.textUpTo() else null }
        }.getOrNull()
        for (base in directory) ask(base + ip.orEmpty())?.let(::parse)?.let { return it }
        return if (ip == null) ask(trace)?.let(::parseTrace) else null
    }

    /** ipwho.is: {country_code, city, connection: {org, isp}}, country.is: {country: Kürzel}. */
    internal fun parse(body: String): Place? = runCatching {
        val answer = Json.parseToJsonElement(body) as JsonObject
        fun JsonObject.text(name: String) = (get(name) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (answer.text("success") == "false") return null
        val country = country(answer.text("country_code").ifEmpty { answer.text("country") }) ?: return null
        val network = answer["connection"] as? JsonObject
        Place(answer.text("city").let { GERMAN[it] ?: it }, country, network?.let { it.text("org").ifEmpty { it.text("isp") } }.orEmpty().take(40))
    }.getOrNull()

    /** Cloudflare: je Zeile „name=wert“, loc = Land. */
    internal fun parseTrace(body: String): Place? =
        body.lineSequence().firstOrNull { it.startsWith("loc=") }?.substringAfter('=')?.trim()?.let(::country)?.let { Place("", it, "") }

    private fun country(code: String): String? = code.takeIf { it.length == 2 }?.let { Locale.Builder().setRegion(it.uppercase()).build().getDisplayCountry(Locale.GERMANY) }

    /** So stehen die Städte auch in den Listen der VPN-Apps. */
    private val GERMAN = mapOf(
        "Vienna" to "Wien", "Zurich" to "Zürich", "Geneva" to "Genf", "Munich" to "München", "Cologne" to "Köln", "Nuremberg" to "Nürnberg", "Brussels" to "Brüssel",
        "Warsaw" to "Warschau", "Prague" to "Prag", "Bucharest" to "Bukarest", "Copenhagen" to "Kopenhagen", "Milan" to "Mailand", "Rome" to "Rom",
        "Lisbon" to "Lissabon", "Moscow" to "Moskau", "The Hague" to "Den Haag", "Dusseldorf" to "Düsseldorf", "Luxembourg" to "Luxemburg", "Athens" to "Athen",
        "Belgrade" to "Belgrad", "Kyiv" to "Kiew", "Frankfurt" to "Frankfurt am Main",
    )

    /** Kurz, für den Wert der Zeile: „8 ms · nicht weit“, leer = noch nicht gemessen. */
    fun value(url: String): String = current(url)?.let { "${it.label} · ${rating(it)}" }.orEmpty()

    private fun current(url: String): Run? = ProviderTls.serverOf(url)?.let(known::get)?.runs?.firstOrNull()

    private fun rating(run: Run) = when {
        run.mean < CLOSE_MS -> "ganz nah"
        run.mean < 12 -> "nicht weit"
        else -> "weit weg"
    }

    /** Alles, was in den Einstellungen zum offenen Stück steht, auf dem Fernseher wie unter Windows. */
    fun explain(url: String, streams: Collection<String> = emptyList()): String {
        val all = ProviderTls.serverOf(url)?.let(known::get) ?: Known()
        val exit = serversOf(url, streams).firstNotNullOfOrNull { exitName(it.substringBeforeLast(':')) } ?: "VPN-Server"
        val here = all.runs.firstOrNull()
        val best = all.runs.minByOrNull { it.mean }
        val places = all.servers.filter { it.place.isNotEmpty() }.distinctBy { it.place to it.operator }
        val towns = places.map { it.city.ifEmpty { it.country } }.distinct()
        return listOfNotNull(
            if (ProviderTls.strict) "„Durchgehend“ sperrt Sender ohne HTTPS. Mit „An“ wäre nur dieses Stück lesbar, vom Videoserver bis zu deinem $exit."
            else "Nur dieses Stück ist noch lesbar, vom Videoserver bis zu deinem $exit" + (here?.town?.ifEmpty { null }?.let { " ($it)" } ?: "") + ". Ab dort ist alles verschlüsselt.",
            places.ifEmpty { null }?.let { list ->
                val one = all.servers.size == 1
                (if (one) "Der Videoserver steht" else "Die Videoserver stehen") + " laut Verzeichnis in " +
                    list.joinToString(" und ") { it.place + if (it.operator.isEmpty()) "" else " (Betreiber: ${it.operator})" } + "."
            },
            when {
                here == null || best == null -> null
                here.mean < CLOSE_MS -> "Kürzer geht es kaum."
                best !== here && here.mean - best.mean > NOISE_MS && best.exit.isNotEmpty() -> "Am kürzesten war es mit ${best.town} (${best.label}): Stelle dein VPN wieder darauf."
                exit != "VPN-Server" -> null
                towns.isNotEmpty() -> "Kürzer wird es mit einem VPN-Standort in oder nahe ${towns.joinToString(" oder ")}: in deiner VPN-App umstellen und hierher zurückkommen."
                else -> "Probiere andere Standorte in deiner VPN-App und komm hierher zurück."
            },
            all.runs.filter { it.exit.isNotEmpty() }.takeIf { it.size > 1 }?.sortedBy { it.mean }?.joinToString(" · ", "Gemessen: ", ".") { "${it.town} ${it.label}" },
            "OK misst neu.",
        ).joinToString(" ")
    }

    /** Für den Bericht, ohne Orte und Betreiber. null: nichts gemessen. */
    fun report(url: String): String? {
        val all = ProviderTls.serverOf(url)?.let(known::get)?.takeIf { it.runs.isNotEmpty() } ?: return null
        val best = all.runs.minBy { it.mean }
        return "offenes Stück ${all.runs.first().label}" + (if (all.runs.size > 1) ", am kürzesten von ${all.runs.size} Standorten ${best.label}" else "") +
            " (${if (all.servers.size == 1) "ein Videoserver" else "${all.servers.size} Videoserver"})"
    }

    private const val NOTHING = "Hier gibt es gerade nichts zu messen."
}
