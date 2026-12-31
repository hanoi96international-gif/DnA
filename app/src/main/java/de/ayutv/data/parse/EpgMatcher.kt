package de.ayutv.data.parse

import java.text.Normalizer

/**
 * Ordnet Sender der Playlist den Sendern eines XMLTV-EPGs zu. IPTV-Listen schmücken Namen und Kennungen
 * aus („Sendername“, „Sendername“, „Sendername“, „Sendername“), EPGs nennen denselben Sender schlicht
 * „Sendername“ mit Kennung „Sendername“. Beide Seiten werden deshalb auf einen Kern gebracht: ohne Länder-Vorsatz,
 * Qualitätsangaben, Klammern, Zeichen und Großschreibung; bekannte Zweitnamen (Sender = Sender) gelten
 * als gleich. Gibt es denselben Kern in mehreren Ländern, gewinnt das Land aus dem Vorsatz (sonst [country]).
 *
 * Reihenfolge: Kennung genau → Kennung ohne Groß/klein → Kern der Kennung → Kern des Namens →
 * Kern ohne Füllwörter ("TV", "Deutschland", "Channel").
 */
class EpgMatcher(private val country: String = Hid.s("IAs="), private val names: Names = Names()) {
    /**
     * Zerlegte Sendernamen. Das Zerlegen ist auf dem Stick das Teuerste am Zuordnen, und eine Playlist hat schnell 18.000 Sender: Wer
     * mehrere Quellen nacheinander durchgeht, gibt allen dieselben [Names] – bis 0.80.5 begann jede Quelle wieder von vorn.
     */
    class Names {
        private val names = HashMap<String, Name>()
        private val ids = HashMap<String, Key>()

        operator fun get(name: String): Name = names.getOrPut(name) { Name(name) }
        internal fun id(id: String): Key = ids.getOrPut(id) { analyse(id, isId = true) }
    }

    /** Ein Sendername und was sich daraus ergibt; ausgerechnet wird jedes Stück erst, wenn es jemand braucht. */
    class Name internal constructor(private val text: String) {
        val key: Key by lazy(LazyThreadSafetyMode.NONE) { analyse(text, isId = false) }
        /** Ohne Vorsatz des Anbieters; null = er hat keinen (oder besteht nur daraus). */
        internal val bare: Key? by lazy(LazyThreadSafetyMode.NONE) { withoutPrefix(text).takeIf { it != text && it.isNotBlank() }?.let { analyse(it, isId = false) } }
        /** Kern des Namens ohne Vorsatz des Anbieters. */
        internal val core: String get() = (bare ?: key).strong
        internal val same: Pair<String, String>? by lazy(LazyThreadSafetyMode.NONE) { sameProgramme(core) }
    }

    /** [uhd]: eigener UHD-Sender des EPGs („Sendername“ zeigt nur ausgewählte Spiele). */
    private class Guide(val id: String, val country: String?, val uhd: Boolean, val live: Boolean)

    private val exact = HashMap<String, String>()
    private val lower = HashMap<String, String>()
    private val strong = HashMap<String, MutableList<Guide>>()
    private val weak = HashMap<String, MutableList<Guide>>()
    /** Namenskerne je EPG-Sender (aus Kennung und Anzeigenamen), um eine Zuordnung zu prüfen. */
    private val keysOf = HashMap<String, MutableSet<String>>()
    private val countryOf = HashMap<String, String>()

    private fun key(name: String): Key = names[name].key
    private fun core(name: String): String = names[name].core

    /** Ein Sender des EPGs mit seinen Anzeigenamen. */
    fun addGuideChannel(id: String, names: Collection<String>) {
        if (id.isBlank() || id in exact) return
        exact[id] = id
        lower.putIfAbsent(id.lowercase(), id)
        val idKey = analyse(id, isId = true)
        val nameKeys = names.map { analyse(it, isId = false) }
        val guide = Guide(id, idKey.country ?: nameKeys.firstNotNullOfOrNull { it.country }, idKey.uhd || nameKeys.any { it.uhd }, idKey.live || nameKeys.any { it.live })
        guide.country?.let { countryOf[id] = it }
        val keys = keysOf.getOrPut(id) { HashSet() }
        for (k in listOf(idKey) + nameKeys) {
            if (k.strong.isNotEmpty()) keys += k.strong
            if (k.weak.isNotEmpty()) keys += k.weak
            if (k.strong.isNotEmpty()) strong.getOrPut(k.strong) { ArrayList() }.addUnique(guide)
            if (k.weak.isNotEmpty()) weak.getOrPut(k.weak) { ArrayList() }.addUnique(guide)
        }
    }

    val isEmpty: Boolean get() = exact.isEmpty()

    /** Die Kennung [id], wie dieses EPG sie schreibt, wenn es sie gibt (Groß/klein egal). */
    fun known(id: String?): String? {
        val key = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return exact[key] ?: lower[key.lowercase()]
    }

