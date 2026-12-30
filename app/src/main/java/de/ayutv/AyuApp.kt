package de.ayutv

import de.ayutv.data.parse.pairing
import android.app.Activity
import android.app.Application
import android.os.Bundle
import de.ayutv.ui.components.hasTouchscreen
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.launch
import de.ayutv.data.repo.SyncWorker
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import okio.Path.Companion.toOkioPath

class AyuApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    /** DnA-TV ist zu sehen (Spielplan nur dann auffrischen). */
    @Volatile private var visible = false

    /** Offene Player (auch im Hintergrund). */
    @Volatile private var openPlayers = 0
    /** Kein Player mehr offen, auch nicht angehalten im Hintergrund. */
    val playersClosed: Boolean get() = openPlayers == 0
    /** Spuren löschen beim Schließen. */
    val traces by lazy {
        de.ayutv.data.Traces(this, container) {
            visible || container.recordings.running || de.ayutv.player.CastService.relay != null ||
                container.playlists.state.value is de.ayutv.data.repo.SyncState.Running
        }
    }
    private var selfCompile: de.ayutv.data.update.SelfCompile? = null

    /**
     * Hängt ein Bild-Decoder dieser App, während niemand mehr zuschaut, endet ihr Prozess: Nur so räumt Android ihn ab. Sonst
     * bliebe er liegen und nähme anderen Apps und der Oberfläche des Fire TV das Bild. Läuft eine Aufnahme oder Übertragung, bleibt sie.
     */
    private fun endIfDecoderHangs() {
        if (visible || de.ayutv.data.update.SelfCompile.installing || !de.ayutv.player.dna.engine.DnaEngineCore.decoderHangs) return
        if (container.recordings.running || de.ayutv.player.CastService.relay != null) return
        de.ayutv.player.dna.engine.DnaLog.w("AyuApp", "Bild-Decoder hängt, App nicht zu sehen: Prozess endet, damit Android ihn abräumt")
        runCatching { de.ayutv.data.Diagnostics.saveDecoderHang(this, de.ayutv.player.dna.engine.DnaEngineCore.journal(120)) }
        de.ayutv.player.AppRestart.end()
    }

    override fun onCreate() {
        super.onCreate()
        val started = System.currentTimeMillis()
        // Vor allem anderen: Was die App ablegt, legt sie nur verschlüsselt ab.
        de.ayutv.data.security.Vault.install(this)
        AppTime.fixZone()
        val process = processName()
        CrashReport.install(this, process)
        Log.guardPlayer()
        // Der Übersetzer-Prozess braucht nichts davon (keine Datenbank, keine Synchronisierung).
        if (process.endsWith(":mt")) return DispatcherNudge.start { 2_000 }
        // Der Neustart-Prozess auch nicht: Er beendet nur die App und öffnet sie wieder.
        if (process.endsWith(":restart")) return
        de.ayutv.ui.MotionScale.install(this)
        if (!de.ayutv.data.security.Vault.ready()) return waitForKey()
        AppTime.follow(this)
        DispatcherNudge.start { if (visible || openPlayers > 0) 2_000 else 10_000 }
        de.ayutv.ui.UiPerformance.init(this)
        de.ayutv.data.repo.OpenSubtitlesQuota.init(this)
        de.ayutv.data.translate.DeepLUsage.init(de.ayutv.data.translate.DeepLUsagePrefs(this))
        // Speicher fast voll: gleich aufräumen, nicht erst nachts (sonst wird der ganze Fire TV träge).
        Thread {
            runCatching { if (de.ayutv.data.StorageCleaner.isLow(this)) de.ayutv.Log.i("AyuStorage", de.ayutv.data.StorageCleaner.clean(this)) }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
        // Öffnet sie gerade jemand, gehören die ersten Sekunden der Oberfläche; eine überfällige Hintergrundaufgabe finge sonst gleich an.
        if (opening()) de.ayutv.data.UserFirst.reserve(START_MS)
        container = AppContainer(this)
        de.ayutv.ui.UiPerformance.busy = { container.playlists.state.value is de.ayutv.data.repo.SyncState.Running }
        // Spielplan (OpenLigaDB) für die Partie im TV-Guide und in der Vorschau, wenn der TV-Guide nur „Live: 2. BL“ nennt.
        // Nur solange DnA-TV zu sehen ist und Sport läuft oder bald kommt; geladen wird höchstens stündlich.
        de.ayutv.data.sport.MatchHints.install(container.liveScores)
        de.ayutv.data.sport.MatchHints.onChange = { de.ayutv.data.parse.ProgrammeLabels.clear() }
        container.scope.launch {
            // Nicht gleich beim Start (da lädt die Oberfläche), und die Sport-Sendungen nur alle 10 Minuten durchsuchen:
            // Das Durchsuchen kostet auf dem Stick spürbar Rechenzeit.
            kotlinx.coroutines.delay(20_000)
            de.ayutv.data.UserFirst.awaitQuiet(5_000, atMostMs = 60_000L)
            var shows = emptyList<de.ayutv.data.sport.LiveScores.Show>()
            var showsAt = 0L
            while (true) {
                if (visible) {
                    // Laufende Sport-Sendungen (3 Stunden): welche Ligen gebraucht werden, dann Spielpläne laden und alle
                    // gemeinsam zuordnen (per Ausschluss über alle Sender) – auch ohne Besuch im Sport-Bereich steht bei
                    // „Live: BL“ die Partie.
                    if (System.currentTimeMillis() - showsAt >= 10 * 60_000L) {
                        shows = runCatching {
                            container.content.sportEvents(hours = 3).map { e ->
                                e.programme.let { de.ayutv.data.sport.LiveScores.Show(it.title, it.subtitle, it.description, it.start, it.stop, it.pairing()) }
                            }
                        }.getOrDefault(emptyList())
                        showsAt = System.currentTimeMillis()
                    }
                    // Ohne Sport in den nächsten 3 Stunden: nichts laden (vorher jede Minute, auch nachts).
                    if (shows.isNotEmpty()) {
                        container.liveScores.want(shows.map { de.ayutv.data.sport.LiveScores.leagueOf(it.title + " " + it.subtitle.orEmpty()) })
                        runCatching { de.ayutv.data.sport.MatchHints.update(container.liveScores.current()) }
                        runCatching { de.ayutv.data.sport.MatchHints.learn(shows) }
                    }
                }
                kotlinx.coroutines.delay(10 * 60_000L)
            }
        }
        // Player vorbereiten, solange ihn noch niemand braucht: Beim ersten Sender kostete das den Hauptthread zusammen 158 ms (Kurzbericht 30.12.).
        container.scope.launch(kotlinx.coroutines.Dispatchers.Default) {
            de.ayutv.data.UserFirst.awaitQuiet(1_000, atMostMs = 15_000L)
            runCatching { de.ayutv.player.dna.engine.DnaEnginePlayer.warmUp() }.onFailure { Log.w("DnaEnginePlayer", "Vorbereiten: $it") }
        }
        // Einstellung „Flüssige Bedienung“ (weniger Bewegung) laufend übernehmen.
        container.scope.launch { container.settings.settings.collect { de.ayutv.ui.UiPerformance.setSmooth(it.smoothUi) } }
        // Ließ sich etwas nicht speichern, weil der Speicher des Geräts voll ist: gleich aufräumen, höchstens alle 10 Minuten.
        val cleanedAt = java.util.concurrent.atomic.AtomicLong(-1L)
        BackgroundErrors.onStorageFull = {
            val now = android.os.SystemClock.elapsedRealtime()
            val last = cleanedAt.get()
            if ((last < 0 || now - last > 10 * 60_000L) && cleanedAt.compareAndSet(last, now)) container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                de.ayutv.Log.i("AyuStorage", de.ayutv.data.StorageCleaner.clean(this@AyuApp))
            }
        }
        // Bildwiederholrate: „Fest 50 Hz“ laufend übernehmen (die Menüs stellen den Fernseher dann einmal auf 50 Hz).
        container.scope.launch {
            container.settings.settings.collect { s ->
                de.ayutv.player.FrameRateMatcher.configure(fixed = s.matchFrameRate && s.frameRateFixed50 && !s.frameRateFilmsOnly)
            }
        }
        // Schutz des Fernsehers: War er kurz nach einem Wechsel der Bildwiederholrate nicht erreichbar (Absturz), bleibt
        // die Anpassung aus – auch nach einem Neustart der App, bis sie von Hand wieder eingeschaltet wird.
        de.ayutv.player.FrameRateMatcher.onProtect = {
            container.scope.launch { runCatching { container.settings.update { s -> s.copy(matchFrameRate = false) } } }
        }
        // Veraltete Playlists/EPG im Hintergrund auffrischen, ohne den Start zu blockieren.
        // Kindersicherung: Verlässt man die App (Home-Taste, anderes Programm), ist wieder alles gesperrt.
        // So ist die Sperre auch beim nächsten Start sofort aktiv.
        ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
            // Bildwiederholrate: Ohne die App vorn bestimmt das System den Modus (kein „Rückfall“ des Fernsehers).
            if (event == Lifecycle.Event.ON_START) de.ayutv.player.FrameRateMatcher.onAppForeground()
            if (event == Lifecycle.Event.ON_STOP) de.ayutv.player.FrameRateMatcher.onAppBackground()
            if (event == Lifecycle.Event.ON_STOP && container.parental.unlocked.value) {
                container.scope.launch { container.parental.lock() }
            }
            // Handy als Fernbedienung: nur auf dem Fernseher. Der Hintergrund-Dienst hält sie auch dann am Laufen,
            // wenn DnA-TV nicht zu sehen ist (Übergabe vom Handy startet den Player von selbst).
            if (event == Lifecycle.Event.ON_START) visible = true
            if (event == Lifecycle.Event.ON_START) de.ayutv.data.UserFirst.reserve(START_MS)
            if (event == Lifecycle.Event.ON_STOP) visible = false
            if (event == Lifecycle.Event.ON_START) traces.shown()
            if (event == Lifecycle.Event.ON_STOP) traces.hidden()
            if (event == Lifecycle.Event.ON_START) selfCompile?.onVisible()
            if (event == Lifecycle.Event.ON_START) System.currentTimeMillis().let { now ->
                container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { de.ayutv.data.update.UpdateTrace.opened(this@AyuApp, now) } }
            }
            if (event == Lifecycle.Event.ON_STOP) selfCompile?.onHidden()
            if (event == Lifecycle.Event.ON_STOP) listOf(6_000L, 15_000L).forEach { ms ->
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(::endIfDecoderHangs, ms)
            }
            when (event) {
                Lifecycle.Event.ON_START -> container.scope.launch {
                    if (!hasTouchscreen() && container.settings.current().phoneRemote) container.remote.start()
                }
                Lifecycle.Event.ON_STOP -> if (!de.ayutv.data.remote.RemoteService.running) container.remote.stop()
                else -> Unit
            }
        })
        selfCompile = de.ayutv.data.update.SelfCompile(
            this, container.scope,
            quiet = {
                !visible && !opening() && !container.recordings.running && de.ayutv.player.CastService.relay == null &&
                    container.playlists.state.value !is de.ayutv.data.repo.SyncState.Running
            },
            // Ein angehaltener Film im Hintergrund bliebe sonst nicht an seiner Stelle stehen.
            canEnd = { openPlayers == 0 && de.ayutv.data.update.SelfCompile.endsItself(this) },
            end = { de.ayutv.player.AppRestart.end() },
        ).also { it.onHidden() }
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            /** Name der Seite für den Kurzbericht („Seitenwechsel: Player onPause“). */
            fun page(activity: Activity) = when (activity) {
                is MainActivity -> "Menü"
                is de.ayutv.player.PlayerActivity -> "Player"
                else -> activity.javaClass.simpleName
            }
            override fun onActivityResumed(activity: Activity) {
                de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onResume")
                container.foreground = java.lang.ref.WeakReference(activity)
                de.ayutv.ui.UiPerformance.inPlayer = activity !is MainActivity
                // Ruckeln der Menüs messen (für den Fehlerbericht); der Player zählt seine Bilder selbst.
                if (activity is MainActivity) de.ayutv.ui.UiPerformance.watch(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onPause")
                if (container.foreground?.get() === activity) container.foreground = null
                de.ayutv.ui.UiPerformance.unwatch(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is de.ayutv.player.PlayerActivity) openPlayers++
                de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onCreate")
            }
            override fun onActivityStarted(activity: Activity) = de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onStart")
            override fun onActivityStopped(activity: Activity) = de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onStop")
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activity is de.ayutv.player.PlayerActivity) openPlayers--
                de.ayutv.ui.UiPerformance.lifecycle(page(activity), "onDestroy")
            }
        })
        // Kindersicherung: Nach jedem Start ist wieder alles gesperrt (vor allem anderen anwenden).
        container.scope.launch {
            container.parental.applyLocks()
            container.syncWhenIdle()
        }
        // Fernseher: auch im Hintergrund (und nach dem Einschalten) für das Handy erreichbar.
        container.scope.launch {
            if (!hasTouchscreen() && container.settings.current().phoneRemote) de.ayutv.data.remote.RemoteService.start(this@AyuApp)
        }
        runCatching { SyncWorker.schedule(this) }
        runCatching { de.ayutv.data.repo.PretranslateWorker.schedule(this) }
        runCatching { de.ayutv.data.repo.ChannelCheckWorker.schedule(this) }
        container.scope.launch {
            kotlinx.coroutines.delay(15_000)
            // Bilder laden und verkleinern, Sendungen durchsuchen (unten): nicht, während jemand durch die Menüs geht.
            de.ayutv.data.UserFirst.awaitQuiet(5_000, atMostMs = 5 * 60_000L)
            runCatching { de.ayutv.data.FireTvHome.update(this@AyuApp, container) }
        }
        // Nach dem Update auf diese Version: alles, was noch lesbar auf dem Gerät liegt, verschlüsseln und die lesbare Fassung löschen.
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(3_000)
            runCatching { de.ayutv.data.security.Vault.protectLeftovers(this@AyuApp, started) }.onFailure { de.ayutv.Log.w("AyuVault", "Altes", it) }
            runCatching { de.ayutv.data.repo.EmbeddedPrep(this@AyuApp, container).hideOldNames() }
            runCatching {
                de.ayutv.data.security.Vault.dropLost(this@AyuApp) {
                    container.recordings.dropLost()
                    SingletonImageLoader.get(this@AyuApp).diskCache?.clear()
                }
            }.onFailure { de.ayutv.Log.w("AyuVault", "Unlesbares", it) }
            // Große Aufnahmen nur, solange niemand schaut (Fernsehen hat Vorrang); sonst eben später.
            while (container.recordings.readable().isNotEmpty()) {
                if (openPlayers == 0) runCatching { container.recordings.protectOld { openPlayers == 0 } }
                kotlinx.coroutines.delay(10 * 60_000L)
            }
        }
        // Erinnerungen nach einem Update oder Prozessneustart sicher wieder einplanen.
        container.scope.launch {
            container.reminders.rescheduleAll()
            container.recordings.rescheduleAll()
            container.updates.dropOldSessions()
        }
    }

    /**
     * Der Schlüsselspeicher des Geräts antwortet nicht: Nichts Gespeichertes lässt sich öffnen, und was die App jetzt schriebe, ersetzte es.
     * Sie endet deshalb, ohne etwas anzufassen. Öffnet sie gerade jemand, wartet [KeyWaitActivity] im eigenen Prozess und öffnet sie wieder.
     */
    private fun waitForKey() {
        if (opening()) startActivity(android.content.Intent(this, KeyWaitActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /**
     * Öffnet jemand die App gerade? Android weiß das ein paar Sekunden, bevor sie selbst etwas davon merkt (auf dem Stick dauert der
     * erste Start). Endete der Prozess genau dann, fiele der Nutzer zurück in den Startbildschirm.
     */
    private fun opening(): Boolean {
        val state = android.app.ActivityManager.RunningAppProcessInfo()
        runCatching { android.app.ActivityManager.getMyMemoryState(state) }.onFailure { return false }
        return state.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun processName(): String =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) getProcessName()
        else runCatching { java.io.File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault(packageName)

    /**
     * Speicher abgeben, sobald die Menüs nicht mehr zu sehen sind oder das System knapp wird: Die App bleibt für das
     * Handy im Hintergrund erreichbar, soll dem Fire TV dabei aber keinen Platz wegnehmen. Bilder kommen beim
     * nächsten Öffnen schnell aus dem Speicher auf der Platte zurück.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Die langen Sender- und Filmlisten sind schnell neu gelesen: abgeben, bevor das System die App beendet.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            runCatching { container.content.forget() }
        val cache = runCatching { SingletonImageLoader.get(this).memoryCache }.getOrNull() ?: return
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> runCatching { cache.clear() }
            // Knapp, aber die App ist vorn (meist läuft gerade ein Film): nur die ältere Hälfte abgeben. Vorher war der
            // Cache danach ganz leer, und beim Zurückkommen musste die Startseite jedes Poster und Logo neu entschlüsseln,
            // während sie schon gezeichnet wurde (Kurzbericht 12.12.: 92 % der Bilder auf „Start“ über 25 ms).
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> runCatching { cache.trimToSize(cache.maxSize / 2) }
        }
    }

    /** Logos und Poster: kleiner Speicher-Cache (Fire TV Stick hat wenig RAM), großer Disk-Cache. */
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { container.http })) }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.15).build() }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve(de.ayutv.data.StorageCleaner.IMAGES).toOkioPath())
                .fileSystem(de.ayutv.data.security.SealedImages({ de.ayutv.data.security.Vault.keyFor("images v1") }))
                .maxSizeBytes(150L * 1024 * 1024)
                .build()
        }
        .crossfade(false)
        // Schwacher Stick (4 kleine Kerne): Beim Scrollen durch Senderlisten entschlüsselte Coil sonst viele Logos und
        // Poster gleichzeitig und ließ der Oberfläche keinen Kern frei – die Menüs ruckelten. Auf schwachen Geräten
        // höchstens 2 Bilder zugleich entschlüsseln und 4 laden; die Bedienung hat Vorrang, Bilder kommen kurz danach.
        .apply {
            if (de.ayutv.ui.UiPerformance.reduced) {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                decoderCoroutineContext(kotlinx.coroutines.Dispatchers.Default.limitedParallelism(2))
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                fetcherCoroutineContext(kotlinx.coroutines.Dispatchers.IO.limitedParallelism(4))
            }
        }
        .build()

    private companion object {
        /** So lange nach dem Öffnen gehört das Gerät der Oberfläche (siehe [de.ayutv.data.UserFirst]). */
        const val START_MS = 8_000L
    }
}
