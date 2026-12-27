package de.ayutv.data.net

/** Einstellung „Nur verschlüsselt“ (Fire TV, Handy und Windows). */
enum class OnlyEncrypted(val label: String) {
    OFF("Aus"),
    /** Ohne HTTPS nur, wenn der Weg selbst verschlüsselt ist: durch ein VPN oder zu einem Proxy der Art „HTTPS“. */
    ON("An"),
    /** Gar nichts ohne HTTPS: Hinter dem VPN-Server oder dem Proxy wäre es sonst lesbar. */
    THROUGHOUT("Durchgehend");

    fun next(): OnlyEncrypted = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(on: Boolean, throughout: Boolean): OnlyEncrypted = if (!on) OFF else if (throughout) THROUGHOUT else ON
    }
}
