package de.ayutv

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.net.OpenStretch
import okhttp3.Request
import org.junit.Test
import org.junit.runner.RunWith

/**
 * „Offenes Stück“ fragt öffentliche Verzeichnisse, wo der Videoserver steht. Antworten sie noch so, wie die App es erwartet, und lässt sich die
 * Verbindung zu den Vergleichsadressen messen? Nur fürs Protokoll: Ein fremder Dienst darf einmal klemmen, ohne dass deshalb der Bau scheitert.
 */
@RunWith(AndroidJUnit4::class)
class PlaceDirectoryTest {
    private val http = ApplicationProvider.getApplicationContext<AyuApp>().container.http

    @Test
    fun theRealDirectories() {
        for (address in OpenStretch.directory.flatMap { listOf(it + "8.8.8.8", it) } + OpenStretch.trace) {
            val answer = runCatching { http.newCall(Request.Builder().url(address).header("Accept", "application/json").build()).execute().use { it.code to it.body.string() } }
            val body = answer.getOrNull()?.second.orEmpty()
            val place = OpenStretch.parse(body) ?: OpenStretch.parseTrace(body)
            Log.i(TAG, "Verzeichnis $address: ${answer.getOrNull()?.first ?: answer.exceptionOrNull()} → ${place?.let { "${it.label} / ${it.operator}" } ?: "nicht erkannt: ${body.take(200)}"}")
        }
        for (host in listOf("1.1.1.1", "8.8.8.8")) Log.i(TAG, "Verbindung zu $host: ${List(3) { OpenStretch.connect(host, 443, http) }} ms")
    }

    private companion object {
        const val TAG = "AyuAngebot"
    }
}
