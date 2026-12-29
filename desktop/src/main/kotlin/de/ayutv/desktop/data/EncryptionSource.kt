package de.ayutv.desktop.data

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.EncryptionSearch
import kotlinx.coroutines.delay

/**
 * Was die Suche nach verschlüsselten Videos unter Windows braucht. [inUse]: Läuft etwas, das die Verbindung zum Anbieter braucht? [stoppedAt]: Wann
 * lief zuletzt etwas?
 */
class EncryptionSource(private val store: Store, private val agent: () -> String, private val stoppedAt: () -> Long, private val inUse: () -> Boolean) : EncryptionSearch.Source {
    override suspend fun providers() = store.playlists.value.filter { it.enabled }.map { EncryptionSearch.Provider(it.id, it.url, streams(it.id)) }

    /** Je Server der Sender und Filme eine Adresse. */
    fun streams(id: Long): List<String> {
        val content = store.content.value[id] ?: return emptyList()
        val byHost = LinkedHashMap<String, String>()
        content.channels.forEach { s -> AppProxy.hostOf(s.url)?.let { byHost.putIfAbsent(it, s.url) } }
        content.movies.forEach { m -> AppProxy.hostOf(m.url)?.let { byHost.putIfAbsent(it, m.url) } }
        return byHost.values.toList()
    }

    override suspend fun samples(id: Long): EncryptionSearch.Samples {
        val own = (store.recentChannels() + store.favorites()).filter { it.playlistId == id }.distinctBy { it.key }.take(6).map { it.url }
        val content = store.content.value[id]
        val others = content?.channels.orEmpty().shuffled().distinctBy { it.group }.take(4).map { it.url } +
            content?.movies.orEmpty().shuffled().distinctBy { it.category }.take(2).map { it.url }
        return EncryptionSearch.Samples(own + others, agent())
    }

    override fun busy() = inUse() || AppProxy.gateClosed

    override suspend fun awaitQuiet() {
        while (System.currentTimeMillis() - stoppedAt() < QUIET_MS) delay(1_000)
    }

    private companion object {
        const val QUIET_MS = 30_000L
    }
}
