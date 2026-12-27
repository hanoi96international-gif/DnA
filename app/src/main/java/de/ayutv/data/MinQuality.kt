package de.ayutv.data

/** Mindestqualität der Sender (Fire TV, Handy und Windows): Bekannt schlechtere erscheinen nicht. */
enum class MinQuality(val label: String, val height: Int) {
    ALL("Alle", 0),
    HD("ab HD (720p)", 720),
    FHD("ab Full HD (1080p)", 1080),
    UHD("nur 4K", 2160);

    fun next(): MinQuality = entries[(ordinal + 1) % entries.size]
}
