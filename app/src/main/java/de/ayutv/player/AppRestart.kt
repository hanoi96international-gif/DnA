package de.ayutv.player

import de.ayutv.data.security.securePrefs
import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * App von selbst neu starten, wenn der Bild-Decoder des Geräts hängt (Kurzbericht 23.12. 23:20). Endet der Prozess der App, räumt
 * Android ihre Decoder ab – auch einen, der sich nicht mehr freigeben lässt. Danach öffnet [RestartActivity] denselben Sender
 * oder Film wieder. Das Gerät selbst darf eine App nicht neu starten.
 */
internal object AppRestart {
    enum class Decision {
        /** Jetzt neu starten. */
        RESTART,
        /** Half eben schon nicht: Decoder sperren, bis das Gerät neu startet ([DecoderQuarantine]), und mit dem eigenen weiter. */
        QUARANTINE,
        /** Aufnahme oder Download läuft in der App – nicht abreißen lassen, gleich hier mit dem eigenen Decoder weiter. */
        SOFTWARE,
        /** Der Decoder ist schon gesperrt, und der eigene schafft dieses Bild nicht (4K). */
        GIVE_UP,
        /** Niemand schaut hier zu (App nicht vorn, Bild-in-Bild, Übertragung zum Fernseher). */
        NOT_VISIBLE,
    }

    /** Hängt der Decoder so bald wieder, hilft ein Neustart der App nicht – sonst liefe das im Kreis. */
    const val AGAIN_AFTER_MS = 2 * 60 * 60_000L

    /** [blocked]: Der Decoder des Geräts ist schon gesperrt (siehe [DecoderQuarantine]). */
    fun decide(nowMs: Long, lastMs: Long, recording: Boolean, visible: Boolean, blocked: Boolean): Decision = when {
        !visible -> Decision.NOT_VISIBLE
        blocked -> Decision.GIVE_UP
        recording -> Decision.SOFTWARE
        nowMs - lastMs in 0 until AGAIN_AFTER_MS -> Decision.QUARANTINE
        else -> Decision.RESTART
    }

    fun lastMs(context: Context): Long = prefs(context).getLong(LAST, 0L)

    /** Gleich auf die Platte: Der Prozess endet wenige Sekunden später. */
    fun mark(context: Context, nowMs: Long) {
        prefs(context).edit().putLong(LAST, nowMs).commit()
    }

    /** Austauschbar für den Rundgang: Dort darf der Prozess nicht enden. */
    @Volatile var open: (Activity, Intent) -> Unit = { activity, intent ->
        // [RestartActivity] beendet diesen Prozess gleich von außen: Gesammelte Merkwerte vorher auf den Speicher.
        runCatching { de.ayutv.data.security.Vault.flush() }
        activity.startActivity(intent)
    }

    /** Prozess beenden, damit Android einen hängenden Decoder abräumt (im Rundgang ausgetauscht, sonst endete er mit). */
    @Volatile var end: () -> Unit = {
        // Merkwerte werden kurz gesammelt, bevor sie verschlüsselt auf den Speicher kommen: Hier endet alles, also jetzt.
        runCatching { de.ayutv.data.security.Vault.flush() }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun prefs(context: Context) = context.securePrefs("app_restart")
    private const val LAST = "last"
}
