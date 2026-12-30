package de.ayutv.player.dna.engine

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.ProviderTls

/**
 * Hält die App selbst den Stream auf, nützt kein neuer Versuch derselben Verbindung: „Nur verschlüsselt“ sperrt ihn, oder das VPN fehlt, ohne das nichts
 * hinausgeht. Dafür hat der Player eigene Antworten (anderer Weg, Hinweis, auf das VPN warten). Bis 0.80.2 erfuhr er davon bei Live-Sendern
 * nie, denn darunter wurde weiter verbunden, bis er selbst „Stream hängt“ meldete und alles von vorn begann.
 */
internal object StreamStop {
    /** [error]: Meldung des gescheiterten Versuchs, [url]: die Adresse beim Anbieter. */
    fun known(error: String?, url: String): Boolean = ProviderTls.blocked(error) != null || AppProxy.stoppedByGate(url)
}
