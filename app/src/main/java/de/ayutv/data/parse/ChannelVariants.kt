package de.ayutv.data.parse

import java.util.concurrent.ConcurrentHashMap

/**
 * Viele Anbieter führen denselben Sender mehrfach: „Sendername“, „Sendername“, „Sendername“, „Sendername“,
 * „Sendername“. In Listen erscheint er einmal, in der besten Fassung; fällt sie aus, springt der Player
 * auf die nächste. Gleich sind Sender derselben Playlist mit gleichem Namenskern (ohne Länder-Vorsatz,
 * Anbieter-Vorsatz und Qualitätsangaben). „Sendername“ und „Sendername“ bleiben verschieden.
 */
object ChannelVariants {
    private val keys = ConcurrentHashMap<String, String>()
    private const val NONE = "\u0000"

    /** Deutschsprachige Länder und Sender ohne Landesangabe gehören zusammen, alle anderen Länder bleiben für sich. */
    private val GERMAN = setOf(null, "de", "at", "ch")
    private const val LAND = '#'

    /**
     * Namenskern oder null, wenn der Name zu wenig hergibt, um sicher zusammenzufassen. Sender aus anderen Sprachräumen tragen ihr Land
     * dahinter: Gleichnamige Sender senden dort in einer anderen Sprache – bis 0.74.8 erschienen sie als ein Sender, mal mit dem
     * einen, mal mit dem anderen Bild, und teilten sich ein Programm.
     */
    fun key(name: String): String? {
        val cached = keys[name]
        if (cached != null) return cached.takeIf { it != NONE }
        val bare = EpgMatcher.withoutPrefix(name).ifBlank { name }
        val core = EpgMatcher.analyse(bare, isId = false)
        val strong = core.strong
        // Das Land steht meist im Vorsatz; ohne Vorsatz ist es schon bekannt.
        val land = if (bare == name) core.country else EpgMatcher.analyse(name, isId = false).country
        val key = if (strong.length >= 2 && strong.any { it.isLetter() }) strong + (if (land in GERMAN) "" else "$LAND$land") else null
        if (keys.size < 200_000) keys[name] = key ?: NONE
        return key
    }

    /** Der reine Namenskern aus [key], ohne Land. */
    fun core(key: String): String = key.substringBefore(LAND)

    /** Reihenfolge der Fassungen: Full-HD/HD, unbearbeitet (RAW), 4K, ohne Angabe, SD, Ersatz. */
    fun rank(name: String): Int {
        val n = " " + ChannelQuality.simplified(name) + " "
        val uhd = ChannelQuality.isUhd(n)
        return when {
            ChannelQuality.isBackup(n) -> 5
            !uhd && ("hd" in n || "1080" in n) && HD.containsMatchIn(n) -> 0
            "raw" in n && RAW.containsMatchIn(n) -> 1
            uhd -> 2
            ChannelQuality.isSd(n) -> 4
            else -> 3
        }
    }
    private val HD = Regex(Hid.s("GAxpSzwya2vzMXQ1KF0JaWsypyAYDA=="))
    private val RAW = Regex(Hid.s("GAwzTCMKdQ=="))

    /**
     * Eine Liste mit jedem Sender einmal: an der Stelle seines ersten Auftretens, in seiner besten Fassung.
     * [name] und [group] holen Name und Playlist aus den Einträgen (Sender verschiedener Playlists bleiben getrennt).
     */
    fun <T> merge(items: List<T>, name: (T) -> String, group: (T) -> Long, score: (T) -> Int = { rank(name(it)) }): List<T> {
        val best = LinkedHashMap<Any, T>(items.size)
        for (item in items) {
            val key: Any = key(name(item))?.let { group(item) to it } ?: Any()
            val current = best[key]
            if (current == null || score(item) < score(current)) best[key] = item
        }
        return best.values.toList()
    }

    /** Andere Fassungen desselben Senders aus [candidates], beste zuerst. */
    fun <T> alternatives(
        target: T,
        candidates: List<T>,
        name: (T) -> String,
        group: (T) -> Long,
        same: (T, T) -> Boolean,
        score: (T) -> Int = { rank(name(it)) },
    ): List<T> {
        val key = key(name(target)) ?: return emptyList()
        return candidates.filter { !same(it, target) && group(it) == group(target) && key(name(it)) == key }
            .sortedBy(score)
    }

    /** Gruppen von Fassungen desselben Senders (nur Sender mit mehr als einer Fassung). */
    fun <T> groups(items: List<T>, name: (T) -> String, group: (T) -> Long): List<List<T>> =
        items.groupBy { item -> key(name(item))?.let { group(item) to it } }.filterKeys { it != null }.values.filter { it.size > 1 }
}
