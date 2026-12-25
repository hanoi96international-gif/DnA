package de.ayutv.data.security

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/**
 * Hauptschlüssel der App: 32 zufällige Byte, einmal erzeugt. Mit ihm ist die Datenbank verschlüsselt, und daraus entstehen die
 * Schlüssel für Einstellungen und Dateien (siehe [Vault]). Gespeichert ist er nur versiegelt mit dem Schlüssel im Android-Keystore
 * (siehe [Credentials]) – ohne dieses Gerät ist er nicht zu gebrauchen.
 */
object DatabaseKey {
    internal const val PREFS = "db_key"
    private const val KEY = "key"

    /**
     * [key]: der Schlüssel (immer vorhanden). [lost]: Ein gespeicherter Schlüssel ließ sich nicht mehr entschlüsseln
     * (Keystore zurückgesetzt) – es gibt einen neuen, eine damit verschlüsselte alte Datenbank ist nicht mehr lesbar.
     */
    class Result(val key: ByteArray, val lost: Boolean)

    @Volatile private var known: Result? = null

    /** Liegt der Hauptschlüssel wirklich versiegelt da? false: Der Keystore dieses Geräts verweigert die Arbeit. */
    @Volatile var sealed = true
        private set

    /**
     * Je Prozess nur einmal beim Keystore. [create] = false (Übersetzer in eigenem Prozess): nie einen neuen anlegen – sonst
     * überschriebe er den der App, falls der Keystore gerade nicht antwortet.
     */
    @Synchronized
    fun obtain(context: Context, create: Boolean = true): Result {
        known?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY, null)
        val result = if (stored == null) Result(if (create) create(prefs) else random(), lost = false) else {
            // Der Keystore antwortet kurz nach dem Gerätestart manchmal noch nicht: ein paar Mal versuchen, bevor der
            // Schlüssel als verloren gilt.
            var plain: String? = null
            for (attempt in 0 until 5) {
                plain = Credentials.reveal(stored)
                if (plain != null) break
                Thread.sleep(300L * (attempt + 1))
            }
            val key = plain?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }?.takeIf { it.size == 32 }
            when {
                key != null -> {
                    // Beim Anlegen verweigerte der Keystore: jetzt nachholen, sobald er wieder arbeitet.
                    if (create && !Credentials.isProtected(stored)) store(prefs, key)
                    Result(key, lost = false)
                }
                create -> Result(create(prefs), lost = true)
                else -> Result(random(), lost = true)
            }
        }
        known = result
        return result
    }

    private fun random() = ByteArray(32).also { SecureRandom().nextBytes(it) }

    private fun create(prefs: android.content.SharedPreferences): ByteArray = random().also { store(prefs, it) }

    private fun store(prefs: android.content.SharedPreferences, raw: ByteArray) {
        val plain = Base64.encodeToString(raw, Base64.NO_WRAP)
        var value = Credentials.protect(plain)
        for (attempt in 1..3) {
            if (Credentials.isProtected(value)) break
            Thread.sleep(200L * attempt)
            value = Credentials.protect(plain)
        }
        sealed = Credentials.isProtected(value)
        // commit (nicht apply): Der Schlüssel muss sicher gespeichert sein, bevor die Datenbank damit verschlüsselt wird.
        prefs.edit().putString(KEY, value).commit()
    }
}
