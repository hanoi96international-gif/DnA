package de.ayutv.ui

import de.ayutv.data.security.securePrefs
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicLong

/**
 * Wie viel Bewegung die Oberfläche sich leisten kann, und wie flüssig sie tatsächlich läuft.
 *
 * Auf schwachen Geräten (Fire TV Stick 4K: 32 Bit, 2 GB, kleiner Grafikchip) entfallen Überblendungen zwischen
 * den Bereichen, das Start-Intro und das Federn der Seitenleiste: Jede Überblendung zeichnet den ganzen Bildschirm
 * zweimal halbdurchsichtig, das schafft der Grafikchip nicht ohne Ruckeln.
 */
object UiPerformance {
    /**
     * Weniger Bewegung: schwaches Gerät, vom System als Gerät mit wenig Speicher gemeldet, oder vom Nutzer gewählt
     * (*Einstellungen → Bedienung → Aussehen → Flüssige Bedienung*). Als Compose-Zustand: Umschalten wirkt sofort.
     */
    var reduced: Boolean by androidx.compose.runtime.mutableStateOf(false)
        private set
    @Volatile private var automatic = false
    @Volatile private var chosen = false

    /** Einstellung „Flüssige Bedienung“. */
    fun setSmooth(on: Boolean) {
        chosen = on
        reduced = automatic || on
    }

    /** Nur für Tests: wie auf einem schwachen Stick (ohne Übergänge, Hintergrund kleiner gezeichnet). */
    @androidx.annotation.VisibleForTesting
    fun force(value: Boolean) {
        reduced = value
    }

    fun init(context: Context) {
        val lowRam = runCatching { context.getSystemService(ActivityManager::class.java).isLowRamDevice }.getOrDefault(false)
        automatic = lowRam || de.ayutv.data.DeviceInfo.isWeak(context)
        reduced = automatic || chosen
        prefs = context.securePrefs("ui_performance")
        glides = prefs?.getInt(KEY_NO_GLIDE, 0) != de.ayutv.BuildConfig.VERSION_CODE
        app = context.applicationContext
        // Fiel die Entscheidung gegen das Gleiten kurz nach einem Update, als die App noch nicht übersetzt war (alles langsamer):
        // Ist sie es jetzt, zählt sie nicht mehr.
        if (!glides && prefs?.getBoolean(KEY_JUDGED_EARLY, false) == true) Thread({
            if (de.ayutv.data.update.Precompiled.translated(context) == true) {
                prefs?.edit()?.remove(KEY_NO_GLIDE)?.remove(KEY_JUDGED_EARLY)?.apply()
                glides = true
            }
        }, "GlideAgain").start()
    }

    // ------------------------------------------------------------------ Gleiten oder springen

    @android.annotation.SuppressLint("StaticFieldLeak") // Die App selbst, kein Bildschirm.
    private var app: Context? = null
    private var prefs: android.content.SharedPreferences? = null
    /**
     * Gleiten Listen beim Blättern an ihren Platz? Auf einem schwachen Gerät nur, solange es das ohne Auslassen schafft (gemessen,
     * siehe [GlideJudge]); sonst springen sie, bis zur nächsten Version.
     */
    @Volatile var glides = true
        private set
    private val judge = GlideJudge()
    /** Bis dahin (System.nanoTime) gleitet gerade eine Liste. */
    @Volatile private var glidingUntil = 0L

    /** Eine Liste setzt sich in Bewegung. */
    fun glideStarted() {
        glidingUntil = System.nanoTime() + GLIDE_MS * 1_000_000
    }

    private fun judgeGlide(startNs: Long, skipped: Int) {
        if (!reduced || !glides || startNs > glidingUntil || !judge.frame(skipped)) return
        glides = false
        // Läuft im Hintergrund (Handler der Bildmessung), darf also nachlesen.
        val early = app?.let { de.ayutv.data.update.Precompiled.translated(it) } == false
        prefs?.edit()?.putInt(KEY_NO_GLIDE, de.ayutv.BuildConfig.VERSION_CODE)?.putBoolean(KEY_JUDGED_EARLY, early)?.apply()
    }

    /** Nur für Tests. */
    @androidx.annotation.VisibleForTesting
    fun forceGlide(value: Boolean) {
        glides = value
    }

    /**
     * Soll die Seite sich bei Android für die Übersicht der offenen Apps beschreiben (Name, Farben)? Android tut das bei jedem Öffnen
     * im Hauptthread und wartet auf die Antwort. Schaltet der Fernseher dabei gerade um, dauert sie: 599 ms beim Öffnen des Players
     * (Kurzbericht 24.12.). Auf dem Fernseher zeigt die Übersicht davon nichts, dort entfällt der Aufruf.
     */
    fun describesTask(context: Context): Boolean = runCatching {
        context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK !=
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    }.getOrDefault(true)

