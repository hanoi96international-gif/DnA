package de.ayutv.data

import de.ayutv.data.security.readSealedLines
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import de.ayutv.data.parse.Hid

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import de.ayutv.AppContainer
import de.ayutv.BuildConfig
import de.ayutv.NativeCrashLog
import de.ayutv.data.repo.Translators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Fehlerbericht per Knopfdruck: Gerät, Speicher, Einstellungen, Übersetzer, TV-Guide, die letzte
 * Wiedergabe und das eigene Systemprotokoll in einer Textdatei. Nichts darin führt zum Nutzer oder zu seinem Anbieter zurück:
 * Server heißen „Anbieter 1“, Playlists „Playlist 1“, IP-Adressen, Zugangsdaten und lange Kennungen sind unkenntlich ([Redaction]).
 */
object Diagnostics {
    /** Alles, was für den Bericht mitgeschrieben wird ([Traces] löscht es beim Schließen). */
    val FILES: List<String> get() = listOf(PLAYER_FILE, SELFTEST_FILE, CRASH_FILE, HANG_FILE, CAST_FILE, WATCH_FILE, OPEN_FILE)
    private const val PLAYER_FILE = "player_session.txt"
    private const val SELFTEST_FILE = "last_selftest.txt"
    private const val CRASH_FILE = "last_crash_report.txt"
    private const val HANG_FILE = "decoder_hang.txt"
    private const val CAST_FILE = "cast_session.txt"
    /** Wiedergabe-Protokoll ([de.ayutv.data.parse.WatchLog]), vom Player geschrieben. */
    const val WATCH_FILE = "watch_log.tsv"
    /** Welche Sender aufgingen, wie schnell, und welche nicht ([de.ayutv.data.parse.OpenLog]). */
    const val OPEN_FILE = "open_log.tsv"

