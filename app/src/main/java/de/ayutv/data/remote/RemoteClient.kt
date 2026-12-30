package de.ayutv.data.remote

import de.ayutv.data.net.bytesUpTo
import de.ayutv.data.security.securePrefs
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import de.ayutv.Log
import de.ayutv.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import de.ayutv.data.setup.LocalLink
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Handy-Seite der Fernbedienung: Fernseher im Heimnetz finden, Tasten schicken, abgleichen.
 * Adresse und Schlüssel des zuletzt gekoppelten Fernsehers bleiben (verschlüsselt) gespeichert.
 */
class RemoteClient(private val context: Context, private val container: AppContainer) {
    data class Tv(val name: String, val address: String)

    private val prefs = context.securePrefs("remote_client")
    private val http = container.http.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    var address: String?
        get() = prefs.getString("address", null)
        set(value) = prefs.edit().putString("address", value).apply()

    val paired: Boolean get() = !address.isNullOrEmpty() && (prefs.contains(DEVICE) || prefs.contains(OLD_PIN))

    /** Kopplung aufheben. */
    fun forget() {
        prefs.edit().remove(DEVICE).remove(OLD_PIN).apply()
        link = null
    }

    /** Fernseher mit DnA-TV im Heimnetz (laufend ergänzt). */
    fun discover(): Flow<List<Tv>> = callbackFlow {
        val nsd = context.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            close()
            return@callbackFlow
        }
        val found = LinkedHashMap<String, Tv>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "Suche fehlgeschlagen: $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                resolve(info, tries = 5)
            }

            @Suppress("DEPRECATION")
            private fun resolve(info: NsdServiceInfo, tries: Int) {
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        // Android löst nur einen Namen zugleich auf: Bei zwei Fernsehern fehlte sonst der zweite.
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && tries > 1) launch {
                                kotlinx.coroutines.delay(400)
                                resolve(info, tries - 1)
                            }
                        }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            if (':' in host) return
                            found[host] = Tv(info.serviceName, "http://$host:${info.port}")
                            trySend(found.values.toList())
                        }
                    })
                }
            }
        }
        runCatching { nsd.discoverServices(RemoteServer.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    /** Mit der PIN koppeln: Danach hat das Handy einen eigenen Schlüssel, die PIN wird nicht gespeichert. Liefert den Namen des Fernsehers. */
    suspend fun pair(address: String, pin: String): String = withContext(Dispatchers.IO) { pairNow(address, pin); name() }

    /** Verbindung prüfen; liefert den Namen des Fernsehers. */
    suspend fun check(): String = withContext(Dispatchers.IO) { name() }

    private fun name(): String = Regex("\"name\":\"([^\"]*)\"").find(call("/info"))?.groupValues?.get(1) ?: "Fernseher"

    suspend fun key(name: String) = withContext(Dispatchers.IO) { call("/key?k=$name") }

    suspend fun search(text: String) = withContext(Dispatchers.IO) { call("/search", text) }

    /** Eigenen Stand schicken, den des Fernsehers übernehmen. */
    suspend fun sync(): DeviceSync.Result {
        val sync = DeviceSync(container)
        val mine = sync.export()
        val theirs = withContext(Dispatchers.IO) { call("/sync", mine) }
        return sync.import(theirs)
    }

    /**
     * Beim Fernseher als Übersetzer melden ([helperAddress] = null: abmelden). Liefert die Sprachen, in die der
     * Fernseher übersetzt (deren Modelle das Handy vorab lädt).
     */
    suspend fun registerHelper(helperAddress: String?): List<String> = withContext(Dispatchers.IO) {
        val name = java.net.URLEncoder.encode(android.os.Build.MODEL, "UTF-8")
        val body = call("/helper?name=$name", helperAddress.orEmpty())
        Regex("\"([a-z]{2,3})\"").findAll(body.substringAfter("languages")).map { it.groupValues[1] }.toList()
    }

    /** Sender oder Film auf dem Fernseher starten (der holt den Stream selbst beim Anbieter). */
    suspend fun play(request: RemotePlay) = withContext(Dispatchers.IO) { call("/play", request.encode()) }

    /** Fehlerbericht des Fernsehers (ohne Passwörter), zum Weiterschicken vom Handy. */
    suspend fun report(short: Boolean = false): String =
        withContext(Dispatchers.IO) { call(if (short) "/report-short" else "/report") }

    /** Verbindung zum gekoppelten Fernseher (je Kopplung eine). */
    @Volatile private var link: LocalLink.Client? = null

    private fun connect(address: String, name: String, secret: ByteArray) = LocalLink.Client(name, secret) { path, body ->
        val request = Request.Builder().url(address.trimEnd('/') + path).post(body.toRequestBody("application/octet-stream".toMediaType())).build()
        http.newCall(request).execute().use { LocalLink.Answer(it.code, it.body.bytesUpTo()) }
    }

    @Synchronized private fun pairNow(address: String, pin: String) {
        val answer = connect(address, LocalLink.PIN, pin.toByteArray()).call("/pair", android.os.Build.MODEL)
        if (answer.code != 200 || LocalLink.Devices.parse(answer.text) == null) throw IOException("Koppeln nicht möglich (${answer.code})")
        // commit: Der Schlüssel muss da sein, ehe die alte PIN verschwindet.
        prefs.edit().putString("address", address).putString(DEVICE, answer.text.trim()).remove(OLD_PIN).commit()
        link = null
    }

    @Synchronized private fun link(): LocalLink.Client {
        link?.let { return it }
        val address = address ?: throw IOException("Kein Fernseher gekoppelt")
        // Ältere Versionen merkten sich die PIN: einmal damit koppeln, dann ist sie weg.
        if (!prefs.contains(DEVICE)) prefs.getString(OLD_PIN, null)?.let { pairNow(address, it) }
        val (id, key) = prefs.getString(DEVICE, null)?.let(LocalLink.Devices::parse) ?: throw LocalLink.NotPaired()
        return connect(address, id, key).also { link = it }
    }

    /** Anfrage über die verschlüsselte Verbindung: Wer das WLAN mitliest, sieht weder PIN noch Inhalt (siehe [LocalLink]). */
    private fun call(path: String, body: String = ""): String {
        val answer = link().call(path, body)
        val text = answer.text
        if (answer.code == 404 && path.startsWith("/play")) throw IOException(text.ifBlank { "Auf dem Fernseher nicht gefunden" })
        if (answer.code !in 200..299) throw IOException("Fernseher antwortet mit ${answer.code}${if (text.isNotBlank()) ": " + text.take(120) else ""}")
        return text
    }

    companion object {
        private const val TAG = "RemoteClient"
        private const val DEVICE = "device"
        private const val OLD_PIN = "pin"
    }
}
