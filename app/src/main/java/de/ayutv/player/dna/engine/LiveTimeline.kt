package de.ayutv.player.dna.engine

import java.util.zip.CRC32

/**
 * Lückenlose Medienzeit für einen Live-Strom, auch wenn dessen Uhr springt – nach dem Neuverbinden oder mitten in der
 * Verbindung. Springt sie zurück, gibt es zwei Fälle, die sich nur am Inhalt unterscheiden lassen:
 *
 * - **Wiederholung**: Der Anbieter schickt die letzten Sekunden noch einmal (aus seinem Puffer). Dieselben Proben mit
 *   denselben Zeiten: überspringen, bis Neues kommt.
 * - **Neustart beim Anbieter**: Sein Umrechner beginnt von vorn, die Uhr wieder bei derselben Startzeit – mit neuem
 *   Inhalt. Ab dem ersten Schlüsselbild nahtlos anschließen.
 *
 * Springt sie ein Stück vor ([HOLE_US] bis [AHEAD_US]), fehlt im Strom etwas: Die Quelle des Anbieters war kurz weg. Die Lücke
 * wird herausgeschnitten, für Bild und Ton gleich weit. Bis 0.74.3 blieb sie stehen, und die Wiedergabe sprang hin und her,
 * bis beide darüber hinweg waren.
 *
 * Bis 0.73.0 entschied allein die Zeit („diese Zeit gab es schon“). Neu umgerechnete Sender beginnen aber nach jedem
 * Neustart im selben Raster: Jedes neue Bild galt als Wiederholung und wurde verworfen, bis der Strom so lange lief wie vor
 * dem Neustart. Kurzbericht 23.12.: RTL UHD – Daten kamen an, trotzdem fiel der Vorrat von 20 s auf 0, und das Bild stand.
 *
 * Nur für einen Thread (den Lese-Thread).
 */
