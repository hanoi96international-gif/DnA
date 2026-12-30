package de.ayutv.ui

import android.content.Context
import android.database.ContentObserver
import android.provider.Settings
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer

/**
 * Wie schnell Animationen laufen (Entwickleroptionen von Android, 0 = keine). Compose fragt das System erst danach, wenn die erste Animation beginnt, und
 * zwar mitten im Hauptthread: Beim Start stand die Oberfläche dabei 471 ms (Kurzbericht 30.12.: „Start: AndroidUiDispatcher @ ? in
 * MemoryIntArray.nativeGet“). Deshalb liest die App den Wert selbst, neben dem Hauptthread, und gibt ihn Compose in jedem Fenster vor. Ändert ihn jemand,
 * gilt der neue sofort.
 */
object MotionScale : MotionDurationScale {
    private val factor = mutableFloatStateOf(1f)
    override val scaleFactor: Float get() = factor.floatValue

    /** Einmal je Prozess, bevor das erste Fenster entsteht. */
    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    fun install(context: Context) {
        val resolver = context.applicationContext.contentResolver
        WindowRecomposerPolicy.setFactory { window -> window.createLifecycleAwareWindowRecomposer(this) }
        fun read() {
            runCatching { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }.onSuccess { factor.floatValue = it.coerceIn(0f, 10f) }
        }
        Thread({
            // Ohne Handler meldet Android Änderungen auf einem eigenen Thread. Erst anmelden, dann lesen: Dazwischen geht nichts verloren.
            runCatching {
                resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) = read()
                })
            }
            read()
        }, "motion-scale").start()
    }
}
