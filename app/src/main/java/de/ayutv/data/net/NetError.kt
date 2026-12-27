package de.ayutv.data.net

import de.ayutv.data.Redaction
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Was beim Laden schiefging, in Worten, die jeder versteht: Bis 0.75.4 stand in der App „Failed to connect to …“. Eigene Meldungen
 * („HTTP 403“, „Proxy 1 nicht erreichbar“) bleiben, wie sie sind, nur ohne Adressen und Zugangsdaten.
 */
object NetError {
    fun tell(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(6).toList()
        // Die Kette der Proxys weiß es am genauesten.
        chain.firstNotNullOfOrNull { (it as? ProxyChain.ChainException)?.message }?.let { return Redaction.apply(it) }
        val own = error.message.orEmpty()
        return when {
            chain.any { it is UnknownHostException } -> "Adresse nicht gefunden. Gibt es Internet, und stimmt sie?"
            NO_NETWORK.any { it in own } -> "Keine Internetverbindung"
            error is SocketTimeoutException || own == "timeout" || own.endsWith("timed out") -> "Der Server antwortet nicht"
            error is ConnectException || error is NoRouteToHostException || own.startsWith("Failed to connect") -> "Der Server ist nicht erreichbar"
            error is SSLException -> "Die verschlüsselte Verbindung zum Server kam nicht zustande"
            CUT.any { own.startsWith(it, ignoreCase = true) } -> "Der Server hat die Verbindung getrennt"
            own.isBlank() -> "Unerwarteter Fehler (${error.javaClass.simpleName})"
            else -> Redaction.apply(own)
        }
    }

    private val NO_NETWORK = listOf("Network is unreachable", "ENETUNREACH", "Network unreachable")
    private val CUT = listOf("unexpected end of stream", "Connection reset", "stream was reset", "Broken pipe", "Socket closed", "Software caused connection abort", "\\n not found")
}
