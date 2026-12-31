package de.ayutv.data.net

/**
 * „Schutzschild“ (Einstellungen → Netz & Daten, Fire TV, Handy und Windows): was die App zum Schutz kann, auf einen Blick, und eine Taste, die einschaltet,
 * was davon noch aus ist. Sie schaltet nur ein, was keinen Sender sperrt. Was trotzdem lesbar bleibt, steht genauso da ([ways]).
 */
object Shield {
    /** Alle Einstellungen, um die es geht. [proxy]: Es läuft einer; [wipe]: Spuren löschen beim Schließen. */
    data class Choice(
        val encryption: OnlyEncrypted, val secureDns: Boolean, val vpnGuard: VpnGuard, val wipe: Boolean,
        val proxy: Boolean, val proxyAll: Boolean, val proxyStreams: Boolean, val proxySubtitles: Boolean,
    )

    /**
     * Eine Playlist: [status], ob mit „Nur verschlüsselt“ jeder ihrer Sender weiterliefe ([playsOn]), und ob feststeht, dass mit „Durchgehend“ keiner
     * mehr spielte ([never]).
     */
    class Way(val name: String, val status: ProviderTls.Status, val playsOn: Boolean, val never: Boolean = false) {
        val closed: Boolean get() = status.state in WHOLE && status.detail.isEmpty()
    }

    /** Eine Zeile. [fix]: was OK daran ändert (null: gut so, oder die App kann es nicht ändern). [more]: Damit schützt sie mehr als vorher. */
    class Part(val title: String, val value: String, val text: String, val good: Boolean, val fix: ((Choice) -> Choice)? = null, private val more: Boolean = true) {
        /** Schutz, der noch aus ist: Ihn schaltet die Taste für alles mit ein. */
        val missing: Boolean get() = fix != null && more
    }

    private val WHOLE = setOf(ProviderTls.State.ENCRYPTED, ProviderTls.State.SELF_SIGNED)

    fun way(name: String, url: String, streams: Collection<String>): Way {
        val status = ProviderTls.status(url, streams)
        return Way(name, status, ProviderTls.carried(url) || status.state in WHOLE && status.detail.isEmpty(), ProviderTls.neverEncrypted(url, streams))
    }

