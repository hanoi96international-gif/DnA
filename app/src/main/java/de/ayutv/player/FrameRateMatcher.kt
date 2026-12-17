package de.ayutv.player

import android.app.Activity
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.ayutv.player.FrameRatePolicy.Decision

/**
 * Passt die Bildwiederholrate des Fernsehers an die Bildrate des Videos an (50 Hz für deutsches TV, 23,976 Hz für
 * Filme) – schonend: OB und WANN umgeschaltet wird, entscheidet [FrameRatePolicy] (feste Live-Rate, erst wenn der Sender
 * läuft, nie schnell hintereinander, Schutz nach Problemen des Fernsehers).
 *
 * Ein Moduswechsel lässt HDMI neu synchronisieren (1–3 s schwarz); [onSwitch] meldet Beginn und Ende, damit der Player
 * so lange pausiert. Außerhalb eines Wechsels verlangt das Fenster immer genau den Modus, in dem der Fernseher gerade
 * läuft: So schaltet auch das System nicht von sich aus um (etwa auf seinen Standard, wenn das Fenster wechselt).
 */
class FrameRateMatcher(private val activity: Activity) {
    /** Letztes Ereignis der Anpassung (für den Kurzbericht, wenn die Bildrate nicht zum Fernseher passt). */
    @Volatile var lastEvent: String = ""
        private set
    private var listener: DisplayManager.DisplayListener? = null
    private val handler = Handler(Looper.getMainLooper())
    private val phone = de.ayutv.data.DeviceInfo.isPhone(activity)

    /** true = Fernseher schaltet um, false = fertig (oder Zeitüberschreitung). */
    var onSwitch: (Boolean) -> Unit = {}

    /** Das System hat den Wechsel nicht ausgeführt (Fire TV: „Originalbildrate anpassen“ aus). Einmal je Modus und App-Start. */
    var onIgnored: () -> Unit = {}

    /** Live-Rate: Familie, auf die Live-TV fest eingestellt wird (aus den bisher geschauten Sendern). */
    var liveHome: FrameRatePolicy.Family = FrameRatePolicy.Family.PAL

    var switching = false
        private set

    /** Zuletzt gewünschte Bildrate des laufenden Senders/Films (für spätere Prüfungen und nach einem Wechsel). */
    private var wantedFps = 0f
    private var wantedLive = false
    private val recheck = Runnable { if (wantedFps > 0f && visible()) match(wantedFps, wantedLive) }

