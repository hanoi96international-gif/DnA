package de.ayutv.data.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Kommt ein Video lesbar an, sucht die App von selbst nach einem ganz verschlüsselten Weg ([ProviderTls.searchQuietly]), sobald niemand die
 * Verbindung zum Anbieter braucht. Bis 0.80.0 fand sie ihn nur, wenn der Nutzer in den Einstellungen nachsah.
 */
class EncryptionSearch(private val source: Source, private val log: (String) -> Unit) {
    /** Eine Playlist; [streams]: je Server ihrer Sender und Filme eine Adresse. */
    class Provider(val id: Long, val url: String, val streams: List<String>)
    /** Adressen von Sendern und Filmen, die laufen sollten, die wichtigsten zuerst, und die Kennung des Players. */
    class Samples(val urls: List<String>, val agent: String?)

    /** Fire TV und Windows legen Playlists verschieden ab. */
    interface Source {
        suspend fun providers(): List<Provider>
        /**
         * Sender, die der Nutzer schaut, und ein paar quer durch die Playlist: Oft verteilt der Anbieter sie auf mehrere Server.
         */
        suspend fun samples(id: Long): Samples
        /** Läuft gerade etwas, oder tut jemand etwas? Mancher Anbieter erlaubt nur eine Verbindung. */
        fun busy(): Boolean
        /** Wartet, bis eine Weile niemand etwas getan hat. */
        suspend fun awaitQuiet()
    }

    suspend fun samples(id: Long): Samples = withContext(Dispatchers.IO) { source.samples(id) }

    /** Läuft, solange die App läuft. */
    suspend fun run() {
        ProviderTls.wanted.collect { times ->
            // Beim Start ist meist nichts offen. Dann bleiben die Playlists ungelesen: Auf dem Fire TV Stick dauert das, und die Menüs gehen vor.
            if (times == 0) return@collect
            try {
                withContext(Dispatchers.IO) {
                    awaitQuiet()
                    for (provider in source.providers()) whenQuiet(provider)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Suche nach verschlüsselten Videos: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun whenQuiet(provider: Provider) {
        while (ProviderTls.worthSearching(provider.url, provider.streams)) {
            awaitQuiet()
            if (search(provider, null, source::busy)) return
            // Etwas kam dazwischen, die Frage ist noch offen: später weiter, sobald wieder niemand schaut.
            delay(PAUSE_MS)
        }
    }

    private suspend fun awaitQuiet() {
        do {
            while (source.busy()) delay(CHECK_MS)
            source.awaitQuiet()
        } while (source.busy())
    }

    /**
     * „Nur verschlüsselt“ sperrt [url]: gleich nach einem anderen Weg suchen, der Zuschauer wartet darauf. true: Es gibt jetzt einen, noch einmal
     * abspielen lohnt sich.
     */
    suspend fun now(url: String, stopped: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!ProviderTls.worthSearching(url, waiting = true)) return@withContext false
        val host = AppProxy.hostOf(url)
        val provider = source.providers().firstOrNull { p -> AppProxy.hostOf(p.url) == host || p.streams.any { AppProxy.hostOf(it) == host } }
        // Nur der Server dieses Senders: Der Zuschauer wartet.
        search(Provider(provider?.id ?: NONE, url, emptyList()), url, stopped) && ProviderTls.hasWay(url)
    }

    /** false: unterbrochen. */
    private suspend fun search(provider: Provider, first: String?, stopped: () -> Boolean): Boolean {
        val samples = if (provider.id == NONE) Samples(emptyList(), null) else source.samples(provider.id)
        val finished = ProviderTls.searchQuietly(provider.url, provider.streams, listOfNotNull(first) + samples.urls, samples.agent, stopped, waiting = first != null)
        log("Suche nach verschlüsselten Videos " + if (finished) "fertig: ${ProviderTls.status(provider.url, provider.streams)}" else "unterbrochen")
        return finished
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val CHECK_MS = 5_000L
        const val PAUSE_MS = 30_000L
    }
}