    fun parts(now: Choice, ways: List<Way>): List<Part> = buildList {
        val stops = ways.filter { !it.playsOn }
        val forced = now.encryption != OnlyEncrypted.OFF
        val never = ways.filter { it.never }
        // „Durchgehend“ bei einem Anbieter ohne HTTPS: Da ist nichts sicherer, da spielt nur nichts.
        if (now.encryption == OnlyEncrypted.THROUGHOUT && never.isNotEmpty()) add(Part(
            "Unverschlüsseltes sperren", "Sperrt Sender", "${OnlyEncrypted.silence(never)} OK stellt auf ${if (stops.isEmpty()) "„An“" else "„Aus“"}: Dann läuft alles wieder.",
            good = false, fix = { c -> c.copy(encryption = if (stops.isEmpty()) OnlyEncrypted.ON else OnlyEncrypted.OFF) }, more = false,
        )) else add(Part(
            "Unverschlüsseltes sperren", now.encryption.label,
            when {
                forced -> "„Nur verschlüsselt“ ist an: Die App schickt nichts lesbar los."
                stops.isEmpty() -> "Aus. Alle deine Sender laufen auch damit weiter."
                else -> "Aus, und das ist hier richtig: ${names(stops)} lieferte damit nicht mehr alle Sender, weil die Server mit den Videos kein HTTPS können. HTTPS nimmt " +
                    "die App trotzdem überall, wo es geht."
            },
            good = forced || stops.isNotEmpty(),
            fix = if (forced || stops.isNotEmpty()) null else { c -> c.copy(encryption = OnlyEncrypted.ON) },
        ))
        val dns = now.secureDns || forced
        add(Part(
            "Verschlüsselte Namensauflösung", onOff(dns), "Welche Server die App anspricht, sieht dein Internetanbieter damit nicht.", dns,
            if (dns) null else { c -> c.copy(secureDns = true) },
        ))
        val guarded = now.vpnGuard != VpnGuard.OFF
        add(Part(
            "Schutz bei VPN-Ausfall", now.vpnGuard.label,
            if (guarded) "Fällt ein VPN aus, das hier lief, wartet die App, statt mit deiner eigenen Adresse weiterzumachen."
            else "Fällt dein VPN aus, macht die App mit deiner eigenen Adresse weiter.",
            guarded, if (guarded) null else { c -> c.copy(vpnGuard = VpnGuard.AUTO) },
        ))
        if (now.proxy) {
            val gaps = listOfNotNull(
                "nur ausgewählte Playlists laufen darüber".takeIf { !now.proxyAll }, "die Videos laufen daran vorbei".takeIf { !now.proxyStreams },
                "die Untertitel laufen daran vorbei".takeIf { now.proxyAll && !now.proxySubtitles },
            )
            add(Part(
                "Alles über den Proxy", if (gaps.isEmpty()) "An" else "Teilweise",
                if (gaps.isEmpty()) "Niemand außer deinem ersten Proxy sieht deine eigene Adresse. Fällt er aus, macht die App nicht heimlich ohne ihn weiter."
                else gaps.joinToString("; ").replaceFirstChar(Char::uppercase) + ". Wer dort antwortet, sieht deine eigene Adresse.",
                gaps.isEmpty(), if (gaps.isEmpty()) null else { c -> c.copy(proxyAll = true, proxyStreams = true, proxySubtitles = true) },
            ))
        }
        add(Part(
            "Spuren löschen beim Schließen", onOff(now.wipe), "Protokolle, letzte Suchen und Reste verschwinden, sobald die App zu ist. Einen Kurzbericht also vorher holen.",
            now.wipe, if (now.wipe) null else { c -> c.copy(wipe = true) },
        ))
        for (way in ways) add(Part(
            "Weg der Sender: ${way.name}", if (way.closed) "Ganz verschlüsselt" else way.status.label,
            if (way.closed) "Von der App bis zum Server deines Anbieters kann niemand mitlesen."
            else ProviderTls.meaning(way.status).ifEmpty { "Mehr zeigt „VPN-Tunnel & Verschlüsselung“." } + closing(way.status),
            way.closed,
        ))
    }

    /** Womit sich das offene Stück verkleinern lässt. Die App nimmt es, sobald es da ist. */
    private fun closing(status: ProviderTls.Status): String =
        if (!status.proxied || AppProxy.current.exitEncrypted) ""
        else " Bis kurz vor den Anbieter verschlüsselt ein letzter Proxy der Art „HTTPS (verschlüsselt)“: Trägst du so einen ein, nimmt die App ihn sofort."

    /** Alles eingeschaltet, was [parts] anbietet; null: Da ist nichts mehr. */
    fun raised(now: Choice, parts: List<Part>): Choice? = parts.filter { it.missing }.mapNotNull { it.fix }.takeIf { it.isNotEmpty() }?.fold(now) { c, fix -> fix(c) }

    fun label(parts: List<Part>): String = parts.count { it.good }.let { if (it == parts.size) "Vollständig" else "$it von ${parts.size}" }

    /** Was immer an ist und sich nicht abschalten lässt. */
    const val ALWAYS = "Zugangsdaten, Datenbank, Einstellungen, Aufnahmen und Protokolle liegen nur verschlüsselt auf dem Gerät. Abgleich, Fernbedienung und Sicherungen sind " +
        "verschlüsselt. Bekannte Dienste spricht die App nie ohne HTTPS an, Updates nimmt sie nur mit der Unterschrift von DnA-TV, und im Fehlerbericht stehen weder " +
        "Adressen noch Passwörter."

    private fun onOff(on: Boolean) = if (on) "An" else "Aus"
    internal fun names(ways: List<Way>) = ways.joinToString(" und ") { "„${it.name}“" }.let { if (ways.size > 3) "${ways.size} Playlists" else it }
}
