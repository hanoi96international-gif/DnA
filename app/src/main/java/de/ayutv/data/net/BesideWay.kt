package de.ayutv.data.net

import java.util.concurrent.ConcurrentHashMap

/**
 * Der Umweg, auf dem ein Video ohne HTTPS sofort beim Empfang verschlüsselt wird, obwohl der Anbieter den VPN-Server nicht zulässt.
 *
 * Fotos 30.12.: Der Anbieter lehnt die Adresse des VPN-Servers ab (HTTP 511), die der Proxys nicht. Die Proxys übertragen aber offen: Was der Videoserver
 * schickt, wäre von ihm über beide Proxys bis zum VPN-Server lesbar. Abgelehnt wird meist schon beim Abruf, nicht erst beim Video. Also: Den Sender mit HTTPS
 * über die Proxys abrufen (davon können sie nichts lesen), und das Video dort, wohin der Anbieter weiterleitet, vom VPN-Server selbst holen lassen.
 *
 * Nur mit „Nur verschlüsselt: An“, VPN und Proxys, die benutzt werden, obwohl sie offen übertragen ([ProxyConfig.evenOpen]). Lässt auch der Videoserver den
 * VPN-Server nicht zu, nimmt dieselbe Anfrage gleich wieder den Weg über die Proxys ([refuse]), und das merkt sich die App.
 */
object BesideWay {
    /** Videoserver („name:port“), die der VPN-Server gerade selbst fragt. */
    private val open: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Videoserver, die ihn nicht zulassen, und bis wann das gilt. */
    private val refused = ConcurrentHashMap<String, Long>()
    /** Videoserver, von denen so schon ein Video kam. */
    private val works: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Kann es ihn mit diesen Einstellungen geben? Hinter einem letzten Proxy der Art „HTTPS“ ist er nicht nötig: Der verschlüsselt selbst. */
    val possible: Boolean
        get() = AppProxy.current.let { it.active && it.streams && it.evenOpen && !it.exitEncrypted } && !AppProxy.resting &&
            ProviderTls.level == OnlyEncrypted.ON && AppProxy.gate?.required == true

    /** Fragt der VPN-Server [host] selbst? Nur ohne HTTPS: Mit HTTPS kann kein Proxy etwas lesen. */
    internal fun uses(scheme: String?, host: String?, port: Int): Boolean =
        open.isNotEmpty() && scheme == "http" && host != null && key(host, if (port > 0) port else 80) in open && possible

    /**
     * Der Server [from] leitet ein Video zum Server [host] ohne HTTPS weiter. Soll es der VPN-Server selbst holen? Beim ersten Mal zeigt ein kurzes
     * Verbinden, ob er dort überhaupt ankommt; auf Schweigen wartete der Zuschauer sonst lange.
     */
    internal fun offer(from: String, host: String, port: Int): Boolean {
        if (!possible || !AppProxy.proxies(from) || AppProxy.isLocal(host)) return false
        val key = key(host, port)
        if (isRefused(key)) return false
        // Lehnten schon zwei ab und ließ ihn noch keiner zu, machen es wohl alle so.
        if (works.isEmpty() && refused.keys.count(::isRefused) >= 2) return false
        if (key in open) return true
        if (!reach(host, port)) {
            refused[key] = ProviderTls.now() + PAUSE_MS
            return false
        }
        // Eine Verbindung über die Proxys, die noch offen ist, würde sonst weiterbenutzt.
        if (open.add(key)) AppProxy.onNewWay()
        return true
    }

    /** Für Tests stellbar. */
    @Volatile internal var reach: (String, Int) -> Boolean = { host, port -> runCatching { AppProxy.reachBeside(host, port, REACH_MS).close() }.isSuccess }

    internal fun worked(key: String) { works += key }

    /** Von dort kam auf diesem Weg nichts Brauchbares: wieder über die Proxys. */
    internal fun refuse(key: String) {
        refused[key] = ProviderTls.now() + PAUSE_MS
        works -= key
        if (open.remove(key)) AppProxy.onNewWay()
    }

    /** Über die Proxys kam auch nichts: Es lag also nicht daran. */
    internal fun acquit(key: String) { refused -= key }

    private fun isRefused(key: String) = refused[key]?.let { it > ProviderTls.now() } == true

    internal fun forget() {
        open.clear()
        refused.clear()
        works.clear()
    }

    internal fun key(host: String, port: Int) = "${host.lowercase()}:$port"

    private const val PAUSE_MS = 6 * 60 * 60_000L
    private const val REACH_MS = 2_500
}
