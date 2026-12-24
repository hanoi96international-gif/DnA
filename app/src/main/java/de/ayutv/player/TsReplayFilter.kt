package de.ayutv.player

/**
 * Nach dem Neuverbinden schicken viele IPTV-Server zuerst noch einmal die letzten Sekunden aus ihrem
 * Puffer. Im Bild ist das ein Sprung zurück. Der Filter merkt sich je Elementarstrom (PID) den
 * Zeitstempel (PTS) der zuletzt begonnenen Einheit. Nach [reconnected] lässt er jeden Strom erst ab
 * genau dieser Einheit wieder durch, die Wiederholung davor fällt weg. Die zuletzt begonnene Einheit wartet hier, bis die
 * nächste anfängt: Riss die Verbindung mitten im Bild, stünde sonst erst das halbe und dann noch einmal das ganze in der
 * Aufnahme, und das Bild wäre bis zum nächsten Vollbild gestört. Tabellen (PAT, PMT …) gehen immer durch. Sind es keine TS-Daten,
 * bleibt alles unverändert.
 *
 * Eine ältere Zeit allein ist noch keine Wiederholung: Beginnt der Umrechner des Anbieters neu, startet auch die Uhr wieder
 * vorn – mit neuem Inhalt. Deshalb wird der Anfang erst zurückgehalten und mit dem schon Gesehenen verglichen; nur gleicher
 * Inhalt fällt weg.
 *
 * Ausgegeben werden nur ganze 188-Byte-Pakete. Ein angefangenes Paket am Ende der alten Verbindung
 * wird verworfen, sonst stünde der Extractor danach versetzt.
 */