    /**
     * Kennung des EPG-Senders für einen Sender der Playlist, oder null. [nameFirst]: Der Name zählt vor der Kennung – für die freien
     * Quellen, mit denen der Anbieter seine Kennungen nie abgeglichen hat. Trägt ein Sender die eines anderen, bekäme er sonst dessen
     * Programm, obwohl die Quelle ihn unter seinem Namen kennt.
     */
    fun match(epgId: String?, name: String, nameFirst: Boolean = false): String? {
        var id = epgId?.trim().orEmpty()
        if (nameFirst && id.isNotEmpty()) byOwnName(name)?.let { own ->
            val hit = known(id)
            if (hit == null || hit != own && (!fitsName(hit, name) || foreign(hit, name) && !foreign(own, name))) return own
        }
        if (id.isNotEmpty()) {
            val hit = exact[id] ?: lower[id.lowercase()]
            // Kennung des Anbieters, aber mit anderer Sendernummer als im Namen („… 3“ mit der Kennung von
            // „… 2“ – bei manchen Anbietern vertauscht): Der Name zählt, die Kennung nicht.
            if (hit != null && !conflicts(hit, name)) return hit
            if (hit != null || numberConflict(names.id(id).strong, core(name))) id = ""
        }
        val byName = key(name)
        val byId = if (id.isNotEmpty()) names.id(id) else null
        val wanted = byName.country ?: byId?.country ?: country
        val uhd = byName.uhd || byId?.uhd == true
        val live = byName.live
        byId?.let { k -> pick(strong[k.strong], wanted, uhd, live)?.let { return it } }
        pick(strong[byName.strong], wanted, uhd, live)?.let { return it }
        pick(weak[byName.weak], wanted, uhd, live)?.let { return it }
        byId?.let { k -> pick(weak[k.weak], wanted, uhd, live)?.let { return it } }
        // Regionalfenster („Sendername“, „Sendername“): sonst das Hauptprogramm der Anstalt.
        byName.region?.let { pick(strong[it], wanted, uhd, live)?.let { id -> return id } }
        // Eigene Vorsätze des Anbieters („Sendername“, „Sendername“, „Sendername“): ohne sie noch einmal.
        names[name].bare?.let { k ->
            pick(strong[k.strong], wanted, uhd, live)?.let { return it }
            pick(weak[k.weak], wanted, uhd, live)?.let { return it }
            k.region?.let { pick(strong[it], wanted, uhd, live)?.let { id -> return id } }
        }
        // Landesfassung mit gleichem Programm, nur anderer Werbung („Sendername Land“): sonst der Sender selbst.
        return names[name].same?.let { (key, land) -> pick(strong[key], land, uhd, live) }
    }

    /** EPG-Sender mit genau dem Kern des Namens (mit und ohne Vorsatz des Anbieters), sonst null. */
    private fun byOwnName(name: String): String? {
        val key = key(name)
        val wanted = key.country ?: country
        return pick(strong[key.strong], wanted, key.uhd, key.live) ?: pick(strong[core(name)], wanted, key.uhd, key.live)
    }

    /** Gehört der EPG-Sender [guideId] zu einem anderen Land als der Sender [name]? Ohne Landesangabe im EPG: nein. */
    fun foreign(guideId: String, name: String): Boolean {
        val land = countryOf[guideId] ?: return false
        return land != (key(name).country ?: country)
    }

    /**
     * Widerspricht die Sendernummer im Namen dem EPG-Sender [guideId]? Gleicher Sender, andere Nummer
     * („Sendername“ gegen „Sendername“, „Sendername“ gegen „… 2“). Technik-Angaben
     * (4K, 50 fps, 1080p) zählen nicht als Nummer. Unbekannte Kennung oder anderer Sender: kein Widerspruch.
     */
    fun conflicts(guideId: String, name: String): Boolean {
        val keys = keysOf[guideId] ?: return false
        val core = core(name)
        if (core.isEmpty()) return false
        val family = keys.filter { familyOf(it) == familyOf(core) }
        return family.isNotEmpty() && family.none { numbersOf(it) == numbersOf(core) }
    }

    /** Führt die Kennung [epgId] des Anbieters zu einem EPG-Sender mit anderer Nummer als im Namen? */
    fun idConflicts(epgId: String?, name: String): Boolean {
        val id = epgId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val hit = exact[id] ?: lower[id.lowercase()] ?: return false
        return conflicts(hit, name)
    }

    /**
     * Kennung des Anbieters, die im EPG nicht vorkommt und eine andere Sendernummer trägt als der Name (alle Sender
     * einer Reihe mit „Sendername“, „Sendername“ 2 mit der von 1)? Dann taugt sie nicht als Ablage für sein Programm.
     */
    fun idNumberDiffers(epgId: String?, name: String): Boolean {
        val id = epgId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (exact[id] != null || lower[id.lowercase()] != null) return false
        return numberConflict(names.id(id).strong, core(name))
    }

    /**
     * Passt der Sendername zum EPG-Sender [guideId]? Manche Anbieter geben einem Sender die Kennung eines
     * anderen („Sendername“ mit der Kennung von „Sendername“): Dann stimmt sein Programm nicht.
     * Unbekannte Sender und Namen ohne verwertbaren Kern gelten als passend.
     */
    fun fitsName(guideId: String, name: String): Boolean {
        val keys = keysOf[guideId] ?: return true
        val k = key(name)
        if (k.strong.length < 3 || k.strong in keys || k.region in keys) return true
        val bare = names[name].bare ?: k
        if (bare.strong in keys || bare.region in keys) return true
        // Nur Füllwörter verschieden („Sendername“ / „Bibel“) oder Landesfassung mit demselben Programm: passt.
        return k.weak in keys || bare.weak in keys || names[name].same?.first in keys
    }

    /**
     * Unter gleich lautenden EPG-Sendern zuerst den mit passender UHD-Angabe: „Sendername“ bekommt
     * den eigenen UHD-Sender, „Sendername“ das normale Programm. Gibt es nur eine Fassung (bei „Sendername“
     * meist), gilt diese. Danach das gewünschte Land.
     */
    private fun pick(candidates: List<Guide>?, wanted: String, uhd: Boolean, live: Boolean): String? {
        if (candidates.isNullOrEmpty()) return null
        val same = candidates.filter { it.uhd == uhd }.ifEmpty { candidates }
        // Führt die Liste einen Sender doppelt, einmal mit „Live“ für seine Zusatzkanäle: jedem seinen eigenen Eintrag.
        val pool = same.filter { it.live == live }.ifEmpty { same }
        return (pool.firstOrNull { it.country == wanted }
            ?: pool.firstOrNull { it.country == null }
            ?: pool.first()).id
    }