    // ------------------------------------------------------------------ Ruckel-Messung

    /** Zählt die Bilder getrennt: ruhige Bedienung und während im Hintergrund Playlist oder TV-Guide geladen werden. */
    private class Counter {
        val frames = AtomicLong()
        val slow = AtomicLong()
        val verySlow = AtomicLong()
        val worstMs = AtomicLong()
        fun add(ms: Long) {
            frames.incrementAndGet()
            if (ms > SLOW_MS) slow.incrementAndGet()
            if (ms > VERY_SLOW_MS) verySlow.incrementAndGet()
            worstMs.accumulateAndGet(ms) { a, b -> maxOf(a, b) }
        }
        fun text(): String {
            val total = frames.get()
            if (total == 0L) return "0 Bilder"
            fun share(n: Long) = String.format(java.util.Locale.GERMAN, "%.1f %%", n * 100.0 / total)
            return "$total Bilder, über ${SLOW_MS} ms: ${share(slow.get())}, über ${VERY_SLOW_MS} ms: ${share(verySlow.get())}, längstes ${worstMs.get()} ms"
        }
    }
    /**
     * Woran langsame Bilder (über [SLOW_MS]) ihre Zeit verlieren, aufsummiert in µs: Eingabe/Animation, Aufbau und
     * Anordnung (Compose), Zeichenbefehle erzeugen, an die Grafik übergeben und die Grafik selbst. So zeigt der
     * Kurzbericht, ob die App zu viel rechnet oder der Grafikchip am Limit ist.
     */
    private class SlowParts {
        val frames = AtomicLong()
        val input = AtomicLong()
        val layout = AtomicLong()
        val draw = AtomicLong()
        val sync = AtomicLong()
        val gpu = AtomicLong()
        val total = AtomicLong()
        val waiting = AtomicLong()
        fun text(): String? {
            val n = frames.get().takeIf { it > 0 } ?: return null
            fun ms(v: AtomicLong) = String.format(java.util.Locale.GERMAN, "%.1f", v.get() / 1000.0 / n)
            return "$n langsame Bilder im Mittel: vorher belegt (Hauptthread) ${ms(waiting)} ms, Eingabe/Animation ${ms(input)} ms, Aufbau/Anordnung ${ms(layout)} ms, " +
                "Zeichnen ${ms(draw)} ms, Übergabe ${ms(sync)} ms" +
                // Ab Android 10 holt das System hier auch den nächsten freien Bildspeicher: Eine lange Übergabe heißt dann
                // meist, dass der Grafikchip mit dem vorigen Bild noch nicht fertig ist.
                (if (Build.VERSION.SDK_INT >= 29) " (mit Warten auf den Grafikchip)" else "") +
                (if (gpu.get() > 0) ", Grafikchip ${ms(gpu)} ms" else "") +
                ", Rest (Warten auf Grafik/Bildschirm) " + String.format(java.util.Locale.GERMAN, "%.1f",
                    (total.get() - waiting.get() - input.get() - layout.get() - draw.get() - sync.get()).coerceAtLeast(0) / 1000.0 / n) + " ms"
        }
    }
    /**
     * Wie flüssig es wirklich aussah: Bilder, die der Bildschirm ausließ, weil der Hauptthread das nächste zu spät begann. Die Dauer
     * eines Bildes (oben) sagt das nicht: Bei 50 Hz stehen oft zwei Bilder in der Warteschlange, jedes braucht dann 40 ms bis zum
     * Bildschirm und trotzdem fehlt keins.
     */
    private class Flow {
        val drawn = AtomicLong()
        val missed = AtomicLong()
        fun add(skipped: Int) {
            drawn.incrementAndGet()
            missed.addAndGet(skipped.toLong())
        }
        fun share() = missed.get() * 100.0 / (missed.get() + drawn.get()).coerceAtLeast(1)
    }
    private val flow = Flow()
    private val flowBySection = java.util.concurrent.ConcurrentHashMap<String, Flow>()
    @Volatile private var refreshNs = 1_000_000_000L / 60

    private fun flowText(): String? {
        if (flow.drawn.get() == 0L) return null
        fun text(f: Flow) = "${f.missed.get()} von ${f.missed.get() + f.drawn.get()} (" + String.format(java.util.Locale.GERMAN, "%.0f %%", f.share()) + ")"
        val worst = flowBySection.entries.filter { it.value.drawn.get() >= 60 }.sortedByDescending { it.value.share() }.take(3)
        return "ausgelassene Bilder: ${text(flow)}" + (if (worst.isEmpty()) "" else ", " + worst.joinToString(", ") { "${it.key} ${text(it.value)}" }) +
            (if (reduced && !glides) ", Listen springen statt zu gleiten" else "")
    }

