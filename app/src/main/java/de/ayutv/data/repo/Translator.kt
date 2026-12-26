package de.ayutv.data.repo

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
