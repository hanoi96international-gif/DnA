package de.ayutv.data.net

/** „Nur mit VPN senden“ (Fire TV, Handy und Windows). */
enum class VpnGuard(val label: String) {
    /** Sobald hier einmal ein VPN lief, geht ohne VPN nichts mehr hinaus. */
    AUTO("Automatisch"),
    ON("Immer"),
    OFF("Aus"),
}