    private fun MutableList<Guide>.addUnique(guide: Guide) {
        if (none { it.id == guide.id }) add(guide)
    }

    class Key(val strong: String, val weak: String, val country: String?, val region: String? = null, val uhd: Boolean = false, val live: Boolean = false)

    companion object {
        /** Kern des Namens ohne Vorsatz des Anbieters („Sendername“, „DE | …“). */
        fun coreOf(name: String): String {
            val bare = withoutPrefix(name).ifBlank { name }
            return analyse(bare, isId = false).strong
        }

        /** Sender ohne Nummer („Sendername“ → „Sendername“). */
        fun familyOf(key: String): String = key.filterNot { it.isDigit() }

        /** Nummern im Kern („Sendername“ → „10“, „Sendername“ → „3“). */
        fun numbersOf(key: String): String =
            if (key.none { it.isDigit() }) "" else NUMBERS.findAll(key).joinToString(",") { it.value.trimStart('0').ifEmpty { "0" } }

        private val NUMBERS = Regex("""\d+""")

        /**
         * TV-Guide-Sender für die Auswahl „Programm zuordnen“ nach Nähe zum Sendernamen [name]: gleicher Sender mit
         * gleicher Nummer zuerst, andere Nummer desselben Senders dahinter. Jeder EPG-Sender einmal, unter seinem
         * passendsten Namen (mehrere Quellen nennen denselben Sender verschieden).
         */
        fun <T> rank(name: String, items: List<T>, id: (T) -> String, label: (T) -> String): List<T> {
            val wanted = coreOf(name)
            return items.map { item ->
                val key = coreOf(label(item))
                item to editDistance(wanted, key) + if (numberConflict(wanted, key)) 3 else 0
            }
                .groupBy { id(it.first) }.values.map { list -> list.minBy { it.second } }
                .sortedWith(compareBy<Pair<T, Int>>({ it.second }, { label(it.first) }))
                .map { it.first }
        }

        /** Gleicher Sender, andere Nummer (beide Kerne bekannt)? */
        fun numberConflict(a: String, b: String): Boolean =
            a.isNotEmpty() && b.isNotEmpty() && familyOf(a).length >= 3 && familyOf(a) == familyOf(b) && numbersOf(a) != numbersOf(b)

        /** Länderkürzel, die als Vorsatz ("DE: ", "|AT| ", "[CH] ") oder Endung („Sendername“) vorkommen. */
        private val LIVE = Hid.s("KAc3SA==")

        private val COUNTRIES = mapOf(
            Hid.s("IAs=") to Hid.s("IAs="), Hid.s("Iwsz") to Hid.s("IAs="), Hid.s("IAs0") to Hid.s("IAs="), Hid.s("IwszQDU4bg==") to Hid.s("IAs="), Hid.s("IAs0WSc1fzaiZyA=") to Hid.s("IAs="), "d" to Hid.s("IAs="),
            Hid.s("JRo=") to Hid.s("JRo="), Hid.s("JRs1") to Hid.s("JRo="), Hid.s("JwY=") to Hid.s("JwY="), Hid.s("Nxso") to Hid.s("JwY="), Hid.s("MQU=") to Hid.s("MQU="), Hid.s("Iww=") to Hid.s("MQU="), Hid.s("IQA=") to Hid.s("MQU="),
            Hid.s("MR0=") to Hid.s("MR0="), Hid.s("MR0g") to Hid.s("MR0="), Hid.s("KgI=") to Hid.s("KgI="), Hid.s("Jgs=") to Hid.s("Jgs="), Hid.s("Ihw=") to Hid.s("Ihw="), Hid.s("LRo=") to Hid.s("LRo="), Hid.s("IR0=") to Hid.s("IR0="),
            Hid.s("NAI=") to Hid.s("NAI="), Hid.s("MBw=") to Hid.s("MBw="), Hid.s("NBo=") to Hid.s("NBo="), Hid.s("IAU=") to Hid.s("IAU="), Hid.s("Nws=") to Hid.s("Nws="), Hid.s("KgE=") to Hid.s("KgE="), Hid.s("Igc=") to Hid.s("Igc="),
            Hid.s("JxQ=") to Hid.s("JxQ="), Hid.s("LBs=") to Hid.s("LBs="), Hid.s("NgE=") to Hid.s("NgE="), Hid.s("Ixw=") to Hid.s("Ixw="), Hid.s("LBw=") to Hid.s("LBw="), Hid.s("Nh0=") to Hid.s("Nh0="), Hid.s("Nhs=") to Hid.s("Nhs="),
            Hid.s("JRw=") to Hid.s("JRw="), Hid.s("JQI=") to Hid.s("JQI="), Hid.s("IRY=") to Hid.s("IRY="), Hid.s("PRs=") to Hid.s("IRY="),
        )

        /** Angaben zu Bild, Ton und Technik, die nichts über den Sender sagen. */
        private val NOISE = setOf(
            Hid.s("LAo="), Hid.s("IgYl"), Hid.s("MQYl"), Hid.s("Nwo="), Hid.s("LB8="), Hid.s("KB8="), "4k", "8k", Hid.s("LAoz"), Hid.s("LAozHGQ="), Hid.s("IBg="), Hid.s("LAs3Tg=="), "h265", "h264", "x265",
            "1080p", "1080i", "720p", "2160p", "3840p", "576i", Hid.s("cV4nXSc="), Hid.s("cl4nXSc="), Hid.s("dlsnXSc="), Hid.s("Ih4y"), Hid.s("Ng82"), Hid.s("Jg8iRiEm"), Hid.s("JQI1"),
            Hid.s("KRstWT0="), Hid.s("KRstWT03Yj6qZg=="), Hid.s("IAEtTy0="), Hid.s("JRosQic="), Hid.s("JQ1y"), Hid.s("IAo="), Hid.s("Mgcx"), Hid.s("KAc3SA=="), Hid.s("IgskSQ=="), Hid.s("IwsuTzg5dDGmbQ=="),
            Hid.s("LAoxQSEl"), Hid.s("KxwoSg=="), Hid.s("KxwoSj04djY="), Hid.s("KAE2"), Hid.s("LAcmRQ=="), Hid.s("MAsyWQ=="), Hid.s("Kgs2"), Hid.s("Kgs0"), Hid.s("KwAtVA=="), Hid.s("IRgkQyA="),
        )

        /** Empfangsweg und Herkunft des Streams hinter dem Namen: sagt nichts über den Sender. */
        private val RECEPTION = setOf(
            Hid.s("Nw81"), Hid.s("Mwsj"), Hid.s("MwsjSTg="), Hid.s("MwsjXz0m"), Hid.s("IBgj"), Hid.s("IBgjXg=="), Hid.s("IBgjXmY="), Hid.s("IBgjTg=="), Hid.s("IBgjWQ=="), Hid.s("IBgjWWY="), Hid.s("LR41Ww=="), Hid.s("Kxo1"), Hid.s("Jwov"), Hid.s("NxozSDU7"), Hid.s("Nxwi"),
        )

        /** Füllwörter, ohne die ein Name meist noch eindeutig ist. Nur für den zweiten, schwächeren Abgleich. */
        private val FILLER = setOf(Hid.s("MBg="), Hid.s("MAstSCI/ZDOsZw=="), Hid.s("JwYgQzozew=="), Hid.s("IAs0WSc1fzaiZyA="), Hid.s("IwszQDU4bg=="), Hid.s("IwszQDU4"), Hid.s("NwsvSTEk"), Hid.s("IgszQyczfz+t"), Hid.s("IAs="))

        /**
         * Sender mit angehängtem Kürzel des Bundeslands („Sendername“ = Wien, „Sendername“ = Steiermark, auch „Sendername“):
         * Regionalfenster wie „Sendername“, fällt also auf das Hauptprogramm zurück (Kurzbericht 04.12.2026: neun solche
         * Sender ohne TV-Guide).
         */
        private val STATE_SUFFIX = Regex(Hid.s("GgEzS2Z+KGChdS8SL1E7KmQmsH04Gj1bKCFrP+ot"))
        private val STATE_MAIN = Hid.s("KxwnHw==")

        /** Bei diesen gehört die Nummer dahinter zum Namen, auch mit Leerzeichen. */
        private val NUMBERED = setOf(Hid.s("Kxwn"), Hid.s("Nxwn"))
        /** Angabe hinter dem Namen, dass der Sender nur in einem Land läuft. */
        private val GEO = Hid.s("Iwsu")
        /** Fassung für Gaststätten und der Sender, der sie so nennt. */
        private val BAR = Hid.s("Jg8z")
        private val BAR_OWNER = Hid.s("IA87Qw==")

        /** Anstalten mit Regionalprogrammen: „Sendername“ fällt auf „Sendername“ zurück. */
        private val REGIONAL = setOf(Hid.s("KQoz"), Hid.s("Mwoz"), Hid.s("Kgoz"), Hid.s("Jhw="), Hid.s("Nxkz"), Hid.s("LBw="), Hid.s("Ngwj"), Hid.s("Nxw="), Hid.s("KxwnHw=="), Hid.s("NxwnHA=="))

        /** Land als Wort hinter dem Sendernamen → Kürzel. */
        private val LAND_WORDS = mapOf(Hid.s("JRsyWSY/dg==") to Hid.s("JRo="), Hid.s("Kx01SCYkcjOgYQ==") to Hid.s("JRo="), Hid.s("KwsyWTEkZT+qaiw=") to Hid.s("JRo="), Hid.s("Nw0pWjE/bQ==") to Hid.s("JwY="))

        /**
         * Sender, deren Fassung für ein Nachbarland dasselbe Programm mit anderer Werbung zeigt (Kurzbericht 22.12.2026: sechs
         * solche Sender ohne TV-Guide). Nur diese: Bei anderen steht das Land für einen eigenen Sender mit eigenem Programm.
         */
        private val SAME_PROGRAMME = setOf(Hid.s("Nhot"), Hid.s("NhotWCQ="), Hid.s("NhotVyMzfg=="), Hid.s("NxsxSCYkYzY="), Hid.s("MgE5"), Hid.s("Kgc1Xzs="), Hid.s("MAstSGE="))

        /** Kern des Senders und Land, wenn [key] der Kern der Landesfassung eines Senders aus [SAME_PROGRAMME] ist. */
        private fun sameProgramme(key: String): Pair<String, String>? {
            val (word, land) = LAND_WORDS.entries.firstOrNull { key.length > it.key.length && key.endsWith(it.key) } ?: return null
            val base = canonical(key.removeSuffix(word))
            return if (base in SAME_PROGRAMME) base to land else null
        }

        /** Zweitnamen → ein Name (nach dem Zusammenziehen, ohne Leer- und Sonderzeichen). */
        private val ALIASES = mapOf(
            Hid.s("JRwl") to Hid.s("IA8ySCYlYz8="), Hid.s("IRwyWTE=") to Hid.s("IA8ySCYlYz8="), Hid.s("JRwlRTA=") to Hid.s("IA8ySCYlYz8="), Hid.s("JRwlTDgmfzs=") to Hid.s("JQIxRTU="), Hid.s("JhwgQSQ+dg==") to Hid.s("JQIxRTU="),
            Hid.s("NBwuGg==") to Hid.s("NBwuXj0zdT+t"), Hid.s("NBwuGjk3byI=") to Hid.s("NBwuXj0zdT+tZCUWOQ=="), Hid.s("NBwuXj0zdT+tZCUW") to Hid.s("NBwuXj0zdT+tZCUWOQ=="),
            Hid.s("NhotHw==") to Hid.s("NhotVyMzfg=="), Hid.s("NhotRD0=") to Hid.s("NhotVyMzfg=="), Hid.s("NhotXTgjZA==") to Hid.s("NhotWCQ="), Hid.s("NhotQz0iZTU=") to Hid.s("Kgc1Xzs="),
            Hid.s("Lw8jSDhn") to Hid.s("Lw8jSDgzfjSw"), Hid.s("Lw8jSDhnczWofA==") to Hid.s("Lw8jSDgzfjSwbSsFNA=="), Hid.s("Lw8jSDgzfjSwaigPMl49NWQ=") to Hid.s("Lw8jSDgzfjSwaigPMl49NWQ="),
            Hid.s("Nw81HA==") to Hid.s("Nw81HA=="), Hid.s("Nw81SD04ZA==") to Hid.s("Nw81HA=="), Hid.s("Kho3") to Hid.s("Kho3"), Hid.s("Klx1") to Hid.s("MwstWQ=="), Hid.s("MwstWTpkIw==") to Hid.s("MwstWQ=="),
            Hid.s("Klx1STs9Yg==") to Hid.s("Klx1STs9Yg=="), Hid.s("NxsxSCYkYzY=") to Hid.s("NxsxSCYkYzY="), Hid.s("MAEmSjsmey+w") to Hid.s("MAEmSjsmey+w"),
            Hid.s("IRszQicmeCi3") to Hid.s("IRszQicmeCi3OA=="), Hid.s("Nx4uXyAyfj2qfSUC") to Hid.s("Nx4uXyAyfj2qfSUCJ1gnJXU7r2U="),
            Hid.s("NwU4Tj04cjeieTYLLEQxJHI0") to Hid.s("NwU4Tj04cjeieTYLLEQxJHI="), Hid.s("NwU4Tj04cjeieTYLLEQxJHI0s2UxHXMZ") to Hid.s("NwU4Tj04cjeieTYLLEQxJHIqr3w3XHU="), Hid.s("NxkzXiY=") to Hid.s("Nxkz"),
            Hid.s("Jg84SCY/ZDmrbDcIJF86JXIypmc=") to Hid.s("Jhw="), Hid.s("JhwnSCY4ZD+rbCo=") to Hid.s("Jhw="), Hid.s("LBwnSCY4ZD+rbCo=") to Hid.s("LBw="), Hid.s("KQozSzEkeSmmYSEA") to Hid.s("KQoz"),
            Hid.s("KgozSzEkeSmmYSEA") to Hid.s("Kgoz"), Hid.s("MwozSzEkeSmmYSEA") to Hid.s("Mwoz"), Hid.s("NxkzSzEkeSmmYSEA") to Hid.s("Nxkz"), Hid.s("NgwjSzEkeSmmYSEA") to Hid.s("Ngwj"),
            Hid.s("IQcvXjIzZC6qfyUC") to Hid.s("KwAk"), Hid.s("JRwlQjoz") to Hid.s("KwAk"), Hid.s("PgonQzE5") to Hid.s("PgonQzE5"), Hid.s("PgonRDoweA==") to Hid.s("PgonRDoweA=="),
            Hid.s("MAstSGE=") to Hid.s("MAstSGE="), Hid.s("IAMgVQ==") to Hid.s("IAMgVQ=="), Hid.s("Nwc5VQ==") to Hid.s("Nwc5VQ=="), Hid.s("LwcqTA==") to Hid.s("LwcqTA=="), Hid.s("LwcqTCI5eTuxbTEAJVcwMA==") to Hid.s("LwcqTA=="),
            Hid.s("KxwnSD04ZA==") to Hid.s("KxwnHA=="), Hid.s("KxwnVyMzfg==") to Hid.s("KxwnHw=="), Hid.s("KxwnRD0/") to Hid.s("KxwnHg=="),
            Hid.s("KgciRg==") to Hid.s("KgciRjE6eD6mZio="), Hid.s("NxwnSD04ZA==") to Hid.s("NxwnHA=="), Hid.s("NxwnVyMzfg==") to Hid.s("NxwnHw=="), Hid.s("JQAoVTEmey+w") to Hid.s("JQAoVTEmey+w"),
            Hid.s("dV01RSciZT+mfTEAKFsxJGQ7rw==") to Hid.s("dV01RSciZT+mfQ=="), Hid.s("MQYlHDYv") to Hid.s("MQYlHA=="), Hid.s("MQYlHDYvfz4=") to Hid.s("MQYlHA=="), Hid.s("NwU4TCA6djS3YC8=") to Hid.s("NwU4TCA6djS3YCc="),
            Hid.s("KQ8mSDoidimzZjYa") to Hid.s("KQ8mSDoidimzZjYa"), Hid.s("KQ8mSDoidi61ejQBM1k=") to Hid.s("KQ8mSDoidimzZjYa"), Hid.s("MAstSD85eimzZjYa") to Hid.s("KQ8mSDoidimzZjYa"),
            Hid.s("IA87Q2U0dig=") to Hid.s("IA87Q2U="), Hid.s("IA87Q2Y0dig=") to Hid.s("IA87Q2Y="), Hid.s("Nx4uXyAyfj2qfSUCcA==") to Hid.s("Nx4uXyAyfj2qfSUCcF04I2Q="),
            // Amazon: „Sendername“ (epgshare01 DE), „Sendername“ (CH), in Listen auch „Sendername“.
            Hid.s("NBwoQDEgfj6mZg==") to Hid.s("NBwoQDE="), Hid.s("JQMgVzs4ZyiqZCE=") to Hid.s("NBwoQDE="), Hid.s("JQMgVzs4ZyiqZCEYKEkxOQ==") to Hid.s("NBwoQDE="), Hid.s("NBwoQDEgfj6mZigHN0g=") to Hid.s("NBwoQDE="),
            Hid.s("NBwoQDEgfj6mZjceLl8g") to Hid.s("NBwoQDE="), Hid.s("JQMgVzs4ZyiqZCEYKEkxOXsztWw=") to Hid.s("NBwoQDE="),
            Hid.s("NhotXiEmcig=") to Hid.s("NxsxSCYkYzY="),
            // Aus Kurzberichten (01.11.2026): Schreibweisen der Anbieter gegen die Namen im TV-Guide.
            Hid.s("Iwsu") to Hid.s("IwsuWTE6ciyqei0BLw=="), Hid.s("LB0kH2A=") to Hid.s("LB0k"), Hid.s("LAsyXj0ldDKmezYbL0kyI3kx") to Hid.s("LBw="), Hid.s("NwEvVDUueQ==") to Hid.s("JRYv"),
            Hid.s("JxwoQDE/eSymejAHJkwgP3g0") to Hid.s("JxwoQDEmey+wYCoYJF4gP3A7t2ArAA=="), Hid.s("JxszRDslfi66aiwPL0MxOmc1tGw2CyVPLSVnM6ZuIQI=") to Hid.s("JxszRDslfi66aiwPL0MxOg=="),
            Hid.s("LAEsSDM3ZS6mZzAY") to Hid.s("LAEsSDU4cz2ieyALL1ki"), Hid.s("LAEsSDM3ZT6mZzAY") to Hid.s("LAEsSDU4cz2ieyALL1ki"), Hid.s("IQsvWTEkYzuqZyk=") to Hid.s("IQsvWTEkYzuqZykLL1k="),
            // Sender heißt in manchen TV-Guides „Sendername“ (gleicher Sender von Discovery).
            Hid.s("LAk1Ww==") to Hid.s("LAEsSDU4cz2ieyALL1ki"),
            // Kurzbericht 04.12.2026: Schreibweise des Anbieters („Sendername“) für die Sender im TV-Guide.
            Hid.s("NwgzHA==") to Hid.s("NxwnHA=="), Hid.s("NwgzHw==") to Hid.s("NxwnHw=="),
        )

        private val BRACKETS = Regex("""\[[^\]]*\]|\([^)]*\)|\{[^}]*\}""")
        private val PLUS_SHIFT = Regex("""\+\s*(\d{1,2})\b""")
        private val HD_PLUS = Regex(Hid.s("GAwpSQglPQbo"))
        /** Trenner hinter einem Länder-Vorsatz. */
        private const val SEPARATORS = "|:]▎│·•★"
        private const val DASHES = "-–—"
        /** Ausgeschriebene Länder vor einem Trenner; sonst nur Kürzel bis drei Buchstaben. */
        private val LONG_COUNTRIES = listOf("germany", "deutschland")
        /** Diese Kürzel gelten auch ohne Trenner. */
        private val SPACED_COUNTRIES = listOf("de", "ger", "deu", "at", "ch", "uk")
        private val PLUS_NAME = Regex("""\+(?!\s*\d)""")
        private val ID_COUNTRY = Regex("""\.([a-z]{2,3})(?:@.*)?$""")
        private val ID_FEED = Regex("""@.*$""")
        /** Längere zuerst: „…uhd“ endet auch auf „hd“. */
        private val GLUED_NOISE = listOf("hevc", "h265", "fhd", "uhd", "hd", "4k", "8k")
        private val UHD_TOKENS = setOf(Hid.s("MQYl"), "4k", "2160p", "3840p", "8k")

        /** „24/7“ und „24-7“ (Dauersender) gehören nicht zum Namen. */
        private val ROUND_THE_CLOCK = Regex("""\b24\s*[/-]\s*7\b""")
        /** Ein Wort: Das „Fi“ ist nicht Finnland. */
        private val SCI_FI = Regex("""\bsci[\s._-]*fi\b""")

        private val TIME_SHIFT = Regex(Hid.s("GB1rcX8KZHDrVSAVcAFmKz5y/DMYHWsFa2x/JrB9IBIyWSE4cz+tNm0yIwRrfih7mFUgQBwE"), RegexOption.IGNORE_CASE)

        /**
         * Zeitversatz im Namen („Sendername“, „Sendername“): Stunden und Name ohne die Angabe; null ohne
         * Versatz. Für Sender, die es im EPG nicht eigens gibt: Sie zeigen das Programm des Hauptsenders später.
         */
        fun timeShift(name: String): Pair<Int, String>? {
            if ('+' !in name) return null
            val m = TIME_SHIFT.find(name) ?: return null
            val hours = m.groupValues[1].toIntOrNull()?.takeIf { it in 1..48 } ?: return null
            val base = name.removeRange(m.range).trim()
            return if (base.isEmpty()) null else hours to base
        }

        /** Wie verschieden zwei Namenskerne sind (Bearbeitungsabstand); gleiche zuerst, leere zuletzt. */
        fun editDistance(a: String, b: String): Int {
            if (a.isEmpty() || b.isEmpty()) return 1_000
            if (a == b) return -1
            val prev = IntArray(b.length + 1) { it }
            val cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                cur.copyInto(prev)
            }
            return prev[b.length]
        }