    /** Player sichtbar: Ein geplanter Wechsel löst nicht aus, während die App im Hintergrund ist. */
    private fun visible(): Boolean = !activity.isFinishing &&
        ((activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ?: true)
    private var timeout: Runnable? = null
    private var settle: Runnable? = null

    /** Neuer Sender oder Film: Alles, was für den vorigen noch wartet, fällt weg. */
    fun onContentStart(live: Boolean) {
        handler.removeCallbacks(recheck)
        wantedFps = 0f
        wantedLive = live
        policy.onContentStart(live, SystemClock.elapsedRealtime())
    }

    /** Bildrate des laufenden Inhalts bekannt (gemerkt, gemeldet oder gemessen). Liefert true, wenn jetzt umgeschaltet wird. */
    @Suppress("DEPRECATION")
    fun match(frameRate: Float, live: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || frameRate <= 0f) return false
        // Handy: kein HDMI-Moduswechsel (Pause, schwarzes Bild). Der Player teilt dem System die Bildrate selbst mit
        // (Surface.setFrameRate), das Handy wählt nahtlos eine passende Bildwiederholrate (z. B. 50/100 Hz für 25 fps).
        if (phone) return false
        wantedFps = frameRate
        wantedLive = live
        handler.removeCallbacks(recheck)
        // Während eines Wechsels nichts Neues verlangen: Danach wird mit der dann gültigen Rate neu entschieden.
        if (switching || !visible()) return false
        val display = activity.windowManager.defaultDisplay ?: return false
        val mode = display.mode
        val current = FrameRatePolicy.Mode(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
        val modes = supportedModes(display, current.id)
        val now = SystemClock.elapsedRealtime()
        when (val decision = policy.decide(frameRate, live, current, modes, liveHome, now)) {
            is Decision.Stay -> {
                hold(current.id)
                if (live) keep(current)
                note(decision.note)
                return false
            }
            is Decision.Later -> {
                hold(current.id)
                note(decision.note)
                handler.postDelayed(recheck, (decision.atMs - now).coerceAtLeast(500L))
                return false
            }
            is Decision.Switch -> {
                val target = modes.firstOrNull { it.id == decision.modeId } ?: return false
                // Fürs Protokoll (Kurzbericht): Jeder Moduswechsel lässt HDMI neu verhandeln. Hängt danach der Fernseher,
                // lässt sich so ablesen, ob und wann die App kurz vorher umgeschaltet hat.
                de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Wechsel ${current.width}×${current.height} ${decision.note}")
                lastEvent = decision.note
                policy.noteSwitch(target.id, now, player = true)
                if (live) keep(target)
                startSwitch(target.id)
                val attributes = activity.window.attributes
                attributes.preferredDisplayModeId = target.id
                activity.window.attributes = attributes
                return true
            }
        }
    }

    @Suppress("DEPRECATION")
    fun currentRefreshRate(): Float = runCatching { activity.windowManager.defaultDisplay.refreshRate }.getOrDefault(0f)

    /** Gründe nur bei Änderung protokollieren: [match] wird oft aufgerufen (jede Formatmeldung, alle 5 min). */
    private fun note(text: String) {
        if (text == lastEvent) return
        lastEvent = text
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: $text")
    }

    /** Fenster verlangt genau den laufenden Modus (kein Wechsel, auch nicht vom System). */
    private fun hold(modeId: Int) {
        val attributes = activity.window.attributes
        if (attributes.preferredDisplayModeId == modeId) return
        attributes.preferredDisplayModeId = modeId
        activity.window.attributes = attributes
    }

    /** Für die Menüs merken (nur 50/60 Hz, bei 24 Hz liefe die Oberfläche ruckelig). */
    private fun keep(mode: FrameRatePolicy.Mode) {
        if (mode.refreshRate >= 47f) keptModeId = mode.id
    }

    fun reset() {
        // Nicht am Fenster drehen: Es geht ohnehin zu, und jede Änderung hier könnte einen Wechsel auslösen.
        wantedFps = 0f
        handler.removeCallbacks(recheck)
        finishSwitch()
    }

    @Suppress("DEPRECATION")
    private fun startSwitch(modeId: Int) {
        finishSwitch()
        switching = true
        onSwitch(true)
        de.ayutv.ui.UiPerformance.displaySwitching(Timing.MAX_SWITCH_MS + Timing.SETTLE_MS)
        val manager = activity.getSystemService(DisplayManager::class.java)
        val displayId = activity.windowManager.defaultDisplay.displayId
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (id != displayId || activity.windowManager.defaultDisplay.mode.modeId != modeId || settle != null) return
                policy.noteReached(modeId)
                de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Wechsel ausgeführt")
                lastEvent = "Wechsel ausgeführt"
                // Modus steht, der Fernseher braucht aber noch einen Moment für das neue HDMI-Signal: erst dann weiter.
                timeout?.let { handler.removeCallbacks(it) }
                timeout = null
                val s = Runnable { finishSwitch() }
                settle = s
                handler.postDelayed(s, Timing.SETTLE_MS)
            }
        }
        listener = l
        manager?.registerDisplayListener(l, handler)
        // Manche Geräte melden den Wechsel nicht (oder lehnen ihn ab): spätestens dann weiterspielen.
        val t = Runnable {
            timeout = null
            if (activity.windowManager.defaultDisplay.mode.modeId != modeId) {
                de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Wechsel nach ${Timing.MAX_SWITCH_MS / 1000} s nicht ausgeführt – Modus bis zum Neustart nicht mehr verlangt")
                lastEvent = "Fernseher hat den Wechsel nicht ausgeführt – bis zum Neustart kein neuer Versuch"
                if (keptModeId == modeId) keptModeId = 0
                if (policy.noteRefused(modeId)) onIgnored()
                // Wieder den Modus verlangen, in dem der Fernseher läuft: kein späterer Wechsel durch das System.
                hold(activity.windowManager.defaultDisplay.mode.modeId)
            } else policy.noteReached(modeId)
            finishSwitch()
        }
        timeout = t
        handler.postDelayed(t, Timing.MAX_SWITCH_MS)
    }

    private fun finishSwitch() {
        listener?.let { activity.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        listener = null
        timeout?.let { handler.removeCallbacks(it) }
        timeout = null
        settle?.let { handler.removeCallbacks(it) }
        settle = null
        if (switching) {
            switching = false
            onSwitch(false)
            // Mit der jetzt gültigen Rate neu entscheiden (meist: passt). Ein weiterer Wechsel käme frühestens nach dem
            // Mindestabstand der Regeln.
            if (wantedFps > 0f) handler.post(recheck)
        }
    }

    private object Timing {
        /** Nach dem Wechsel so lange warten, bis Bild und Ton weiterlaufen (Fernseher, Soundbar, AV-Receiver). */
        const val SETTLE_MS = 2_000L
        const val MAX_SWITCH_MS = 6_000L
    }

    companion object {
        private const val TAG = "AyuDisplay"

        /** Regeln und Verlauf für alle Fenster der App gemeinsam (Player und Menüs zählen gemeinsam). */
        val policy = FrameRatePolicy()

        /**
         * Vom Fernseher angebotene Modi. Fire OS fragt dafür jedes Mal den HDMI-Dienst (IAmazonHdmiServiceManager) – im
         * Hauptthread einmal 580 ms (Kurzbericht 12.12.: „FrameRateMatcher.match in Binder getSupportedModes“). Die Liste
         * ändert sich nur mit dem Fernseher (HDMI neu verbunden): einmal im Hintergrund holen, dann aus dem Speicher und
         * nebenbei auffrischen. Fehlt der laufende Modus in der Liste (anderer Fernseher), wird sofort neu gefragt.
         */
        @Volatile private var modesCache: List<FrameRatePolicy.Mode>? = null
        @Volatile private var modesAtMs = 0L
        private val modesLoading = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val MODES_REFRESH_MS = 5 * 60_000L

        private fun loadModes(display: android.view.Display): List<FrameRatePolicy.Mode> {
            val modes = display.supportedModes.map { FrameRatePolicy.Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
            modesCache = modes
            modesAtMs = SystemClock.elapsedRealtime()
            return modes
        }

        private fun refreshModesInBackground(display: android.view.Display) {
            if (!modesLoading.compareAndSet(false, true)) return
            kotlin.concurrent.thread(name = "ayu-display-modes", isDaemon = true) {
                try {
                    runCatching { loadModes(display) }
                } finally {
                    modesLoading.set(false)
                }
            }
        }

        /** Modi aus dem Speicher (nebenbei aufgefrischt); nur ohne passende Liste wird hier gefragt. */
        private fun supportedModes(display: android.view.Display, currentModeId: Int): List<FrameRatePolicy.Mode> {
            val cached = modesCache
            if (cached != null && cached.any { it.id == currentModeId }) {
                if (SystemClock.elapsedRealtime() - modesAtMs > MODES_REFRESH_MS) refreshModesInBackground(display)
                return cached
            }
            return loadModes(display)
        }

        /** Beim Öffnen des Players: die Modi schon im Hintergrund holen, bevor die Bildrate des ersten Senders feststeht. */
        @Suppress("DEPRECATION")
        fun prefetchModes(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            if (modesCache != null && SystemClock.elapsedRealtime() - modesAtMs <= MODES_REFRESH_MS) return
            val display = runCatching { activity.windowManager.defaultDisplay }.getOrNull() ?: return
            refreshModesInBackground(display)
        }

        /** Fernseher neu verbunden (HDMI): Liste beim nächsten Mal neu holen. */
        fun forgetModes() {
            modesCache = null
        }

        /**
         * Zuletzt für Live-TV gewählter 50/60-Hz-Modus. Die Menüs bleiben dabei, statt beim Verlassen des Players auf den
         * Standard zurückzuschalten: Sonst wird das Bild beim nächsten Sender wieder schwarz.
         */
        @Volatile var keptModeId = 0

        /**
         * HDMI getrennt oder wieder da (aus dem Player). Liefert den Grund, wenn deshalb jetzt der Schutz greift: Der
         * Fernseher war kurz nach einem Wechsel lange weg (Absturz, Neustart) – bis zum Neustart der App kein Wechsel mehr.
         */
        fun onHdmi(plugged: Boolean, switching: Boolean): String? {
            val trouble = policy.onHdmi(plugged, switching, SystemClock.elapsedRealtime()) ?: return null
            de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Schutz aktiv – $trouble. Bis zum Neustart der App keine Wechsel der Bildwiederholrate mehr")
            return trouble
        }

        /** Einstellung von Hand umgestellt: neu versuchen dürfen (Sperren und Schutz aufheben). */
        fun resetProtection() {
            policy.resetLocks()
        }

        /** Für den Kurzbericht. */
        fun summary(): String = policy.summary()

        /**
         * Player öffnet: genau den laufenden Modus verlangen (kein Wechsel beim Öffnen). Ohne Vorgabe schaltete der
         * Fernseher auf den Standard (60 Hz) und danach wieder auf 50 Hz – jedes Mal schwarz. Hat die App gerade erst
         * umgeschaltet (Menüs, der Fernseher ist noch dabei), dessen Ziel – nicht zurück in den alten Modus.
         */
        @Suppress("DEPRECATION")
        fun holdCurrent(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val current = runCatching { activity.windowManager.defaultDisplay.mode.modeId }.getOrDefault(0)
            val recent = SystemClock.elapsedRealtime() - policy.lastSwitchAt < RECENT_SWITCH_MS && policy.lastModeId != 0
            val wanted = if (recent) policy.lastModeId else current
            if (wanted == 0) return
            val attributes = activity.window.attributes
            if (attributes.preferredDisplayModeId == wanted) return
            attributes.preferredDisplayModeId = wanted
            activity.window.attributes = attributes
        }

        private const val RECENT_SWITCH_MS = 10_000L
        private val menuHandler = Handler(Looper.getMainLooper())
        private var menuRetry: Runnable? = null

        /**
         * In [activity] (Menüs) den gemerkten Modus anfordern, oder mit [enabled] = false wieder den Standard. Nach einem
         * Film (24 Hz) nicht sofort: Die Regeln geben den Zeitpunkt vor (kurz warten, Abstand, Ruhe nach HDMI-Problemen);
         * bis dahin bleibt der laufende Modus. [returnedAt] = Rückkehr in die Menüs.
         */
        @Suppress("DEPRECATION")
        fun applyKept(activity: Activity, enabled: Boolean, returnedAt: Long = SystemClock.elapsedRealtime()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            menuRetry?.let { menuHandler.removeCallbacks(it) }
            menuRetry = null
            val attributes = activity.window.attributes
            val wanted = if (enabled) keptModeId else 0
            val mode = runCatching { activity.windowManager.defaultDisplay.mode }.getOrNull()
            // Ausgeschaltet (von Hand in den Einstellungen) oder nichts zu ändern: gleich übernehmen.
            if (!enabled || mode == null || wanted == mode.modeId || (wanted == 0 && policy.lastModeId != mode.modeId)) {
                if (attributes.preferredDisplayModeId != wanted) {
                    attributes.preferredDisplayModeId = wanted
                    activity.window.attributes = attributes
                }
                return
            }
            val current = FrameRatePolicy.Mode(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
            val now = SystemClock.elapsedRealtime()
            when (val decision = policy.decideMenu(current, wanted, now, returnedAt)) {
                is Decision.Switch -> {
                    // Der Fernseher schaltet gleich um: Bild 1–3 s schwarz, das System hält Fenster und Grafik an. Die
                    // Ruckel-Messung der Menüs zählt das für sich.
                    de.ayutv.ui.UiPerformance.displaySwitching(Timing.MAX_SWITCH_MS + Timing.SETTLE_MS)
                    de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Menüs ${"%.2f".format(java.util.Locale.GERMANY, mode.refreshRate)} Hz → " +
                        if (wanted == 0) "Standard" else "gemerkter Modus")
                    policy.noteSwitch(wanted, now, player = false)
                    attributes.preferredDisplayModeId = wanted
                    activity.window.attributes = attributes
                }
                is Decision.Stay -> {
                    if (attributes.preferredDisplayModeId != current.id) {
                        attributes.preferredDisplayModeId = current.id
                        activity.window.attributes = attributes
                    }
                }
                is Decision.Later -> {
                    if (attributes.preferredDisplayModeId != current.id) {
                        attributes.preferredDisplayModeId = current.id
                        activity.window.attributes = attributes
                    }
                    val ref = java.lang.ref.WeakReference(activity)
                    val retry = Runnable {
                        menuRetry = null
                        val a = ref.get() ?: return@Runnable
                        val resumed = (a as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
                            ?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ?: !a.isFinishing
                        if (resumed && !a.isFinishing) applyKept(a, enabled = true, returnedAt = returnedAt)
                    }
                    menuRetry = retry
                    menuHandler.postDelayed(retry, (decision.atMs - now).coerceAtLeast(500L))
                }
            }
        }
    }
}
