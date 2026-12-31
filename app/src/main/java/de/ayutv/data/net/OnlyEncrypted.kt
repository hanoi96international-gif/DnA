package de.ayutv.data.net

/** Einstellung „Nur verschlüsselt“ (Fire TV, Handy und Windows). */
enum class OnlyEncrypted(val label: String) {
    OFF("Aus"),
    /** Ohne HTTPS nur, wenn der Weg selbst verschlüsselt ist: durch ein VPN oder zu einem Proxy der Art „HTTPS“. */
    ON("An"),
    /** Gar nichts ohne HTTPS: Hinter dem VPN-Server oder dem Proxy wäre es sonst lesbar. */
    THROUGHOUT("Durchgehend");

    /**
     * Was OK in den Einstellungen daraus macht. „Durchgehend“ kommt nicht vor, wenn damit bei keiner Playlist ([ways]) mehr etwas spielte: Bis 0.80.5
     * lag es zwischen „An“ und „Aus“, und danach blieb jeder Sender schwarz. Steht es schon da, führt OK auf „An“.
     */
    fun next(ways: List<Shield.Way>): OnlyEncrypted =
        if (!stopsAll(ways)) entries[(ordinal + 1) % entries.size] else if (this == ON) OFF else ON

    /** Was die gewählte Stufe heißt, und was mit den Playlists des Nutzers geschieht oder bei „Durchgehend“ geschähe. */
    fun text(ways: List<Shield.Way>): String {
        val never = ways.filter { it.never }
        return when (this) {
            OFF -> "Aus: HTTPS, wo es geht, sonst wie bisher."
            ON -> "An: Unverschlüsselt geht nichts mehr hinaus. Läuft ein VPN, spielt auch ein Anbieter ohne HTTPS weiter: bis zum VPN-Server verschlüsselt, danach lesbar. " +
                "Wie kurz dieses Stück wird, bestimmt der Standort deines VPNs (siehe „Offenes Stück“)." + when {
                    never.isEmpty() -> ""
                    stopsAll(ways) -> " Mehr geht bei ${Shield.names(never)} nicht: $WHY Mit „Durchgehend“ spielte dort kein einziger Sender, deshalb lässt OK es aus."
                    else -> " Mit „Durchgehend“ spielte bei ${Shield.names(never)} kein Sender mehr: $WHY"
                }
            THROUGHOUT -> if (never.isEmpty()) "Durchgehend: Auch hinter dem VPN geht nichts ohne HTTPS hinaus. Das sperrt nur, es verschlüsselt nicht mehr als „An“: Kann der Server " +
                "eines Senders oder Films kein HTTPS und findet die App keinen anderen Weg zu ihm, spielt er nicht."
            else "Durchgehend: ${silence(never)}" + when {
                !never.all { it.playsOn } -> ""
                stopsAll(ways) -> " OK stellt auf „An“: Dann läuft alles, verschlüsselt bis zum VPN-Server oder Proxy."
                else -> " Mit „An“ läuft alles, verschlüsselt bis zum VPN-Server oder Proxy."
            }
        }
    }

    companion object {
        private const val WHY = "Die Server mit den Videos können dort kein HTTPS, das hat die App geprüft, und ändern kann es nur der Anbieter."

        /** Was „Durchgehend“ bei den Playlists [never] heißt. */
        internal fun silence(never: List<Shield.Way>) = "Damit spielt bei ${Shield.names(never)} kein einziger Sender. $WHY"

        fun of(on: Boolean, throughout: Boolean): OnlyEncrypted = if (!on) OFF else if (throughout) THROUGHOUT else ON

        /** Spielte mit „Durchgehend“ nirgends mehr etwas? */
        fun stopsAll(ways: List<Shield.Way>): Boolean = ways.isNotEmpty() && ways.all { it.never }
    }
}
