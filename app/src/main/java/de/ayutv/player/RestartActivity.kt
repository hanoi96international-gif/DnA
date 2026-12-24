package de.ayutv.player

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import de.ayutv.MainActivity
import java.io.File

/**
 * Beendet die App und öffnet sie an derselben Stelle wieder (siehe [AppRestart]). Läuft im eigenen Prozess, damit sie das Ende
 * der App überlebt, und braucht nichts von ihr. Drückt man derweil die Home-Taste, wird nichts mehr geöffnet.
 */
class RestartActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var text: TextView
    private var shown = false
    private var waited = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Den Fernseher in seinem Modus lassen, sonst schaltete er auf 60 Hz und gleich wieder zurück – zweimal schwarz.
        FrameRateMatcher.withoutTransitionAnimation(this)
        FrameRateMatcher.holdCurrent(this)
        text = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            textSize = 20f
            setPadding(80, 40, 80, 40)
            text = "Der Bild-Decoder hängt. DnA-TV startet neu und macht gleich weiter …"
        }
        setContentView(text)
        handler.postDelayed(::endApp, SAVE_MS)
        handler.postDelayed(::openAgain, SAVE_MS + FREE_MS)
    }

    override fun onStart() {
        super.onStart()
        shown = true
    }

    override fun onStop() {
        super.onStop()
        shown = false
    }

    /** Nur genau den Prozess, der den Neustart wollte: Ein Dienst kann die App inzwischen schon frisch gestartet haben. */
    private fun endApp() {
        val pid = intent.getIntExtra(EXTRA_PID, 0)
        val own = getSystemService(ActivityManager::class.java)?.runningAppProcesses.orEmpty()
            .any { it.pid == pid && it.processName == packageName }
        if (own) Process.killProcess(pid)
    }

    private fun openAgain() {
        if (!shown) return finish()
        // Steckt der Prozess im Treiber fest, endet er nicht. Dann keinen zweiten Decoder daneben: nur noch der Stecker hilft.
        if (File("/proc/${intent.getIntExtra(EXTRA_PID, 0)}").exists()) {
            if (waited < STUCK_MS) {
                waited += 500
                handler.postDelayed(::openAgain, 500)
            } else text.text = "Das reicht diesmal nicht. " + DECODER_RESTART_TEXT
            return
        }
        startActivities(
            arrayOf(
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                Intent(this, PlayerActivity::class.java).putExtras(intent),
            )
        )
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Schon vorher weg (Zurück): die App trotzdem beenden, der hängende Decoder soll nicht bleiben.
        endApp()
        super.onDestroy()
    }

    companion object {
        const val DECODER_RESTART_TEXT = "Der Bild-Decoder dieses Geräts hängt. Bitte das Gerät neu starten – beim Fire TV den " +
            "Stecker kurz ziehen. Danach läuft alles wieder."
        /** Der Decoder ist gesperrt, dieses Bild ist für den eigenen zu groß. */
        const val NO_4K_TEXT = "4K geht erst wieder, wenn das Gerät neu gestartet ist (beim Fire TV den Stecker kurz ziehen): Sein " +
            "Bild-Decoder hängt. Alles bis Full HD läuft weiter."
        const val EXTRA_PID = "restart_pid"
        /** Zeit für die App, Filmposition und Bericht zu speichern. */
        private const val SAVE_MS = 3_000L
        /** Zeit für Android, den Decoder der beendeten App abzuräumen, bevor ein neuer kommt. */
        private const val FREE_MS = 3_000L
        private const val STUCK_MS = 8_000L

        /** [player] = Aufruf des Players, der danach wieder laufen soll. */
        fun intent(context: Context, player: Intent): Intent =
            Intent(context, RestartActivity::class.java).putExtras(player).putExtra(EXTRA_PID, Process.myPid())
    }
}
