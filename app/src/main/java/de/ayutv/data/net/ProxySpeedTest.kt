package de.ayutv.data.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Speedtest für den Proxy: Antwortzeit und Geschwindigkeit direkt und über jeden Proxy-Weg, gegen einen neutralen
 * Messserver (nicht den TV-Anbieter: der erlaubt oft nur eine Verbindung und liefert Live-Sender nur in Echtzeit).
 * Gemessen wird der Reihe nach: direkt (nicht, solange alles über den Proxy läuft), Proxy 1 (bzw. Proxy 2 bei „nur Proxy 2“) und bei der Kette Proxy 1 → Proxy 2 –
 * so ist zu sehen, welches Glied bremst. Proxy 2 allein wird bei der Kette nie gemessen (er sähe sonst die eigene IP).
 * Jeder Weg mit einer einzigen Verbindung, wie ein Videostream sie nutzt. Nichts wird gespeichert außer dem letzten
 * Ergebnis im Speicher (für den Kurzbericht); keine Zugangsdaten verlassen das Gerät außer an die Proxys selbst.
 */
object ProxySpeedTest {
    /** [label]: „Direkt“, „Proxy 1“, „Proxy 2“ oder „Proxy 1 → Proxy 2“; [hops]: Anzahl der Proxys auf dem Weg. */
    data class Route(val label: String, val hops: Int, val pingMs: Long?, val jitterMs: Long?, val download: SpeedStats.Download?, val error: String?)

    /** [routes]: direkt zuerst, der eingestellte Weg zuletzt. */
    data class Result(val at: Long, val routes: List<Route>) {
        val direct: Route? get() = routes.firstOrNull { it.hops == 0 }

        /** Der eingestellte Weg (bei der Kette Proxy 1 → Proxy 2). */
        val main: Route? get() = routes.lastOrNull()?.takeIf { it.hops > 0 }

        /** Bei der Kette: Proxy 1 allein. */
        val first: Route? get() = routes.firstOrNull { it.hops == 1 }?.takeIf { main?.hops == 2 }

        fun summary(): String = buildString {
            routes.forEach { append(it.label).append(": ").append(line(it)).append('\n') }
            val m = main ?: return@buildString
            val p = m.download
            if (p != null) append("Über ${m.label} ${SpeedStats.verdict(p)}.")
            hints().forEach { append(' ').append(it) }
        }.trimEnd()

        /** Wo es bremst: Proxy gegen direkt, bei der Kette Proxy 2 gegen Proxy 1 allein. */
        fun hints(): List<String> = buildList {
            val m = main ?: return@buildList
            val p = m.download
            val d = direct?.download
            val f = first?.download
            if (f != null && p != null && f.lowKbps > p.lowKbps * 2) {
                add("Proxy 1 allein ist mehr als doppelt so schnell – Proxy 2 (oder die Strecke dorthin) bremst.")
            } else if (d != null && p != null && d.lowKbps > p.lowKbps * 2) {
                add(if (m.hops > 1) "Direkt ist die Leitung mehr als doppelt so schnell – die Kette bremst." else "Direkt ist die Leitung mehr als doppelt so schnell – ${m.label} bremst.")
            }
            if (f != null && d != null && p != null && d.lowKbps > f.lowKbps * 2 && f.lowKbps <= p.lowKbps * 2) add("Schon Proxy 1 bremst.")
            val fp = first?.pingMs
            val mp = m.pingMs
            if (fp != null && mp != null && mp > fp) add("Proxy 2 kostet etwa ${mp - fp} ms Ping.")
        }

        /** Eine Zeile für den Kurzbericht. */
        fun report(): String = "Proxy-Speedtest ${SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(at))}: " +
            routes.joinToString(" · ") { (if (it.hops == 0) "direkt " else "über ${it.label} ") + line(it) }

        private fun line(r: Route): String {
            r.error?.let { if (r.download == null) return "Fehler ($it)" }
            val parts = ArrayList<String>()
            r.pingMs?.let { parts += "Ping $it ms" + (r.jitterMs?.let { j -> " (±$j)" } ?: "") }
            r.download?.let { parts += "${SpeedStats.mbit(it.kbps)}, schwächste Sekunde ${SpeedStats.mbit(it.lowKbps)}" }
            return parts.joinToString(", ").ifEmpty { "keine Messung" }
        }
    }