    private val calm = Counter()
    private val loading = Counter()
    private val calmParts = SlowParts()
    private val loadingParts = SlowParts()
    /**
     * Bilder beim Seitenwechsel (Player öffnet oder schließt) und während der Fernseher die Bildwiederholrate umschaltet.
     * Kurzbericht 10.12.: 31 % der Menü-Bilder langsam, auf „Start“ 88 %, längstes 1445 ms – nach Serien (23,976 Hz) ging
     * der Fernseher beim Zurückkehren jedes Mal auf 50 Hz, das Bild war 1–3 s schwarz und das System hielt Grafik und
     * Fensterverwaltung an. Davon sieht man nichts, es verdeckte aber, wie flüssig die Bedienung selbst läuft: Diese Bilder
     * zählen deshalb für sich und nicht bei „ruhig“, den Bereichen und den Teilzeiten.
     */
    private val switching = Counter()
    /** Je Bereich (Start, Live TV, TV-Guide …) eigene Zählung: zeigt im Gerätecheck, wo es ruckelt. */
    private val bySection = java.util.concurrent.ConcurrentHashMap<String, Counter>()
    /** Bereich, der gerade zu sehen ist (von der Oberfläche gesetzt). */
    @Volatile var section: String = ""
    /** Vorne liegende Seite (Menüs oder Player): lange Aufgaben werden ihr zugeordnet. */
    @Volatile var inPlayer: Boolean = false
    /** Läuft in Live TV die Mini-Vorschau? Dann zählen Bilder und Tasten dort als „Live TV mit Vorschau“. */
    @Volatile var previewPlaying: Boolean = false
    /**
     * Bereich für die Zählung: mit laufender Vorschau eigens, weil dann jedes Videobild das Menü neu zeichnet. Ebenso, während im
     * Hintergrund geladen wird ([busy]): Bis 0.75.0 fehlten diese Tasten und Aufgaben ganz, und als die Menüs nach einem Update minutenlang
     * langsam waren, stand im Kurzbericht nur, wie viele Bilder es betraf, aber nicht, woran es lag (Bericht 26.12.).
     */
    private fun area(busy: Boolean = false): String =
        section.ifEmpty { "Menü" }.let { if (previewPlaying) "$it mit Vorschau" else it }.let { if (busy) it + WHILE_LOADING else it }

    /** Lädt gerade etwas im Hintergrund (Playlist, TV-Guide)? Von der App gesetzt. */
    @Volatile var busy: () -> Boolean = { false }
    private fun busyNow() = runCatching { busy() }.getOrDefault(false)
    private val listeners = HashMap<Window, Window.OnFrameMetricsAvailableListener>()
    /** Eigener Thread für die Bildzeiten und die Meldungen der Anzeige (nicht der Hauptthread). */
    private var statsHandler: Handler? = null
    private fun statsHandler(): Handler =
        statsHandler ?: Handler(HandlerThread("frame-stats").apply { start() }.looper).also { statsHandler = it }

    // ------------------------------------------------------------------ Seitenwechsel und Umschalten der Anzeige

    /** Zeitraum (System.nanoTime), in dem gerade etwas umschaltet; jeder neue Anlass verlängert ihn. */
    private class Span {
        @Volatile private var from = 0L
        @Volatile private var until = 0L
        @Synchronized fun hold(ms: Long) {
            val now = System.nanoTime()
            if (until == 0L || now > until) from = now
            until = maxOf(until, now + ms * 1_000_000)
        }
        /** Überschneidet sich [startNs]…[endNs] mit dem Zeitraum? */
        fun overlaps(startNs: Long, endNs: Long): Boolean = until != 0L && endNs >= from && startNs <= until
    }
    /** Seitenwechsel: kurz nach jedem Schritt im Lebenszyklus einer Seite (Menü, Player). */
    private val pageSwitch = Span()
    /** Der Fernseher schaltet die Bildwiederholrate um (angefordert oder gemeldet). */
    private val displaySwitch = Span()
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var displayModeId = 0
    private val displayModeChanges = AtomicLong()

    /**
     * Schritt im Lebenszyklus einer Seite, von der App gemeldet ([page] z. B. „Player“, [step] „onPause“). Lange Aufgaben,
     * in denen das passiert, heißen danach („Seitenwechsel: Player onPause“) – im Kurzbericht standen sie nur als
     * „ActivityThread$H/null“. Die Bilder kurz danach zählen zum Seitenwechsel.
     */
    fun lifecycle(page: String, step: String) {
        pageSwitch.hold(PAGE_SWITCH_MS)
        if (step == "onResume") visible = true else if (step == "onStop") visible = false
        if (taskStartNs != 0L && taskSteps.size < 8) taskSteps += page to step
    }

