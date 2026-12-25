package de.ayutv.data.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import de.ayutv.Log
import java.io.File
import java.security.SecureRandom

/**
 * Hauptschlüssel der App: 32 zufällige Byte, einmal erzeugt. Mit ihm ist die Datenbank verschlüsselt, und daraus entstehen die
 * Schlüssel für Einstellungen und Dateien (siehe [Vault]). Gespeichert ist er nur versiegelt mit dem Schlüssel im Android-Keystore
 * (siehe [Credentials]) – ohne dieses Gerät ist er nicht zu gebrauchen.
 */
object DatabaseKey {
    internal const val PREFS = "db_key"
    private const val KEY = "key"
    private const val COPY = "db_key.sicher"
    /** So oft fragt die App einen stummen Schlüsselspeicher, jede halbe Sekunde einmal. Danach wartet [de.ayutv.KeyWaitActivity]. */
    internal const val PATIENCE = 6
    /** So oft muss ein arbeitender Schlüsselspeicher den Schlüssel verweigern, bevor er als verloren gilt. */
    internal const val REFUSALS = 5

    /**
     * [key]: der Schlüssel (immer vorhanden). [lost]: Ein gespeicherter Schlüssel ließ sich nicht mehr entschlüsseln
     * (Keystore zurückgesetzt) – es gibt einen neuen, eine damit verschlüsselte alte Datenbank ist nicht mehr lesbar.
     */
    class Result(val key: ByteArray, val lost: Boolean)

    /** Der Schlüsselspeicher des Geräts antwortet gerade nicht. Alles Gespeicherte ist noch da, nur nicht zu öffnen. */
    class Silent : IllegalStateException("Der Schlüsselspeicher des Geräts antwortet nicht")

    @Volatile private var known: Result? = null

    /** Liegt der Hauptschlüssel wirklich versiegelt da? false: Der Keystore dieses Geräts verweigert die Arbeit. */
    @Volatile var sealed = true
        private set

    /**
     * Je Prozess nur einmal beim Keystore. [create] = false (Übersetzer in eigenem Prozess): nie einen neuen anlegen – sonst
     * überschriebe er den der App. Antwortet der Keystore auch nach ein paar Sekunden nicht: [Silent]. Bis 0.75.0 galt der Schlüssel
     * dann als verloren, und die App ging mit leeren Playlists und Einstellungen auf.
     */
    @Synchronized
    fun obtain(context: Context, create: Boolean = true): Result {
        known?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val copy = File(context.filesDir, COPY)
        // Ohne diesen einen Wert ist alles andere unlesbar, auch jede zweite Fassung: Er liegt deshalb selbst zweimal da.
        val stored = listOfNotNull(prefs.getString(KEY, null), runCatching { copy.readText() }.getOrNull()?.takeIf(Credentials::isProtected)).distinct()
        val result = if (stored.isEmpty()) Result(if (create) create(prefs, copy) else random(), lost = false) else {
            val opened = open({ stored.firstNotNullOfOrNull { s -> decode(Credentials.reveal(s))?.let { s to it } } }, Credentials::works, Thread::sleep)
            when {
                opened != null -> {
                    val (value, key) = opened
                    // Beim Anlegen verweigerte der Keystore: jetzt nachholen, sobald er wieder arbeitet.
                    if (create) if (Credentials.isProtected(value)) keep(prefs, copy, value) else store(prefs, copy, key)
                    Result(key, lost = false)
                }
                create -> {
                    Credentials.forgetKey()
                    Result(create(prefs, copy), lost = true)
                }
                else -> Result(random(), lost = true)
            }
        }
        known = result
        return result
    }

    /**
     * Den gespeicherten Schlüssel öffnen, null = verloren. Das ist er erst, wenn der Keystore nachweislich arbeitet ([works]) und ihn
     * mehrmals nacheinander trotzdem nicht herausgibt. Arbeitet er nicht (kurz nach dem Gerätestart möglich): [Silent].
     */
    internal fun <T : Any> open(reveal: () -> T?, works: () -> Boolean, pause: (Long) -> Unit): T? {
        var refused = 0
        var silent = 0
        while (true) {
            reveal()?.let { return it }
            if (works()) refused++ else { refused = 0; silent++ }
            if (refused >= REFUSALS) return null
            if (silent >= PATIENCE) throw Silent()
            pause(500)
        }
    }

    private fun decode(plain: String?): ByteArray? =
        plain?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }?.takeIf { it.size == 32 }

    private fun random() = ByteArray(32).also { SecureRandom().nextBytes(it) }

    private fun create(prefs: SharedPreferences, copy: File): ByteArray = random().also { store(prefs, copy, it) }

    private fun store(prefs: SharedPreferences, copy: File, raw: ByteArray) {
        val plain = Base64.encodeToString(raw, Base64.NO_WRAP)
        var value = Credentials.protect(plain)
        for (attempt in 1..3) {
            if (Credentials.isProtected(value)) break
            Thread.sleep(200L * attempt)
            value = Credentials.protect(plain)
        }
        sealed = Credentials.isProtected(value)
        keep(prefs, copy, value.orEmpty())
    }

    /** An beiden Stellen ablegen, wo er dort noch nicht steht. Die zweite bekommt ihn nur versiegelt. */
    private fun keep(prefs: SharedPreferences, copy: File, value: String) {
        // commit (nicht apply): Der Schlüssel muss sicher gespeichert sein, bevor die Datenbank damit verschlüsselt wird.
        if (prefs.getString(KEY, null) != value) prefs.edit().putString(KEY, value).commit()
        runCatching {
            if (!Credentials.isProtected(value)) copy.delete()
            else if (!copy.isFile || copy.readText() != value) {
                val fresh = File(copy.path + ".neu")
                fresh.outputStream().use { it.write(value.toByteArray()); it.fd.sync() }
                if (!fresh.renameTo(copy)) error("Umbenennen fehlgeschlagen")
            }
        }.onFailure { Log.w("DatabaseKey", "Zweite Fassung des Schlüssels", it) }
    }
}
