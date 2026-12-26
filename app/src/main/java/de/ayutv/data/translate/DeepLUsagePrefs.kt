package de.ayutv.data.translate

import android.content.Context
import de.ayutv.data.security.securePrefs

/** Verbrauch bei DeepL auf Android: in den verschlüsselten Einstellungen der App. */
class DeepLUsagePrefs(context: Context) : DeepLUsage.Memory {
    private val prefs = context.securePrefs("deepl_usage")

    override fun text(name: String): String = prefs.getString(name, "").orEmpty()

    override fun number(name: String): Long = prefs.getLong(name, 0L)

    override fun write(texts: Map<String, String>, numbers: Map<String, Long?>) {
        val editor = prefs.edit()
        texts.forEach { (name, value) -> editor.putString(name, value) }
        numbers.forEach { (name, value) -> if (value == null) editor.remove(name) else editor.putLong(name, value) }
        editor.apply()
    }
}
