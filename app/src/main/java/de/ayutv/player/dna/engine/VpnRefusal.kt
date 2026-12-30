package de.ayutv.player.dna.engine

import de.ayutv.data.net.AppProxy
import java.util.concurrent.ConcurrentHashMap

/**
 * Die Proxys ruhen („Nur verschlüsselt“ mit VPN, [AppProxy.resting]), und der Anbieter sieht deshalb die Adresse des VPN-Servers. Manche lassen die
 * nicht zu. Kurzbericht und Foto 30.12. mit 0.80.4: 37× „HTTP 511“ in zehn Minuten, über die Proxys lief derselbe Sender. Der Player schrieb nur
 * „Stream hängt, verbinde neu“, und der Hinweis auf die Proxys kam nie, denn bei Live-Sendern verbindet die Aufzeichnung selbst immer weiter.
 */
object VpnRefusal {
    /** Server, die über das VPN schon ein Video schickten: Lehnt so einer ab, ist wohl nur die vorige Verbindung noch offen. */
    private val delivered: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Server, bei denen es feststeht: Der nächste Sender von dort muss es nicht noch einmal herausfinden. */
    private val certain: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Lehnt der Anbieter das Video [url] mit der Meldung [error] ab, und liefe es über die Proxys vielleicht? Dann der HTTP-Code. */
    fun code(error: String?, url: String?): Int? {
        val host = AppProxy.hostOf(url) ?: return null
        return ProviderRefusal.codeOf(error)?.takeIf { AppProxy.restsFor(host) }
    }

    /** Steht es nach [refusals] Ablehnungen in Folge fest? Ein belegter Zugang gibt sich nach ein paar Sekunden, diese Ablehnung nie. */
    fun certain(error: String?, url: String?, refusals: Int): Boolean {
        val code = code(error, url) ?: return false
        val host = AppProxy.hostOf(url).orEmpty().lowercase()
        val enough = (if (ProviderRefusal.byAddress(code)) 2 else 3) + if (host in delivered) 3 else 0
        if (host !in certain && refusals < enough) return false
        certain += host
        return true
    }

    /** Von dort kam eben ein Video. */
    fun delivered(url: String?) {
        val host = AppProxy.hostOf(url)?.lowercase() ?: return
        if (!AppProxy.restsFor(host)) return
        delivered += host
        certain -= host
    }

    /** Anderer Weg (VPN-Standort, Proxy, Einstellung): Was bisher galt, sagt darüber nichts. */
    fun forget() {
        delivered.clear()
        certain.clear()
    }

    /** Was der Zuschauer liest. */
    fun reason(code: Int): String = "Dein Anbieter lehnt deinen VPN-Server ab (HTTP $code)"

    /** Was sich mit dem Angebot ändert ([throughout]: „Nur verschlüsselt“ steht auf „Durchgehend“). */
    fun explain(throughout: Boolean): String =
        "Der Abruf läuft dann verschlüsselt über ${proxies("deinen Proxy", "deine Proxys")}. Das Video holt der VPN-Server selbst, wenn der Anbieter ihn dort zulässt. " +
            "Sonst kommt es auch über ${proxies("den Proxy", "die Proxys")} und ist bis zum VPN-Server lesbar. Gilt für alle Sender" +
            (if (throughout) ", und „Nur verschlüsselt“ steht danach auf „An“" else "") + ". Oder probiere in deiner VPN-App einen anderen Standort."

    fun proxies(one: String, both: String): String = if (AppProxy.current.chained) both else one
}
