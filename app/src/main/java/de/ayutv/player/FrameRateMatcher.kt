package de.ayutv.player

import android.app.Activity
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs

/**
 * Passt die Bildwiederholrate des Fernsehers an die Bildrate des Videos an (z. B. 50 Hz für
 * deutsches TV, 23,976 Hz für Filme). Das beseitigt das typische Ruckeln bei Kameraschwenks.
 *
 * Ein Moduswechsel lässt HDMI neu synchronisieren (1–3 s schwarz). Deshalb:
 * - pro Ziel-Modus nur einmal anfordern, nie erneut, solange der Fernseher noch umschaltet
 * - 25/30 fps auf 50/60 Hz statt 25/30 Hz (das können alle Fernseher ruckelfrei, 25 Hz flimmert)
 * - [onSwitch] meldet Beginn und Ende des Wechsels, damit der Player so lange pausiert
 * - beim Zappen und nach vielen Wechseln bremst [guard] (Fernseher schonen, siehe [SwitchGuard])
 */
class FrameRateMatcher(private val activity: Activity) {
    private var requestedModeId = 0
    /** Letztes Ereignis der Anpassung (für den Kurzbericht, wenn die Bildrate nicht zum Fernseher passt). */
    @Volatile var lastEvent: String = ""
        private set
    private var listener: DisplayManager.DisplayListener? = null
    private var timeout: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())
    private val phone = de.ayutv.data.DeviceInfo.isPhone(activity)

    /** true = Fernseher schaltet um, false = fertig (oder Zeitüberschreitung). */
    var onSwitch: (Boolean) -> Unit = {}

    /** Das System hat den Wechsel nicht ausgeführt (Fire TV: „Originalbildrate anpassen“ aus). Einmal pro App-Start. */
    var onIgnored: () -> Unit = {}

    /** Die Bremse greift (zu viele Wechsel in kurzer Zeit); [until] = Uhrzeit, ab der wieder umgeschaltet wird. Je Phase einmal. */
    var onBrake: (until: String) -> Unit = {}

    /** Ist der Player vorne? Ein aufgeschobener Wechsel entfällt, wenn nicht (beim Zurückkommen wird neu gemessen). */
    var active: () -> Boolean = { true }

    var switching = false
        private set

    /** Während eines Wechsels gewünschte Bildrate (z. B. geschätzt umgeschaltet, dann gemeldet): danach nachholen. */
    private var pending = 0f

    /** Beim Zappen aufgeschobener Wechsel (eigener Handler: [finishSwitch] leert [handler] ganz). */
    private val deferHandler = Handler(Looper.getMainLooper())
    private var deferred: Runnable? = null

    init {
        if (!phone) watchModes(activity)
    }

    /** Liefert true, wenn ein Wechsel angefordert wurde. */
    @Suppress("DEPRECATION")
    fun match(frameRate: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || frameRate <= 0f) return false
        // Handy: kein HDMI-Moduswechsel (Pause, schwarzes Bild). Der Player teilt dem System die Bildrate selbst mit
        // (Surface.setFrameRate), das Handy wählt nahtlos eine passende Bildwiederholrate (z. B. 50/100 Hz für 25 fps).
        if (phone) return false
        if (switching) {
            pending = frameRate
            return false
        }
        val display = activity.windowManager.defaultDisplay ?: return false
        // Hat das System den letzten Wechsel nicht ausgeführt, nicht bei jedem Sender erneut 5 s pausieren.
        // Kam der Modus doch noch (Fernseher war nur langsam), gilt es wieder.
        // Nur kurz und nur für diesen einen Modus: Früher blieb die Anpassung nach einem einzigen nicht ausgeführten
        // Wechsel (Fernseher/Soundbar langsam) bis zum App-Neustart aus – danach liefen viele Sender auf 60 Hz.
        if (ignoredModeId != 0) {
            if (display.mode.modeId == ignoredModeId || SystemClock.elapsedRealtime() - ignoredAtMs > IGNORE_MS) ignoredModeId = 0
        }
        val current = display.mode
        val modes = supportedModes(display, current.modeId)
        val best = pickMode(modes, DisplayModeInfo(current.modeId, current.physicalWidth, current.physicalHeight, current.refreshRate), frameRate)
            ?: run {
                lastEvent = "kein passender Modus für $frameRate fps (Fernseher bietet ${modes.map { "%.2f".format(java.util.Locale.GERMANY, it.refreshRate) }.distinct().joinToString("/")} Hz)"
                return false
            }
        // Läuft der Fernseher schon im passenden Modus (aus den Menüs übernommen): ihn für dieses Fenster festhalten.
        // Früher blieb die Vorgabe des Player-Fensters dann leer – sobald es vorne war, schaltete das System auf den
        // Standard (59,94/60 Hz) zurück und kurz darauf wieder auf 50 Hz: bei jedem Sender zweimal schwarz.
        if (best == current.modeId) {
            keep(modes, best)
            // Weitergezappt auf einen Sender mit der Rate, die schon läuft: Ein aufgeschobener Wechsel entfällt.
            cancelDeferred()
            guard.satisfied()
            if (activity.window.attributes.preferredDisplayModeId != best) {
                val attributes = activity.window.attributes
                attributes.preferredDisplayModeId = best
                activity.window.attributes = attributes
            }
            requestedModeId = best
            return false
        }
        if (best == ignoredModeId) {
            lastEvent = "Modus gesperrt (zweimal nicht ausgeführt), nächster Versuch nach 10 min"
            return false
        }
        val now = SystemClock.elapsedRealtime()
        // Der Wechsel auf genau diesen Modus läuft schon (z. B. beim Öffnen aus den Menüs übernommen): nicht noch einmal.
        if (activity.window.attributes.preferredDisplayModeId == best && guard.underway(best, now)) return false
        val target = modes.firstOrNull { it.id == best }?.let { "%.2f Hz".format(java.util.Locale.GERMANY, it.refreshRate) } ?: "Modus $best"
        // Fernseher schonen: beim Zappen erst umschalten, wenn man auf dem Sender bleibt; nach vielen Wechseln eine Weile gar nicht.
        when (val decision = guard.decide(best, now)) {
            is SwitchGuard.Decision.Later -> {
                if (decision.first) de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Wechsel auf $target (für $frameRate fps) aufgeschoben – " +
                    "kurz zuvor schon umgeschaltet; in ${(decision.inMs + 999) / 1000} s, wenn der Sender bleibt")
                lastEvent = "beim Zappen aufgeschoben (Fernseher schonen)"
                defer(frameRate, decision.inMs)
                return false
            }
            is SwitchGuard.Decision.Braked -> {
                val until = clockIn(decision.inMs)
                if (decision.first) {
                    de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: schon ${decision.count} Wechsel in ${decision.windowMinutes} min – " +
                        "Fernseher schonen, bis $until bleibt es bei ${"%.2f".format(java.util.Locale.GERMANY, current.refreshRate)} Hz (wollte $target)")
                    onBrake(until)
                }
                lastEvent = "Schutz: ${decision.count} Wechsel in ${decision.windowMinutes} min, nächster frühestens $until"
                defer(frameRate, decision.inMs)
                return false
            }
            SwitchGuard.Decision.Now -> cancelDeferred()
        }
        // Für die Menüs merken (nur 50/60 Hz, bei 24 Hz liefe die Oberfläche ruckelig). Erst jetzt, wo wirklich umgeschaltet
        // wird: Ein nur aufgeschobener Wechsel darf die Menüs beim Verlassen des Players nicht umschalten lassen.
        keep(modes, best)
        // Schon angefordert, der Fernseher läuft aber nicht (mehr) darin: neu anfordern. Vorher blieb requestedModeId nach
        // einem Wechsel gesetzt; schaltete das Gerät danach selbst zurück (HDMI neu verhandelt, System), verlangte die App den
        // Modus nie wieder – Kurzbericht 29.11.: DAZN 1080p50 29 min auf 59,9 Hz, 4K 50 fps 71 min auf 59,9 Hz. Die
        // Prüfung „zweimal nicht ausgeführt → 10 min Ruhe“ bremst weiter, falls der Fernseher ihn ablehnt.
        if (best == requestedModeId) {
            de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: läuft wieder mit ${"%.2f".format(java.util.Locale.GERMANY, current.refreshRate)} Hz – fordere den Modus für $frameRate fps erneut an")
            lastEvent = "zurückgefallen auf ${"%.2f".format(java.util.Locale.GERMANY, current.refreshRate)} Hz, neu angefordert"
        }
        // Fürs Protokoll (Kurzbericht): Jeder Moduswechsel lässt HDMI neu verhandeln. Hängt danach der Fernseher (Bild nur
        // Striche, Kurzbericht 21.11.), lässt sich so ablesen, ob und wann die App kurz vorher umgeschaltet hat.
        modes.firstOrNull { it.id == best }?.let { to ->
            de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Wechsel ${current.physicalWidth}×${current.physicalHeight} " +
                "${"%.2f".format(java.util.Locale.GERMANY, current.refreshRate)} Hz → ${to.width}×${to.height} " +
                "${"%.2f".format(java.util.Locale.GERMANY, to.refreshRate)} Hz (für $frameRate fps)")
        }
        requestedModeId = best
        guard.requested(now, best)
        startSwitch(best)
        val attributes = activity.window.attributes
        attributes.preferredDisplayModeId = best
        activity.window.attributes = attributes
        return true
    }

    /** Für die Menüs merken (nur 50/60 Hz, bei 24 Hz liefe die Oberfläche ruckelig). */
    private fun keep(modes: List<DisplayModeInfo>, modeId: Int) {
        modes.firstOrNull { it.id == modeId }?.takeIf { it.refreshRate >= 47f }?.let { keptModeId = modeId }
    }

    /** Wechsel später noch einmal versuchen (nur, solange der Player vorne ist). Ein neuer Wunsch ersetzt den alten. */
    private fun defer(frameRate: Float, inMs: Long) {
        cancelDeferred()
        val retry = Runnable {
            deferred = null
            if (!activity.isFinishing && !activity.isDestroyed && runCatching { active() }.getOrDefault(false)) match(frameRate)
        }
        deferred = retry
        deferHandler.postDelayed(retry, inMs.coerceAtLeast(MIN_DEFER_MS))
    }

    private fun cancelDeferred() {
        deferred?.let { deferHandler.removeCallbacks(it) }
        deferred = null
    }

    /** Uhrzeit in [inMs] (für Hinweis und Bericht). */
    private fun clockIn(inMs: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY).format(java.util.Date(System.currentTimeMillis() + inMs))

    data class DisplayModeInfo(val id: Int, val width: Int, val height: Int, val refreshRate: Float)

    @Suppress("DEPRECATION")
    fun currentRefreshRate(): Float = runCatching { activity.windowManager.defaultDisplay.refreshRate }.getOrDefault(0f)

    companion object {
        /**
         * Vom Fernseher angebotene Modi. Fire OS fragt dafür jedes Mal den HDMI-Dienst (IAmazonHdmiServiceManager) – im
         * Hauptthread einmal 580 ms (Kurzbericht 12.12.: „FrameRateMatcher.match in Binder getSupportedModes“). Die Liste
         * ändert sich nur mit dem Fernseher (HDMI neu verbunden): einmal im Hintergrund holen, dann aus dem Speicher und
         * nebenbei auffrischen. Fehlt der laufende Modus in der Liste (anderer Fernseher), wird sofort neu gefragt.
         */
        @Volatile private var modesCache: List<DisplayModeInfo>? = null
        @Volatile private var modesAtMs = 0L
        private val modesLoading = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val MODES_REFRESH_MS = 5 * 60_000L

        private fun loadModes(display: android.view.Display): List<DisplayModeInfo> {
            val modes = display.supportedModes.map { DisplayModeInfo(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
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
        private fun supportedModes(display: android.view.Display, currentModeId: Int): List<DisplayModeInfo> {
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
         * Zuletzt für Sender und Filme gewählter 50/60-Hz-Modus. Die Menüs bleiben dabei, statt beim Verlassen des
         * Players auf den Standard zurückzuschalten: Sonst wird das Bild beim nächsten Sender wieder schwarz.
         */
        @Volatile var keptModeId = 0

        /**
         * Modus, den das System zweimal hintereinander nicht eingestellt hat (0 = keiner): für [IGNORE_MS] nicht erneut
         * anfordern (sonst bei jedem Sender 5 s Pause). Andere Modi bleiben erlaubt.
         */
        @Volatile var ignoredModeId = 0
        @Volatile private var ignoredAtMs = 0L
        /** Nicht ausgeführte Wechsel in Folge (ein langsamer Fernseher allein sperrt noch nichts). */
        @Volatile private var misses = 0
        private const val IGNORE_MS = 10 * 60_000L
        private const val TAG = "AyuDisplay"
        /** Kürzeste Wartezeit eines aufgeschobenen Wechsels (kein Dauerkreisen bei fast abgelaufener Frist). */
        private const val MIN_DEFER_MS = 250L

        /** Alle Wechsel der Anzeige seit dem App-Start, für alle Player gemeinsam: Fernseher schonen, Kurzbericht. */
        val guard = SwitchGuard()
        private var modeWatch: DisplayManager.DisplayListener? = null
        @Volatile private var watchedModeId = 0

        /**
         * Jeden neuen Anzeigemodus an [guard] melden, auch die, die nicht von der App kommen (System, Fernseher, Startseite
         * des Fire TV). Einmal je App-Start, im Hauptthread.
         */
        private fun watchModes(activity: Activity) {
            if (modeWatch != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val manager = activity.applicationContext.getSystemService(DisplayManager::class.java) ?: return
            fun modeId() = runCatching { manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode?.modeId ?: 0 }.getOrDefault(0)
            watchedModeId = modeId()
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                    val now = modeId()
                    if (now == 0 || now == watchedModeId) return
                    watchedModeId = now
                    guard.observed(SystemClock.elapsedRealtime())
                }
            }
            runCatching { manager.registerDisplayListener(listener, Handler(Looper.getMainLooper())) }.onSuccess { modeWatch = listener }
        }

        /**
         * Fernseher: Player ohne Fensteranimation öffnen und schließen. Solange ein Fenster animiert, lässt Android seine
         * gewünschte Bildwiederholrate außer Acht (RefreshRatePolicy: „the animation should run in default refresh rate“,
         * Android 11/Fire OS 8): Der Fernseher schaltete bei jedem Öffnen und Schließen des Players auf den Standard
         * (59,94 Hz) und nach der Animation gleich wieder auf 50 Hz – zwei HDMI-Wechsel in einer Sekunde (Kurzbericht 13.12.:
         * 66 Wechsel in gut zwei Stunden, immer wieder kurz Streifen im Bild). Welche Animation ein Wechsel bekommt, bestimmt
         * das oberste Fenster, beim Öffnen wie beim Schließen also der Player. Vor dem ersten Zeichnen aufrufen.
         */
        fun withoutTransitionAnimation(activity: Activity) {
            if (de.ayutv.data.DeviceInfo.isPhone(activity)) return
            activity.window.setWindowAnimations(de.ayutv.R.style.AyuActivityAnimationNone)
        }

        /** Für den Kurzbericht: wie oft umgeschaltet, beim Zappen aufgeschoben und gebremst wurde (null = noch nichts). */
        fun reportLine(): String? = guard.summary(SystemClock.elapsedRealtime())

        /** In [activity] (Menüs) den gemerkten Modus anfordern, oder mit [enabled] = false wieder den Standard. */
        fun applyKept(activity: Activity, enabled: Boolean) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            if (modeWatch == null && !de.ayutv.data.DeviceInfo.isPhone(activity)) watchModes(activity)
            val wanted = if (enabled) keptModeId else 0
            // Läuft der Fernseher noch in einem anderen Modus (zurück aus einer Serie mit 23,976 Hz), schaltet er gleich um:
            // Bild 1–3 s schwarz, das System hält Fenster und Grafik an. Die Ruckel-Messung der Menüs zählt das für sich.
            @Suppress("DEPRECATION")
            val current = runCatching { activity.windowManager.defaultDisplay.mode.modeId }.getOrDefault(0)
            if (wanted != 0 && current != 0 && current != wanted) {
                de.ayutv.ui.UiPerformance.displaySwitching(Timing.MAX_SWITCH_MS + Timing.SETTLE_MS)
                // Auch dieser Wechsel zählt für den Schutz (nur einmal, solange er läuft).
                val now = SystemClock.elapsedRealtime()
                if (!guard.underway(wanted, now)) guard.requested(now, wanted)
            }
            val attributes = activity.window.attributes
            if (attributes.preferredDisplayModeId == wanted) return
            attributes.preferredDisplayModeId = wanted
            activity.window.attributes = attributes
        }

        /**
         * Passender Anzeigemodus für [frameRate], bei gleicher Auflösung (kein Umschalten zwischen 4K und 1080p).
         * 25/30 fps bevorzugt mit 50/60 Hz, Filme (23,976/24) exakt. Je Ziel der nächstliegende Modus,
         * damit 23,976 und 24 Hz nicht verwechselt werden. null = nichts Passendes (oder schon richtig).
         */
        fun pickMode(modes: List<DisplayModeInfo>, current: DisplayModeInfo, frameRate: Float): Int? {
            if (frameRate <= 0f) return null
            val sameSize = modes.filter { it.width == current.width && it.height == current.height }
            val targets = if (frameRate in 24.5f..30.5f) listOf(frameRate * 2, frameRate) else listOf(frameRate, frameRate * 2)
            for (target in targets) {
                val best = sameSize.filter { abs(it.refreshRate - target) < 0.05f }.minByOrNull { abs(it.refreshRate - target) }
                if (best != null) return best.id
            }
            return null
        }
    }

    fun reset() {
        pending = 0f
        cancelDeferred()
        guard.satisfied()
        finishSwitch()
        if (requestedModeId == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val attributes = activity.window.attributes
        attributes.preferredDisplayModeId = 0
        activity.window.attributes = attributes
        requestedModeId = 0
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
                if (id != displayId || activity.windowManager.defaultDisplay.mode.modeId != modeId) return
                misses = 0
                de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige: Wechsel ausgeführt")
                lastEvent = "Wechsel ausgeführt"
                // Modus steht, der Fernseher braucht aber noch einen Moment für das neue HDMI-Signal.
                timeout?.let { handler.removeCallbacks(it) }
                handler.postDelayed({ finishSwitch() }, Timing.SETTLE_MS)
            }
        }
        listener = l
        manager?.registerDisplayListener(l, handler)
        // Manche Geräte melden den Wechsel nicht (oder lehnen ihn ab): spätestens dann weiterspielen.
        val t = Runnable {
            if (activity.windowManager.defaultDisplay.mode.modeId != modeId) {
                guard.unanswered()
                misses++
                de.ayutv.player.dna.engine.DnaLog.w(TAG, "Anzeige: Wechsel nach ${Timing.MAX_SWITCH_MS / 1000} s nicht ausgeführt ($misses. Mal)")
                lastEvent = "Fernseher hat den Wechsel nicht ausgeführt ($misses. Mal)" + if (misses >= 2) ", 10 min gesperrt" else ""
                // Erst beim zweiten Mal in Folge als „schaltet nicht um“ werten (Hinweis, kurze Sperre dieses Modus).
                if (misses >= 2) {
                    ignoredModeId = modeId
                    ignoredAtMs = SystemClock.elapsedRealtime()
                    keptModeId = 0
                    onIgnored()
                }
                // Nicht gleich wieder denselben Modus anfordern; beim nächsten Sender neu versuchen.
                requestedModeId = 0
            } else misses = 0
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
        handler.removeCallbacksAndMessages(null)
        if (switching) {
            switching = false
            onSwitch(false)
            val next = pending
            pending = 0f
            if (next > 0f) handler.post { match(next) }
        }
    }

    private object Timing {
        const val SETTLE_MS = 1_200L
        const val MAX_SWITCH_MS = 5_000L
    }
}
