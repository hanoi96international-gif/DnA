package de.ayutv.data.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Kommt ein Video lesbar an, sucht die App von selbst nach einem ganz verschlüsselten Weg ([ProviderTls.searchQuietly]), sobald niemand die
 * Verbindung zum Anbieter braucht. Bis 0.80.0 fand sie ihn nur, wenn der Nutzer in den Einstellungen nachsah.
 *
 * Sie fragt mit dem Zugang des Nutzers nach Sendern, und mancher Anbieter erlaubt nur eine Verbindung. Bis 0.80.5 begann sie schon nach 15 s ohne
 * Taste (Windows: 30 s nach dem letzten Bild) und nach jeder Unterbrechung 30 s später von vorn: Wer im Menü einen Sender aussuchte, bekam ihn dann
 * nicht oder nur schwarz, weil sein Zugang belegt war. Jetzt gilt überall dasselbe: [quietMs] Ruhe vorher und [pauseMs] Abstand danach.
 */
class EncryptionSearch(
    private val source: Source, private val quietMs: Long = QUIET_MS, private val pauseMs: Long = PAUSE_MS, private val checkMs: Long = CHECK_MS,
    private val log: (String) -> Unit,
) {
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
        /** Läuft gerade etwas, oder tut jemand etwas? Dann beginnt keine Suche, und eine laufende hört sofort auf. */
        fun busy(): Boolean
        /** So lange (ms) hat schon niemand etwas getan. */
        fun quietMs(): Long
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
            delay(pauseMs)
        }
    }

    /** Wartet, bis [quietMs] lang nichts lief und niemand etwas tat. Ein Sender kann auch ohne Taste enden, deshalb zählt beides. */
    private suspend fun awaitQuiet() {
        var idleSince = System.nanoTime()
        while (true) {
            if (source.busy()) idleSince = System.nanoTime()
            else if (minOf(source.quietMs(), (System.nanoTime() - idleSince) / 1_000_000) >= quietMs) return
            delay(checkMs)
        }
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

    internal companion object {
        private const val NONE = Long.MIN_VALUE
        private const val CHECK_MS = 5_000L
        const val QUIET_MS = 5 * 60_000L
        const val PAUSE_MS = 30 * 60_000L
    }
}
