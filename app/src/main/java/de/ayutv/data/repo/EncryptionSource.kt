package de.ayutv.data.repo

import de.ayutv.AppContainer
import de.ayutv.data.UserFirst
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.EncryptionSearch
import kotlinx.coroutines.flow.first

/** Was die Suche nach verschlüsselten Videos auf dem Fire TV und dem Handy braucht. */
class EncryptionSource(private val container: AppContainer) : EncryptionSearch.Source {
    override suspend fun providers() = container.db.playlists().all().filter { it.enabled }.map {
        EncryptionSearch.Provider(it.id, it.url, container.db.channels().originsOf(it.id) + container.db.vod().originsOf(it.id))
    }

    override suspend fun samples(id: Long): EncryptionSearch.Samples {
        val seen = container.db.history().recentLiveKeys(12).mapNotNull { container.db.channels().byKey(it) }
        val own = (seen + container.db.channels().favorites()).filter { it.playlistId == id }.distinctBy { it.key }.take(6)
        return EncryptionSearch.Samples(
            own.map { it.url } + container.db.channels().anyOf(id, 4) + container.db.vod().anyOf(id, 2),
            own.firstOrNull()?.userAgent ?: container.settings.settings.first().userAgent,
        )
    }

    /** Eine Taste genügt: Wer blättert, startet vielleicht gleich einen Sender, und dann muss die Verbindung frei sein. */
    override fun busy() = container.watching || UserFirst.quietMs() < 1_000 || de.ayutv.ui.UiPerformance.previewPlaying || container.recordings.running ||
        ChannelCheck.running || de.ayutv.player.PlayerActivity.activeTv != null || AppProxy.gateClosed

    override suspend fun awaitQuiet() = UserFirst.awaitQuiet(15_000, atMostMs = 10 * 60_000L)
}
