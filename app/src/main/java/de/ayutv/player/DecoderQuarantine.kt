package de.ayutv.player

import de.ayutv.data.security.securePrefs
import android.content.Context
import android.provider.Settings
import kotlin.math.abs

/**
 * Der Bild-Decoder des Geräts hängt, und auch ein Neustart der App half nicht: Bis das Gerät neu gestartet ist, fasst die App ihn
 * nicht mehr an. Sie dekodiert bis Full HD selbst – es gibt weiter ein Bild, und der Stick stürzt nicht ab. Vorher blieb nur
 * eine Meldung, und wer weiter umschaltete, riskierte wieder das grüne Bild (Kurzbericht 23.12. 23:20).
 */
internal object DecoderQuarantine {
    /** Kennzeichen eines Gerätestarts: Zähler von Android, sonst der ungefähre Zeitpunkt (Uhr minus Laufzeit, ms). */
    data class Boot(val count: Int, val atMs: Long) {
        fun same(other: Boot): Boolean =
            if (count > 0 && other.count > 0) count == other.count else abs(atMs - other.atMs) < CLOCK_SLACK_MS
    }

    /** Dieser Gerätestart (steht fest, solange die App läuft). */
    @Volatile private var known: Boolean? = null

    fun active(context: Context): Boolean {
        known?.let { return it }
        val p = prefs(context)
        val at = p.getLong(AT, 0L)
        return (at != 0L && Boot(p.getInt(COUNT, 0), at).same(boot(context))).also { known = it }
    }

    fun start(context: Context) {
        val now = boot(context)
        prefs(context).edit().putInt(COUNT, now.count).putLong(AT, now.atMs).commit()
        known = true
    }

    /** Nur für den Rundgang. */
    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
        known = false
    }

    private fun boot(context: Context) = Boot(
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0),
        System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime(),
    )

    private fun prefs(context: Context) = context.securePrefs("decoder_quarantine")
    private const val COUNT = "boot_count"
    private const val AT = "boot_at"
    private const val CLOCK_SLACK_MS = 10 * 60_000L
}
