package de.ayutv.data.repo

import de.ayutv.data.attempt
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.Kept
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.db.TableChanges
import de.ayutv.data.parse.ProgrammeLabels
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import java.util.Calendar

/**
 * Was „Start“ zeigt und erst ausgerechnet werden muss. Es bleibt im Speicher wie alle Listen ([Kept]): Beim nächsten Öffnen steht die Seite
 * sofort ganz da und frischt nur auf, was von der Uhrzeit abhängt.
 */
class StartRows(private val content: ContentRepository, changes: TableChanges) {
    /** Zuletzt gesehene Sender. */
    val recentChannels = Kept(changes, "history", *ContentRepository.LIVE_TABLES) { content.recentLive.first().mapNotNull { content.channel(it.key) } }
    val recommendations = Kept(changes, "history", *ContentRepository.LIVE_TABLES) { content.recommendations() }

    // Die nächsten drei hängen auch an Favoriten, Verlauf und TV-Guide. Die Seite fragt sie deshalb bei jedem Öffnen und jeder Änderung neu
    // ab ([Kept.since]) und zeigt bis dahin den bisherigen Stand – nur keinen Sender, dessen Gruppe inzwischen ausgeblendet oder gesperrt ist.

    /** Was auf den Sendern der Seite gerade läuft, je EPG-Kennung. */
    // Titel und Partien entstehen im Hintergrund, bevor die Kacheln sie zeigen (siehe ProgrammeLabels).
    val playing = Kept(changes, *ContentRepository.GROUP_TABLES) { content.nowPlaying(channels()).also { ProgrammeLabels.prepare(it.values) } }

    /** „Jetzt live im Sport“: laufende Spiele aller Sender (auch Event-Sender mit Spiel im Namen). */
    val sport = Kept(changes, *ContentRepository.GROUP_TABLES) {
        val now = System.currentTimeMillis()
        content.sportEvents(hours = 1, now = now)
            .filter { it.programme.start <= now && it.programme.stop > now }
            .distinctBy { it.channel.key } // Schlüssel der Reihe müssen eindeutig sein
            .take(20)
            .also { list -> ProgrammeLabels.prepare(list.map { it.programme }) }
    }

    /** „Heute um 20:15“: was am Abend auf den eigenen Sendern (Favoriten, zuletzt gesehen, Vorschläge) beginnt; danach leer. */
    val evening = Kept(changes, *ContentRepository.GROUP_TABLES) {
        val evening = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 20); set(Calendar.MINUTE, 15); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        if (System.currentTimeMillis() >= evening) return@Kept emptyList<Pair<ChannelEntity, ProgrammeEntity>>()
        val channels = channels()
        val shows = content.nowPlaying(channels, evening + 60_000)
        channels.mapNotNull { c -> c.epgId?.let { shows[it] }?.let { c to it } }
            // Echte Abendsendungen: beginnen zwischen 19:55 und 20:30 (keine Sendung, die schon seit Stunden läuft).
            .filter { (_, p) -> p.start in (evening - 20 * 60_000)..(evening + 15 * 60_000) && p.stop - p.start >= 25 * 60_000 }
            .distinctBy { (_, p) -> p.title to p.start }
            .take(20)
            .also { list -> ProgrammeLabels.prepare(list.map { it.second }) }
    }

    /** Alle Sender, die auf der Seite vorkommen können. */
    private suspend fun channels(): List<ChannelEntity> =
        (content.favoriteChannels.first() + recentChannels.first() + recommendations.first().flatMap { it.channels }).distinctBy { it.key }

    /**
     * Nach jedem gesehenen Sender und jedem Favoriten gleich im Hintergrund neu lesen, was daran hängt – auch wenn gerade eine andere Seite
     * offen ist. Sonst fehlten beim Öffnen von „Start“ im ersten Bild genau diese Reihen, und alles darunter rutschte nach.
     */
    suspend fun keepReady() = combine(content.recentLive, content.favoriteKeys) { _, _ -> }.collect {
        attempt {
            content.favoriteChannels.first()
            content.continueWatching.first()
            recentChannels.first()
            recommendations.first()
        }
    }
}
