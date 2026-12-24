package de.ayutv.player

/**
 * Fehler bei Filmen und Folgen in Worten für den Zuschauer. Bisher hieß es auch dort „Sender liefert gerade nichts“
 * (Kurzbericht 22.12.: siebenmal derselbe Film ohne Bild, ohne dass zu sehen war, woran es liegt).
 */
internal object FilmError {
    private val HTTP = Regex("""HTTP (\d{3})""")

    private fun code(message: String?): Int? = HTTP.find(message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

    private fun missing(message: String?): Boolean = code(message).let { it == 404 || it == 410 }

    private fun noPicture(message: String?): Boolean = "kein Bild nach" in message.orEmpty()

    /** Hilft ein weiterer Versuch nicht? [attempts]: bisherige Wiederholungen. Ohne Bild wird einmal wiederholt. */
    fun isFinal(message: String?, attempts: Int): Boolean =
        missing(message) || message.orEmpty().startsWith("Dateiformat ") || message.orEmpty().startsWith("Kein Bild-Decoder") || noPicture(message) && attempts >= 1

    fun text(message: String?, viaProxy: Boolean): String {
        val m = message.orEmpty()
        val way = if (viaProxy) "Anbieter oder Proxy-Weg" else "Anbieter"
        return when {
            missing(m) -> "Der Anbieter hat diese Datei nicht (mehr) – ${code(m)}"
            m.startsWith("Dateiformat ") -> "Der Film liegt beim Anbieter als ${m.removePrefix("Dateiformat ").substringBefore(' ')}-Datei – dieses alte Format kann die App nicht abspielen"
            m.startsWith("Kein Bild-Decoder") -> m.replaceFirst("Kein Bild-Decoder", "Dieses Gerät kann das Bild nicht dekodieren: kein Decoder")
            "nur Ton" in m -> "Die Datei beim Anbieter liefert nur Ton, kein Bild"
            "kein Schlüsselbild" in m -> "Die Datei beim Anbieter ist beschädigt (kein vollständiges Bild)"
            "keine Daten empfangen" in m -> "Der Film liefert keine Daten ($way)"
            noPicture(m) -> "Der Film zeigt kein Bild: ${m.substringAfter(" s: ", "").substringBefore(" ·").ifBlank { "Decoder oder Datei" }}"
            "Server kann nicht springen" in m -> "Diese Datei lässt sich beim Anbieter nur im Ganzen laden, nicht abspielen"
            m.startsWith("Verbindung zum Film abgebrochen") -> "Verbindung zum Film abgebrochen ($way)"
            m.startsWith("Datei lässt sich nicht lesen") -> "Der Film lässt sich nicht lesen ($way)" + (code(m)?.let { " – HTTP $it" } ?: "")
            else -> "Der Film liefert gerade nichts ($way)"
        }
    }
}
