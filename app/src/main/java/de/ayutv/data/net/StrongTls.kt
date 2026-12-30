package de.ayutv.data.net

import javax.net.ssl.SSLSocket

/**
 * Verschlüsselung für Verbindungen, die die App selbst aufbaut (ein Proxy mit HTTPS): nur TLS 1.3 und 1.2 und nur Verfahren, bei denen ein
 * Mitschnitt auch später unlesbar bleibt, wenn der Schlüssel des Servers in fremde Hände kommt. Ältere Geräte (Fire OS 6) böten von sich aus
 * noch TLS 1.0 mit längst geknackten Verfahren an, und wer dazwischensitzt, könnte die Verbindung darauf herunterhandeln.
 */
object StrongTls {
    private val VERSIONS = listOf("TLSv1.3", "TLSv1.2")
    /** GCM und ChaCha20 mit eigenem Schlüssel je Verbindung (TLS 1.3 hat nur solche). */
    private fun strong(suite: String) = suite.startsWith("TLS_AES_") || suite.startsWith("TLS_CHACHA20_") ||
        suite.startsWith("TLS_ECDHE_") && (suite.contains("_GCM_") || suite.contains("CHACHA20"))

    fun versions(supported: Array<String>): Array<String> = VERSIONS.filter { it in supported }.toTypedArray()

    /** In der Reihenfolge des Geräts: Es weiß, was seine Hardware am schnellsten rechnet. */
    fun suites(supported: Array<String>, enabled: Array<String>): Array<String> =
        enabled.filter(::strong).ifEmpty { supported.filter(::strong) }.toTypedArray()

    /** Kennt das Gerät nichts davon (gibt es nicht ab Android 7), scheitert die Verbindung, statt schwächer zu verschlüsseln. */
    fun harden(socket: SSLSocket): SSLSocket = socket.apply {
        enabledProtocols = versions(supportedProtocols)
        enabledCipherSuites = suites(supportedCipherSuites, enabledCipherSuites)
    }
}