    /** Letztes Ergebnis, nur im Speicher. */
    @Volatile var last: Result? = null
        private set

    private const val PING_URL = "https://speed.cloudflare.com/__down?bytes=0"
    /** Je Abruf höchstens 100 MB; ist er vor Ablauf der Messzeit fertig, folgt der nächste. */
    private val DOWNLOAD_URLS = listOf("https://speed.cloudflare.com/__down?bytes=100000000", "https://proof.ovh.net/files/100Mb.dat")
    private const val SECONDS = 8
    /** Obergrenze je Weg, damit eine schnelle direkte Leitung nicht Hunderte MB verbraucht. */
    private const val MAX_BYTES = 150L * 1024 * 1024

    /** [onPhase]: was gerade gemessen wird (für die Anzeige), z. B. „2/3: Proxy 1 …“. */
    suspend fun run(http: OkHttpClient, config: ProxyConfig, onPhase: (String) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        fun base() = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
        val plan = if (config.complete && AppProxy.notTried(config) == null) ProxyCheck.plan(config) else emptyList()
        // Läuft alles über den Proxy, sieht auch der Messserver die eigene Adresse nicht.
        val direct = !AppProxy.hidesAddress
        val total = plan.size + if (direct) 1 else 0
        val routes = ArrayList<Route>()
        if (direct) {
            onPhase("1/$total: direkt …")
            routes += route("Direkt", 0, base().proxy(Proxy.NO_PROXY).build(), ProxyCheck::explain)
        }
        plan.forEach { (label, hops) ->
            onPhase("${routes.size + 1}/$total: $label …")
            routes += ProxyCheck.withProxiedClient(base(), hops) { client, why -> route(label, hops.size, client, why) }
        }
        Result(System.currentTimeMillis(), routes).also { last = it }
    }

    private fun route(label: String, hops: Int, client: OkHttpClient, explain: (Throwable) -> String): Route {
        val times = ArrayList<Long>()
        var failure: String? = null
        repeat(5) {
            val started = now()
            runCatching {
                client.newCall(Request.Builder().url(PING_URL).build()).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    r.body.bytesUpTo()
                }
                times += now() - started
            }.onFailure { if (failure == null) failure = explain(it) }
        }
        val ping = SpeedStats.ping(times)
        var speed: SpeedStats.Download? = null
        for (url in DOWNLOAD_URLS) {
            val measured = runCatching { measure(client, url) }
            speed = measured.getOrNull()
            if (speed != null) break
            measured.exceptionOrNull()?.let { if (failure == null) failure = explain(it) }
        }
        if (speed == null && failure == null) failure = "keine Daten"
        return Route(label, hops, ping?.first, ping?.second, speed, failure.takeIf { speed == null || ping == null })
    }

    /** Monotone Uhr in ms (reines Kotlin: gleich auf dem Fire TV und unter Windows). */
    private fun now(): Long = System.nanoTime() / 1_000_000

    /** Einige Sekunden so schnell wie möglich laden, über eine Verbindung (wie ein Videostream). */
    private fun measure(client: OkHttpClient, url: String): SpeedStats.Download? {
        val reads = ArrayList<Pair<Long, Int>>(4096)
        val buffer = ByteArray(64 * 1024)
        var first = -1L
        var bytes = 0L
        val end = now() + SECONDS * 1000L + 2_000
        // Fertig nach SECONDS Sekunden ab dem ersten Byte, spätestens nach SECONDS + 2 (langsamer Aufbau).
        fun done() = now().let { now -> now >= end || first >= 0 && now - first >= SECONDS * 1000L } || bytes >= MAX_BYTES
        while (!done()) {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                val stream = r.body.byteStream()
                while (!done()) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    val now = now()
                    if (first < 0) first = now
                    reads += (now - first) to n
                    bytes += n
                }
            }
        }
        return SpeedStats.download(reads)
    }
}
