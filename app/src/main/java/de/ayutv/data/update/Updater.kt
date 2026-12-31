package de.ayutv.data.update

import de.ayutv.data.net.upTo
import de.ayutv.data.net.textUpTo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import de.ayutv.Log
import androidx.core.content.FileProvider
import de.ayutv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Updates ohne Link: fragt das neueste Release bei GitHub ab, lädt die APK und übergibt sie dem
 * Paket-Installer. Android prüft dabei die Signatur; nur eine Version mit demselben Schlüssel geht drüber.
 */
class Updater(private val context: Context, private val http: OkHttpClient, private val now: () -> Long = System::currentTimeMillis) {
    /** [sha256]: Prüfsumme der APK, wie GitHub sie zur Datei meldet (Kleinbuchstaben-Hex), sonst null. */
    data class Release(val version: String, val apkUrl: String, val sizeBytes: Long, val notes: String, val sha256: String? = null)

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val percent: Int) : State
        data class Ready(val release: Release, val file: File) : State
        data class Failed(val message: String) : State
    }

    /**
     * Ohne Proxy nur auf ausdrücklichen Wunsch ([direct]): GitHub sieht dabei die eigene Adresse. Von selbst weicht die App nie aus
     * (bis 0.74.9 lief jeder zweite Versuch direkt).
     */
    private fun client(direct: Boolean): OkHttpClient = if (direct) http.newBuilder().proxy(java.net.Proxy.NO_PROXY).build() else http

    /** Läuft das Laden über den Proxy? Dann bietet die Oberfläche nach einem Fehler „ohne Proxy“ an. */
    val viaProxy: Boolean get() = de.ayutv.data.net.AppProxy.proxies("github.com")

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    private var lastCheck = 0L

    /**
     * Höchstens alle [CHECK_MS] bei GitHub nachfragen (bei jeder Rückkehr ins Menü), auf Wunsch sofort. Bis 0.80.5 alle sechs Stunden: Der Fire
     * TV hält die App stundenlang offen, am 03.12. bot der Stick noch 0.61.49 an, als 0.61.51 schon zwei Stunden draußen war.
     */
    suspend fun check(force: Boolean = false, direct: Boolean = false): Release? = withContext(Dispatchers.IO) {
        val at = now()
        val before = state.value
        if (!force && at - lastCheck in 0 until CHECK_MS) return@withContext (before as? State.Available)?.release
        // Lädt gerade: Die Anzeige gehört dem Download, nicht einer neuen Prüfung.
        if (before is State.Downloading) return@withContext null
        lastCheck = at
        // Was schon angeboten ist, bleibt währenddessen stehen: Sonst verschwände der Hinweis jedes Mal kurz, samt der Auswahl darauf.
        val offered = (before as? State.Available)?.release ?: (before as? State.Ready)?.release
        val shown = if (force || offered == null) State.Checking.also { _state.value = it } else before
        // Wurde währenddessen „Installieren“ gedrückt, gehört die Anzeige dem Download.
        fun show(state: State) { _state.compareAndSet(shown, state) }
        runCatching { latest(client(direct)) }
            .onSuccess { release ->
                show(when {
                    release == null || !isNewer(release.version, BuildConfig.VERSION_NAME) -> State.UpToDate
                    // Schon geladen: nicht noch einmal.
                    before is State.Ready && before.release.version == release.version && before.file.isFile -> before
                    else -> State.Available(release)
                })
            }
            .onFailure {
                Log.i(TAG, "Update-Prüfung fehlgeschlagen", it)
                // Kurz nach dem Einschalten ist das WLAN oft noch nicht da: nicht erst in einer halben Stunde wieder fragen.
                lastCheck = at - CHECK_MS + RETRY_MS
                // Von selbst nachgefragt: kein Hinweis auf der Startseite, der Nutzer kann daran nichts tun.
                if (force) show(State.Failed("Keine Verbindung zu GitHub" + if (viaProxy && !direct) " über den Proxy" else ""))
                else if (offered == null) show(State.Idle)
            }
        (state.value as? State.Available)?.release
    }

    private fun latest(http: OkHttpClient): Release? {
        val request = Request.Builder().url(LATEST_URL).header("Accept", "application/vnd.github+json").build()
        val body = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body.textUpTo()
        }
        return parseRelease(body, if (browserOnly) PHONE_APK else TV_APK) ?: parseRelease(body, TV_APK)
    }

    /** Handy-Fassung ohne Installationsrecht: Updates öffnen den Download im Browser. */
    val browserOnly: Boolean get() = BuildConfig.BUILD_TYPE == "phone"

    /** Lädt die APK und meldet den Fortschritt; danach [install]. */
    suspend fun download(release: Release, direct: Boolean = false): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "DnA-TV-${release.version}.apk")
        _state.value = State.Downloading(release, 0)
        // GitHub antwortet zeitweise mit 502/503/504 (oder der Proxy der App läuft in eine Zeitüberschreitung): mehrmals
        // versuchen, mit wachsender Pause.
        var lastError: Exception? = null
        for (attempt in 0 until 5) {
            if (attempt > 0) kotlinx.coroutines.delay(2_000L shl attempt)
            val result = downloadOnce(client(direct), release, target) ?: verify(release, target)
            if (result == null) return@withContext target.also { _state.value = State.Ready(release, it) }
            lastError = result
            Log.w(TAG, "Update-Download Versuch ${attempt + 1} fehlgeschlagen", result)
            if (result.message?.startsWith("HTTP 4") == true || result.message?.contains("signiert") == true) break
        }
        target.delete()
        _state.value = State.Failed("Download fehlgeschlagen: ${lastError?.let(de.ayutv.data.net.NetError::tell).orEmpty()}")
        null
    }

    /** Ein Download-Versuch; null wenn fertig, sonst der Fehler. */
    private fun downloadOnce(http: OkHttpClient, release: Release, target: File): Exception? {
        try {
            http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val total = response.body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
                response.body.byteStream().upTo().use { input ->
                    target.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPercent = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                            if (percent != lastPercent) {
                                lastPercent = percent
                                _state.value = State.Downloading(release, percent)
                            }
                        }
                    }
                }
            }
            return null
        } catch (e: Exception) {
            return e
        }
    }

    /**
     * Heruntergeladene APK prüfen, bevor sie dem Installer übergeben wird: Prüfsumme wie von GitHub gemeldet (verändert
     * oder unvollständig übertragen) und dieselbe Signatur wie die installierte App (fremde APK). null = in Ordnung.
     */
    private fun verify(release: Release, file: File): Exception? {
        release.sha256?.let { expected ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) return SecurityException("Prüfsumme der APK stimmt nicht – Download verworfen")
        }
        if (!sameSigner(file)) return SecurityException("APK ist nicht von DnA-TV signiert – Download verworfen")
        return null
    }

    /** Trägt die APK dieselbe Signatur wie die installierte App? (Ohne lesbare Angaben: Android prüft beim Installieren.) */
    @Suppress("DEPRECATION")
    private fun sameSigner(file: File): Boolean = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            val archive = pm.getPackageArchiveInfo(file.path, flags)?.signingInfo ?: return@runCatching true
            val installed = pm.getPackageInfo(context.packageName, flags).signingInfo ?: return@runCatching true
            val theirs = (if (archive.hasMultipleSigners()) archive.apkContentsSigners else archive.signingCertificateHistory).map { it.toCharsString() }
            val ours = (if (installed.hasMultipleSigners()) installed.apkContentsSigners else installed.signingCertificateHistory).map { it.toCharsString() }
            follows(theirs, ours)
        } else {
            val archive = pm.getPackageArchiveInfo(file.path, android.content.pm.PackageManager.GET_SIGNATURES)?.signatures ?: return@runCatching true
            val installed = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNATURES).signatures ?: return@runCatching true
            archive.map { it.toCharsString() }.toSet() == installed.map { it.toCharsString() }.toSet()
        }
    }.getOrDefault(true)

    /** Darf die App Pakete installieren? (Fire TV / Android 8+: einmal „Unbekannte Apps“ erlauben.) */
    fun canInstall(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Einstellung „Unbekannte Apps installieren“ für DnA-TV öffnen. */
    fun permissionIntent(): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    } else null

    /** [again]: Der Installer war für dieses Update schon einmal offen, es wurde aber nicht installiert. */
    fun installIntent(file: File, again: Boolean = false): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        @Suppress("DEPRECATION")
        return Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            // CLEAR_TASK nur beim zweiten Anlauf: Steht vom ersten noch ein Fenster des Installers offen (mit Home verlassen), holte
            // Android sonst nur dieses alte nach vorn. Beim ersten genau wie bis 0.74.2 – so zeigte das Fire TV danach „Öffnen“.
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or if (again) Intent.FLAG_ACTIVITY_CLEAR_TASK else 0)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
    }

    /**
     * Seit der Prüfung kann eine neuere Version erschienen sein: vor dem Laden noch einmal nachsehen, sonst installierte „OK“ die ältere (und
     * danach käme gleich der nächste Hinweis). Antwortet GitHub nicht bald, bleibt es bei der angebotenen.
     */
    private suspend fun newestNow(offered: Release, direct: Boolean): Release = withContext(Dispatchers.IO) {
        if (lastCheck == 0L || now() - lastCheck in 0..FRESH_MS) return@withContext offered
        val quick = client(direct).newBuilder().callTimeout(ASK_AGAIN_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val latest = runCatching { latest(quick) }.onSuccess { lastCheck = now() }.getOrNull()
        newest(offered, latest)
    }

    /** Ablauf beim Klick auf „Installieren“: neueste Version bestimmen, Erlaubnis holen, laden, Installer öffnen. */
    suspend fun downloadAndInstall(offered: Release, direct: Boolean = false, start: (Intent) -> Unit) {
        val loaded = state.value as? State.Ready
        if (!browserOnly && !canInstall()) {
            // Nach dem Erlauben einfach noch einmal auf „Installieren“.
            permissionIntent()?.let { runCatching { start(it) } }
            _state.value = State.Available(offered)
            return
        }
        // Gleich zeigen, dass es losgeht: Die Nachfrage kann einige Sekunden dauern, ein zweites „OK“ lüde sonst doppelt.
        _state.value = State.Downloading(offered, 0)
        val release = newestNow(offered, direct)
        if (browserOnly) {
            _state.value = State.Available(release)
            runCatching { start(Intent(Intent.ACTION_VIEW, Uri.parse(release.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { _state.value = State.Failed("Browser nicht verfügbar: ${it.message}") }
            return
        }
        val file = loaded?.takeIf { it.release.version == release.version }?.file?.takeIf { it.isFile } ?: download(release, direct) ?: return
        install(release, file, start)
    }

    /**
     * Die APK geht an den Installer des Geräts: Er zeigt den Fortschritt und danach „Öffnen“.
     *
     * 0.74.3 bis 0.74.5 installierten selbst (PackageInstaller-Sitzung mit Profil), damit Android die App gleich dabei übersetzt.
     * Das warf den Nutzer aus der App, ohne Knopf „Öffnen“, und auf dem Stick ließ sie sich erst nach einer Minute wieder starten
     * (Rückmeldung vom 24.12.). Selbst öffnen darf sie sich nicht (Android 10+). Die Menüs liefen in den Kurzberichten danach nicht
     * messbar flüssiger. Das Profil legt die App beim ersten Start ab, übersetzt wird im Ruhezustand.
     */
    internal fun install(release: Release, file: File, start: (Intent) -> Unit) {
        _state.value = State.Ready(release, file)
        // Ab jetzt arbeitet der Installer mit der Datei dieser App: Bis sie wieder zu sehen ist, beendet sie sich nicht selbst und
        // lässt auch nichts übersetzen (beides stünde dem Installieren im Weg).
        SelfCompile.installing = true
        val again = UpdateTrace.asked(context, release.version)
        runCatching { start(installIntent(file, again)) }.onFailure {
            SelfCompile.installing = false
            _state.value = State.Failed("Installer nicht verfügbar: ${it.message}")
        }
    }

    /** Reste abgebrochener Sitzungen von 0.74.3 bis 0.74.5: Jede hält eine ganze APK auf dem Speicher. */
    fun dropOldSessions() {
        runCatching { context.packageManager.packageInstaller.let { installer -> installer.mySessions.forEach { installer.abandonSession(it.sessionId) } } }
    }

    companion object {
        /**
         * Schlüssel-Historien, der älteste zuerst: Der Schlüssel, der hier gerade gilt, muss auch in der neuen App stehen. Ein gemeinsamer
         * früherer genügt nicht (der liegt offen im Quelltext).
         */
        internal fun follows(theirs: List<String>, ours: List<String>): Boolean = ours.lastOrNull() in theirs

        private const val TAG = "DnAUpdate"
        /** So oft höchstens (GitHub erlaubt ohne Anmeldung 60 Anfragen je Stunde und Adresse). */
        internal const val CHECK_MS = 30 * 60_000L
        /** So lange gilt eine Prüfung beim Klick auf „Installieren“ noch. */
        private const val FRESH_MS = 60_000L
        private const val ASK_AGAIN_MS = 8_000L
        private const val RETRY_MS = 5 * 60_000L
        const val LATEST_URL = "https://api.github.com/repos/hanoi96international-gif/DnA/releases/latest"
        private val json = Json { ignoreUnknownKeys = true }

        /** Release aus der Antwort von GitHub: Version aus dem Tag (v0.26.0), Download der DnA-TV.apk. */
        const val TV_APK = "DnA-TV.apk"
        const val PHONE_APK = "DnA-TV-Handy.apk"

        fun parseRelease(body: String, assetName: String = TV_APK): Release? {
            val root = json.parseToJsonElement(body).jsonObject
            val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
            val asset = root["assets"]?.jsonArray?.map { it.jsonObject }
                ?.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == assetName } ?: return null
            val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
            val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            val notes = (root["body"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
                ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            return Release(tag.removePrefix("v"), url, size, notes, digest)
        }

        /** Was installiert wird: die angebotene Version oder die gerade gefundene, wenn sie neuer ist. */
        fun newest(offered: Release, latest: Release?): Release = latest?.takeIf { isNewer(it.version, offered.version) } ?: offered

        /** "0.26.1" neuer als "0.26.0"? Zahlen je Stelle vergleichen, Zusätze („-beta“) ignorieren. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val a = parts(candidate)
            val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }
}
