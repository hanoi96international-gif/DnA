package de.ayutv.data.translate

import android.content.Context
import de.ayutv.data.security.securePrefs

/** Gelernte Namen je Serie (oder Film), damit auch die nächste Folge sie von der ersten Zeile an kennt. */
class SeriesNames(context: Context) {
    private val prefs = context.securePrefs("translation_names")

    fun get(key: String): Set<String> = TranslationNames.decode(prefs.getString(key, null).orEmpty())

    /** Neue Namen ergänzen; gibt alle bekannten zurück. */
    fun add(key: String, names: Set<String>): Set<String> {
        val known = get(key)
        val all = known + names
        if (all.size != known.size) prefs.edit().putString(key, TranslationNames.encode(all)).apply()
        return all
    }
}