    /** Die App fordert einen anderen Anzeigemodus an: Bis er steht (höchstens [maxMs]), zählt alles zum Umschalten. */
    fun displaySwitching(maxMs: Long) = displaySwitch.hold(maxMs)

    /** Meldet der Fernseher einen neuen Modus, zählt das Umschalten mit (auch die Wechsel, die der Player auslöst). */
    private fun watchDisplay(context: Context) {
        if (displayListener != null) return
        val manager = context.getSystemService(DisplayManager::class.java) ?: return
        fun mode() = runCatching { manager.getDisplay(Display.DEFAULT_DISPLAY)?.mode?.modeId ?: 0 }.getOrDefault(0)
        displayModeId = mode()
        fun readRate() = runCatching { manager.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate }.getOrNull()
            ?.takeIf { it in 20f..240f }?.let { refreshNs = (1_000_000_000L / it).toLong() }
        readRate()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                readRate()
                val now = mode()
                if (now == 0 || now == displayModeId) return
                displayModeId = now
                displayModeChanges.incrementAndGet()
                // Modus steht, HDMI synchronisiert aber noch neu (Bild schwarz).
                displaySwitch.hold(DISPLAY_SETTLE_MS)
            }
        }
        runCatching { manager.registerDisplayListener(listener, statsHandler()) }.onSuccess { displayListener = listener }
    }

    // ------------------------------------------------------------------ Lange Aufgaben auf dem Hauptthread

    /**
     * Was den Hauptthread länger als [LONG_TASK_MS] belegt (Handler und Aufgabe, wie Android sie benennt). Langsame Bilder
     * warten im Mittel ~30 ms darauf (Kurzbericht 11.11.): Diese Liste zeigt, welche Arbeit dort nicht hingehört.
     */
    private val longTasks = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
    @Volatile private var mainWatched = false
    @Volatile private var taskStartNs = 0L
    private var taskName: String? = null
    /** Die laufende „Aufgabe“ ist ein Tastendruck (kein Eintrag der Nachrichten-Schleife). */
    private var keyTask = false
    /** Schritte im Lebenszyklus während der laufenden Aufgabe (nur Hauptthread), z. B. „Player“ to „onPause“. */
    private val taskSteps = ArrayList<Pair<String, String>>(8)
    /** Stelle im eigenen Code, an der die laufende lange Aufgabe gerade steckte (vom Prüf-Thread gelesen). */
    @Volatile private var taskSample: String? = null

    /**
     * Coroutinen heißen für Android alle gleich („HandlerContext$$ExternalSyntheticLambda1“, Kurzbericht 28.11.: 46× Ø 125 ms
     * im Player, ohne Hinweis worauf). Läuft eine Aufgabe länger als [SAMPLE_AFTER_MS] (35 ms; CI 29.11.: Coroutinen im Player lagen mit Ø 44 ms unter der früheren Grenze von 60 ms und blieben unbenannt), liest ein kleiner Prüf-Thread
     * laufend den Stapel des Hauptthreads und merkt sich die häufigste Stelle in DnA-TV (samt Systemaufruf) für den Kurzbericht.
     */
    private fun startSampler() {
        val main = android.os.Looper.getMainLooper().thread
        Thread({
            // Je lange Aufgabe alle [SAMPLE_EVERY_MS] eine Probe; gemeldet wird die häufigste Stelle. Vorher nur eine Probe
            // nach 35 ms – bei 613 ms in onStop (Kurzbericht 29.11.) zeigte sie nur, wo es anfing, nicht, wo die Zeit blieb.
            var current = 0L
            val counts = HashMap<String, Int>()
            while (true) {
                val asleep = System.nanoTime()
                try { Thread.sleep(SAMPLE_EVERY_MS) } catch (_: InterruptedException) { return@Thread }
                noteFreeze(asleep, System.nanoTime())
                val started = taskStartNs
                if (started == 0L || (System.nanoTime() - started) / 1_000_000 < SAMPLE_AFTER_MS) continue
                if (started != current) {
                    current = started
                    counts.clear()
                }
                val stack = runCatching { main.stackTrace }.getOrNull() ?: continue
                val label = stackLabel(stack)
                counts[label] = (counts[label] ?: 0) + 1
                // Gehört die Probe noch zu derselben Aufgabe?
                if (taskStartNs == started) taskSample = counts.maxByOrNull { it.value }?.key
            }
        }, "main-sampler").apply {
            isDaemon = true
            // Normale Priorität: Mit der niedrigsten kam der Prüf-Thread auf dem ausgelasteten Gerät oft nicht dran
            // (Kurzbericht 10.12.: „Start: ActivityThread$H 12× Ø 94 ms“ ohne eine einzige Probe). Er schläft fast immer und
            // liest den Stapel nur, solange eine Aufgabe länger als [SAMPLE_AFTER_MS] läuft.
            priority = Thread.NORM_PRIORITY
        }.start()
    }

    // ------------------------------------------------------------------ Stand die ganze App?

    /** Ist eine Seite der App zu sehen? Im Hintergrund hält Android sie an, das zählt nicht. */
    @Volatile private var visible = false
    /** Anzahl, Summe (ms) und längstes Mal, dass auch der Prüf-Thread nicht drankam. */
    private val freezes = LongArray(3)
    @Volatile private var freezeFromNs = 0L
    @Volatile private var freezeUntilNs = 0L

    /**
     * Der Prüf-Thread schläft immer nur [SAMPLE_EVERY_MS]. Wacht er viel später auf, stand nicht eine Stelle im Hauptthread, sondern
     * die ganze App: Speicherbereinigung, oder das Gerät hatte keinen Kern frei. Im Kurzbericht hieß das bisher nach der Stelle, an
     * der der Hauptthread zufällig war („PlayerActivity.getPlayer“ 567 ms) – eine Stelle, die gar nichts tut.
     */
    internal fun noteFreeze(asleepNs: Long, awakeNs: Long, seen: Boolean = visible) {
        val ms = (awakeNs - asleepNs) / 1_000_000 - SAMPLE_EVERY_MS
        if (!seen || ms < FREEZE_MS) return
        freezeFromNs = asleepNs
        freezeUntilNs = awakeNs
        synchronized(freezes) {
            freezes[0]++
            freezes[1] += ms
            freezes[2] = maxOf(freezes[2], ms)
        }
    }

    /** Stand die ganze App während mindestens der Hälfte von [startNs]…[endNs]? */
    internal fun frozenDuring(startNs: Long, endNs: Long): Boolean =
        minOf(freezeUntilNs, endNs) - maxOf(freezeFromNs, startNs) >= (endNs - startNs) / 2

    internal fun freezeText(): String? {
        val (n, sum, worst) = synchronized(freezes) { freezes.copyOf() }
        if (n == 0L) return null
        return "ganze App stand $n× (zusammen $sum ms, längstens $worst ms)" + gcText()
    }

    /** Speicherbereinigung seit dem Start der App: wie oft und wie lange sie die App anhielt. */
    private fun gcText(): String {
        fun stat(name: String) = runCatching { android.os.Debug.getRuntimeStat(name)?.toLongOrNull() }.getOrNull()
        val count = stat("art.gc.blocking-gc-count") ?: return ""
        return ", Speicherbereinigung hielt an: $count× zusammen ${stat("art.gc.blocking-gc-time") ?: 0} ms"
    }

    /**
     * Wo der Hauptthread gerade steckt: die Stelle in DnA-TV („?“ = keine, nur System) und, wenn er im System wartet,
     * worauf. Wartet er auf einen anderen Prozess (Binder), steht dort der gefragte Dienst statt „BinderProxy.transactNative“,
     * z. B. „Binder IActivityTaskManager.activityPaused“: Die Seite meldet sich ab, das System schaltet dabei die Anzeige um.
     */
    internal fun stackLabel(stack: Array<StackTraceElement>): String {
        val own = stack.firstOrNull { it.className.startsWith("de.ayutv") && !it.className.startsWith("de.ayutv.ui.UiPerformance") }
        // Wo der Hauptthread wirklich steckt (oft im System: Keystore, MediaCodec, Datei), dazu die eigene Stelle.
        val top = stack.firstOrNull()?.takeIf { it !== own && !it.className.startsWith("de.ayutv") }
        fun short(e: StackTraceElement) = "${e.className.substringAfterLast('.').substringBefore('$')}.${e.methodName}"
        val where = top?.let { t ->
            if (t.className != "android.os.BinderProxy") short(t)
            else stack.firstOrNull { it.className.endsWith("\$Stub\$Proxy") }?.let { "Binder ${short(it)}" } ?: short(t)
        }
        // Nichts von DnA-TV im Stapel: Dann sagt der Baustein, der das System fragte, woher es kommt (Kurzbericht 30.12.: „@ ? in
        // MemoryIntArray.nativeGet“, 471 ms beim Start, und niemand wusste, wer da eine Einstellung des Systems las).
        val part = if (own == null) stack.firstOrNull { e -> SYSTEM_CODE.none(e.className::startsWith) } else null
        return ((own ?: part)?.let(::short) ?: "?") + (where?.takeIf { part == null || it != short(part) }?.let { " in $it" } ?: "")
    }

    /** Android, Java und der Verteiler der Aufgaben: Sie stehen in jedem Stapel und sagen nichts. */
    private val SYSTEM_CODE = listOf("android.", "com.android.", "java.", "javax.", "dalvik.", "libcore.", "sun.", "jdk.", "kotlin.", "kotlinx.coroutines.",
        "de.ayutv.ui.UiPerformance", "androidx.compose.ui.platform.AndroidUiDispatcher")

    private fun watchMainThread() {
        if (mainWatched) return
        mainWatched = true
        startSampler()
        android.os.Looper.getMainLooper().setMessageLogging { line -> onLooperLine(line) }
    }

    /** Zeile der Nachrichten-Schleife des Hauptthreads (Beginn und Ende jeder Aufgabe). */
    internal fun onLooperLine(line: String) {
        if (line.startsWith(">>>>> Dispatching")) {
            taskSample = null
            taskSteps.clear()
            keyTask = false
            taskName = line
            taskStartNs = System.nanoTime()
        } else if (line.startsWith("<<<<< Finished") && taskStartNs != 0L && !keyTask) {
            val started = taskStartNs
            val ms = (System.nanoTime() - started) / 1_000_000
            taskStartNs = 0L
            // Bilder selbst (Choreographer) zählen schon oben; hier nur, was dazwischen den Hauptthread belegt.
            if (ms >= LONG_TASK_MS && "Choreographer" !in taskName.orEmpty()) {
                // „>>>>> Dispatching to Handler (android.view.Choreographer$FrameHandler) {…} android.view.Choreographer$FrameDisplayEventReceiver@…: 0“
                // bzw. ohne Runnable „… (android.app.ActivityThread$H) {…} null: 159“ (Nummer des Auftrags).
                val h = taskName.orEmpty().substringAfter("Handler (")
                val handler = h.substringBefore(')').substringAfterLast('.')
                val callback = h.substringAfter("} ", "").substringBefore('@').substringBefore(':').substringAfterLast('.')
                val job = when {
                    taskSteps.isNotEmpty() -> stepsText()
                    callback == "null" -> "$handler/" + systemJob(handler, h.substringAfter("} ", "").substringAfter(": ", "").trim())
                    else -> "$handler/$callback"
                }
                noteLongTask(job, ms, started)
            }
            taskSteps.clear()
        }
    }

    /** „Player onStop+onDestroy, Menü onStart“ aus den gemeldeten Schritten. */
    private fun stepsText(): String {
        val out = StringBuilder()
        var page = ""
        for ((p, step) in taskSteps) {
            if (p == page) {
                out.append('+').append(step)
            } else {
                if (out.isNotEmpty()) out.append(", ")
                out.append(p).append(' ').append(step)
                page = p
            }
        }
        return out.toString()
    }

    /** Aufträge des Systems an die App (ActivityThread$H) beim Namen: Im Kurzbericht stand bisher nur „null“. */
    private fun systemJob(handler: String, what: String): String =
        if (handler != "ActivityThread\$H") "Nachricht $what"
        else when (what) {
            "159" -> "Lebenszyklus"
            "160" -> "Seite neu aufbauen"
            "113" -> "Broadcast"
            "114" -> "Dienst erzeugen"
            "115" -> "Dienst-Auftrag"
            "116" -> "Dienst beenden"
            "121" -> "Dienst binden"
            "122" -> "Dienst lösen"
            "118" -> "Konfiguration"
            "124" -> "Speicher knapp"
            "140" -> "Speicher abgeben"
            "149" -> "Übergang fertig"
            else -> "Auftrag $what"
        }

    private fun noteLongTask(job: String, ms: Long, startedNs: Long) {
        val area = when {
            taskSteps.isNotEmpty() -> "Seitenwechsel"
            inPlayer -> "Player"
            else -> section.ifEmpty { "Menü" }
        } + if (busyNow()) WHILE_LOADING else ""
        // Schaltete der Fernseher dabei um, wartet der Hauptthread oft nur auf das System (Fenster, Grafik).
        val display = if (displaySwitch.overlaps(startedNs, System.nanoTime())) " (Fernseher schaltete um)" else ""
        val where = if (frozenDuring(startedNs, System.nanoTime())) " @ ganze App stand" else taskSample?.let { " @ $it" } ?: ""
        val name = ("$area: $job$where").take(140) + display
        val entry = longTasks.getOrPut(name) { LongArray(2) }
        synchronized(entry) { entry[0]++; entry[1] += ms }
        if (longTasks.size > 60) longTasks.keys.firstOrNull()?.let { longTasks.remove(it) }
    }

    /** Die Aufgaben, die den Hauptthread am längsten belegt haben (Anzahl × Mittel). */
    private fun longTasksText(): String? {
        val top = longTasks.entries.sortedByDescending { it.value[1] }.take(5)
        if (top.isEmpty()) return null
        return "Hauptthread lange belegt durch: " + top.joinToString(", ") { (name, v) -> "$name ${v[0]}× (Ø ${v[1] / maxOf(1, v[0])} ms)" }
    }

    // ------------------------------------------------------------------ Tastendrücke

    /**
     * Tastendrücke je Bereich: Anzahl, Summe (µs), längster (µs), Anzahl über [KEY_SLOW_MS]. Android führt Tasten nicht
     * über die Nachrichten-Schleife: Fokuswechsel (Suche nach der nächsten Kachel, Nachladen in Listen) tauchte bisher nur
     * als „vorher belegt“ beim nächsten Bild auf (Kurzbericht 10.12.: 31 ms im Mittel), ohne zu zeigen, woher.
     */
    private val keys = java.util.concurrent.ConcurrentHashMap<String, LongArray>()

    /** Vor dem Verteilen einer Taste (Hauptthread). Liefert den Startzeitpunkt für [keyFinished]. */
    fun keyStarted(): Long {
        val now = System.nanoTime()
        // Für den Prüf-Thread wie eine Aufgabe: Dauert die Taste lange, zeigt der Kurzbericht, wo die Zeit blieb.
        if (mainWatched && taskStartNs == 0L) {
            taskSample = null
            taskSteps.clear()
            keyTask = true
            taskStartNs = now
        }
        return now
    }

    /** Nach dem Verteilen einer Taste ([down]: gedrückt, sonst losgelassen). */
    fun keyFinished(startedNs: Long, down: Boolean) {
        val endNs = System.nanoTime()
        val ours = keyTask && taskStartNs == startedNs
        if (ours) {
            taskStartNs = 0L
            keyTask = false
        }
        if (pageSwitch.overlaps(startedNs, endNs) || displaySwitch.overlaps(startedNs, endNs)) return
        val us = (endNs - startedNs) / 1000
        if (down) {
            val entry = keys.getOrPut(area(busyNow())) { LongArray(4) }
            synchronized(entry) {
                entry[0]++
                entry[1] += us
                entry[2] = maxOf(entry[2], us)
                if (us > KEY_SLOW_MS * 1000) entry[3]++
            }
        }
        if (ours && us >= LONG_TASK_MS * 1000) noteLongTask(if (down) "Taste" else "Taste losgelassen", us / 1000, startedNs)
    }

    /** Bereiche, in denen eine Taste den Hauptthread am längsten belegt (mindestens 10 Tasten). */
    private fun keysText(): String? {
        val shown = keys.entries.map { (name, v) -> name to synchronized(v) { v.copyOf() } }
            .filter { it.second[0] >= 10 }
            .sortedByDescending { it.second[1] / it.second[0] }
            .take(3)
        if (shown.isEmpty()) return null
        return "Tasten (Fokuswechsel im Hauptthread): " + shown.joinToString(", ") { (name, v) ->
            String.format(java.util.Locale.GERMAN, "%s %d× Ø %.1f ms, längste %d ms", name, v[0], v[1] / 1000.0 / v[0], v[2] / 1000) +
                (if (v[3] > 0) ", ${v[3]}× über $KEY_SLOW_MS ms" else "")
        }
    }

    // ------------------------------------------------------------------ Bilder der Menüs

    /** Dauer jedes gezeichneten Bildes der Menüs mitzählen (kostet nichts, solange nichts gezeichnet wird). */
    fun watch(activity: Activity) {
        watchMainThread()
        watchDisplay(activity.applicationContext)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val window = activity.window
        if (window in listeners) return
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return@OnFrameMetricsAvailableListener
            val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val ms = totalNs / 1_000_000
            // Beim Seitenwechsel oder Umschalten des Fernsehers: für sich zählen (siehe [switching]).
            val startNs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
                else System.nanoTime() - totalNs
            if (pageSwitch.overlaps(startNs, startNs + totalNs) || displaySwitch.overlaps(startNs, startNs + totalNs)) {
                switching.add(ms)
                return@OnFrameMetricsAvailableListener
            }
            val skipped = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ((metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP) - startNs + refreshNs / 4) / refreshNs).toInt().coerceAtLeast(0) else 0
            val busyNow = busyNow()
            if (!busyNow && !previewPlaying) {
                flow.add(skipped)
                if (section.isNotEmpty()) flowBySection.getOrPut(area()) { Flow() }.add(skipped)
                judgeGlide(startNs, skipped)
            }
            (if (busyNow) loading else calm).add(ms)
            if (ms > SLOW_MS) with(if (busyNow) loadingParts else calmParts) {
                fun part(id: Int) = runCatching { metrics.getMetric(id) / 1000 }.getOrDefault(0L)
                frames.incrementAndGet()
                total.addAndGet(part(FrameMetrics.TOTAL_DURATION))
                waiting.addAndGet(part(FrameMetrics.UNKNOWN_DELAY_DURATION))
                input.addAndGet(part(FrameMetrics.INPUT_HANDLING_DURATION) + part(FrameMetrics.ANIMATION_DURATION))
                layout.addAndGet(part(FrameMetrics.LAYOUT_MEASURE_DURATION))
                draw.addAndGet(part(FrameMetrics.DRAW_DURATION))
                sync.addAndGet(part(FrameMetrics.SYNC_DURATION) + part(FrameMetrics.COMMAND_ISSUE_DURATION) + part(FrameMetrics.SWAP_BUFFERS_DURATION))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) gpu.addAndGet(part(FrameMetrics.GPU_DURATION))
            }
            if (section.isNotEmpty()) bySection.getOrPut(area(busyNow)) { Counter() }.add(ms)
        }
        runCatching { window.addOnFrameMetricsAvailableListener(listener, statsHandler()) }.onSuccess { listeners[window] = listener }
    }

    fun unwatch(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val window = activity.window
        listeners.remove(window)?.let { runCatching { window.removeOnFrameMetricsAvailableListener(it) } }
    }

    /** Für den Fehlerbericht: Anteil ruckeliger Bilder seit dem Start. */
    fun summary(): String {
        if (calm.frames.get() == 0L && loading.frames.get() == 0L && switching.frames.get() == 0L) return "noch keine Messung"
        val parts = listOfNotNull(
            "ruhig: ${calm.text()}",
            loading.takeIf { it.frames.get() > 0 }?.let { "während Playlist/TV-Guide laden: ${it.text()}" },
            switching.takeIf { it.frames.get() > 0 }?.let { "beim Seitenwechsel oder Umschalten des Fernsehers (nicht bei „ruhig“): ${it.text()}" },
        )
        // Die Bereiche mit dem größten Anteil langsamer Bilder (mindestens 60 Bilder gemessen).
        val worst = bySection.entries.filter { it.value.frames.get() >= 60 }
            .sortedByDescending { it.value.slow.get().toDouble() / it.value.frames.get() }
            .take(3)
            .joinToString(" · ") { (name, c) ->
                "$name " + String.format(java.util.Locale.GERMAN, "%.0f %%", c.slow.get() * 100.0 / c.frames.get()) +
                    " über ${SLOW_MS} ms (${c.frames.get()} Bilder)"
            }
        val modeChanges = displayModeChanges.get().takeIf { it > 0 }?.let { "Fernseher schaltete ${it}× die Bildwiederholrate um" }
        return parts.joinToString(" · ") + (flowText()?.let { " · $it" } ?: "") + (if (worst.isNotEmpty()) " · am langsamsten: $worst" else "") +
            (if (reduced) " (weniger Bewegung aktiv)" else "") + (calmParts.text()?.let { " · $it" } ?: "") +
            (loadingParts.text()?.let { " · beim Laden $it" } ?: "") +
            (keysText()?.let { " · $it" } ?: "") + (modeChanges?.let { " · $it" } ?: "") +
            (freezeText()?.let { " · $it" } ?: "") + (longTasksText()?.let { " · $it" } ?: "")
    }

    private const val SLOW_MS = 25L
    private const val WHILE_LOADING = " beim Laden"
    /** In dieser App-Version gleiten Listen nicht mehr (zu langsam). */
    private const val KEY_NO_GLIDE = "no_glide_version"
    /** Entschieden, solange die App noch nicht übersetzt war. */
    private const val KEY_JUDGED_EARLY = "no_glide_early"
    /** So lange nach einem Tastendruck gehört ein Bild zum Gleiten der Liste. */
    private const val GLIDE_MS = 160L
    private const val LONG_TASK_MS = 30L
    private const val SAMPLE_AFTER_MS = 35L
    private const val SAMPLE_EVERY_MS = 20L
    /** So viel zu spät muss der Prüf-Thread aufwachen, damit es als „ganze App stand“ zählt. */
    private const val FREEZE_MS = 80L
    private const val VERY_SLOW_MS = 50L
    /** Eine Taste, die den Hauptthread länger belegt als ein Bild bei 50 Hz, lässt das nächste Bild zu spät kommen. */
    private const val KEY_SLOW_MS = 20L
    /** So lange nach einem Schritt im Lebenszyklus zählen Bilder zum Seitenwechsel (erste Bilder, Bilder neu laden). */
    private const val PAGE_SWITCH_MS = 1_500L
    /** So lange nach einem neuen Anzeigemodus bleibt das Bild schwarz (HDMI synchronisiert neu). */
    private const val DISPLAY_SETTLE_MS = 3_000L
}