        /**
         * Name oder Kennung auf ihren Kern bringen (öffentlich für Tests und die Suche nach Sendern).
         *
         * Läuft beim Öffnen von Live TV über alle Sendernamen und beim TV-Guide über alle Namen der Quellen. Eine Suche mit Muster ist auf
         * dem Stick je Aufruf teuer, und bis 0.75.0 waren es rund zwanzig je Name: Direkt nach einem Update vergingen damit Sekunden, bis die
         * Senderliste erschien. Deshalb wird zuerst nachgesehen, ob das Gesuchte überhaupt vorkommen kann; das Einfache geht ganz ohne Muster.
         */
        fun analyse(raw: String, isId: Boolean): Key {
            var text = plain(raw)
            var country: String? = null
            if (isId) {
                // „Sendername“, „Sendername“, „Sendername“
                if ('.' in text) ID_COUNTRY.find(text)?.let { m -> COUNTRIES[m.groupValues[1]]?.let { country = it; text = text.substring(0, m.range.first) } }
                if ('@' in text) text = text.replace(ID_FEED, "")
                text = text.replace('.', ' ').replace('_', ' ')
            }
            if ("24" in text) text = text.replace(ROUND_THE_CLOCK, " ")
            if ("sci" in text) text = text.replace(SCI_FI, "scifi")
            if ('+' in text) text = text.replace(HD_PLUS, Hid.s("ZAYlXTgjZHo=")).replace(PLUS_SHIFT, Hid.s("ZB4tWCdyJno=")).replace(PLUS_NAME, Hid.s("ZB4tWCd2"))
            // Länder-Vorsatz, auch mehrfach („Sendername“)
            for (round in 1..3) {
                val lead = leadingCountry(text) ?: break
                if (lead.code !in COUNTRIES && lead.code !in NOISE) break
                country = country ?: COUNTRIES[lead.code]
                text = text.substring(lead.end)
            }
            leadingCountryWord(text)?.let { lead ->
                if (text.length > lead.end + 1) {
                    country = country ?: COUNTRIES[lead.code]
                    text = text.substring(lead.end)
                }
            }
            if ('[' in text || '(' in text || '{' in text) {
                // Land in Klammern am Ende: „Sendername“
                BRACKETS.findAll(text).forEach { m -> COUNTRIES[m.value.trim('[', ']', '(', ')', '{', '}', ' ').lowercase()]?.let { country = country ?: it } }
                text = text.replace(BRACKETS, " ")
            }
            val allTokens = tokensOf(text)
            // UHD-Fassung („Sendername“, „Sendername“, „Sendername“), auch angehängt („Sendername“).
            val uhd = allTokens.any { it in UHD_TOKENS || (it.length > 3 && (it.endsWith("uhd") || it.endsWith("4k")) && !it.startsWith("uhd")) }
            // Empfangsweg („SAT“, „WEB“, „DVB-C“): nur hinter dem Namen, sonst wäre „Sendername“ weg.
            val tokens = allTokens.filterIndexedTo(ArrayList(allTokens.size)) { i, t -> t !in NOISE && !(i > 0 && (t == GEO || t in RECEPTION)) }
            // "DE" am Ende („Sendername“), aber nicht, wenn der Name nur daraus besteht
            if (tokens.size > 1 && tokens.last().length >= 2 && tokens.last() in COUNTRIES) {
                country = country ?: COUNTRIES[tokens.last()]
                tokens.removeAt(tokens.lastIndex)
            }
            // Gastronomie-Fassung („Sendername“) zeigt dasselbe Programm wie der Sender selbst.
            if (tokens.size > 1 && tokens.last() == BAR && tokens.first() == BAR_OWNER) tokens.removeAt(tokens.lastIndex)
            val strong = canonical(tokens.joinToString(""))
            val weakTokens = tokens.filter { it !in FILLER }
            val weak = if (weakTokens.isEmpty() || weakTokens.size == tokens.size) strong else canonical(weakTokens.joinToString(""))
            val first = tokens.firstOrNull()?.let { if (it in NUMBERED) it + tokens.getOrNull(1).orEmpty() else it }
                ?.let { if (it.startsWith(STATE_MAIN) && STATE_SUFFIX.matches(it)) STATE_MAIN else it }
            val region = first?.takeIf { it in REGIONAL && canonical(it) != strong }
            return Key(strong, weak, country, region, uhd, LIVE in allTokens)
        }

