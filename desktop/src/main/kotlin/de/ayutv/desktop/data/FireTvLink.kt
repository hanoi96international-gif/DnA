package de.ayutv.desktop.data

import de.ayutv.data.net.bytesUpTo
import de.ayutv.data.setup.LocalLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Verschlüsselte Verbindung zum Fire TV für den Abgleich und „Auf Fernseher abspielen“ ([LocalLink]). Mit der PIN wird einmal
 * gekoppelt; danach hat der PC einen eigenen Schlüssel, und die PIN steht nirgends mehr.
 */
class FireTvLink(private val store: Store, http: OkHttpClient) {
    private val http = http.newBuilder().proxy(java.net.Proxy.NO_PROXY).connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private var link: Pair<String, LocalLink.Client>? = null

    val ready: Boolean get() = store.user.value.let { it.syncAddress.isNotBlank() && (it.syncDevice.isNotEmpty() || it.syncPin.isNotBlank()) }

    /** Anfrage an den Fire TV; Fehler mit einer Meldung für den Nutzer. */
    @Synchronized
    fun call(path: String, body: String): LocalLink.Answer {
        val address = normalize(store.user.value.syncAddress)
        if (store.user.value.syncPin.isNotBlank()) pair(address, store.user.value.syncPin.trim())
        val device = store.user.value.syncDevice
        val (id, key) = LocalLink.Devices.parse(device) ?: throw IOException("Bitte Adresse und PIN des Fire TV eintragen")
        val client = link?.takeIf { it.first == "$address $device" }?.second ?: connect(address, id, key).also { link = "$address $device" to it }
        try {
            return client.call(path, body)
        } catch (e: IOException) {
            // Kopplung am Fernseher aufgehoben, oder unter der Adresse antwortet inzwischen ein anderer: neu koppeln.
            if (e !is LocalLink.NotPaired && e !is LocalLink.WrongSecret) throw e
            store.updateUser { it.copy(syncDevice = "") }
            throw LocalLink.NotPaired()
        }
    }

    private fun pair(address: String, pin: String) {
        val answer = try {
            connect(address, LocalLink.PIN, pin.toByteArray()).call("/pair", "PC " + (System.getenv("COMPUTERNAME") ?: "Windows"))
        } catch (e: LocalLink.WrongSecret) {
            // Nicht alle halbe Stunde wieder mit der falschen versuchen: Der Fire TV wechselt nach einigen Versuchen die PIN.
            store.updateUser { it.copy(syncPin = "") }
            throw IOException("Falsche PIN (Fire TV: Einstellungen → Netz & Daten → Handy als Fernbedienung)")
        }
        if (answer.code != 200 || LocalLink.Devices.parse(answer.text) == null) throw IOException("Koppeln nicht möglich (${answer.code})")
        store.updateUser { it.copy(syncDevice = answer.text.trim(), syncPin = "") }
    }

    private fun connect(address: String, name: String, secret: ByteArray) = LocalLink.Client(name, secret) { path, body -> post(http, address + path, body) }

    companion object {
        /** „192.168.178.40“ → „http://192.168.178.40:8096“. */
        fun normalize(address: String): String = address.trim().substringBefore("/#").trimEnd('/').let { if ("://" in it) it else "http://$it" }
            .let { if (Regex(""":\d+$""").containsMatchIn(it.substringAfter("://"))) it else "$it:8096" }

        fun post(http: OkHttpClient, url: String, body: ByteArray): LocalLink.Answer =
            http.newCall(Request.Builder().url(url).post(body.toRequestBody("application/octet-stream".toMediaType())).build()).execute()
                .use { LocalLink.Answer(it.code, it.body.bytesUpTo()) }
    }
}
