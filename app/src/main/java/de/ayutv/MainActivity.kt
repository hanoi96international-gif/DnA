package de.ayutv

import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import de.ayutv.ui.LocalContainer
import de.ayutv.ui.AyuRoot
import de.ayutv.ui.components.FitToScreen
import de.ayutv.ui.components.hasTouchscreen
import de.ayutv.ui.keepWindowPrivate
import de.ayutv.ui.theme.AyuTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Siehe [de.ayutv.ui.UiPerformance.describesTask]. */
    override fun setTaskDescription(description: android.app.ActivityManager.TaskDescription?) {
        if (de.ayutv.ui.UiPerformance.describesTask(this)) super.setTaskDescription(description)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        de.ayutv.player.FrameRateMatcher.withoutTransitionAnimation(this)
        keepWindowPrivate()
        val container = (application as AyuApp).container
        if (hasTouchscreen()) hideSystemBars()
        // Kurzes Intro nur beim echten Start (nicht nach Drehen o. Ä.), passend zum Design (Standard: keins).
        // Schwaches Gerät: kein Intro, die Zeit gehört dem Laden der App.
        var intro by androidx.compose.runtime.mutableStateOf(savedInstanceState == null && !de.ayutv.ui.UiPerformance.reduced)
        // Die Oberfläche malt ihren Hintergrund selbst über den ganzen Bildschirm (AppBackground). Den des Fensters zeichnete der
        // Grafikchip bei jedem Bild unsichtbar darunter mit. Handys behalten ihn (Ränder neben Kamera und Leisten).
        if (!hasTouchscreen()) window.decorView.post { window.setBackgroundDrawable(null) }
        setContent {
            CompositionLocalProvider(LocalContainer provides container) {
                AyuTheme {
                    FitToScreen {
                        androidx.compose.foundation.layout.Box {
                            AyuRoot()
                            if (!hasTouchscreen() || de.ayutv.ui.home.Idle.onTouchForTest) de.ayutv.ui.home.AmbientScreen(idle)
                            if (intro) when (de.ayutv.ui.theme.AyuColors.theme) {
                                de.ayutv.ui.theme.UiTheme.PRESTIGE -> de.ayutv.ui.theme.PrestigeIntro { intro = false }
                                de.ayutv.ui.theme.UiTheme.NORDLICHT -> de.ayutv.ui.theme.AuroraIntro { intro = false }
                                de.ayutv.ui.theme.UiTheme.HANNOVER -> de.ayutv.ui.theme.StadiumIntro { intro = false }
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
        handleSearchIntent(intent)
        // Ist beim letzten Mal etwas abgestürzt, den Grund zeigen (zum Fotografieren und Melden). Ermittelt abseits des
        // Hauptthreads: Dafür liest die App das Systemprotokoll bzw. die Stapel aller Threads – auf dem Fire TV teils Sekunden.
        if (savedInstanceState == null) lifecycleScope.launch(BackgroundErrors.handler) {
            val app = applicationContext
            // Erst löschen, was vom letzten Schließen noch offen ist, sonst entstünde der Bericht aus schon fälligen Spuren.
            runCatching { (app as AyuApp).traces.catchUp() }
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                CrashReport.takePending(app)?.also { de.ayutv.data.Diagnostics.saveCrash(app, it) }
            } ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("Beim letzten Mal ist etwas schiefgegangen")
                .setMessage("$report\n\nAlles Weitere steht im Fehlerbericht: Einstellungen → Netz & Daten → Fehlerbericht.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSearchIntent(intent)
    }

    /** Sprachassistent oder Suche des Systems: Begriff direkt in der Suche öffnen. */
    private fun handleSearchIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEARCH) return
        val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
        (application as AyuApp).container.searchRequests.value = query
    }

    /** Für den Ruhebildschirm: wann zuletzt bedient wurde, und ob er gerade zu sehen ist. */
    internal val idle = de.ayutv.ui.home.Idle()

    /** Berührung oder Maus; Tasten siehe [dispatchKeyEvent]. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        de.ayutv.data.UserFirst.touched()
    }

    /** Suchtaste der Fernbedienung öffnet die Suche. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        de.ayutv.data.UserFirst.touched()
        // Ruhebildschirm sichtbar: Die Taste beendet ihn nur (und wirkt nicht im Menü dahinter).
        if (idle.touch()) {
            idle.swallowUntilUp = event.action == KeyEvent.ACTION_DOWN
            return true
        }
        if (idle.swallowUntilUp) {
            if (event.action == KeyEvent.ACTION_UP) idle.swallowUntilUp = false
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH) {
            if (event.action == KeyEvent.ACTION_UP) (application as AyuApp).container.searchRequests.value = ""
            return true
        }
        // Wie lange der Hauptthread mit der Taste beschäftigt ist (Fokuswechsel, Klick): Android meldet das nirgends, im
        // Kurzbericht stand es nur als „vorher belegt“ beim nächsten Bild.
        val started = de.ayutv.ui.UiPerformance.keyStarted()
        try {
            return super.dispatchKeyEvent(event)
        } finally {
            de.ayutv.ui.UiPerformance.keyFinished(started, down = event.action == KeyEvent.ACTION_DOWN)
        }
    }

    /**
     * In der Übersicht der letzten Apps legt Android ein Bild der Menüs ab (Sender, Filme): ohne Inhalt. Bis Android 12 geht das nur, indem
     * das Fenster beim Verlassen als vertraulich gilt. Der Fernseher zeigt keine solchen Bilder, dort bliebe nur die Arbeit.
     */
    private fun hideFromRecents(leaving: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 33) return setRecentsScreenshotEnabled(false)
        if (!hasTouchscreen()) return
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        if (leaving) window.addFlags(secure) else window.clearFlags(secure)
    }

    /** Abmeldung der HDMI-Beobachtung der Menüs (siehe [onResume]). */
    private var stopHdmiWatch: (() -> Unit)? = null

    /** Wartende Vorbereitung der Übersetzer (siehe [onResume]); endet, sobald die Menüs verlassen werden. */
    private var prepareJob: kotlinx.coroutines.Job? = null

    /**
     * Zurück im Menü (kein Film läuft, genug Speicher frei): Übersetzer vorbereiten, die während
     * eines Films keinen Platz hatten. Beim nächsten Film passen sie dann neben die Wiedergabe.
     */
    override fun onResume() {
        super.onResume()
        hideFromRecents(false)
        de.ayutv.player.PlayerActivity.menusInFront()
        // Zurück aus dem Player: Ruhebildschirm aus, die Zeit läuft neu.
        idle.touch()
        idle.showing = false
        // Menüs in der Bildwiederholrate des zuletzt geschauten Senders lassen (bei „Fest 50 Hz“: 50 Hz): Kein Umschalten
        // (schwarzes Bild) beim Verlassen des Players und keins beim nächsten Sender mit derselben Rate.
        de.ayutv.player.FrameRateMatcher.applyKept(this, enabled = true)
        // HDMI auch in den Menüs beobachten: Hier schaltet die App bei „Fest 50 Hz“ um. Ist der Fernseher danach nicht
        // erreichbar, bleibt die Anpassung aus (Schutz).
        stopHdmiWatch?.invoke()
        stopHdmiWatch = de.ayutv.player.FrameRateMatcher.watchHdmi(this) {
            android.widget.Toast.makeText(this, de.ayutv.player.FrameRateMatcher.PROTECT_HINT, android.widget.Toast.LENGTH_LONG).show()
        }
        de.ayutv.data.net.SecureTunnel.retry()
        // Neue Version bei GitHub? (höchstens jede halbe Stunde nachfragen, siehe Updater.check)
        (application as AyuApp).container.let { c -> c.scope.launch { c.updates.check() } }
        if (!de.ayutv.data.translate.OnDeviceTranslator.hasPendingPreparation(filesDir)) return
        val container = (application as AyuApp).container
        prepareJob?.cancel()
        prepareJob = lifecycleScope.launch(BackgroundErrors.handler) {
            // Nicht gleich beim Zurückkommen aus dem Player: Das Laden der Modelle (gut 200 MB, alle Kerne) fiel genau in
            // die ersten Bilder der Startseite (Kurzbericht 12.12.: 92 % der Bilder auf „Start“ über 25 ms). Erst, wenn
            // eine Weile keine Taste gedrückt wurde; wer vorher einen Film startet, schiebt es aufs nächste Mal.
            while (true) {
                val quietMs = android.os.SystemClock.elapsedRealtime() - idle.lastInput
                if (quietMs >= PREPARE_QUIET_MS) break
                kotlinx.coroutines.delay(PREPARE_QUIET_MS - quietMs)
            }
            container.scope.launch {
                runCatching { de.ayutv.data.repo.Translators.remote.preparePending() }
                    .onSuccess { de.ayutv.Log.i("DnAPrepare", "Vorbereitet: $it") }
                de.ayutv.data.repo.Translators.remote.release()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        hideFromRecents(true)
        prepareJob?.cancel()
        prepareJob = null
        stopHdmiWatch?.invoke()
        stopHdmiWatch = null
    }

    /** Nicht mehr zu sehen (Startseite des Geräts, Player): Beim Zurückkommen stehen gleich die Menüs da, nicht erst der Ruhebildschirm. */
    override fun onStop() {
        super.onStop()
        idle.showing = false
    }

    private companion object {
        /** So lange ohne Taste in den Menüs, bevor die Übersetzer vorbereitet werden. */
        const val PREPARE_QUIET_MS = 30_000L
    }
}

/** Handy/Tablet: Vollbild wie auf dem Fernseher, Statusleiste und Navigation nur nach Wischen vom Rand. */
fun android.app.Activity.hideSystemBars() {
    androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
        hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
