package de.ayutv.data.security

import android.content.SharedPreferences
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Wie `SharedPreferences`, nur verschlüsselt auf dem Gerät ([SealedFiles]). Gelesen wird aus dem Arbeitsspeicher; [Editor.apply]
 * schreibt gleich darauf im Hintergrund, [Editor.commit] vor der Rückkehr.
 *
 * [old]: Werte aus der lesbaren Datei früherer Versionen (null = keine); [forget] löscht sie, sobald die verschlüsselte Fassung
 * sicher auf dem Speicher liegt.
 */
internal class SecurePrefs(
    private val file: File,
    private val files: SealedFiles,
    private val old: () -> Map<String, *>? = { null },
    private val forget: () -> Unit = {},
) : SharedPreferences {
    private val lock = Any()
    private val values: MutableMap<String, Any> by lazy { load() }
    private var pending: Future<*>? = null
    /** Stand der Werte und der zuletzt geschriebene: Mehrere schnelle Änderungen ergeben nur ein Schreiben. */
    private var version = 0L
    @Volatile private var saved = 0L
    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    private fun load(): MutableMap<String, Any> {
        val stored = files.read(file)?.let { runCatching { decode(it) }.getOrNull() }
        val former = runCatching { old() }.getOrNull() ?: return stored ?: HashMap()
        // Liegt beides da, brach der Umzug zwischen Schreiben und Löschen ab: Die verschlüsselte Fassung ist die neuere.
        val merged = stored ?: HashMap<String, Any>().apply { former.forEach { (key, value) -> if (value != null) put(key, value) } }
        runCatching {
            if (stored == null) files.write(file, encode(merged))
            forget()
        }
        return merged
    }

    override fun getAll(): Map<String, *> = synchronized(lock) { HashMap(values) }

    private inline fun <reified T> value(key: String?, default: T): T = synchronized(lock) { values[key] as? T ?: default }

    override fun getString(key: String?, defValue: String?): String? = value(key, defValue)
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? =
        synchronized(lock) { (values[key] as? Set<String>)?.toSet() ?: defValues }
    override fun getInt(key: String?, defValue: Int): Int = value(key, defValue)
    override fun getLong(key: String?, defValue: Long): Long = value(key, defValue)
    override fun getFloat(key: String?, defValue: Float): Float = value(key, defValue)
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = value(key, defValue)
    override fun contains(key: String?): Boolean = synchronized(lock) { key in values }
    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners += listener
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners -= listener
    }

    /** Wartet, bis alles Geänderte auf dem Speicher liegt. */
    fun flush() {
        synchronized(lock) { pending }?.let { runCatching { it.get() } }
    }

    private fun save(): Boolean = runCatching {
        synchronized(writing) {
            val (data, at) = synchronized(lock) { (if (saved == version) null else encode(values)) to version }
            if (data != null) {
                files.write(file, data)
                saved = at
            }
        }
    }.isSuccess

    private val writing = Any()

    private inner class Editor : SharedPreferences.Editor {
        /** Wert null = entfernen. */
        private val changes = LinkedHashMap<String, Any?>()
        private var clear = false

        private fun set(key: String?, value: Any?) = apply { if (key != null) synchronized(changes) { changes[key] = value } }

        override fun putString(key: String?, value: String?) = set(key, value)
        override fun putStringSet(key: String?, values: Set<String>?) = set(key, values?.toSet())
        override fun putInt(key: String?, value: Int) = set(key, value)
        override fun putLong(key: String?, value: Long) = set(key, value)
        override fun putFloat(key: String?, value: Float) = set(key, value)
        override fun putBoolean(key: String?, value: Boolean) = set(key, value)
        override fun remove(key: String?) = set(key, null)
        override fun clear() = apply { clear = true }

        override fun commit(): Boolean {
            change()
            return save()
        }

        override fun apply() {
            if (!change()) return
            synchronized(lock) { pending = WRITER.submit { save() } }
        }

        /** Übernimmt die Änderungen in den Arbeitsspeicher; true, wenn sich etwas geändert hat. */
        private fun change(): Boolean {
            val touched = ArrayList<String>()
            synchronized(lock) {
                val now = values
                synchronized(changes) {
                    if (clear) {
                        touched += now.keys - changes.keys
                        now.clear()
                    }
                    for ((key, value) in changes) {
                        if (now[key] == value) continue
                        if (value == null) now.remove(key) else now[key] = value
                        touched += key
                    }
                    changes.clear()
                    clear = false
                }
                if (touched.isNotEmpty()) version++
            }
            if (listeners.isNotEmpty()) touched.forEach { key -> listeners.forEach { it.onSharedPreferenceChanged(this@SecurePrefs, key) } }
            return touched.isNotEmpty()
        }
    }

    companion object {
        /** Ein Schreiber für alle: Der Speicher des Sticks ist langsam, mehrere zugleich bremsten nur. */
        private val WRITER = Executors.newSingleThreadExecutor { r -> Thread(r, "secure-prefs").apply { isDaemon = true } }

        internal fun encode(values: Map<String, Any>): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                fun text(s: String) = s.toByteArray().let { out.writeInt(it.size); out.write(it) }
                out.writeInt(values.size)
                for ((key, value) in values) {
                    text(key)
                    when (value) {
                        is String -> { out.writeByte('s'.code); text(value) }
                        is Int -> { out.writeByte('i'.code); out.writeInt(value) }
                        is Long -> { out.writeByte('l'.code); out.writeLong(value) }
                        is Float -> { out.writeByte('f'.code); out.writeFloat(value) }
                        is Boolean -> { out.writeByte('b'.code); out.writeBoolean(value) }
                        is Set<*> -> { out.writeByte('m'.code); out.writeInt(value.size); value.forEach { text(it as String) } }
                        else -> throw IllegalArgumentException("$key: ${value.javaClass}")
                    }
                }
            }
        }.toByteArray()

        internal fun decode(data: ByteArray): MutableMap<String, Any> = DataInputStream(ByteArrayInputStream(data)).use { input ->
            fun text() = ByteArray(input.readInt()).also(input::readFully).toString(Charsets.UTF_8)
            val out = HashMap<String, Any>()
            repeat(input.readInt()) {
                val key = text()
                out[key] = when (val type = input.readByte().toInt().toChar()) {
                    's' -> text()
                    'i' -> input.readInt()
                    'l' -> input.readLong()
                    'f' -> input.readFloat()
                    'b' -> input.readBoolean()
                    'm' -> List(input.readInt()) { text() }.toSet()
                    else -> throw IllegalArgumentException("Art $type")
                }
            }
            out
        }
    }
}
