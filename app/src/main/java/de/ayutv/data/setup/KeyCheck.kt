package de.ayutv.data.setup

import de.ayutv.BuildConfig
import de.ayutv.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Prüft die eingetragenen Zugänge sofort, damit man nicht erst im Film merkt, dass ein Schlüssel
 * falsch kopiert wurde. Liefert lesbare Zeilen für Fernseher und Handy-Seite.
 */
object KeyCheck {
    data class Line(val ok: Boolean, val text: String)

    suspend fun run(http: OkHttpClient, settings: AppSettings): List<Line> = withContext(Dispatchers.IO) {
        listOfNotNull(openSubtitles(http, settings), deepl(http, settings))
    }

    private fun openSubtitles(http: OkHttpClient, settings: AppSettings): Line {
        val answer = OpenSubtitlesCheck(http, BuildConfig.VERSION_NAME).run(settings.openSubtitlesApiKey, settings.openSubtitlesUser, settings.openSubtitlesPassword)
        answer.daily?.let { de.ayutv.data.repo.OpenSubtitlesQuota.daily = it }
        return Line(answer.ok, answer.text)
    }

    private suspend fun deepl(http: OkHttpClient, settings: AppSettings): Line? {
        if (settings.deeplKey.isBlank()) return null
        return runCatching { de.ayutv.data.translate.DeepLTranslator(http, settings.deeplKey, null).usage() }.fold(
            onSuccess = { Line(true, "DeepL: Schlüssel gültig, ${it.used} von ${it.limit} Zeichen in diesem Monat verbraucht") },
            onFailure = { Line(false, it.message ?: "DeepL: keine Verbindung") },
        )
    }
}
