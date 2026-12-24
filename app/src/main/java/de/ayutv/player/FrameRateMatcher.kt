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
 * läuft: So schaltet auch das System nicht von sich aus um (etwa auf seinen Standard, wenn das Fenster wechselt) – siehe
 * [demand].
 *
 * „Fest 50 Hz“ geht einen eigenen Weg: Dort verlangen alle Fenster der App immer 50 Hz, auch wenn der Fernseher gerade mit einer
 * anderen Rate läuft ([keepFixed], Regeln in [FixedRateGuard]).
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

    /** Der Fernseher springt immer wieder zurück: Hinweis, wie sich die Rate am Fire TV fest einstellen lässt. Einmal je App-Start. */
    var onBounces: () -> Unit = {}

    /** Live-Rate: Familie, auf die Live-TV fest eingestellt wird (aus den bisher geschauten Sendern). */
    var liveHome: FrameRatePolicy.Family = FrameRatePolicy.Family.PAL

    var switching = false
        private set

    /** Zuletzt gewünschte Bildrate des laufenden Senders/Films (für spätere Prüfungen und nach einem Wechsel). */
    private var wantedFps = 0f
    private var wantedLive = false
    private val recheck = Runnable { if (wantedFps > 0f) match(wantedFps, wantedLive) }

    /** Player sichtbar: Ein geplanter Wechsel löst nicht aus, während die App im Hintergrund ist. */
    private fun visible(): Boolean = !activity.isFinishing &&
        ((activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ?: true)

    private var waitingForStart = false

    /** Noch nicht (oder nicht mehr) sichtbar: neu prüfen, sobald der Player sichtbar wird – nicht vorher, nicht im Takt. */
    private fun recheckWhenVisible() {
        if (waitingForStart || activity.isFinishing) return
        val owner = activity as? androidx.lifecycle.LifecycleOwner ?: return
        waitingForStart = true
        owner.lifecycle.addObserver(object : androidx.lifecycle.LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: androidx.lifecycle.Lifecycle.Event) {
                if (event != androidx.lifecycle.Lifecycle.Event.ON_START && event != androidx.lifecycle.Lifecycle.Event.ON_DESTROY) return
                source.lifecycle.removeObserver(this)
                waitingForStart = false
                if (event == androidx.lifecycle.Lifecycle.Event.ON_START) handler.post(recheck)
            }
        })
    }
    private var timeout: Runnable? = null
    private var settle: Runnable? = null

    /** „Fest 50 Hz“: feste Rate unabhängig vom Inhalt (0 = aus, die Rate richtet sich nach Sender/Film). */
    private var fixedFps = 0f

    /** Neuer Sender oder Film: Alles, was für den vorigen noch wartet, fällt weg. */
    fun onContentStart(live: Boolean) {
        policy.onContentStart(live, SystemClock.elapsedRealtime())
        // Feste Rate hängt nicht am Inhalt: Ein geplanter Wechsel dorthin bleibt.
        if (fixedFps > 0f) return
        handler.removeCallbacks(recheck)
        wantedFps = 0f
        wantedLive = live
    }

    /**
     * „Fest 50 Hz“: Der Player läuft immer mit [FIXED_FPS]. Steht der Fernseher schon dort (Menüs haben beim Öffnen der App
     * umgestellt), passiert nichts; sonst stellt [keepFixed] um und achtet weiter darauf, egal was läuft.
     */
    fun matchFixed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || phone) return
        // Schutz des Fernsehers: Die Einstellung geht gerade auf „Aus“ – hier nicht wieder einschalten.
        if (policy.protection.isNotEmpty()) return
        fixedFps = FIXED_FPS
        wantedFps = FIXED_FPS
        wantedLive = false
        handler.removeCallbacks(recheck)
        watching = java.lang.ref.WeakReference(this)
        // Direkt geöffnet (Fire-TV-Empfehlungen): Die Einstellung ist hier schon gelesen, in den Menüs noch nicht angekommen.
        if (!fixedMode) configure(fixed = true)
        if (!visible()) recheckWhenVisible()
        keepFixed()
    }

    /** Bildrate des laufenden Inhalts bekannt (gemerkt, gemeldet oder gemessen). Liefert true, wenn jetzt umgeschaltet wird. */
    @Suppress("DEPRECATION")
    fun match(frameRate: Float, live: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || frameRate <= 0f) return false
        // Handy: kein HDMI-Moduswechsel (Pause, schwarzes Bild). Der Player teilt dem System die Bildrate selbst mit
        // (Surface.setFrameRate), das Handy wählt nahtlos eine passende Bildwiederholrate (z. B. 50/100 Hz für 25 fps).
        if (phone) return false
        // Feste Rate: Bildrate des Inhalts zählt nicht.
        if (fixedFps > 0f) {
            matchFixed()
            return switching
        }
        wantedFps = frameRate
        wantedLive = live
        handler.removeCallbacks(recheck)
        // Während eines Wechsels nichts Neues verlangen: Danach wird mit der dann gültigen Rate neu entschieden.
        if (switching) return false
        if (!visible()) {
            recheckWhenVisible()
            return false
        }
        watching = java.lang.ref.WeakReference(this)
        val display = activity.windowManager.defaultDisplay ?: return false
        val mode = display.mode
        val current = FrameRatePolicy.Mode(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
        val modes = supportedModes(display, current.id)
        val now = SystemClock.elapsedRealtime()
        when (val decision = policy.decide(frameRate, live, current, modes, liveHome, now)) {
            is Decision.Stay -> {
                demand(activity, current.id, current.refreshRate)
                if (live) keep(current)
                note(decision.note)
                tellBounces(now)
                return false
            }
            is Decision.Later -> {
                val hold = modes.firstOrNull { it.id == decision.holdModeId } ?: current
                demand(activity, hold.id, hold.refreshRate)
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
                receiver.restless(now)
                if (live) keep(target)
                startSwitch(target.id)
                demandAnew(activity, target.id, target.refreshRate, current.id, current.refreshRate)
                return true
            }
        }
    }

    private fun tellBounces(now: Long) {
        if (bouncesTold || !policy.bounces && !policy.restless(now)) return
        bouncesTold = true
        onBounces()
    }

    /** Hat der Fernseher einen Modus, in dem 24 Bilder/s aufgehen (24, 48, 72, 120 Hz)? */
    @Suppress("DEPRECATION")
    fun hasFilmMode(): Boolean = runCatching {
        val display = activity.windowManager.defaultDisplay
        supportedModes(display, display.mode.modeId).any { m -> (m.refreshRate / 24f).let { kotlin.math.abs(it - kotlin.math.round(it)) < 0.01f && it > 0.9f } }
    }.getOrDefault(true)

    @Suppress("DEPRECATION")
    fun currentRefreshRate(): Float = runCatching { activity.windowManager.defaultDisplay.refreshRate }.getOrDefault(0f)

    /** Gründe nur bei Änderung protokollieren: [match] wird oft aufgerufen (jede Formatmeldung, alle 5 min). */
    private fun note(text: String) {
        if (text == lastEvent) return
        lastEvent = text
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: $text")
    }

    /** Für die Menüs merken (nur 50/60 Hz, bei 24 Hz liefe die Oberfläche ruckelig). */
    private fun keep(mode: FrameRatePolicy.Mode) {
        if (mode.refreshRate >= 47f) keptModeId = mode.id
    }

    /** Der Fernseher hat den verlangten Modus verlassen: gleich nach den Regeln neu entscheiden. true = dieser Player kümmert sich. */
    private fun onLeft(): Boolean {
        if (wantedFps <= 0f || switching || !visible()) return false
        match(wantedFps, wantedLive)
        return true
    }

    fun reset() {
        // Nicht am Fenster drehen: Es geht ohnehin zu, und jede Änderung hier könnte einen Wechsel auslösen.
        wantedFps = 0f
        fixedFps = 0f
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
            if (fixedFps > 0f) {
                // Feste Rate: Der Wunsch bleibt stehen, [keepFixed] versucht es weiter.
                if (activity.windowManager.defaultDisplay.mode.modeId != modeId) note("Fernseher hat noch nicht auf 50 Hz umgeschaltet – die App versucht es weiter")
            } else if (activity.windowManager.defaultDisplay.mode.modeId != modeId) {
                if (policy.noteRefused(modeId)) {
                    de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Wechsel nach ${Timing.MAX_SWITCH_MS / 1000} s nicht ausgeführt – Modus bis zum Neustart nicht mehr verlangt")
                    lastEvent = "Fernseher hat den Wechsel nicht ausgeführt – bis zum Neustart kein neuer Versuch"
                    if (keptModeId == modeId) keptModeId = 0
                    onIgnored()
                    // Wieder den Modus verlangen, in dem der Fernseher läuft: kein späterer Wechsel durch das System.
                    activity.windowManager.defaultDisplay.mode.let { demand(activity, it.modeId, it.refreshRate) }
                } else {
                    // Er lief darin schon: später noch einmal (die Regeln bestimmen, wann).
                    de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Wechsel nach ${Timing.MAX_SWITCH_MS / 1000} s nicht ausgeführt – später noch einmal")
                    lastEvent = "Fernseher hat den Wechsel nicht ausgeführt – später noch einmal"
                }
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
        private var bouncesTold = false

        /** Regeln und Verlauf für alle Fenster der App gemeinsam (Player und Menüs zählen gemeinsam). */
        val policy = FrameRatePolicy()

        /** Handy: Den Bildschirm steuert das System, hier nichts festhalten. Ändert sich nie, daher nur einmal fragen. */
        @Volatile private var phoneDevice: Boolean? = null
        private fun isPhone(activity: Activity) = phoneDevice ?: de.ayutv.data.DeviceInfo.isPhone(activity).also { phoneDevice = it }

        /**
         * Das Fenster verlangt ab jetzt diesen Modus (0 = keine Vorgabe) – mit Nummer UND Bildwiederholrate.
         *
         * Die Nummer allein genügt nicht: Android 11 (Fire OS 8) beachtet sie nicht, solange ein Fenster animiert oder auf
         * einen Seitenwechsel wartet (RefreshRatePolicy.getPreferredModeId liefert dann 0). Bei jedem Öffnen und Schließen des
         * Players galt so kurz gar keine Vorgabe, und der Fernseher sprang von 50 auf den Standard (59,94 Hz). Die App hielt
         * das für einen Rückfall des Fernsehers und blieb dort (Kurzbericht 23.12.: „Fernseher ist von selbst
         * zurückgeschaltet“, HDMI verband sich gut 2 s nach dem Öffnen des Players neu). Die Bildwiederholrate dagegen gilt auch während der
         * Animation (DisplayContent, DisplayManagerService.setDisplayPropertiesInternal). Sie muss genau die des Modus sein.
         */
        private fun demand(activity: Activity, modeId: Int, refreshRate: Float) {
            val rate = if (modeId == 0 || isPhone(activity)) 0f else refreshRate
            policy.noteDemanded(modeId)
            val attributes = activity.window.attributes
            if (attributes.preferredDisplayModeId == modeId && attributes.preferredRefreshRate == rate) return
            attributes.preferredDisplayModeId = modeId
            attributes.preferredRefreshRate = rate
            activity.window.attributes = attributes
        }

        /**
         * Umstellen. Verlangt das Fenster den Modus schon (der Fernseher ist zurückgesprungen, etwa weil HDMI neu verhandelt
         * hat), ändert dieselbe Angabe nichts: Android gibt nur eine Änderung an den Bildschirm weiter. Dann kurz den laufenden
         * Modus verlangen – dabei schaltet nichts um – und gleich darauf den gewünschten.
         */
        private fun demandAnew(activity: Activity, modeId: Int, refreshRate: Float, currentId: Int, currentRate: Float) {
            if (activity.window.attributes.preferredDisplayModeId != modeId || currentId == modeId) return demand(activity, modeId, refreshRate)
            demand(activity, currentId, currentRate)
            val ref = java.lang.ref.WeakReference(activity)
            menuHandler.postDelayed({
                val a = ref.get()?.takeIf { !it.isFinishing } ?: return@postDelayed
                // Inzwischen anders entschieden (Einstellung aus, anderer Modus): nicht dazwischenfunken.
                if (a.window.attributes.preferredDisplayModeId == currentId) demand(a, modeId, refreshRate)
            }, RELEASE_MS)
        }

        private const val RELEASE_MS = 300L

        /** Player, der zuletzt über die Bildrate entschieden hat (für [watchModes]). */
        private var watching: java.lang.ref.WeakReference<FrameRateMatcher>? = null

        /** Wann der Player zuletzt öffnete und HDMI sich zuletzt meldete: zeigt im Bericht, was dem Rücksprung vorausging. */
        private var playerOpenedAt = 0L
        private var hdmiAt = 0L

        private fun circumstances(): String {
            val now = SystemClock.elapsedRealtime()
            return listOfNotNull(
                playerOpenedAt.takeIf { it > 0 && now - it < 30_000 }?.let { "${(now - it) / 1000} s nach dem Öffnen des Players" },
                hdmiAt.takeIf { it > 0 && now - it < 15_000 }?.let { "${(now - it) / 1000} s nach einer HDMI-Meldung" },
                policy.lastSwitchAt.takeIf { it > 0 && now - it < 60_000 }?.let { "${(now - it) / 1000} s nach dem Umstellen" },
            ).joinToString(", ")
        }

        /** Bildwiederholrate eines Modus aus dem Speicher (0 = unbekannt; dafür wird der HDMI-Dienst nicht eigens gefragt). */
        private fun rateOf(modeId: Int): Float = modesCache?.firstOrNull { it.id == modeId }?.refreshRate ?: 0f

        /**
         * Fernseher: Menüs und Player ohne Fensteranimation wechseln. Zweite Sicherung neben [demand]: Neuere Android-Fassungen
         * beachten während einer Animation auch die Bildwiederholrate nicht. Welche Animation ein Seitenwechsel bekommt, bestimmt
         * das oberste undurchsichtige Fenster: beim Schließen des durchsichtigen Players ([ScreenHandover]) also das der Menüs.
         * In onCreate aufrufen.
         */
        fun withoutTransitionAnimation(activity: Activity) {
            if (!isPhone(activity)) activity.window.setWindowAnimations(de.ayutv.R.style.AyuActivityAnimationNone)
        }

        private var modeWatch: DisplayManager.DisplayListener? = null

        /**
         * Für den Kurzbericht mitzählen, wenn der Fernseher den verlangten Modus verlässt, ohne dass die App es wollte – so
         * zeigt der nächste Bericht, ob das noch vorkommt. Einmal je App-Start, im Hauptthread.
         */
        private fun watchModes(activity: Activity) {
            if (modeWatch != null || isPhone(activity)) return
            val manager = activity.applicationContext.getSystemService(DisplayManager::class.java) ?: return
            fun mode() = runCatching { manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode }.getOrNull()
            var seen = mode()?.modeId ?: 0
            val watch = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                    if (fixedMode) onDisplayChangedFixed()
                    val now = mode() ?: return
                    if (now.modeId == seen) return
                    seen = now.modeId
                    receiver.restless(SystemClock.elapsedRealtime())
                    if (!policy.leftDemanded(now.modeId)) return
                    val at = java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY).format(java.util.Date()) +
                        circumstances().let { if (it.isEmpty()) "" else ", $it" }
                    // Erst kurz danach zählen: Geht die App gerade in den Hintergrund, darf das System umschalten.
                    menuHandler.postDelayed({
                        if (!policy.noteLeft(at)) return@postDelayed
                        de.ayutv.player.dna.engine.DnaLog.w(TAG,
                            "Anzeige: um $at auf ${now.physicalWidth}×${now.physicalHeight} ${"%.2f".format(java.util.Locale.GERMANY, now.refreshRate)} Hz " +
                                "gesprungen, ohne dass die App es verlangt hat (Modus ${now.modeId})")
                        // Immer noch falsch: gleich zurückstellen. Bis 0.74.3 fiel es erst beim nächsten Nachsehen auf (alle 5 min).
                        // („Fest 50 Hz“: darum kümmert sich [keepFixed].)
                        if (fixedMode || !policy.isOff(mode()?.modeId ?: return@postDelayed)) return@postDelayed
                        if (watching?.get()?.onLeft() != true) menuActivity?.get()?.takeIf(::resumed)?.let { applyKept(it, enabled = true) }
                    }, LEFT_CHECK_MS)
                }
            }
            runCatching { manager.registerDisplayListener(watch, menuHandler) }.onSuccess { modeWatch = watch }
        }

        private const val LEFT_CHECK_MS = 2_500L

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

        /** Nach dem Laden im Hauptthread ausführen (auch wenn das Laden schon lief, als danach gefragt wurde). */
        @Volatile private var afterLoad: (() -> Unit)? = null

        private fun refreshModesInBackground(display: android.view.Display, then: (() -> Unit)? = null) {
            if (then != null) afterLoad = then
            if (!modesLoading.compareAndSet(false, true)) return
            kotlin.concurrent.thread(name = "ayu-display-modes", isDaemon = true) {
                try {
                    runCatching { loadModes(display) }
                } finally {
                    modesLoading.set(false)
                }
                afterLoad?.let {
                    afterLoad = null
                    menuHandler.post(it)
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
            if (modesCache != null && modesAtMs != 0L && SystemClock.elapsedRealtime() - modesAtMs <= MODES_REFRESH_MS) return
            val display = runCatching { activity.windowManager.defaultDisplay }.getOrNull() ?: return
            refreshModesInBackground(display)
        }

        /** Fernseher neu verbunden (HDMI): Liste beim nächsten Mal neu holen. */
        fun forgetModes() {
            // „Fest 50 Hz“ braucht die Liste durchgehend: Sie wird gleich danach neu geholt ([prefetchModes]).
            if (fixedMode) modesAtMs = 0L else modesCache = null
        }

        /**
         * Zuletzt für Live-TV gewählter 50/60-Hz-Modus. Die Menüs bleiben dabei, statt beim Verlassen des Players auf den
         * Standard zurückzuschalten: Sonst wird das Bild beim nächsten Sender wieder schwarz.
         */
        @Volatile var keptModeId = 0

        /** Was der Receiver an Dolby/DTS annimmt: Während HDMI umschaltet, zählen Hänger und Antworten nicht. */
        private val receiver get() = de.ayutv.player.dna.engine.DnaEngineCore.receiver

        /**
         * HDMI getrennt oder wieder da (aus dem Player). Liefert den Grund, wenn deshalb jetzt der Schutz greift: Der
         * Fernseher war kurz nach einem Wechsel lange weg (Absturz, Neustart) – bis zum Neustart der App kein Wechsel mehr.
         */
        fun onHdmi(plugged: Boolean, switching: Boolean): String? {
            val now = SystemClock.elapsedRealtime()
            hdmiAt = now
            receiver.hdmi(plugged, now)
            guard.noteHdmi(plugged, now)
            val trouble = policy.onHdmi(plugged, switching, now, strikes = if (fixedMode) FIXED_STRIKES else 1)
            if (trouble == null) {
                // Wieder da: Der Fernseher (oder Receiver) bietet vielleicht andere Modi an, auch dieselben mit neuen Nummern.
                if (plugged && fixedMode) menuHandler.post { onDisplayChangedFixed() }
                return null
            }
            de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Schutz aktiv – $trouble. Anpassung der Bildwiederholrate ausgeschaltet")
            // Dauerhaft: Die Einstellung geht auf „Aus“ (bleibt über den Neustart der App), wieder an nur von Hand.
            onProtect?.invoke(trouble)
            return trouble
        }

        /** Hinweis, wenn der Schutz greift. */
        const val PROTECT_HINT = "Der Fernseher war nach dem Umschalten der Bildrate nicht erreichbar. Zum Schutz hat DnA-TV die " +
            "Anpassung ausgeschaltet (Einstellungen → Wiedergabe → „Bildwiederholrate anpassen“)."

        /** Schutz greift: Einstellung dauerhaft ausschalten (setzt die App beim Start). */
        @Volatile var onProtect: ((String) -> Unit)? = null

        /**
         * HDMI-Meldungen in den Menüs verfolgen (auch dort schaltet die App um, bei „Fest 50 Hz“ sogar nur dort). Liefert
         * die Abmeldung. Die erste Meldung ist der jetzige Stand: nur „verbunden“ zählt (beendet eine frühere Trennung).
         */
        fun watchHdmi(activity: Activity, onTrouble: () -> Unit): () -> Unit {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || de.ayutv.data.DeviceInfo.isPhone(activity)) return {}
            var before: Boolean? = null
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    val plugged = intent.getIntExtra(android.media.AudioManager.EXTRA_AUDIO_PLUG_STATE, 1) != 0
                    val was = before
                    before = plugged
                    if (was == null && !plugged) return
                    if (was == plugged) return
                    if (was != null) de.ayutv.player.dna.engine.DnaLog.w(TAG, if (plugged) "HDMI (Menüs): Fernseher wieder verbunden" else "HDMI (Menüs): getrennt")
                    if (onHdmi(plugged, switching = false) != null) onTrouble()
                }
            }
            val ok = runCatching {
                androidx.core.content.ContextCompat.registerReceiver(activity, receiver,
                    android.content.IntentFilter(android.media.AudioManager.ACTION_HDMI_AUDIO_PLUG), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            }.isSuccess
            return { if (ok) runCatching { activity.unregisterReceiver(receiver) } }
        }

        /** „Fest 50 Hz“ eingeschaltet (aus den Einstellungen, laufend übernommen). */
        @Volatile var fixedMode = false
            private set

        /** Rate für „Fest 50 Hz“. */
        const val FIXED_FPS = 50f

        /** Einstellung übernommen: Bei einer Änderung die Menüs gleich danach richten. */
        fun configure(fixed: Boolean) {
            if (fixed == fixedMode) return
            val wasFixed = fixedMode
            fixedMode = fixed
            guard.reset()
            menuHandler.removeCallbacks(fixedCheck)
            menuHandler.post {
                if (fixed) return@post keepFixed()
                val a = menuActivity?.get() ?: return@post
                // Weg von „Fest 50 Hz“: Die Menüs bleiben bei den 50 Hz, statt deswegen umzuschalten.
                if (wasFixed) {
                    @Suppress("DEPRECATION")
                    runCatching { a.windowManager.defaultDisplay.mode }.getOrNull()?.takeIf { it.refreshRate >= 47f }?.let { keptModeId = it.modeId }
                }
                if (resumed(a)) applyKept(a, enabled = true)
            }
        }

        private var menuActivity: java.lang.ref.WeakReference<Activity>? = null

        // ---------------------------------------------------------------- „Fest 50 Hz“

        private val guard = FixedRateGuard()

        /** Bei „Fest 50 Hz“ greift der Schutz erst beim zweiten Mal (siehe [FrameRatePolicy.onHdmi]). */
        private const val FIXED_STRIKES = 2

        /** Offene Fenster der App (Menüs, Player): Alle verlangen dieselbe Rate, denn jederzeit kann ein anderes vorn sein. */
        private val windows = ArrayList<java.lang.ref.WeakReference<Activity>>()

        private fun addWindow(activity: Activity) {
            windows.removeAll { ref -> ref.get().let { it == null || it === activity || it.isDestroyed } }
            windows += java.lang.ref.WeakReference(activity)
        }

        /** Direkt hinter [activity] liegen die Menüs in derselben Aufgabe (nicht: ein anderer Player, die Startseite des Geräts). */
        fun menusBehind(activity: Activity): Boolean {
            val behind = windows.mapNotNull { it.get() }.lastOrNull { it !== activity && !it.isDestroyed }
            return behind is de.ayutv.MainActivity && !behind.isFinishing && behind.taskId == activity.taskId
        }

        /** Der Player, der zuletzt geöffnet wurde und noch offen ist. */
        fun playerInFront(): PlayerActivity? = openWindows().lastOrNull { it is PlayerActivity } as? PlayerActivity

        private fun openWindows() = windows.mapNotNull { it.get() }.filter { !it.isDestroyed && !it.isFinishing }

        private fun inFront(a: Activity) =
            (a as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ?: true

        /** Von neuem verlangen besteht aus zwei Schritten ([demandAgain]): dazwischen nichts anderes tun. */
        private var demandingAgain = false
        private val fixedCheck = Runnable { keepFixed() }
        private var fixedTold = false

        /** Läuft der Fernseher richtig, genügt ein gelegentlicher Blick: Rücksprünge meldet Android von selbst. */
        private const val FIXED_CHECK_MS = 30_000L

        /**
         * „Fest 50 Hz“: Alle Fenster verlangen 50 Hz in der jetzigen Auflösung – immer, auch wenn der Fernseher gerade mit einer
         * anderen Rate läuft. Steht er falsch und kommt nicht von selbst zurück, verlangt die App den Modus nach [FixedRateGuard]
         * von neuem. Aufrufen, sooft sich etwas geändert haben könnte: Ohne Grund passiert nichts. Hauptthread.
         */
        private fun keepFixed() {
            menuHandler.removeCallbacks(fixedCheck)
            if (!fixedMode || demandingAgain || policy.protection.isNotEmpty()) return
            val open = openWindows()
            val any = open.lastOrNull(::inFront) ?: open.lastOrNull() ?: return
            if (isPhone(any)) return
            @Suppress("DEPRECATION")
            val display = runCatching { any.windowManager.defaultDisplay }.getOrNull() ?: return
            val mode = runCatching { display.mode }.getOrNull() ?: return
            val now = SystemClock.elapsedRealtime()
            // Modi aus dem Speicher; fehlen sie, im Hintergrund holen und dann hierher zurück (nicht im Hauptthread fragen).
            val modes = modesCache?.takeIf { list -> list.any { it.id == mode.modeId } }
            if (modes == null || reloadPending) reloadModes(display)
            if (modes == null && !FrameRatePolicy.fits(mode.refreshRate, FIXED_FPS)) {
                // Bis dahin bleibt stehen, was die Fenster verlangen. Ein neues verlangt nichts und ließe das System wählen.
                val known = guard.demandedModeId.takeIf { rateOf(it) > 0f }
                open.filter { it.window.attributes.preferredDisplayModeId == 0 }.forEach {
                    demand(it, known ?: mode.modeId, if (known != null) rateOf(known) else mode.refreshRate)
                }
                return
            }
            val current = FrameRatePolicy.Mode(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
            val plan = guard.plan(current, modes.orEmpty(), FIXED_FPS, front = open.any(::inFront), now = now)
            val target = plan.demand
            // Sofort und in jedem Fall: Kein Fenster der App verlangt noch die falsche Rate.
            open.forEach { demand(it, target.id, target.refreshRate) }
            policy.observe(current.id)
            if (plan.fresh) {
                noteFixedSwitch(target, now)
                de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: fest 50 Hz, ${hz(current.refreshRate)} → ${hz(target.refreshRate)} Hz")
            }
            fun checkAt(at: Long) = menuHandler.postDelayed(fixedCheck, (at - now).coerceAtLeast(500L))
            when (val step = plan.step) {
                FixedRateGuard.Step.Hidden -> Unit
                FixedRateGuard.Step.Fine -> {
                    tellPlayer("steht auf ${hz(current.refreshRate)} Hz")
                    checkAt(now + FIXED_CHECK_MS)
                }
                FixedRateGuard.Step.Impossible -> {
                    tellPlayer("Fernseher bietet bei ${current.width}×${current.height} kein 50 Hz an")
                    // Nach „HDMI wieder da“ kann die Liste kurz unvollständig sein: später neu holen.
                    if (now - modesAtMs >= FIXED_CHECK_MS) reloadModes(display) else checkAt(now + FIXED_CHECK_MS)
                }
                is FixedRateGuard.Step.Underway -> {
                    tellPlayer("Fernseher schaltet auf 50 Hz um")
                    pausePlayer(target)
                    checkAt(step.atMs)
                }
                is FixedRateGuard.Step.Wait -> {
                    tellPlayer("Fernseher ist auf ${hz(current.refreshRate)} Hz gesprungen – 50 Hz bleiben verlangt, nächster Anstoß in " +
                        "${(step.atMs - now + 999) / 1000} s")
                    checkAt(step.atMs)
                }
                FixedRateGuard.Step.Again -> {
                    de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: fest 50 Hz, Fernseher steht auf ${hz(current.refreshRate)} Hz – " +
                        "von neuem verlangt (Versuch ${guard.tries + 1}${circumstances().let { if (it.isEmpty()) "" else ", $it" }})")
                    tellPlayer("Fernseher stand auf ${hz(current.refreshRate)} Hz – 50 Hz von neuem verlangt")
                    pausePlayer(target)
                    guard.noteAgain(now)
                    noteFixedSwitch(target, now)
                    demandAgain(current, target)
                    hintFixed()
                }
            }
        }

        private var reloadAt = 0L
        private var reloadPending = false

        /** Modi im Hintergrund neu holen, dann [keepFixed]. Höchstens alle 2 s: Fehlt der laufende Modus danach immer noch, liefe es sonst im Kreis. */
        private fun reloadModes(display: android.view.Display) {
            val wait = reloadAt + 2_000L - SystemClock.elapsedRealtime()
            if (reloadAt != 0L && wait > 0) {
                reloadPending = true
                menuHandler.postDelayed(fixedCheck, wait)
                return
            }
            reloadPending = false
            reloadAt = SystemClock.elapsedRealtime()
            refreshModesInBackground(display) { keepFixed() }
        }

        private fun noteFixedSwitch(target: FrameRatePolicy.Mode, now: Long) {
            policy.noteSwitch(target.id, now, player = false)
            receiver.restless(now)
            // Der Fernseher schaltet gleich um: Bild 1–3 s schwarz, das System hält Fenster und Grafik an. Die
            // Ruckel-Messung der Menüs zählt das für sich.
            de.ayutv.ui.UiPerformance.displaySwitching(Timing.MAX_SWITCH_MS + Timing.SETTLE_MS)
        }

        /**
         * Den Modus von neuem verlangen. Dieselbe Angabe noch einmal ändert nichts: Android gibt nur eine Änderung an den Bildschirm
         * weiter. Deshalb kurz den laufenden Modus verlangen – dabei schaltet nichts um – und gleich darauf wieder den gewünschten.
         */
        private fun demandAgain(current: FrameRatePolicy.Mode, target: FrameRatePolicy.Mode) {
            demandingAgain = true
            openWindows().forEach { demand(it, current.id, current.refreshRate) }
            menuHandler.postDelayed({
                demandingAgain = false
                if (!fixedMode) return@postDelayed
                openWindows().forEach { demand(it, target.id, target.refreshRate) }
                keepFixed()
            }, RELEASE_MS)
        }

        /** Die Anzeige hat sich geändert (oder HDMI ist wieder da): Modi neu holen – ihre Nummern können andere sein – und prüfen. */
        private fun onDisplayChangedFixed() {
            keepFixed()
            @Suppress("DEPRECATION")
            val display = openWindows().lastOrNull()?.let { a -> runCatching { a.windowManager.defaultDisplay }.getOrNull() } ?: return
            reloadModes(display)
        }

        /** Läuft gerade ein Player, hält er während der Umstellung an (Bild schwarz) – außer der Fernseher nimmt sie ohnehin nicht an. */
        private fun pausePlayer(target: FrameRatePolicy.Mode) {
            val player = watching?.get() ?: return
            if (player.fixedFps > 0f && !player.switching && !guard.quiet && player.visible()) player.startSwitch(target.id)
        }

        private fun tellPlayer(text: String) {
            watching?.get()?.takeIf { it.fixedFps > 0f && !it.switching }?.note(text)
        }

        /** Hilft alles nichts: einmal je App-Start sagen, was sich am Fire TV einstellen lässt. Versucht wird es trotzdem weiter. */
        private fun hintFixed() {
            val player = watching?.get()?.takeIf { it.fixedFps > 0f && it.visible() } ?: return
            if (fixedTold) return
            if (!guard.reachedOnce && guard.misses >= 3) player.onIgnored()
            else if (guard.reachedOnce && guard.tries >= FixedRateGuard.WAITS.size - 1) player.onBounces()
            else return
            fixedTold = true
        }

        private fun hz(rate: Float) = "%.2f".format(java.util.Locale.GERMANY, rate).removeSuffix(",00")

        private fun resumed(a: Activity): Boolean = !a.isFinishing &&
            ((a as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ?: true)

        /** App im Hintergrund (Startseite des Fire TV): Ab jetzt wählt das System den Modus. */
        fun onAppBackground() {
            policy.noteBackground()
            guard.noteHidden(SystemClock.elapsedRealtime())
            menuHandler.removeCallbacks(fixedCheck)
        }

        /** App wieder vorn. */
        fun onAppForeground() {
            policy.noteForeground()
            if (fixedMode) menuHandler.post { keepFixed() }
        }

        /** Einstellung von Hand umgestellt: neu versuchen dürfen (Sperren und Schutz aufheben). */
        fun resetProtection() {
            policy.resetLocks()
            guard.reset()
        }

        /** Für den Kurzbericht. */
        fun summary(): String = policy.summary() + if (fixedMode) ", " + guard.summary(SystemClock.elapsedRealtime()) else ""

        /**
         * Player öffnet: genau den laufenden Modus verlangen (kein Wechsel beim Öffnen). Ohne Vorgabe schaltete der
         * Fernseher auf den Standard (60 Hz) und danach wieder auf 50 Hz – jedes Mal schwarz. Hat die App gerade erst
         * umgeschaltet (Menüs, der Fernseher ist noch dabei) oder ist er aus dem Modus gesprungen, dessen Ziel – nicht zurück in
         * den alten Modus.
         */
        @Suppress("DEPRECATION")
        fun holdCurrent(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            watchModes(activity)
            if (activity is PlayerActivity) playerOpenedAt = SystemClock.elapsedRealtime()
            addWindow(activity)
            // „Fest 50 Hz“: gleich die feste Rate verlangen, nicht die laufende.
            if (fixedMode && !isPhone(activity)) return keepFixed()
            val current = runCatching { activity.windowManager.defaultDisplay.mode }.getOrNull()
            val hold = policy.modeToHold(current?.modeId ?: 0, SystemClock.elapsedRealtime())
            // Nach „HDMI wieder da“ kann ein Modus eine andere Nummer haben: Unbekannte Nummern verlangt die App nicht.
            val wanted = if (hold == current?.modeId || rateOf(hold) > 0f) hold else current?.modeId ?: 0
            if (wanted == 0) return
            demand(activity, wanted, if (wanted == current?.modeId) current.refreshRate else rateOf(wanted))
        }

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
            menuActivity = java.lang.ref.WeakReference(activity)
            watchModes(activity)
            addWindow(activity)
            // „Fest 50 Hz“: Die Menüs (und damit die ganze App) laufen mit 50 Hz in der jetzigen Auflösung.
            if (enabled && fixedMode && !isPhone(activity)) return keepFixed()
            val mode = runCatching { activity.windowManager.defaultDisplay.mode }.getOrNull()
            mode?.let { policy.observe(it.modeId) }
            val wanted = if (enabled) keptModeId else 0
            // Ausgeschaltet (von Hand in den Einstellungen) oder nichts zu ändern: gleich übernehmen.
            if (!enabled || mode == null || wanted == mode.modeId || (wanted == 0 && policy.lastModeId != mode.modeId)) {
                demand(activity, wanted, if (wanted == mode?.modeId) mode.refreshRate else rateOf(wanted))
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
                    receiver.restless(now)
                    demandAnew(activity, wanted, rateOf(wanted), current.id, current.refreshRate)
                    // Hat der Fernseher den Modus angenommen? Nein: bis zum Neustart nicht mehr verlangen (kein Versuch bei
                    // jeder Rückkehr in die Menüs). Ja: merken (ein späterer Rücksprung wird dann berichtigt).
                    if (wanted != 0) {
                        val ref = java.lang.ref.WeakReference(activity)
                        menuHandler.postDelayed({
                            val a = ref.get() ?: return@postDelayed
                            if (policy.lastSwitchAt != now) return@postDelayed
                            val reached = runCatching { a.windowManager.defaultDisplay.mode.modeId }.getOrDefault(0)
                            if (reached == wanted) policy.noteReached(wanted)
                            else if (resumed(a)) {
                                val refused = policy.noteRefused(wanted)
                                de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Menüs – Wechsel nicht ausgeführt, " +
                                    if (refused) "bis zum Neustart kein neuer Versuch" else "später noch einmal")
                                if (refused && keptModeId == wanted) keptModeId = 0
                                applyKept(a, enabled = true)
                            }
                        }, Timing.MAX_SWITCH_MS + Timing.SETTLE_MS)
                    }
                }
                is Decision.Stay -> demand(activity, current.id, current.refreshRate)
                is Decision.Later -> {
                    if (decision.holdModeId != 0) demand(activity, decision.holdModeId, rateOf(decision.holdModeId))
                    else demand(activity, current.id, current.refreshRate)
                    val ref = java.lang.ref.WeakReference(activity)
                    val retry = Runnable {
                        menuRetry = null
                        val a = ref.get() ?: return@Runnable
                        if (resumed(a)) applyKept(a, enabled = true, returnedAt = returnedAt)
                    }
                    menuRetry = retry
                    menuHandler.postDelayed(retry, (decision.atMs - now).coerceAtLeast(500L))
                }
            }
        }
    }
}