internal class LiveTimeline(
    /** Ende der bisher ausgegebenen Medienzeit (µs): Dort schließt ein neu begonnener Strom an. */
    private val lastMediaUs: () -> Long,
    /** Meldung; `forApp` = auch für die App (lange Wiederholung), sonst nur fürs Protokoll. */
    private val note: (text: String, forApp: Boolean) -> Unit,
    private val output: (Sample) -> Unit,
) {
    /** Was von einer Spur bisher angenommen wurde. */
    private class Known(val kind: Kind) {
        /** Größte bisher angenommene Zeit. */
        var maxUs = NONE
        /** Zuletzt angenommene Proben: Zeit → Prüfsumme des Inhalts. */
        private val seen = LinkedHashMap<Long, Long>()
        /** Wie oft es denselben Inhalt darunter gibt: Stille und Standbild wiederholen sich auch ohne Wiederholung. */
        private val contents = HashMap<Long, Int>()
        /** Proben auf fremder Zeit in Folge und die letzte davon. */
        var foreign = 0
        var foreignUs = NONE
        /** Normale Proben, seit etwas zurückgehalten wird. */
        var regular = 0
        /** Bis hierher ausgegeben (Medienzeit), und nach einer herausgeschnittenen Lücke: Früheres überschneidet sich damit. */
        var outUs = NONE
        var outFloorUs = NONE

        fun at(timeUs: Long): Long? = seen[timeUs]
        fun unique(sum: Long): Boolean = contents[sum] == 1

        fun remember(timeUs: Long, sum: Long) {
            seen.put(timeUs, sum)?.let(::forget)
            contents[sum] = (contents[sum] ?: 0) + 1
            if (maxUs == NONE || timeUs > maxUs) maxUs = timeUs
            if (seen.size > SEEN_MAX) {
                val eldest = seen.entries.iterator()
                forget(eldest.next().value)
                eldest.remove()
            }
        }

        private fun forget(sum: Long) {
            val left = (contents[sum] ?: 1) - 1
            if (left > 0) contents[sum] = left else contents.remove(sum)
        }
    }

    private val tracks = HashMap<Int, Known>()
    /** Medienzeit = Zeit im Strom − [baseUs] − herausgeschnittene Lücken davor ([cuts]). */
    private var baseUs = NONE

    /** Herausgeschnittene Lücke: Alles nach [afterUs] (Zeit im Strom) rückt um [lengthUs] vor. */
    private class Cut(val afterUs: Long, val lengthUs: Long)
    private val cuts = ArrayList<Cut>()
    /** Größte angenommene Zeit aller Spuren: Maßstab für Spuren, die es bisher nicht gab. */
    private var latestUs = NONE
    /** Nach einem Neustart: Früheres gehört vor das Schlüsselbild, an dem angeschlossen wurde. */
    private var floorUs = NONE
    /** Zeitabstand der Ton-Rahmen: damit das erste Bild nach dem Anschluss nicht auf dem letzten Rahmen davor liegt. */
    private var stepUs = DEFAULT_STEP_US
    private val crc = CRC32()

    /** Proben nach einem Zeitsprung, solange offen ist, was sie sind. */
    private val held = ArrayList<Sample>()
    /**
     * Davon schon einmal dagewesen (Zeit und Inhalt). Einzelne Treffer beweisen keine Wiederholung: Stille ist immer gleich, und
     * bei ruhigem Bild sind die winzigen Zwischenbilder (50 Bytes „nichts geändert“) nach jedem Neustart dieselben.
     */
    private var matchedBytes = 0L
    /** Neuer Inhalt steht fest, es fehlt noch das Schlüsselbild zum Einsteigen; so viele Bilder bzw. Ton-Rahmen kamen seither. */
    private var waitingForKey = false
    private var keyWaitPictures = 0
    private var keyWaitSound = 0
    /** Neu verbunden, die nächste Probe zeigt, wie es weitergeht (fürs Protokoll). */
    private var reconnected = false

    // Laufende Wiederholung, fürs Protokoll.
    private var replayed = 0
    private var replayedPictures = 0
    private var replayFromUs = NONE
    private var replayToUs = NONE

    fun accept(sample: Sample) {
        val kind = sample.track.codec.kind
        if (kind == Kind.TEXT) {
            if (held.isNotEmpty() || waitingForKey) hold(sample) else if (replayed == 0 && baseUs != NONE) emit(sample)
            return
        }
        if (waitingForKey) {
            waitForKey(sample, kind)
            return
        }
        // Dieselbe Nummer kann nach einem Neustart beim Anbieter eine andere Art Spur tragen (Ton statt Bild).
        val known = tracks[sample.track.id]?.takeIf { it.kind == kind } ?: Known(kind).also { tracks[sample.track.id] = it }
        val sum = checksum(sample.data)
        val before = known.at(sample.timeUs)
        val jumped = jumped(sample.timeUs, known)
        if (before == sum) {
            // Genau diese Probe gab es schon.
            if (held.isEmpty() && (replayed > 0 || !jumped)) noteReplayed(sample, known) else {
                hold(sample)
                if (known.unique(sum)) matchedBytes += sample.data.size
                if (matchedBytes >= PROOF_BYTES) confirmReplay()
            }
            return
        }
        if (jumped) {
            known.foreign++
            known.foreignUs = sample.timeUs
            hold(sample)
            decide(known, sample.track.id)
            return
        }
        // Zeit gab es schon, mitten in einer Wiederholung: Die Probe kam beim Abbruch nur halb an.
        if (before != null && replayed > 0) return
        settle(known, sample.track.id)
        if (sample.timeUs > known.maxUs) endReplay(kind)
        known.regular++
        pass(sample, known, sum)
    }

    /** Verbindung zu Ende: Was noch offen war, entscheidet sich an der nächsten neu. */
    fun interrupted() {
        dropHeld()
        waitingForKey = false
        reconnected = baseUs != NONE
    }

    /** Die Quelle kündigt eine neue Uhr an (HLS „discontinuity“): ab der nächsten Probe nahtlos anschließen. */
    fun newClock() {
        interrupted()
        endReplay(null)
        tracks.clear()
        baseUs = NONE
        cuts.clear()
        latestUs = NONE
        floorUs = NONE
        reconnected = false
    }

    private fun jumped(timeUs: Long, known: Known): Boolean {
        val reference = if (known.maxUs != NONE) known.maxUs else latestUs
        if (reference == NONE) return false
        // Weiter vorn als alles bisher: Im Strom fehlt ein Stück (erst sammeln, siehe [closeHole]).
        if (timeUs - latestUs > HOLE_US) return true
        val back = reference - timeUs
        val allowed = when {
            known.maxUs == NONE -> NEW_TRACK_BACK_US
            known.kind == Kind.VIDEO -> REORDER_US
            else -> AUDIO_BACK_US
        }
        // Spur nach längerer Pause wieder da (Bild- oder Tonlücke), im Takt der anderen: kein Sprung.
        if (back < 0 && latestUs != NONE && timeUs in latestUs - NEW_TRACK_BACK_US..latestUs + AHEAD_US) return false
        if (back > allowed || back < -AHEAD_US) return true
        // Knapp innerhalb, liegt aber bei den fremden Proben davor: gehört zu ihnen.
        return known.foreign > 0 && kotlin.math.abs(timeUs - known.foreignUs) < kotlin.math.abs(back)
    }

    /** Genug gesehen? Bild entscheidet; Ton allein nur, wenn es kein Bild gibt oder keins mehr kommt. */
    private fun decide(known: Known, trackId: Int) {
        if (known.foreign < FOREIGN_MIN) return
        if (known.kind == Kind.VIDEO) {
            if (!closeHole(trackId)) restart()
            return
        }
        val pictures = tracks.values.filter { it.kind == Kind.VIDEO }
        if (pictures.any { it.regular >= FOREIGN_MIN }) {
            // Nur der Ton springt, das Bild läuft normal weiter: unverändert weitergeben (die Wiedergabe gleicht das ab).
            val own = held.filter { it.track.id == trackId }
            held.removeAll(own.toSet())
            val fresh = Known(known.kind).also { tracks[trackId] = it }
            own.forEach { pass(it, fresh, checksum(it.data)) }
        } else if (pictures.isEmpty() || known.foreign >= FOREIGN_AUDIO_ONLY) {
            if (!closeHole(trackId)) restart()
        }
    }

    /**
     * Alles Zurückgehaltene der Spur [trackId] liegt ein Stück weiter vorn: Die Lücke herausschneiden. Die gemerkten Proben
     * bleiben, denn nach dem Neuverbinden wiederholt der Anbieter oft auch das vor der Lücke. false = keine Lücke.
     */
    private fun closeHole(trackId: Int): Boolean {
        val times = held.filter { it.track.id == trackId }.map { it.timeUs }
        val start = times.minOrNull() ?: return false
        if (start - latestUs <= HOLE_US || times.max() - latestUs > AHEAD_US + HOLE_US) return false
        val lengthUs = start - latestUs - (if (tracks[trackId]?.kind == Kind.VIDEO) pictureStep(times) else stepUs)
        note("Im Strom fehlen ${lengthUs / 1000} ms (Quelle beim Anbieter war kurz weg) – schließe die Lücke", false)
        endReplay(null)
        cuts += Cut(latestUs, lengthUs)
        if (cuts.size > CUTS_MAX) {
            // Sehr alte Lücken: Was davor lag, kommt nicht mehr.
            baseUs += cuts.removeAt(0).lengthUs
        }
        latestUs = start - 1
        tracks.values.forEach { it.outFloorUs = it.outUs }
        val pending = held.toList()
        dropHeld()
        reconnected = false
        pending.forEach(::accept)
        return true
    }

    /** Bildabstand aus den ersten Bildern nach der Lücke (Dekodier-Reihenfolge, deshalb sortiert). */
    private fun pictureStep(times: List<Long>): Long =
        times.sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }.minOrNull()?.coerceIn(8_000L, 50_000L) ?: DEFAULT_STEP_US

    /** Wirklich eine Wiederholung: alles Zurückgehaltene gehört dazu, auch ein halb angekommener Anfang. */
    private fun confirmReplay() {
        val repeated = held.filter { it.track.codec.kind != Kind.TEXT }
        dropHeld()
        for (s in repeated) tracks[s.track.id]?.let { noteReplayed(s, it) }
    }

    /** Normale Probe einer Spur: Was von ihr zurückgehalten wurde, waren einzelne Ausreißer (kaputte Zeit). */
    private fun settle(known: Known, trackId: Int) {
        if (held.isEmpty()) return
        known.foreign = 0
        held.removeAll { it.track.id == trackId }
        if (tracks.values.any { it.foreign > 0 }) return
        val text = held.filter { it.track.codec.kind == Kind.TEXT }
        dropHeld()
        text.forEach(::emit)
    }

    /** Neuer Inhalt mit eigener Uhr. */
    private fun restart() {
        val picture = held.any { it.track.codec.kind == Kind.VIDEO } || tracks.values.any { it.kind == Kind.VIDEO }
        val start = held.firstOrNull { it.track.codec.kind == Kind.VIDEO && it.keyframe }
        when {
            start != null -> restartAt(start)
            picture -> {
                // Bilder ohne Bezug braucht niemand; Ton für kurz vor dem Schlüsselbild schon.
                held.removeAll { it.track.codec.kind == Kind.VIDEO }
                waitingForKey = true
                keyWaitPictures = 0
                keyWaitSound = 0
            }
            else -> restartAt(held.first())
        }
    }

    private fun waitForKey(sample: Sample, kind: Kind) {
        if (kind != Kind.VIDEO) {
            hold(sample)
            // Kommt gar kein Bild mehr, geht es mit dem Ton allein weiter.
            if (++keyWaitSound > KEY_WAIT_MAX) restartAt(held.first())
        } else {
            keyWaitSound = 0
            if (!sample.keyframe && ++keyWaitPictures <= KEY_WAIT_MAX) return
            hold(sample)
            restartAt(sample)
        }
    }

    /** Ab [start] lückenlos an das bisher Gespielte anschließen. */
    private fun restartAt(start: Sample) {
        val pending = held.toList()
        val jumpMs = if (latestUs == NONE) 0 else (start.timeUs - latestUs) / 1000
        endReplay(null)
        dropHeld()
        tracks.clear()
        cuts.clear()
        waitingForKey = false
        reconnected = false
        baseUs = start.timeUs - lastMediaUs().coerceAtLeast(0) - stepUs
        latestUs = start.timeUs
        floorUs = start.timeUs
        note("Uhr des Senders sprang um $jumpMs ms, der Inhalt ist neu – schließe nahtlos an", false)
        var reached = false
        for (s in pending) {
            if (s === start) reached = true
            // Bilder vor dem Einstieg haben keinen Bezug; fremde Zeiten (zweiter Sprung beim Warten) ebenso.
            if (s.track.codec.kind == Kind.VIDEO && !reached || s.timeUs !in start.timeUs..start.timeUs + AHEAD_US) continue
            accept(s)
        }
    }

    private fun pass(sample: Sample, known: Known, sum: Long) {
        if (known.kind == Kind.AUDIO && known.maxUs != NONE) {
            val step = sample.timeUs - known.maxUs
            if (step in 5_000L..100_000L) stepUs = step
        }
        if (reconnected && replayed == 0) note("Neu verbunden: Zeit läuft weiter (${(sample.timeUs - latestUs) / 1000} ms), schließe nahtlos an", false)
        reconnected = false
        known.remember(sample.timeUs, sum)
        if (latestUs == NONE || sample.timeUs > latestUs) latestUs = sample.timeUs
        if (baseUs == NONE) baseUs = sample.timeUs - lastMediaUs().coerceAtLeast(0)
        if (floorUs != NONE && sample.timeUs < floorUs) return
        val us = mediaUs(sample.timeUs)
        // Nach einer Lücke beginnt der Ton oft etwas vor dem Bild: Was sich mit schon Ausgegebenem überschneidet, entfällt.
        if (known.kind == Kind.AUDIO && known.outFloorUs != NONE && us <= known.outFloorUs) return
        if (known.outUs == NONE || us > known.outUs) known.outUs = us
        emit(sample)
    }

    private fun mediaUs(timeUs: Long): Long {
        var us = timeUs - baseUs
        for (cut in cuts) if (timeUs > cut.afterUs) us -= cut.lengthUs
        return us
    }

    private fun emit(sample: Sample) =
        output(Sample(sample.track, sample.data, mediaUs(sample.timeUs), sample.keyframe, sample.audio, sample.durationUs))

    private fun hold(sample: Sample) {
        if (held.isEmpty()) tracks.values.forEach { it.regular = 0 }
        held += sample
        // Ohne Entscheidung (eine Spur verstummt gleich nach dem Sprung) nie unbegrenzt sammeln.
        if (held.size > HELD_MAX) held.subList(0, HELD_MAX / 4).clear()
    }

    private fun dropHeld() {
        held.clear()
        matchedBytes = 0
        tracks.values.forEach {
            it.foreign = 0
            it.regular = 0
        }
    }

    private fun checksum(data: ByteArray): Long {
        crc.reset()
        crc.update(data, 0, data.size)
        return crc.value
    }

    // ---------------------------------------------------------------- Wiederholung (Protokoll)

    private fun noteReplayed(sample: Sample, known: Known) {
        replayed++
        if (known.kind == Kind.VIDEO) replayedPictures++
        if (replayFromUs == NONE || sample.timeUs < replayFromUs) replayFromUs = sample.timeUs
        if (replayToUs == NONE || known.maxUs > replayToUs) replayToUs = known.maxUs
        // Schon am Anfang ins Protokoll: Hört die Wiederholung nicht auf (Quelle steht beim Anbieter), zeigte der
        // Kurzbericht sonst nur einen Vorrat, der ohne Grund leer läuft.
        if (replayed == REPLAY_NOTE_AFTER) {
            note("Anbieter schickt schon Gesendetes noch einmal (ab ${(replayToUs - replayFromUs) / 1000} ms zurück) – überspringe", false)
        }
    }

    /** Wieder Neues: mit dem ersten neuen Bild (ohne Bild: Ton) ist die Wiederholung zu Ende; [kind] null = auf jeden Fall. */
    private fun endReplay(kind: Kind?) {
        if (replayed == 0 || kind == Kind.AUDIO && tracks.values.any { it.kind == Kind.VIDEO }) return
        val lengthUs = replayToUs - replayFromUs
        // Der Anfang des Textes ist fest: Daran erkennt die App eine lange Wiederholung (DnaEnginePlayer.onReplay).
        if (replayed >= REPLAY_NOTE_AFTER) {
            note("Anbieter wiederholte ${lengthUs / 1000} ms nach dem Neuverbinden – $replayedPictures Bilder übersprungen", lengthUs >= LONG_REPLAY_US)
        }
        replayed = 0
        replayedPictures = 0
        replayFromUs = NONE
        replayToUs = NONE
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** Bilder kommen in Dekodier-Reihenfolge (B-Bilder): So weit zurück ist normal. */
        private const val REORDER_US = 1_000_000L
        private const val AUDIO_BACK_US = 100_000L
        /** Neue Spur: So weit darf sie hinter den anderen beginnen. */
        private const val NEW_TRACK_BACK_US = 5_000_000L
        /** Weiter voraus ist keine Lücke mehr, sondern eine andere Uhr. */
        private const val AHEAD_US = 15_000_000L
        /** Springt der ganze Strom so weit vor, fehlt darin ein Stück (kürzere Lücken überbrückt die Wiedergabe). */
        private const val HOLE_US = 1_500_000L
        private const val CUTS_MAX = 200
        private const val DEFAULT_STEP_US = 20_000L
        /** So viele Proben in Folge auf fremder Zeit, bis der Sprung gilt (Ton, während ein Bild erwartet wird: etwa 3 s). */
        private const val FOREIGN_MIN = 8
        private const val FOREIGN_AUDIO_ONLY = 150
        /** So viele Bilder höchstens auf ein Schlüsselbild warten (bei 50 je Sekunde 10 s), ohne Bild so viele Ton-Rahmen. */
        private const val KEY_WAIT_MAX = 500
        /** Gemerkte Proben je Spur (Bild 50/s, Ton 47/s: etwa 2 Minuten). */
        private const val SEEN_MAX = 6_000
        private const val HELD_MAX = 800
        /** So viel gleicher Inhalt beweist eine Wiederholung (ein größeres Bild oder einige Ton-Rahmen). */
        private const val PROOF_BYTES = 2_000L
        private const val REPLAY_NOTE_AFTER = 25
        /** Ab so langer Wiederholung gilt die Quelle beim Anbieter als stehend (an die App gemeldet, andere Fassung anbieten). */
        const val LONG_REPLAY_US = 10_000_000L
    }
}