        /** Einfache Buchstaben, klein, ohne Akzente; Hochgestelltes wird normal („ᴴᴰ“ → „hd“). */
        private fun plain(raw: String): String {
            if (raw.all { it.code < 0x80 }) return raw.lowercase()
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKD)
            val out = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val c = text.codePointAt(i)
                when (Character.getType(c)) {
                    Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> Unit
                    else -> out.appendCodePoint(c)
                }
                i += Character.charCount(c)
            }
            return out.toString().lowercase().replace("ß", Hid.s("Nx0="))
        }

        private class Lead(val code: String, val end: Int)

        /** Länderkürzel oder Technik-Angabe mit Trenner am Anfang („DE: “, „|AT| “, „[CH] “, „GER - “). */
        private fun leadingCountry(text: String): Lead? {
            var i = 0
            while (i < text.length && (text[i].isWhitespace() || text[i] == '|' || text[i] == '[')) i++
            val from = i
            while (i < text.length && text[i] in 'a'..'z') i++
            if (i == from || i - from > 3 && LONG_COUNTRIES.none { it.length == i - from && text.startsWith(it, from) }) return null
            val word = i
            while (i < text.length && text[i].isWhitespace()) i++
            if (i == text.length) return null
            // Ein Strich zählt nur mit Abstand davor, sonst wäre er Teil des Namens.
            val marks = if (text[i] in SEPARATORS) SEPARATORS else if (i > word && text[i] in DASHES) DASHES else return null
            while (i < text.length && text[i] in marks) i++
            while (i < text.length && text[i].isWhitespace()) i++
            return Lead(text.substring(from, word), i)
        }

        /** Länderkürzel nur mit Leerzeichen dahinter („DE Sendername“). */
        private fun leadingCountryWord(text: String): Lead? {
            for (code in SPACED_COUNTRIES) {
                if (!text.startsWith(code)) continue
                var i = code.length
                while (i < text.length && text[i].isWhitespace()) i++
                if (i > code.length && i < text.length) return Lead(code, i)
            }
            return null
        }

        /** Zusammenhängende Stücke aus a–z und 0–9. */
        private fun tokensOf(text: String): List<String> {
            val out = ArrayList<String>(6)
            var from = -1
            for (i in text.indices) {
                val c = text[i]
                if (c in 'a'..'z' || c in '0'..'9') {
                    if (from < 0) from = i
                } else if (from >= 0) {
                    out += text.substring(from, i)
                    from = -1
                }
            }
            if (from >= 0) out += text.substring(from)
            return out
        }

        /**
         * Name ohne Vorsätze des Anbieters („Sendername“, „Sendername“, „Sendername“): alles bis zum letzten „:“ oder „|“, solange davor je
         * höchstens 24 Zeichen stehen.
         */
        fun withoutPrefix(name: String): String {
            var end = 0
            var i = 0
            while (true) {
                var stop = i
                while (stop < name.length && name[stop] != ':' && name[stop] != '|') stop++
                if (stop == name.length || stop == i) break
                var a = i
                var b = stop
                while (a < b && name[a].isWhitespace()) a++
                while (b > a && name[b - 1].isWhitespace()) b--
                if (name.codePointCount(a, b) > 24) break
                while (stop < name.length && (name[stop] == ':' || name[stop] == '|')) stop++
                while (stop < name.length && name[stop].isWhitespace()) stop++
                end = stop
                i = stop
            }
            return if (end == 0) name else name.substring(end)
        }

        /** Umbenennungen bei Sender („Sendername“ heißt heute „Sendername“). */
        private val BRAND_RENAMES = listOf(
            Hid.s("NwU4TyE4cz+wZS0JIA==") to Hid.s("NwU4XiQ5ZS6hfCoKJF44P3A7"), Hid.s("NwU4XiQ5ZS6w") to Hid.s("NwU4XiQ5ZS4="),
            Hid.s("NwU4XiQ5ZS6sejALM18xP3Qy") to Hid.s("NwU4XiQ5ZS6ifDcaM0Q1"), Hid.s("NwU4TCElYyiqaA==") to Hid.s("NwU4XiQ5ZS6ifDcaM0Q1"),
            // „Sendername“, „Sendername“, „Sendername“: ohne „Sport“ im Namen.
            Hid.s("NwU4WTsm") to Hid.s("NwU4XiQ5ZS63ZjQ="), Hid.s("NwU4XSYzejOmeygLIEohMw==") to Hid.s("NwU4XiQ5ZS6zeyEDKEgmOnI7pHwh"), Hid.s("NwU4S2U=") to Hid.s("NwU4XiQ5ZS6lOA=="),
            Hid.s("NwU4WTE4eTOw") to Hid.s("NwU4XiQ5ZS63bCoAKF4="), Hid.s("NwU4Sjs6cQ==") to Hid.s("NwU4XiQ5ZS6kZigI"), Hid.s("NwU4QD0u") to Hid.s("NwU4XiQ5ZS6uYDw="),
        )
        /** „Sendername“ heißt im EPG „Sendername“. */
        private val MYTEAM_NAME = Hid.s("KRc1SDU7Yyw=")
        private val MYTEAM = Regex(Hid.s("GgM4WTE3ei61ITceLl8gCnNx6i0="))

        private fun canonical(joined: String): String {
            var key = joined
            // („Sendername“ beginnt selbst mit „Sendername“: deshalb nur auf den alten Anfang prüfen.)
            for ((old, new) in BRAND_RENAMES) if (key.startsWith(old)) { key = new + key.removePrefix(old); break }
            if (key.startsWith(MYTEAM_NAME)) MYTEAM.find(key)?.let { key = it.groupValues[1] + MYTEAM_NAME }
            // Angehängt statt getrennt: „Sendername“, „Sendername“
            while (key.length > 3) {
                val glued = GLUED_NOISE.firstOrNull { key.endsWith(it) } ?: break
                if (key.length - glued.length < 2) break
                key = key.dropLast(glued.length)
            }
            return ALIASES[key] ?: key
        }
    }
}
