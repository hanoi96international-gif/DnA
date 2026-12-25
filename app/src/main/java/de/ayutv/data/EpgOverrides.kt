package de.ayutv.data

import android.content.Context
import de.ayutv.data.parse.EpgMatcher
import de.ayutv.data.parse.GuidePlausibility
import de.ayutv.data.parse.StreamEvidence

/**
 * Von Hand gewählte TV-Guide-Zuordnung je Sender (Schlüssel des Senders → Kennung im EPG). Gilt über
 * jedes Neuladen hinweg, auch wenn der Anbieter dem Sender eine falsche Kennung gibt.
 *
 * Getrennt davon: was der Sender-Strom nahelegt ([StreamEvidence]) – das gilt nur, solange es sich bestätigt.
 */
class EpgOverrides(context: Context) {
    private val prefs = context.getSharedPreferences("epg_overrides", Context.MODE_PRIVATE)
    private val learned = context.getSharedPreferences("epg_learned", Context.MODE_PRIVATE)

    fun get(channelKey: String): String? = prefs.getString(channelKey, null)

    fun set(channelKey: String, guideId: String?) {
        prefs.edit().apply { if (guideId == null) remove(channelKey) else putString(channelKey, guideId) }.apply()
        learned.edit().remove(channelKey).apply()
    }

    fun all(): Map<String, String> = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    private fun evidence(channelKey: String) = StreamEvidence.decode(learned.getString(channelKey, null))

    /** Laut Strom läuft auf dem Sender [title]; im TV-Guide steht das unter [storage]. */
    fun learn(channelKey: String, storage: String, title: String, now: Long = System.currentTimeMillis()) {
        learned.edit().putString(channelKey, StreamEvidence.add(evidence(channelKey), storage, title, now).encode()).apply()
    }

    /** Der TV-Guide unter [storage], an dem der Sender gerade hängt, passt zum Strom. */
    fun confirm(channelKey: String, storage: String?, now: Long = System.currentTimeMillis()) {
        val old = evidence(channelKey) ?: return
        val new = StreamEvidence.confirm(old, storage, now)
        learned.edit().apply { if (new == null) remove(channelKey) else putString(channelKey, new.encode()) }.apply()
    }

    /** Aus dem Strom gelernte Zuordnungen, die sich bestätigt haben. */
    fun learned(now: Long = System.currentTimeMillis()): Map<String, String> = learned.all.mapNotNull { (key, value) ->
        StreamEvidence.decode(value as? String)?.takeIf { it.holds(now) }?.let { key to it.storage }
    }.toMap()

    /**
     * Einmal je Playlist: Bis 0.74.8 standen die automatischen Zuordnungen nach einem einzigen Treffer zwischen den von Hand
     * gewählten und galten für immer. Betroffen sind nur Sport-Sender, die an einem Eintrag derselben Senderreihe hängen
     * ([StreamGuideCheck] zog nie woandershin um). [names]: Sender dieser Playlist (Schlüssel → Name). Liefert, wie viele wegfielen.
     */
    fun dropOldAutomatic(playlistId: Long, names: Map<String, String>): Int {
        val done = "bereinigt:$playlistId"
        if (names.isEmpty() || learned.contains(done)) return 0
        val old = all().filter { (key, guideId) -> names[key]?.let { automatic(it, guideId) } == true }.keys
        prefs.edit().apply { old.forEach(::remove) }.apply()
        learned.edit().putString(done, "").apply()
        return old.size
    }

    companion object {
        fun automatic(name: String, guideId: String): Boolean =
            GuidePlausibility.isSportChannel(name) && EpgMatcher.familyOf(EpgMatcher.coreOf(name)).let { family ->
                family.length >= 3 && family == EpgMatcher.familyOf(EpgMatcher.analyse(guideId, isId = true).strong)
            }
    }
}
