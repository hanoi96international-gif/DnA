package de.ayutv.data

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Wärme des Geräts, wie Android sie selbst einstuft (ab Android 10): für den Bericht und als Hinweis im Player. Ein Stick hinter
 * dem Fernseher wird schnell warm; ab „heiß“ drosselt das System, und Aussetzer haben dann diesen Grund.
 */
class DeviceHeat {
    private var manager: PowerManager? = null
    private var listener: PowerManager.OnThermalStatusChangedListener? = null
    @Volatile private var onChange: ((level: Int, text: String) -> Unit)? = null
    @Volatile private var last = 0
    /** Drosselt das System gerade? Dann ruht, was nicht zum Abspielen gehört. */
    val hot: Boolean get() = last >= HOT

    /**
     * Meldet jede Änderung (auf dem Hauptthread), beim Start nur, wenn das Gerät schon warm ist.
     *
     * Android gibt den angemeldeten Empfänger auch nach dem Abmelden erst frei, wenn der Systemdienst selbst aufräumt. Er darf
     * deshalb weder die Seite noch [onChange] festhalten: Sonst blieb jeder geschlossene Player so lange ganz im Speicher.
     */
    fun start(context: Context, onChange: (level: Int, text: String) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || listener != null) return
        val app = context.applicationContext
        val power = app.getSystemService(PowerManager::class.java) ?: return
        val l = PowerManager.OnThermalStatusChangedListener { level ->
            if (level != last) {
                last = level
                this.onChange?.invoke(level, label(level))
            }
        }
        this.onChange = onChange
        // Manche Geräte bieten das nicht an: dann eben ohne.
        runCatching {
            power.addThermalStatusListener(app.mainExecutor, l)
            manager = power
            listener = l
        }
    }

    fun stop() {
        onChange = null
        val l = listener ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching { manager?.removeThermalStatusListener(l) }
        listener = null
        manager = null
    }

    companion object {
        /** Ab hier drosselt Android deutlich (THERMAL_STATUS_SEVERE). */
        const val HOT = 3

        /** Jetzige Stufe, null = dieses Gerät sagt es nicht. */
        fun now(context: Context): Int? =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null
            else runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }.getOrNull()

        fun label(level: Int): String = when (level) {
            0 -> "normal"
            1 -> "leicht warm"
            2 -> "warm"
            3 -> "heiß, das System drosselt"
            4 -> "sehr heiß, das System drosselt stark"
            else -> "überhitzt"
        }
    }
}
