package de.ayutv.player

import android.content.Context
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast

/**
 * Hält die verlangte Bildwiederholrate, während der Player schließt ([ScreenHandover]): ein durchsichtiger Hinweis von 1×1 Punkt.
 *
 * In dem Augenblick, in dem die Menüs den Player ablösen, zählt Android 11 beide zum Seitenwechsel und beachtet ihre Wünsche nicht
 * (ActivityRecord.setVisibility: „make sure the app is added to the opening apps list“, auch wenn sie schon sichtbar sind). Das dauert
 * nur Millisekunden, kann aber schon genügen, damit HDMI zweimal neu aushandelt. Ein Hinweis (Toast) gehört zu keiner Seite, sein
 * Wunsch gilt durchgehend. Text, Fokus oder Ton hat er nicht.
 *
 * Alles im Hauptthread.
 */
internal class RateHolder(context: Context) {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var toast: Toast? = null

    /** Sein Wunsch zählt (oder zählte schon). */
    var counted = false
        private set

    /** Zeigen. [ready] kommt, sobald sein Wunsch zählt. false: Dieses Gerät zeigt ihn nicht. */
    fun show(modeId: Int, refreshRate: Float, ready: () -> Unit): Boolean {
        if (misses >= MAX_MISSES || modeId == 0) return false
        // Android zeigt je App nur einen Hinweis auf einmal.
        toast?.let { runCatching { it.cancel() } }
        toast = null
        // Bis er eingeblendet ist (Animation des Systems, 500 ms), zählt auch sein Wunsch nicht.
        val scale = runCatching { Settings.Global.getFloat(app.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1f) }.getOrDefault(1f)
        val fadeMs = (FADE_MS * scale.coerceIn(0f, 2f)).toLong() + MARGIN_MS
        val dot = Dot(app, modeId, refreshRate) { handler.postDelayed({ counted = true; misses = 0; ready() }, fadeMs) }
        return runCatching {
            @Suppress("DEPRECATION")
            toast = Toast(app).apply {
                duration = Toast.LENGTH_LONG
                view = dot
                setGravity(Gravity.TOP or Gravity.START, 0, 0)
                show()
            }
        }.isSuccess
    }

    /** Der Player ist zu: Der Hinweis verschwindet, sobald der Seitenwechsel sicher vorbei ist. */
    fun release() {
        val shown = toast ?: return
        toast = null
        if (!counted) misses++
        handler.postDelayed({ runCatching { shown.cancel() } }, AFTER_MS)
    }

    private class Dot(context: Context, private val modeId: Int, private val rate: Float, private val onDrawn: () -> Unit) : View(context) {
        private var drawn = false

        /** Android legt die Angaben des Fensters fest und reicht sie hier durch, bevor es angemeldet wird. */
        override fun setLayoutParams(params: ViewGroup.LayoutParams?) {
            (params as? WindowManager.LayoutParams)?.let {
                it.preferredDisplayModeId = modeId
                it.preferredRefreshRate = rate
                it.width = 1
                it.height = 1
            }
            super.setLayoutParams(params)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(1, 1)

        override fun onDraw(canvas: Canvas) {
            if (drawn) return
            drawn = true
            onDrawn()
        }
    }

    private companion object {
        const val FADE_MS = 500f
        const val MARGIN_MS = 100L
        const val AFTER_MS = 1_200L

        /** So oft hintereinander nicht erschienen (Hinweise gesperrt): bis zum nächsten Start der App nicht mehr darauf warten. */
        const val MAX_MISSES = 2
        var misses = 0
    }
}
