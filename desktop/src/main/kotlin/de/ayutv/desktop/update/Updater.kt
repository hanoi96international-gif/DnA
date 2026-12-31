package de.ayutv.desktop.update

import de.ayutv.data.net.upTo
import de.ayutv.data.net.textUpTo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.ayutv.desktop.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Updates für Windows wie auf dem Fire TV: fragt das neueste Release bei GitHub ab, lädt den Installer
 * (DnA-TV-Windows-Setup.exe) und startet ihn. Der Installer ersetzt die alte Version (gleiche Upgrade-Kennung),
 * Daten im Datenordner bleiben.
 */
class Updater(
    private val http: OkHttpClient, val currentVersion: String = installedVersion(), private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * [sha256]: Prüfsumme des Installers, wie GitHub sie zur Datei meldet (Kleinbuchstaben-Hex), sonst null. [signatureUrl]: die Unterschrift
     * dazu, siehe [UpdateSignature].
     */
    data class Release(
        val version: String, val url: String, val sizeBytes: Long, val notes: String, val sha256: String? = null, val signatureUrl: String? = null,
    )

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val percent: Int) : State
        data class Failed(val message: String) : State
    }

    var state by mutableStateOf<State>(State.Idle); private set
    private var lastCheck = 0L

    /**
     * Höchstens alle [CHECK_MS] nachfragen (nach einem Fehlschlag nach 10 Minuten), auf Wunsch sofort. Bis 0.80.5 alle sechs Stunden: So
     * lange bot die App eine Version an, die schon überholt war.
     */
    suspend fun check(force: Boolean = false): Release? = withContext(Dispatchers.IO) {
        // Lädt gerade: Der Fortschritt bliebe sonst nicht stehen.
        if (state is State.Downloading) return@withContext null
        val at = now()
        val offered = state as? State.Available
        if (!force && at - lastCheck in 0 until CHECK_MS) return@withContext offered?.release
        // Lädt gerade: Die Anzeige gehört dem Download, nicht einer neuen Prüfung.
        if (state is State.Downloading) return@withContext null
        lastCheck = at
        // Was schon angeboten ist, bleibt währenddessen stehen.
        if (force || offered == null) state = State.Checking
        runCatching { latest() }
            .onSuccess { release -> if (state !is State.Downloading) state = if (release != null && isNewer(release.version, currentVersion)) State.Available(release) else State.UpToDate }
            .onFailure {
                Log.warn("Update-Prüfung fehlgeschlagen", it)
                if ((force || offered == null) && state !is State.Downloading) state = State.Failed("Keine Verbindung zu GitHub")
                lastCheck = at - CHECK_MS + 10 * 60_000L
            }
        (state as? State.Available)?.release
    }

    private fun latest(http: OkHttpClient = this.http): Release? {
        val request = Request.Builder().url(LATEST_URL).header("Accept", "application/vnd.github+json").build()
        val body = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body.textUpTo()
        }
        return parseRelease(body)
    }

    /** Nach dem Start: den Installer des letzten Updates löschen (über 100 MB). Läuft er noch, hält Windows ihn fest, dann beim nächsten Mal. */
    fun tidy() {
        if (state !is State.Downloading) folder().deleteRecursively()
    }

    /**
     * Seit der Prüfung kann eine neuere Version erschienen sein: vor dem Laden noch einmal nachsehen. Antwortet GitHub nicht bald, bleibt es bei
     * der angebotenen.
     */
    private fun newestNow(offered: Release): Release {
        if (lastCheck == 0L || now() - lastCheck in 0..FRESH_MS) return offered
        val quick = http.newBuilder().callTimeout(ASK_AGAIN_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val latest = runCatching { latest(quick) }.onSuccess { lastCheck = now() }.getOrNull()
        return latest?.takeIf { isNewer(it.version, offered.version) } ?: offered
    }

    /** Die neueste Version (mindestens [offered]) laden und ihren Installer starten; danach soll sich DnA-TV beenden ([onStarted]). */
    suspend fun install(offered: Release, onStarted: () -> Unit) {
        val file = withContext(Dispatchers.IO) {
            state = State.Downloading(offered, 0)
            val release = newestNow(offered)
            val dir = folder().apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val target = File(dir, "DnA-TV-${release.version}-Setup.exe")
            state = State.Downloading(release, 0)
            runCatching {
                http.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val total = response.body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
                    response.body.byteStream().upTo().use { input ->
                        target.outputStream().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                done += n
                                if (total > 0) {
                                    val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                                    if ((state as? State.Downloading)?.percent != percent) state = State.Downloading(release, percent)
                                }
                            }
                        }
                    }
                }
                // Wie auf dem Fire TV: Verändert oder unvollständig übertragen – nicht starten.
                if (!intact(target, release.sha256)) {
                    target.delete()
                    throw IOException("Prüfsumme des Installers stimmt nicht – Download verworfen")
                }
                if (!signed(release, target)) {
                    target.delete()
                    throw IOException("Der Installer trägt nicht die Unterschrift von DnA-TV – Download verworfen")
                }
                target
            }.onFailure {
                Log.warn("Update-Download fehlgeschlagen", it)
                state = State.Failed("Download fehlgeschlagen: ${de.ayutv.data.net.NetError.tell(it)}")
            }.getOrNull()
        } ?: return
        Log.info("Starte Installer ${file.name}")
        runCatching { ProcessBuilder(file.absolutePath).start() }
            .onSuccess { onStarted() }
            .onFailure { state = State.Failed("Installer lässt sich nicht starten: ${it.message}") }
    }

    private fun signed(release: Release, file: File): Boolean {
        val url = release.signatureUrl ?: return false
        val signature = http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body.textUpTo(16 * 1024L)
        }
        return UpdateSignature.valid(release.version, SETUP, UpdateSignature.sha256(file), signature)
    }

    companion object {
        const val LATEST_URL = "https://api.github.com/repos/hanoi96international-gif/DnA/releases/latest"
        /** So oft höchstens (GitHub erlaubt ohne Anmeldung 60 Anfragen je Stunde und Adresse). */
        internal const val CHECK_MS = 30 * 60_000L
        /** So lange gilt eine Prüfung beim Klick auf „Installieren“ noch. */
        private const val FRESH_MS = 60_000L
        private const val ASK_AGAIN_MS = 8_000L
        const val SETUP = "DnA-TV-Windows-Setup.exe"
        private val json = Json { ignoreUnknownKeys = true }

        internal fun folder() = File(System.getProperty("java.io.tmpdir"), "DnA-TV-Update")

        /** Version dieser App (beim Bauen in die Ressourcen geschrieben). */
        fun installedVersion(): String =
            Updater::class.java.getResourceAsStream("/app.version")?.use { it.readBytes().decodeToString().trim() }?.ifEmpty { null } ?: "0"

        fun parseRelease(body: String, assetName: String = SETUP): Release? {
            val root = json.parseToJsonElement(body).jsonObject
            val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
            val assets = root["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            fun named(name: String) = assets.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == name }
            val asset = named(assetName) ?: return null
            val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
            val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            val notes = (root["body"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
                ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            return Release(tag.removePrefix("v"), url, size, notes, digest, named("$assetName.sig")?.get("browser_download_url")?.jsonPrimitive?.contentOrNull)
        }

        /** Hat [file] die Prüfsumme [sha256]? Ohne Angabe von GitHub (null) zählt allein die Unterschrift. */
        fun intact(file: File, sha256: String?): Boolean {
            return sha256 == null || UpdateSignature.sha256(file) == sha256
        }

        /** "0.41.1" neuer als "0.41.0"? Zahlen je Stelle vergleichen, Zusätze („-beta“) ignorieren. */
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
