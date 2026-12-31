package de.ayutv.data.parse

/**
 * Ist der TV-Guide eines Sport-Senders glaubwürdig? Anbieter liefern für die Sender oft veraltete
 * Daten („Sendepause“, während ein Spiel läuft) oder das Programm eines ganz anderen Senders (MotoGP auf
 * „Sendername“). Dann soll eine andere Quelle (freier TV-Guide) zum Zug kommen.
 */
object GuidePlausibility {
    // Einmal übersetzt: Beide laufen beim Einlesen über jeden Sendernamen.
    private val PREFIXES = Regex("""^(?:\s*[^:|]{1,24}?\s*[:|]+\s*)+""")
    private val SPORT = WordPattern(Hid.s("bFEoBCcmeCi3dSAPO0MoJXwj4zYjAQ=="))

    class Item(val title: String, val subtitle: String?, val category: String?, val start: Long, val stop: Long)

    /** Platzhalter statt Sendung. */
    private val PLACEHOLDER = Regex(
        Hid.s("GjUdXn4LPXKwbCoKJF01I2Q/v3k2ASZfNTt6KqJ8Nws9XjE4cz+waiwCNF4nKmcorG42DyxAMThzP79iIQcvSHQlcjSnfCoJPUYxP3l6s3srCTNMOTtrMaZgKk4tRCIzazGmYCoLYUE9IHIm") +
            Hid.s("bDUfFwktJnbxOTlUYQd9aT8gtntkUTtIPSJrPqZ7PgsoWSg3fC62bCgCPUA7O3I0t2gqR2EFPzN+NKZ1LwsoQ30qeTOgYTBOIFgydmQ/rW0xACZROzBxevxoLRw9Qzt2Pz+1bCoaPV0mOXAoomQpCz1dJjlwKKJkOAwzQjUydDuwfTgDIFk3Pj4m") +
            Hid.s("MAFhTzF2djStZjEAIkgwKks4t2slMiNRCDRjOKdVJhIxXzsxZTuuZGQILkEzImstqnsgTi9CNz43OKZiJQAvWSg9cjOtbGQHL0s7JHo7t2ArACRDKD12NKJlZAAoTjwiNzemYTYSMkQzOD8zrW5tUWFCMjA3cOd1") +
            Hid.s("Kgs5WXQ7di6gYX4SJF50MHg2pH1kRGkXKHI+Ju4iZERlBA=="),
        RegexOption.IGNORE_CASE,
    )

    fun isPlaceholder(title: String, channelName: String = ""): Boolean {
        if (title.isBlank() || PLACEHOLDER.containsMatchIn(title)) return true
        // Nur der Sendername als Titel („Sendername“): Lückenfüller.
        val core = EpgMatcher.coreOf(title)
        return core.length >= 4 && channelName.isNotBlank() && core == EpgMatcher.coreOf(channelName)
    }

    /** Sportart, die der Sendername verspricht („Sendername“ → Fußball), sonst [SportKinds.Kind.OTHER]. */
    fun expectedKind(channelName: String): SportKinds.Kind {
        val bare = channelName.replace(PREFIXES, "")
        return SportKinds.kind(bare, null, null, null)
    }

    /** Lohnt die Prüfung (Sport-Sender: eigene Sportart im Namen oder „Sport“)? */
    fun isSportChannel(channelName: String): Boolean =
        // „Sport“ im Namen ist der schnellste Hinweis. Steht im ganzen Namen kein Wort aus dem Sport, dann auch nicht hinter dem Vorsatz.
        SPORT.containsMatchIn(channelName) || SportKinds.mayBeSport(channelName) && expectedKind(channelName) != SportKinds.Kind.OTHER

    /**
     * Was das Programm von [channelName] im Zeitraum [from, to) taugt:
     * - [GuideChoice.Content.WRONG]: Sendungen einer anderen Sportart, als der Name verspricht (Motorsport auf einem Fußball-Kanal),
     * - [GuideChoice.Content.EMPTY]: nur Platzhalter („Sendepause“) oder gar nichts,
     * - [GuideChoice.Content.REAL]: echte Sendungen. Eine einzige genügt: Zwischen den Spieltagen haben die nummerierten Sender
     *   wirklich Sendepause, und wer ein Spiel nennt, wird gepflegt.
     */
    fun content(channelName: String, items: List<Item>, from: Long, to: Long): GuideChoice.Content {
        var real = 0
        var wrong = 0
        val expected = expectedKind(channelName)
        for (item in items) {
            if (minOf(item.stop, to) <= maxOf(item.start, from) || isPlaceholder(item.title, channelName)) continue
            real++
            if (expected == SportKinds.Kind.OTHER) continue
            val kind = SportKinds.kind(item.title, item.subtitle, item.category, null)
            if (kind != expected && kind != SportKinds.Kind.OTHER) wrong++
        }
        return when {
            wrong > 0 && wrong * 3 >= real -> GuideChoice.Content.WRONG
            real == 0 -> GuideChoice.Content.EMPTY
            else -> GuideChoice.Content.REAL
        }
    }
}
