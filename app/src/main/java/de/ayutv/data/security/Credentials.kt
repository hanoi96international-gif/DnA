package de.ayutv.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import de.ayutv.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Passwörter (Xtream, OpenSubtitles) verschlüsselt speichern. Der Schlüssel liegt im Android-Keystore
 * (auf den meisten Geräten in der Hardware) und verlässt das Gerät nie; ohne ihn sind die gespeicherten
 * Werte unlesbar. Alte, unverschlüsselte Werte werden weiter gelesen und beim nächsten Speichern verschlüsselt.
 */
object Credentials {
    private const val TAG = "Credentials"
    private const val PREFIX = "enc1:"
    private const val ALIAS = "dna_tv_credentials"
    private const val PROBE = "dna_tv_probe"
    private const val IV_BYTES = 12

    /**
     * Schon entschlüsselte Werte (Geheimtext → Klartext). Vorher nur ein einziger Eintrag: Mehrere gespeicherte Geheimnisse
     * (Proxy, OpenSubtitles, DeepL …) verdrängten sich bei jedem Lesen der Einstellungen gegenseitig, und jedes Mal ging
     * es über den Keystore – im Kurzbericht 29.11. hielt das Live TV 370 ms im Hauptthread fest (@ Credentials.key).
     */
    private val revealed = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var cachedKey: SecretKey? = null

    fun isProtected(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    /** Verschlüsselt [plain]; schon verschlüsselte oder leere Werte bleiben, wie sie sind. */
    fun protect(plain: String?): String? {
        if (plain.isNullOrEmpty() || isProtected(plain)) return plain
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val data = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(data, Base64.NO_WRAP)
        }.getOrElse {
            // Keystore defekt (kommt auf einzelnen Geräten vor): lieber unverschlüsselt als gar nicht speichern.
            Log.w(TAG, "Verschlüsseln nicht möglich", it)
            plain
        }
    }

    /** Klartext eines gespeicherten Werts; null, wenn er sich nicht (oder gerade nicht) entschlüsseln lässt. */
    fun reveal(stored: String?): String? {
        if (stored.isNullOrEmpty() || !isProtected(stored)) return stored
        revealed[stored]?.let { return it }
        return runCatching {
            val data = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, data, 0, IV_BYTES))
            String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8)
        }.onSuccess {
            if (revealed.size > 64) revealed.clear()
            revealed[stored] = it
        }.getOrElse {
            Log.w(TAG, "Entschlüsseln nicht möglich", it)
            null
        }
    }

    /** Liegt der Schlüssel in der Hardware (TrustZone, StrongBox), aus der ihn auch das System nicht herausgeben kann? */
    fun inHardware(): Boolean = runCatching {
        val key = key(create = false)
        val info = javax.crypto.SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            .getKeySpec(key, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        @Suppress("DEPRECATION") info.isInsideSecureHardware
    }.getOrDefault(false)

    /** Arbeitet der Schlüsselspeicher gerade überhaupt? Mit einem Probeschlüssel, der gleich wieder verschwindet. */
    fun works(): Boolean = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, generate(PROBE))
        cipher.doFinal(ByteArray(16))
        keystore().deleteEntry(PROBE)
    }.isSuccess

    /** Der Schlüssel ist nachweislich nicht mehr zu gebrauchen: Der nächste [protect] legt einen neuen an. */
    @Synchronized
    fun forgetKey() {
        cachedKey = null
        runCatching { keystore().deleteEntry(ALIAS) }
    }

    private fun keystore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /**
     * „Diesen Schlüssel gibt es nicht“ sagt Android auch, wenn der Dienst nur gerade nicht antwortet. Ein neuer ersetzte dann den alten, und
     * alles damit Verschlüsselte wäre verloren. Beim Entschlüsseln entsteht deshalb nie einer, sonst erst, wenn der Dienst nachweislich
     * arbeitet und den alten auch dann nicht kennt.
     */
    @Synchronized
    private fun key(create: Boolean = true): SecretKey {
        cachedKey?.let { return it }
        fun existing() = (keystore().getKey(ALIAS, null) as? SecretKey)?.also { cachedKey = it }
        existing()?.let { return it }
        check(create && works()) { "Schlüssel nicht erreichbar" }
        return existing() ?: generate(ALIAS).also { cachedKey = it }
    }

    private fun generate(alias: String): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        generateKey()
    }
}