class TsReplayFilter(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private enum class Mode { DETECT, TS, PASS }

    private class Stream {
        var lastStart = -1L
        var maxPts = -1L
        var passing = true
        /** Wo in [tail] die zuletzt begonnene Einheit anfängt (laufende Zählung, -1 = keine) und ihr Zeitstempel. */
        var openAt = -1L
        var openPts = -1L
        /** Zeitstempel → Prüfsumme des Anfangs der zuletzt begonnenen Einheiten. */
        val prints = object : LinkedHashMap<Long, Int>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>?) = size > PRINTS_MAX
        }
    }

    private var mode = Mode.DETECT
    private var work = ByteArray(16 * 1024)
    private var workLen = 0
    private val streams = HashMap<Int, Stream>()
    private var skipping = false
    private var skippedThisTime = 0L
    private var windowPid = -1
    private var windowAt = 0L
    private var windowPts = 0L
    private var newTimeBase = false
    /** Nach dem Neuverbinden zurückgehalten, solange offen ist, ob es eine Wiederholung ist. */
    private val pending = java.io.ByteArrayOutputStream()
    private var undecided = false
    private var same = 0
    private var other = 0
    /** Doch neuer Inhalt: [pending] geht vor dem nächsten Paket hinaus. */
    private var release = false
    /** Fertig geprüfte Pakete ab der ältesten noch nicht vollständigen Einheit; [tailBase] zählt, was schon hinaus ist. */
    private var tail = ByteArray(64 * 1024)
    private var tailLen = 0
    private var tailBase = 0L

    /** Bytes, die als Wiederholung weggefallen sind (seit Beginn). */
    var skippedBytes = 0L
        private set

    val isTs: Boolean get() = mode == Mode.TS

    /** Neue Verbindung zum selben Stream: Rest der alten verwerfen, Wiederholung überspringen. */
    @Synchronized fun reconnected() {
        workLen = 0
        if (mode != Mode.TS) return
        skippedThisTime = 0
        skipping = false
        windowPid = -1
        newTimeBase = false
        pending.reset()
        same = 0
        other = 0
        undecided = true
        for (s in streams.values) if (s.lastStart >= 0) {
            s.passing = false
            skipping = true
        }
    }

    /** Verarbeitet [len] Bytes ab [off]; was bleibt, geht in zusammenhängenden Stücken an [out]. */
    @Synchronized fun process(data: ByteArray, off: Int, len: Int, out: (ByteArray, Int, Int) -> Unit) {
        if (len <= 0) return
        if (mode == Mode.PASS) {
            out(data, off, len)
            return
        }
        if (work.size < workLen + len) work = work.copyOf(maxOf(work.size * 2, workLen + len))
        System.arraycopy(data, off, work, workLen, len)
        workLen += len
        if (mode == Mode.DETECT) {
            val start = findSync(0, strict = true)
            when {
                start >= 0 -> mode = Mode.TS
                workLen >= DETECT_LIMIT -> {
                    mode = Mode.PASS
                    out(work, 0, workLen)
                    workLen = 0
                    return
                }
                else -> return
            }
        }
        var i = 0
        while (i + PACKET <= workLen) {
            if (work[i] != SYNC) {
                val next = findSync(i + 1, strict = false)
                if (next < 0) {
                    i = maxOf(i, workLen - (PACKET - 1))
                    break
                }
                i = next
                continue
            }
            val keep = keep(i)
            if (release) {
                release = false
                val packets = pending.toByteArray()
                pending.reset()
                skippedBytes -= packets.size
                for (k in packets.indices step PACKET) append(packets, k)
            }
            if (keep) append(work, i) else skippedBytes += PACKET
            i += PACKET
        }
        val rest = workLen - i
        if (rest > 0) System.arraycopy(work, i, work, 0, rest)
        workLen = rest
        emit(out)
    }

    private fun append(b: ByteArray, i: Int) {
        if (tail.size < tailLen + PACKET) tail = tail.copyOf(tail.size * 2)
        System.arraycopy(b, i, tail, tailLen, PACKET)
        if (b[i + 1].toInt() and 0x80 == 0) pesPts(b, i)?.let { pts ->
            // Nur Bild und Ton: Untertitel kommen selten, auf ihre nächste Einheit wartete sonst alles.
            if (b[pesStart(b, i) + 3].toInt() and 0xFF in 0xC0..0xEF) streams[pid(b, i)]?.let {
                it.openAt = tailBase + tailLen
                it.openPts = pts
            }
        }
        tailLen += PACKET
    }

    /** Alles vor der ältesten noch nicht vollständigen Einheit ausgeben. */
    private fun emit(out: (ByteArray, Int, Int) -> Unit) {
        // Setzt ein Strom aus (Sender ohne Ton), wartet der Rest nicht ewig auf ihn.
        while (tailLen > TAIL_MAX) {
            val oldest = oldestOpen() ?: break
            if (oldest.openAt > tailBase) break
            oldest.openAt = -1
        }
        val ready = oldestOpen()?.let { (it.openAt - tailBase).toInt() } ?: tailLen
        if (ready <= 0) return
        out(tail, 0, ready)
        System.arraycopy(tail, ready, tail, 0, tailLen - ready)
        tailLen -= ready
        tailBase += ready
    }

    private fun oldestOpen(): Stream? = streams.values.filter { it.openAt >= 0 }.minByOrNull { it.openAt }

    /** Die Einheit, bei der die Verbindung riss, kommt gerade noch einmal ganz: ihr altes Stück fällt weg. */
    private fun dropOpen(pid: Int, s: Stream) {
        val from = (s.openAt - tailBase).toInt()
        s.openAt = -1
        if (from < 0) return
        var to = from
        // Auch die Anfänge der anderen Ströme rücken nach vorn.
        val others = streams.values.filter { it.openAt > tailBase + from }
        var removed = 0
        for (k in from until tailLen step PACKET) {
            val at = tailBase + k
            if (pid(tail, k) == pid) {
                removed += PACKET
                continue
            }
            for (o in others) if (o.openAt == at) o.openAt = at - removed
            if (to != k) System.arraycopy(tail, k, tail, to, PACKET)
            to += PACKET
        }
        tailLen = to
        skippedBytes += removed
    }

    /**
     * Ging es nach dem Neuverbinden nicht nahtlos weiter (anderer Zeitstempel, Server fängt woanders an),
     * meldet das dieser Wert einmal: Dann soll der Player wie bei einem neuen Stream neu ansetzen,
     * sonst liefen die Zeitstempel rückwärts.
     */
    @Synchronized fun takeNewTimeBase(): Boolean = newTimeBase.also { newTimeBase = false }

    /** Ende des Streams (nicht nur der Verbindung): Zurückgehaltenes und noch nicht erkannte Daten ausgeben. */
    @Synchronized fun flush(out: (ByteArray, Int, Int) -> Unit) {
        if (mode == Mode.DETECT && workLen > 0) out(work, 0, workLen)
        if (mode != Mode.TS) workLen = 0
        for (s in streams.values) s.openAt = -1
        emit(out)
    }

    private fun keep(i: Int): Boolean {
        // Fehlerhafte Pakete (Transport-Error-Bit) nicht auswerten, aber weitergeben.
        if (work[i + 1].toInt() and 0x80 != 0) return true
        val pid = pid(work, i)
        val pts = pesPts(work, i)
        if (!skipping) {
            if (pts != null) track(pid, pts, i)
            return true
        }
        val s = streams[pid]
        if (s == null || s.passing) {
            if (pts != null) track(pid, pts, i)
            return true
        }
        if (pts == null) return dropped(i)
        if (undecided) {
            if (s.prints[pts] == print(i)) same++ else if (pts != s.lastStart) other++
        }
        val ahead = diff(pts, s.maxPts)
        when {
            // Der Inhalt ist neu, nur die Uhr begann von vorn: nichts davon verwerfen.
            undecided && other >= OTHER_MIN -> passAll(newBase = true)
            // Genau die zuletzt begonnene Einheit oder etwas Neueres: nahtlos weiter.
            pts == s.lastStart || ahead > 0 -> {
                if (undecided && other > same) passAll(newBase = true) else {
                    confirmed()
                    if (s.openAt >= 0 && s.openPts == pts) dropOpen(pid, s)
                }
                s.passing = true
            }
            // Ganz andere Zeitbasis (Sender neu gestartet) oder keine schnelle Wiederholung: nicht verwerfen.
            ahead < -RESTART_WINDOW || !fastReplay(pid, pts) -> passAll(newBase = true)
            else -> {
                if (undecided && same >= SAME_MIN && other <= SAME_MIN / 10) confirmed()
                return dropped(i)
            }
        }
        if (skipping && streams.values.all { it.passing }) skipping = false
        track(pid, pts, i)
        return true
    }

    /**
     * Eine Wiederholung schickt der Server als Schub, viel schneller als Echtzeit. Kommt das Alte nur
     * in Echtzeit, fängt der Server einfach woanders an: dann nicht sekundenlang Daten verwerfen.
     */
    private fun fastReplay(pid: Int, pts: Long): Boolean {
        val now = clock()
        if (windowPid < 0) {
            windowPid = pid
            windowAt = now
            windowPts = pts
            return true
        }
        if (pid != windowPid) return true
        val elapsed = now - windowAt
        if (elapsed < RATE_WINDOW_MS) return true
        val advancedMs = diff(pts, windowPts) / 90
        windowAt = now
        windowPts = pts
        return advancedMs * 10 >= elapsed * 13
    }

    private fun passAll(newBase: Boolean) {
        for (s in streams.values) s.passing = true
        skipping = false
        if (newBase) newTimeBase = true
        if (undecided) release = true
        undecided = false
    }

    /** Wirklich eine Wiederholung: Zurückgehaltenes fällt weg. */
    private fun confirmed() {
        undecided = false
        pending.reset()
    }

    private fun dropped(i: Int): Boolean {
        if (undecided) {
            pending.write(work, i, PACKET)
            // Weder klar gleich noch klar neu: lieber etwas doppelt als eine Lücke in der Aufnahme.
            if (pending.size() > PENDING_MAX) passAll(newBase = true)
        }
        skippedThisTime += PACKET
        // Sicherung: Wiederholt der Server mehr als üblich, nicht ewig verwerfen.
        if (skippedThisTime > MAX_SKIP_BYTES) passAll(newBase = true)
        return false
    }

    private fun track(pid: Int, pts: Long, i: Int) {
        val s = streams.getOrPut(pid) { Stream() }
        s.prints[pts] = print(i)
        s.lastStart = pts
        val ahead = if (s.maxPts < 0) 1 else diff(pts, s.maxPts)
        if (ahead > 0 || ahead < -RESTART_WINDOW) s.maxPts = pts
    }

    /** Prüfsumme der ersten Bytes einer Einheit (nach dem PES-Kopf, der Rest des Pakets hängt von der Verpackung ab). */
    private fun print(i: Int): Int {
        val p = pesStart(work, i)
        val from = p + 9 + (work[p + 8].toInt() and 0xFF)
        var hash = 1
        for (k in from until minOf(i + PACKET, from + PRINT_BYTES)) hash = hash * 31 + work[k]
        return hash
    }

    /** Sync-Byte ab [from], bestätigt durch die nächsten Pakete (am Pufferende genügt, was da ist). */
    private fun findSync(from: Int, strict: Boolean): Int {
        for (j in from until workLen) {
            if (work[j] != SYNC) continue
            if (strict && j + 2 * PACKET >= workLen) return -1
            if (j + PACKET < workLen && work[j + PACKET] != SYNC) continue
            if (j + 2 * PACKET < workLen && work[j + 2 * PACKET] != SYNC) continue
            return j
        }
        return -1
    }

    companion object {
        const val PACKET = 188
        private const val SYNC: Byte = 0x47
        private const val DETECT_LIMIT = 4096
        private const val MAX_SKIP_BYTES = 48L * 1024 * 1024
        /** 30 s in 90-kHz-Takt: Liegt ein Zeitstempel weiter zurück, hat der Sender eine neue Zeitbasis. */
        private const val RESTART_WINDOW = 30L * 90_000
        private const val RATE_WINDOW_MS = 1_000L
        private const val WRAP = 1L shl 33

        private const val PRINT_BYTES = 120
        private const val PRINTS_MAX = 4_000
        /** So viele Einheiten mit anderem Inhalt: neu. So viele gleiche (fast ohne andere): Wiederholung. */
        private const val OTHER_MIN = 8
        private const val SAME_MIN = 24
        private const val PENDING_MAX = 24 * 1024 * 1024

        /** So viel wartet höchstens auf das Ende einer Einheit (ein 4K-Vollbild bleibt weit darunter). */
        private const val TAIL_MAX = 4 * 1024 * 1024

        private fun pid(b: ByteArray, i: Int): Int = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)

        /** Beginn des PES-Kopfs in diesem Paket (nur gültig, wenn [pesPts] eine Zeit liefert). */
        internal fun pesStart(b: ByteArray, i: Int): Int =
            i + 4 + if (b[i + 3].toInt() and 0x20 != 0) 1 + (b[i + 4].toInt() and 0xFF) else 0

        /** PTS, wenn mit diesem Paket eine Ton-, Bild- oder Untertitel-Einheit (PES) beginnt. */
        internal fun pesPts(b: ByteArray, i: Int): Long? {
            if (b[i + 1].toInt() and 0x40 == 0 || b[i + 3].toInt() and 0x10 == 0) return null
            val p = pesStart(b, i)
            if (p + 14 > i + PACKET) return null
            if (b[p].toInt() != 0 || b[p + 1].toInt() != 0 || b[p + 2].toInt() != 1) return null
            val streamId = b[p + 3].toInt() and 0xFF
            if (streamId !in 0xC0..0xEF && streamId != 0xBD) return null
            if (b[p + 7].toInt() and 0x80 == 0) return null
            return time(b, p + 9)
        }

        /** 33-Bit-Zeit (PTS oder DTS) aus dem PES-Kopf. */
        internal fun time(b: ByteArray, at: Int): Long {
            fun u(k: Int) = b[at + k].toLong() and 0xFF
            return (((u(0) shr 1) and 0x07) shl 30) or (u(1) shl 22) or ((u(2) shr 1) shl 15) or (u(3) shl 7) or (u(4) shr 1)
        }

        /** Abstand zweier PTS mit Überlauf nach 33 Bit (alle 26,5 Stunden). */
        fun diff(a: Long, b: Long): Long {
            val d = (a - b) and (WRAP - 1)
            return if (d >= WRAP / 2) d - WRAP else d
        }
    }
}