    /** Letzte Wiedergabe für den nächsten Bericht merken (Statusmeldungen, Technik, Abbrüche). */
    fun savePlayerSession(context: Context, title: String, lines: List<String>) {
        val time = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date())
        runCatching { File(context.filesDir, PLAYER_FILE).writeSealed(Redaction.apply("$time · $title\n" + lines.takeLast(280).joinToString("\n"))) }
    }

    /** Letzte Übertragung zum Fernseher (LG/DLNA): Ablauf, Antworten des Fernsehers, Stand der Weiterleitung. */
    fun saveCast(context: Context, title: String, lines: List<String>) {
        val time = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY).format(Date())
        runCatching { File(context.filesDir, CAST_FILE).writeSealed(Redaction.apply("$time · $title\n" + lines.takeLast(60).joinToString("\n"))) }
    }

    fun saveSelfTest(context: Context, result: String) {
        runCatching { File(context.filesDir, SELFTEST_FILE).writeSealed(Redaction.apply(result)) }
    }

    /** Der Bild-Decoder des Geräts hing: was die Engine bis dahin sah (die App startet danach neu und verliert es sonst). */
    fun saveDecoderHang(context: Context, lines: List<String>) {
        runCatching { File(context.filesDir, HANG_FILE).writeSealed(Redaction.apply(lines.joinToString("\n"))) }
    }

    /** Absturzmeldung aufheben, damit sie auch nach dem Anzeigen im Bericht steht. */
    fun saveCrash(context: Context, report: String) {
        runCatching { File(context.filesDir, CRASH_FILE).writeSealed(Redaction.apply(report)) }
    }

    /**
     * [short] = Kurzbericht: nur was für Verbesserungen zählt (Netz, Einstellungen, TV-Guide-Lücken, Wiedergabe der
     * letzten 48 h, letzter Absturz), ohne Systemprotokoll – klein genug zum Kopieren in eine Nachricht.
     */
    suspend fun build(context: Context, container: AppContainer, short: Boolean = false): String = withContext(Dispatchers.IO) {
        val out = StringBuilder()
        fun section(title: String) = out.append("\n== ").append(title).append(" ==\n")
        fun file(name: String) = runCatching { File(context.filesDir, name).takeIf { it.isFile }?.readSealed() }.getOrNull()

        out.append(if (short) "DnA-TV Kurzbericht " else "DnA-TV Fehlerbericht ").append(SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY).format(Date())).append('\n')
        out.append("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
        // Wann zuerst installiert und zuletzt aktualisiert: Liegt „installiert“ beim letzten Update, wurde die App neu
        // installiert (vorher deinstalliert) und alle eigenen Daten waren deshalb weg.
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val format = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY)
            out.append("Installiert ${format.format(Date(info.firstInstallTime))}, zuletzt aktualisiert ${format.format(Date(info.lastUpdateTime))}\n")
        }
        out.append("Gerät ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.joinToString()}\n")
        runCatching {
            val memory = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
            val disk = StatFs(context.filesDir.path)
            out.append("Arbeitsspeicher ${memory.totalMem / MB} MB, frei ${memory.availMem / MB} MB" + (if (memory.lowMemory) " (knapp)" else "") + '\n')
            DeviceHeat.now(context)?.let { out.append("Wärme des Geräts: ${DeviceHeat.label(it)}\n") }
            // Belege für Speicher-Abstürze („vom System beendet: zu wenig Speicher“): was die App selbst belegt, wie viel
            // Heap sie haben darf und wie groß der Player-Vorrat zuletzt sein durfte (vorher nur geschätzt).
            val am = context.getSystemService(ActivityManager::class.java)
            val pssMb = runCatching { am?.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))?.firstOrNull()?.totalPss?.div(1024) }.getOrNull()
            out.append("App belegt ${pssMb?.let { "$it MB" } ?: "?"}, Heap höchstens ${Runtime.getRuntime().maxMemory() / MB} MB " +
                "(memoryClass ${am?.memoryClass}, large ${am?.largeMemoryClass})" +
                (de.ayutv.player.PlayerActivity.lastBufferBudgetMb.takeIf { it > 0 }?.let { ", Player-Vorrat zuletzt höchstens $it MB" } ?: "") + '\n')
            out.append("Speicher frei ${disk.availableBytes / MB} MB\n")
        }
        // Nur der Abstand zur Weltzeit (für die Uhrzeiten im Bericht), nicht der Ort.
        out.append("Uhrzeit ${SimpleDateFormat("'UTC'XXX", Locale.GERMANY).format(Date())}\n")

        out.append("Gespeicherte Daten: ${de.ayutv.data.security.Vault.describe()}\n")

        section("Netz")
        out.append("Namensauflösung: ${if (de.ayutv.data.net.SecureDns.active) "verschlüsselt (DNS über HTTPS)" else "normal"}, zuletzt ${de.ayutv.data.net.SecureDns.lastPath}\n")

        out.append("VPN des Geräts: ${de.ayutv.data.net.DeviceVpn.describe()} (nur mit VPN senden: ${container.settings.current().vpnGuard.label})\n")
        out.append("Nur verschlüsselt: ${container.settings.current().encryption.label}\n")
        out.append("VPN-Tunnel: ${de.ayutv.data.net.SecureTunnel.describe()}\n")
        runCatching {
            for (p in container.db.playlists().all()) {
                val streams = container.db.channels().originsOf(p.id) + container.db.vod().originsOf(p.id)
                out.append("Verbindung zum Anbieter ${p.id}: ${de.ayutv.data.net.ProviderTls.status(p.url, streams)}" + (de.ayutv.data.net.OpenStretch.report(p.url)?.let { ", $it" } ?: "") +
                    (if (de.ayutv.data.net.ProviderTls.neverEncrypted(p.url, streams)) ", mit „Durchgehend“ spielte dort nichts" else "") + "\n")
            }
        }
        de.ayutv.data.net.NetInfo.sample(context).let { out.append("Verbindung jetzt: ${it.label}" + (if (it.rssi < 0) ", Signal ${it.rssi} dBm" else "") + "\n") }
        de.ayutv.data.net.ProxyCheck.last?.let { r ->
            out.append("Proxy-Prüfung ${r.timeLabel()}: " + r.ways.joinToString { w -> "über ${w.label} " + (w.seen?.country ?: "nicht erreichbar (${w.error ?: "keine Antwort"})") } +
                (r.problem?.let { ", $it" } ?: "") + "\n")
        }
        de.ayutv.data.net.ProxySpeedTest.last?.let { out.append(it.report()).append('\n') }

        section("Wiedergabe (letzte 48 h)")
        runCatching {
            val lines = File(context.filesDir, WATCH_FILE).takeIf { it.isFile }?.readSealedLines().orEmpty()
            out.append(de.ayutv.data.parse.WatchLog.summary(lines.mapNotNull(de.ayutv.data.parse.WatchLog::decode), System.currentTimeMillis()))
        }

        section("Sender öffnen (letzte 48 h)")
        runCatching {
            val lines = File(context.filesDir, OPEN_FILE).takeIf { it.isFile }?.readSealedLines().orEmpty()
            out.append(de.ayutv.data.parse.OpenLog.summary(lines.mapNotNull(de.ayutv.data.parse.OpenLog::decode), System.currentTimeMillis()))
        }

        section("Oberfläche")
        out.append("Menüs: ${de.ayutv.ui.UiPerformance.summary()}\n")
        // Anzeige: In welcher Auflösung die Menüs gezeichnet werden (Oberfläche) und was der Fernseher bekommt (Modus).
        // Zeichnet ein Stick die Menüs in 4K, ist die Grafik schnell am Limit („Warten auf Grafik“ oben hoch).
        runCatching {
            val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            val metrics = context.resources.displayMetrics
            val mode = display?.mode?.let { m ->
                "${m.physicalWidth}×${m.physicalHeight} ${"%.2f".format(Locale.GERMANY, m.refreshRate)} Hz"
            }
            out.append("Anzeige: Oberfläche ${metrics.widthPixels}×${metrics.heightPixels} (${metrics.densityDpi} dpi)" +
                (mode?.let { ", Fernseher $it" } ?: "") + "\n")
        }
        runCatching { de.ayutv.data.update.UpdateTrace.text(context) }.getOrNull()?.let { out.append("Letztes Update: $it\n") }
        // Baseline-Profil (vorkompilierte Menüs): Wirkt erst, wenn das System die App damit übersetzt hat – bei
        // installierten APKs außerhalb eines Stores meist erst nachts im Ruhezustand. Steht hier „noch nicht“, laufen
        // die Menüs bis dahin im langsameren Interpreter/JIT. Android 9–11 meldet es nicht: dort selbst nachsehen.
        val precompiled = if (de.ayutv.data.update.Precompiled.supported) runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { de.ayutv.data.update.Precompiled.status(context) }
        }.getOrNull() else null
        if (precompiled != null) out.append("Vorkompiliert (Baseline-Profil): $precompiled\n") else runCatching {
            val status = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                androidx.profileinstaller.ProfileVerifier.getCompilationStatusAsync().get(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            out.append("Vorkompiliert (Baseline-Profil): " + when {
                status.isCompiledWithProfile -> "ja"
                status.hasProfileEnqueuedForCompilation() -> "noch nicht – vorgemerkt, das System übersetzt beim nächsten Ruhezustand"
                // Android 11 kann es nicht melden (die Bibliothek fragt dort bewusst nicht ab): kein „nein“ daraus machen.
                // (262144 = RESULT_CODE_ERROR_UNSUPPORTED_API_VERSION)
                status.profileInstallResultCode == 262144 -> "auf diesem Android nicht feststellbar"
                else -> "nein (Code ${status.profileInstallResultCode})"
            } + "\n")
        }

        // Reiter „Apps“: welche Fassung erkannt wurde, und alle Pakete mit passendem Namen (falls die Erkennung irrt).
        if (!short) section("Apps")
        if (!short) de.ayutv.data.parse.StreamingApps.ALL.forEach { app ->
            val found = runCatching { de.ayutv.ui.apps.AppLauncher.installed(context, app) }.getOrNull()
            out.append("${app.name}: ${found ?: "nicht gefunden"}\n")
        }
        if (!short) runCatching {
            val words = listOf(Hid.s("PQE0WSE0cg=="), Hid.s("Kgs1Szg/bw=="), Hid.s("Nx4uWT0wbg=="), "avod", Hid.s("NBwoQDEgfj6mZg=="), "amazonvideo", "firebat")
            context.packageManager.getInstalledApplications(0).map { it.packageName }.filter { p -> words.any { it in p.lowercase() } }
                .sorted().takeIf { it.isNotEmpty() }?.let { out.append("Pakete: ${it.joinToString()}\n") }
        }

        section("Einstellungen")
        runCatching {
            val s = container.settings.current()
            out.append("Puffer ${s.bufferProfile}${if (s.filmDiskBuffer) " + Film-Vorrat" else ""}, Live ${s.liveFormat}, Player DNA Engine, Bildrate ${s.matchFrameRate}${if (s.frameRateFilmsOnly) " (nur Filme)" else ""}, Halbbilder ${if (s.deinterlace) "An" else "Aus"}, Ton ${s.audioOutput}\n")
            // Wie oft der Fernseher umgeschaltet wurde und ob der Schutz greift (Rückmeldung 17.12.: Fernseher abgestürzt).
            out.append("Bildwiederholrate: " + when {
                !s.matchFrameRate -> "aus"
                s.frameRateFilmsOnly -> "nur Filme und Serien"
                s.frameRateFixed50 -> "fest 50 Hz"
                else -> "schonend, Live-Rate ${if (container.playerMemory.liveHome == de.ayutv.player.FrameRatePolicy.Family.NTSC) "60" else "50"} Hz"
            } + ", Filme flüssig bei 50 Hz ${if (s.filmPace) "An" else "Aus"}, ${de.ayutv.player.FrameRateMatcher.summary()}\n")
            out.append("Bildrand ${s.screenMargin.label}, Ton-Bild-Abgleich ${de.ayutv.data.avSyncLabel(s.avSyncMs)}${container.playerMemory.avSyncCount.takeIf { it > 0 }?.let { " (eigener bei $it Sendern/Filmen)" }.orEmpty()}, HDR-Ausgabe ${s.hdrVariant.ifEmpty { "SDR" }}\n")
            out.append("Untertitel ${s.subtitleLanguage}, bei Sendern ${s.liveSubtitleLanguage.ifEmpty { "wie Filme" }}, automatisch ${s.subtitlesAutoOn}, OpenSubtitles ${s.onlineSubtitles}" +
                " (eigener Schlüssel ${s.openSubtitlesKey.isNotBlank()}, Konto ${s.openSubtitlesUser.isNotBlank()})\n")
            out.append("Übersetzung ${s.translationProvider}, zuletzt ${s.lastTranslationTarget.ifEmpty { "-" }}" +
                (if (s.translationProvider == de.ayutv.data.TranslationProvider.DEEPL) ", DeepL-Schlüssel ${s.deeplKey.isNotBlank()}" +
                    (de.ayutv.data.translate.DeepLTranslator.problem?.let { ", zuletzt: $it" } ?: "") +
                    // Wohin das Kontingent ging (Filme oder Sender) und ob es gerade leer ist.
                    "\nDeepL: " + de.ayutv.data.translate.DeepLUsage.summary() else "") + "\n")
            out.append("Zeitversatz ${s.liveTimeshift} (${s.timeshiftMinutes} min${if (s.timeshiftOnPause) ", erst beim Anhalten" else ""}), TV-Guide eigener ${s.ownGuideOnly}, frei ${s.internetGuide}, Verschiebung ${s.epgShiftHours} h\n")
            out.append("Vereine ${s.followedTeams.size}, Stichwörter ${s.alertKeywords.size}, Handy-Fernbedienung ${s.phoneRemote}\n")
            out.append("Proxy ${s.proxyMode}" + (if (s.proxyMode != de.ayutv.data.net.ProxyMode.OFF) ", Proxy 1 ${s.proxyType}, Anmeldung ${s.proxyUser.isNotBlank()}, Videos über Proxy ${if (s.proxyStreams) "An" else "Aus"}, Untertitel ${if (s.proxySubtitles) "An" else "Aus"}, Playlists ${s.proxyPlaylists.size}" else "") +
                ", Weg ${s.proxyRoute.label}" +
                (if (s.proxyRoute != de.ayutv.data.net.ProxyRoute.FIRST) ", Proxy 2 ${s.proxy2Type}, Anmeldung ${s.proxy2User.isNotBlank()}" else "") +
                (s.proxyConfig.missing?.let { ", unvollständig ($it)" } ?: "") +
                (if (de.ayutv.data.net.AppProxy.resting) ", ruht wegen „Nur verschlüsselt“ mit VPN" else if (s.proxyEvenOpen) ", auch ohne Verschlüsselung" else "") +
                // Mit Uhrzeit: Ein Fehler von vor Stunden las sich sonst wie ein gerade aktueller (Kurzbericht 12.12.).
                (de.ayutv.data.net.AppProxy.lastFailure?.let { ", zuletzt ${SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(it.at))}: ${it.message}" } ?: "") + "\n")
        }

        section("Playlists")
        runCatching {
            for (p in container.db.playlists().all()) {
                val status = container.playlists.epgStatus(p.id)
                val limit = container.accountLimits.maxConnections(p.id)
                out.append("Playlist ${p.id}: ${p.type}, ${if (p.enabled) "an" else "aus"}, ${if (p.url.startsWith("https", ignoreCase = true)) "https" else "http"}" +
                    (limit?.let { ", höchstens $it Verbindungen" } ?: "") +
                    (status?.let { ", TV-Guide ${it.withGuide}/${it.total} Sender (${it.sources.joinToString { s -> "${s.first} ${s.second}" }})" } ?: "") + '\n')
            }
        }

        // Sender ohne TV-Guide (je Gruppe), damit fehlende Zuordnungen gezielt verbessert werden können.
        section("Sender ohne TV-Guide")
        runCatching {
            for (p in container.db.playlists().all()) {
                val status = container.playlists.epgStatus(p.id) ?: continue
                if (status.missingChannels.isEmpty()) continue
                out.append("Playlist ${p.id}: ${status.total - status.withGuide} von ${status.total}\n")
                if (status.excluded.isNotEmpty()) out.append("  Nicht mitgezählt (kein Programm möglich oder gerade keines): " +
                    status.excluded.joinToString { "${it.first} ${it.second}" } + "\n")
                status.missingInGroups.groupBy({ it.first }, { it.second }).entries.take(40).forEach { (group, names) ->
                    out.append("  ${group.ifEmpty { "-" }}: ${names.distinct().take(40).joinToString(", ")}${if (names.size > 40) " … (+${names.size - 40})" else ""}\n")
                }
            }
        }

        if (!short) section("Eigene Daten")
        if (!short) runCatching {
            val db = container.db
            val items = db.customGroups().allItems()
            out.append("Favoriten ${db.favorites().keys().size}, eigene Gruppen ${db.customGroups().groups().size} mit ${items.size} Sendern" +
                " (davon ohne passenden Sender ${db.customGroups().orphanItems()}), ausgeblendete Gruppen ${db.hiddenGroups().all().size}\n")
            // Schlüssel beginnen mit der Playlist-Nummer: zeigt, ob Einträge zu einer Playlist gehören, die es nicht mehr gibt.
            val prefixes = (items.map { it.key } + db.favorites().keys()).map { it.substringBefore(':') }.groupingBy { it }.eachCount()
            if (prefixes.isNotEmpty()) out.append("Einträge je Playlist-Nr.: ${prefixes.entries.joinToString { "${it.key}: ${it.value}" }}\n")
        }

        // Kurzbericht: nur das Untertitel-Protokoll (Suche, Download, Ausrichtung mit Uhrzeit) – daran sieht man, wo es
        // bei einem Film lange dauert.
        if (short) runCatching {
            val journal = de.ayutv.data.repo.SubtitleJournal.excerpt(important = 30, routineLines = 6)
            if (journal.isNotEmpty()) {
                section("Untertitel")
                container.subtitles.lastProblem?.let { out.append("Letztes Problem: $it\n") }
                journal.forEach { out.append("  ").append(it).append('\n') }
            }
        }
        if (!short) section("Untertitel")
        if (!short) runCatching {
            out.append("OpenSubtitles: ${de.ayutv.data.repo.OpenSubtitlesQuota.daily.takeIf { it > 0 }?.let { "$it Downloads am Tag" } ?: "Kontingent unbekannt"}\n")
            container.subtitles.lastProblem?.let { out.append("Letztes Problem: $it\n") }
            val journal = de.ayutv.data.repo.SubtitleJournal.lines()
            if (journal.isEmpty()) out.append("Noch nichts gesucht oder ausgerichtet\n")
            journal.forEach { out.append("  ").append(it).append('\n') }
        }

        if (!short) section("Übersetzer")
        if (!short) runCatching {
            out.append("Rechenkern ${Translators.remote.engine.label}\n")
            val pairs = Translators.onDevice.installedPairs()
            out.append("Modelle ${pairs.joinToString().ifEmpty { "keine" }} (${Translators.onDevice.installedBytes() / 1_000_000} MB)\n")
            Translators.remote.lastPeakMb?.let { out.append("Speicher höchstens $it MB\n") }
            out.append("Handy: ${de.ayutv.data.translate.PhoneHelper.describe()}\n")
        }
        if (!short) file(SELFTEST_FILE)?.let { out.append("Letzter Test:\n").append(it).append('\n') }
        NativeCrashLog.lastRecent(context.filesDir, 48 * 3_600_000L)?.let { out.append("Letzter nativer Absturz (letzte 48 h) am ").append(if (short) it.take(1_500) else it).append('\n') }

        de.ayutv.data.db.EncryptedOpenHelperFactory.recovered?.let { out.append(it).append('\n') }
        de.ayutv.BackgroundErrors.recent().takeIf { it.isNotEmpty() }?.let { errors ->
            section("Fehlgeschlagene Aufgaben im Hintergrund")
            errors.forEach { out.append(it).append('\n') }
        }

        // Nur Abstürze der letzten 48 h, mit Datum: Ein alter, längst behobener Absturz las sich sonst wie ein neuer.
        File(context.filesDir, CRASH_FILE).takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() <= 48 * 3_600_000L }?.let { crash ->
            val text = runCatching { crash.readSealed() }.getOrNull() ?: return@let
            section("Letzter Absturz (${SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(crash.lastModified()))})")
            out.append(if (short) text.take(2_000) else text).append('\n')
        }
        File(context.filesDir, HANG_FILE).takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() <= 48 * 3_600_000L }?.let { hang ->
            section("Bild-Decoder hing (${SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(hang.lastModified()))})")
            file(HANG_FILE)?.let { out.append(if (short) de.ayutv.data.parse.WatchLog.sessionExcerpt(it) else it).append('\n') }
        }
        file(CAST_FILE)?.let { section("Letzte Übertragung"); out.append(it).append('\n') }
        file(PLAYER_FILE)?.let { section("Letzte Wiedergabe"); out.append(if (short) de.ayutv.data.parse.WatchLog.sessionExcerpt(it) else it).append('\n') }

        if (!short) {
            section("Protokoll")
            out.append(logcat())
        }
        Redaction.apply(out.toString(), secrets(container))
    }

    /**
     * Eigene Server beim Namen nennen („Anbieter 1“) und die Zugangsdaten melden, damit beides nirgends im Klartext steht: beim Start
     * und nach jedem Laden einer Playlist, denn schon das Systemprotokoll geht durch [Redaction].
     */
    suspend fun registerNames(container: AppContainer) = withContext(Dispatchers.IO) {
        fun host(url: String?) = de.ayutv.data.net.AppProxy.hostOf(url)
        runCatching {
            for (p in container.db.playlists().all()) {
                Redaction.name(host(p.epgUrl), "TV-Guide ${p.id}")
                (container.db.channels().originsOf(p.id) + container.db.vod().originsOf(p.id)).map(::host)
                    .filter { it != host(p.epgUrl) }.forEach { Redaction.name(it, "Anbieter ${p.id} (Streams)") }
                Redaction.name(host(p.url), "Anbieter ${p.id}")
            }
            container.settings.current().tunnelConfig.lines().firstOrNull { it.trim().startsWith("Endpoint", ignoreCase = true) }
                ?.let { Redaction.name(host(it.substringAfter('=').trim()), "VPN-Server") }
        }
        Redaction.secrets = secrets(container)
    }

    /** Alle eigenen Zugangsdaten im Klartext, damit sie im Bericht garantiert nirgends stehen. */
    private suspend fun secrets(container: AppContainer): List<String> {
        val out = ArrayList<String>()
        runCatching {
            for (p in container.db.playlists().all()) {
                p.username?.let { out += it }
                p.password?.let { out += (runCatching { de.ayutv.data.security.Credentials.reveal(it) }.getOrNull() ?: it) }
            }
        }
        runCatching {
            val s = container.settings.current()
            out += listOf(s.openSubtitlesUser, s.openSubtitlesPassword, s.openSubtitlesApiKey, s.proxyUser, s.proxyPassword, s.proxy2User, s.proxy2Password, s.deeplKey)
            // Schlüssel und Adressen aus der Datei des VPN-Anbieters.
            for (line in s.tunnelConfig.lines()) if ('=' in line) out += line.substringAfter('=').split(',').map { it.trim() }.filter { it.length >= 7 }
        }
        return out
    }

    /** Eigenes Systemprotokoll (Android zeigt jeder App nur ihre eigenen Zeilen). */
    private fun logcat(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "1500").redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().readLines()
        process.waitFor()
        lines.filterNot { NOISE.containsMatchIn(it) }.takeLast(900).joinToString("\n") { it.take(400) }
    }.getOrElse { "nicht lesbar: ${it.message}" }

    private val NOISE = Regex("""Choreographer|OpenGLRenderer|ViewRootImpl|InputEventReceiver|chatty|BufferQueue""")

    private const val MB = 1024L * 1024L
}
