package de.ayutv.data.repo

import de.ayutv.data.AppSettings
import de.ayutv.data.TranslationProvider
import de.ayutv.data.translate.DeepLUsage
import de.ayutv.data.translate.OnDeviceTranslator

/** Maschinelle Übersetzung von Untertitelzeilen. Die Reihenfolge der Ergebnisse entspricht der Eingabe. */
interface Translator {
    val name: String
    fun supports(language: String): Boolean
    suspend fun translate(texts: List<String>, target: String): List<String>

    /** [source]: Sprache der Vorlage, falls bekannt (z. B. von der Untertitelspur). */
    suspend fun translate(texts: List<String>, target: String, source: String?): List<String> = translate(texts, target)

    /**
     * Wie oben, mit [context]: Text davor (die letzten Sätze der Szene), der beim Übersetzen hilft, aber selbst nicht
     * übersetzt wird. DeepL nimmt ihn (und berechnet ihn nicht), andere Übersetzer lassen ihn weg.
     */
    suspend fun translate(texts: List<String>, target: String, source: String?, context: String?): List<String> =
        translate(texts, target, source)

    /**
     * Übersetzt gerade ein Dienst im Internet nach [target] (schnell, viele Zeilen je Anfrage, nimmt [context])?
     * false: Es rechnet das Gerät (oder das Handy) – dann in kleinen Schritten arbeiten.
     */
    fun online(target: String): Boolean = false
}

object Translators {
    /** Übersetzer auf dem Gerät; einmal pro App (geladene Modelle bleiben im Speicher). */
    lateinit var onDevice: OnDeviceTranslator

    /**
     * Übersetzer und Texterkennung im eigenen Prozess (für den Player): Speichermangel oder ein
     * Absturz im Modell beendet nur die Übersetzung, nie den Film.
     */
    lateinit var remote: de.ayutv.data.translate.RemoteTranslator

    /** [remote], aber über das Handy, solange eines mitrechnet ([de.ayutv.data.translate.PhoneHelper]). */
    lateinit var withPhone: Translator

    /** Für Übersetzer über das Internet (DeepL). */
    lateinit var http: okhttp3.OkHttpClient

    /** Nur für Tests: eigener DeepL-Server statt deepl.com. */
    @Volatile var deeplBase: String? = null

    private fun onDeviceTranslator(): Translator = if (::withPhone.isInitialized) withPhone else remote

    /**
     * Übersetzer gemäß Einstellung, oder null, wenn die Übersetzung ausgeschaltet ist. [purpose]: Filme/Serien oder
     * Sender – Sender nehmen DeepL nur, solange ein Rest des Kontingents für Filme bleibt ([DeepLUsage]).
     */
    fun from(settings: AppSettings, purpose: DeepLUsage.Purpose = DeepLUsage.Purpose.FILM): Translator? = when (settings.translationProvider) {
        TranslationProvider.ON_DEVICE -> onDeviceTranslator()
        // Ohne Schlüssel oder wenn DeepL nicht kann: auf dem Gerät weiter.
        TranslationProvider.DEEPL -> de.ayutv.data.translate.DeepLTranslator(http, settings.deeplKey, onDeviceTranslator(), deeplBase, purpose)
        TranslationProvider.NONE -> null
    }

    /**
     * Übersetzer für das Vorbereiten in der Ruhezeit (nachts, „Jetzt vorbereiten“) nach [target], oder null: dann nicht
     * im Voraus übersetzen.
     *
     * Nie über DeepL: Mit großem OpenSubtitles-Kontingent bereitete die App nachts bis zu 40 Filme und Folgen vor, jede
     * komplett über DeepL – das Monatskontingent (500.000 Zeichen) war so in einer Nacht verbraucht, auch für Filme, die
     * nie geschaut wurden (Kurzbericht 04.12.: „Monatskontingent aufgebraucht“ am 4. des Monats). DeepL übersetzt beim
     * Schauen in Sekundenbruchteilen, Vorbereiten bringt dort nichts. Übersetzt DeepL gerade nicht (Kontingent leer,
     * Sprache fehlt bei DeepL), rechnet nachts wie früher das Gerät vor.
     */
    fun background(settings: AppSettings, target: String): Translator? = when (settings.translationProvider) {
        TranslationProvider.ON_DEVICE -> onDeviceTranslator()
        TranslationProvider.DEEPL -> {
            val deepl = de.ayutv.data.translate.DeepLTranslator(http, settings.deeplKey, null, deeplBase)
            if (deepl.online(target)) null else onDeviceTranslator()
        }
        TranslationProvider.NONE -> null
    }

    /**
     * Stand bei DeepL nachsehen (kostet keine Zeichen), z. B. vor dem Vorbereiten in der Ruhezeit: Ist das Kontingent
     * wieder frei (neuer Monat) oder inzwischen leer? Danach richtet sich [background].
     */
    suspend fun checkDeepL(settings: AppSettings) {
        if (settings.translationProvider != TranslationProvider.DEEPL || settings.deeplKey.isBlank()) return
        runCatching { de.ayutv.data.translate.DeepLTranslator(http, settings.deeplKey, null, deeplBase).usage() }
    }
}
