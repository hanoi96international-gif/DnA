package de.ayutv.player.dna.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nachbau eines Decoders, der auch dann nicht nachkommt, wenn alle entbehrlichen Bilder wegfallen: Das Bild darf dem Ton trotzdem nicht
 * hinterherlaufen. Bis 0.80.5 fiel es dort weit über eine Sekunde zurück, bevor es zum nächsten Schlüsselbild sprang (Prüflauf 31.12.2026,
 * Decoder 48 %: „im Mittel 1064 ms spät“).
 */
class SlowDecoderTest {
    private val key = byteArrayOf(0, 0, 1, 0x65, 0x55, 0x55)
    private val needed = byteArrayOf(0, 0, 1, 0x41, 0x55, 0x55)
    private val free = byteArrayOf(0, 0, 1, 0x01, 0x55, 0x55)

    /** Ein Film mit B-Pyramide: Die Hälfte der Bilder ist entbehrlich, Bezugsbilder kommen paarweise. */
    private val film = (0 until 32).flatMap { group ->
        val key = group * 50
        listOf(key to 'K', key + 2 to 'R', key + 1 to 'f', key + 4 to 'R', key + 3 to 'f') +
            (key + 8..key + 48 step 4).flatMap { listOf(it to 'R', it - 2 to 'R', it - 3 to 'f', it - 1 to 'f') } + (key + 49 to 'R')
    }

    /** Und einer wie im Gerätetest: nur jedes dritte entbehrlich. */
    private val deviceTest = (0 until 32).flatMap { group ->
        val key = group * 50
        listOf(key to 'K') + (key + 3..key + 48 step 3).flatMap { listOf(it to 'R', it - 2 to 'R', it - 1 to 'f') } + (key + 49 to 'R')
    }

    /**
     * Die Bildfolge des Senders „HD Test 50fps“, mit dem das Gerät geprüft wird (aus seiner Mitschrift, 01.01.): je Bildgruppe die Reihenfolge, in der die Bilder in den
     * Decoder gehen, ein Zeichen je Bild (0–9, A–Z, a–n), vor den entbehrlichen ein Punkt. 58 % sind Bezugsbilder, und die Pyramide wechselt ständig.
     */
    private val real = """
        031.275.4.68CA.9.BFD.EIG.HLJ.KOM.NSQ.P.RWU.T.VaY.X.Zec.b.dig.f.hmk.j.ln
        02.14.386.5.7CA.9.BGE.D.FKI.H.JOM.L.NSQ.P.RWU.T.VaY.X.Zec.b.dig.f.hmk.j.ln
        042.1.386.5.7CA.9.BGE.D.FKI.H.JOM.L.NSQ.P.RVT.UZX.W.Ydb.a.chf.e.glj.i.kn.m
        042.1.386.5.7B9.AFD.C.EJH.G.INL.K.MQO.PTR.SXV.U.WbZ.Y.aec.dhf.gj.imk.ln
        02.14.375.6A8.9DB.CHF.E.GJ.INL.K.MP.OSQ.RWU.T.VZX.Yca.bfd.eig.hmk.j.ln
        031.264.57B9.8.AD.CHF.E.GLJ.I.KPN.M.OTR.Q.SXV.U.WbZ.Y.afd.c.ejh.g.inl.k.m
        031.275.4.6B9.8.AFD.C.EJH.G.IMK.LPN.OSQ.RVT.UYW.XbZ.aec.dhf.glj.i.kn.m
        042.1.386.5.7CA.9.BFD.EJH.G.INL.K.MQO.PTR.SWU.VY.Xca.Z.be.dig.f.hjnl.k.m
        031.264.58.7B9.AEC.DIG.F.HLJ.KOM.NRP.QVT.S.UZX.W.Yca.bge.d.fjh.inl.k.m
        042.1.386.5.7CA.9.BE.DIG.F.HMK.J.LQO.N.PUS.R.TYW.V.Xca.Z.bge.d.fki.h.jnl.m
        042.1.386.5.7B9.AFD.C.EJH.G.INL.K.MRP.O.QVT.S.UZX.W.Ydb.a.chf.e.glj.i.kn.m
        042.1.386.5.7B9.AEC.DIG.F.HMK.J.LQO.N.PTR.SWU.VXbZ.Y.afd.c.eig.hlj.kn.m
        042.1.375.6A8.9EC.B.DIG.F.HLJ.KOM.NSQ.P.RWU.T.VaY.X.Zec.b.dig.f.hmk.j.ln
    """.trim().lines().map { it.trim() }.let { groups ->
        (0 until 32).flatMap { group ->
            val line = groups[group % groups.size]
            line.indices.filter { line[it] != '.' }.map { i ->
                val at = line[i].let { if (it.isDigit()) it - '0' else if (it.isUpperCase()) it - 'A' + 10 else it - 'a' + 36 }
                group * 50 + at to if (at == 0) 'K' else if (line[i - 1] == '.') 'f' else 'R'
            }
        }
    }

    /**
     * So weit (ms) lagen die ersten zwölf Bilder nach dem ersten auf dem gebremsten Testgerät auseinander, ein Anlauf je Zeile (40 vom 01.01., danach gilt sein Tempo). - = er
     * stand, weil alle Plätze voll waren. Die ersten vier und die, die nach dem ersten Ton drankommen, kosten ein Vielfaches.
     */
    private val starts = mapOf(
        "bild1" to """
            117 414 68 93 30 47 18 - 57 96 51 16
            66 180 70 95 28 37 18 - 66 79 19 30
            108 74 80 164 19 15 39 - 24 28 90 28
            70 197 109 93 35 39 32 - - - 67 34
            99 168 73 71 43 22 - - - - 61 37
            116 129 137 120 30 25 - - 115 26 50 32
            113 95 174 116 20 43 87 - 27 - 19 48
            162 258 90 70 67 14 - 37 26 15 13 29
            110 176 50 65 58 21 - - 44 15 19 11
            112 56 50 49 - 33 13 - - 24
            70 198 61 43 46 22 - 31 35 20 34 13
            125 95 63 62 17 22 - - 31 12
            74 163 134 93 21 20 - - 27 20 18 13
            83 62 53 70 20 - - 51 73 18 13 16
        """,
        "bild2" to """
            154 377 109 137 42 25 39 - 45 25 32 71
            129 212 121 175 28 29 37 - 55 59 71 32
            111 245 108 125 26 31 53 42 - 134 124 22
            107 254 126 128 38 25 67 104 72 15 76 25
            143 108 151 198 34 23 34 - 37 58 16 34
            115 107 122 126 30 107 30 - - - 27 93
            131 440 105 116 18 14 - - - 35
            145 216 114 113 85 39 28 48 24 18 16 22
            136 119 152 128 68 49 44 48 29 19
            133 429 103 160 45 15 11 - 12 34 21 19
            152 243 114 126 55 45 13 - - 22 23 42
            102 237 150 119 35 26 - 70 26 27 14 26
            113 120 133 124 23 24 - 27 56 39 26 38
        """,
        "bild3" to """
            211 441 224 208 40 26 49 32 - 45 - 70
            235 218 189 209 84 47 45 49 - 122 46 35
            200 252 243 203 29 38 31 - 111 125 50 38
            227 266 216 232 54 43 42 - 86 36 57 47
            215 378 207 225 59 39 21 - 75 37 33 28
            208 181 216 219 65 46 39 - - 39 53 89
            212 423 194 175 46 54 50 185 103 35 33 40
            229 266 225 184 56 18 37 - 76 40 10 43
            218 278 248 216 37 31 40 - 70 40 30 49
            253 217 213 207 32 46 41 66 58 52
            197 394 201 219 60 45 56 60 41 38 52 78
            215 248 194 192 71 31 34 43 43 33 23 40
            190 177 208 239 49 13 47 36 41 41 29 44
        """,
    ).mapValues { (_, text) -> text.trim().lines().map { line -> line.trim().split(" ").map { it.toIntOrNull() ?: 0 } } }

    /** So verteilt sich dort die Rechenzeit je Bild, im Verhältnis zum Mittel (bild3, 01.01.: 1500 Bilder). [part] = 0 bis 1. */
    private fun spread(part: Double): Double {
        val at = doubleArrayOf(0.0, 0.02, 0.1, 0.25, 0.5, 0.75, 0.9, 0.95, 0.98, 0.995, 1.0)
        val by = doubleArrayOf(0.35, 0.46, 0.62, 0.77, 0.95, 1.17, 1.43, 1.63, 1.84, 2.21, 2.8)
        val i = (1 until at.size).first { part <= at[it] }
        return by[i - 1] + (by[i] - by[i - 1]) * (part - at[i - 1]) / (at[i] - at[i - 1])
    }

    private class Result(val worstUs: Long, val worstAt: Int, val shown: Int, val of: Int, val standUs: Long, val jumps: Int, val lateOnes: Int, val elevenUs: Long = 0,
        /** So lange war es vor dem ersten Ton still, und so viele Bilder waren davor schon zu sehen, für die der Ton dann doch später kam. */
        val silentUs: Long = 0, val ahead: Int = 0,
        /** So viele waren in jedem vollen Abschnitt von 5 s zu sehen. */
        val parts: List<Int> = emptyList()) {
        val share get() = shown.toDouble() / of
        override fun toString() = "größter Rückstand ${worstUs / 1000} ms (Bild $worstAt), gezeigt $shown von $of, längstens ${standUs / 1000} ms ohne neues Bild, $jumps Sprünge, $lateOnes Bilder über 10 ms zu spät"
    }

    /**
     * [speed] = Tempo (1.0 = Echtzeit) bei allen Bildern, jedes [refs]-te ist ein Bezugsbild (1 = alle), alle [gop] Bilder ein Schlüsselbild,
     * vor dem noch Bilder der Gruppe davor liegen (offen, wie bei Sendern üblich). Gewertet wird ab Bild [from]. [pace] = Abspieltempo ab Bild [paceFrom];
     * bei den Bildern [oddAt] geht die Uhr eine halbe Sekunde nach (der Ton stellt sie nach dem Start neu). [brake] = wie beim Decoder des Geräts
     * ([LeadKeeper.enough]). Er gibt erst etwas heraus, wenn [depth] Bilder in ihm stecken, und arbeitet an [parallel] zugleich:
     * Jedes dauert dann so viel länger, nach dem Leeren kommt das erste also entsprechend spät. Die ersten, mit denen er in Gang kommt, [coldStart]-mal so lange.
     * [empties] = nach einem Sprung wird er geleert ([LateSkip.discards]), das dauert [flushUs]; der des Geräts erst, wenn kein fertiges Bild mehr wartet.
     * Der eigene und der von Windows ([roomy]) arbeiten sonst nach einem Sprung nahtlos weiter ([Splice]). Geht das nicht ([seamless]) oder ist das Schlüsselbild
     * noch nicht da, geben sie erst alles heraus, was noch in ihnen steckt, und fangen dann neu an.
     * Mit [surface] genau wie auf dem Gerät: Er beginnt ein Bild erst, wenn einer seiner [outputs] Ausgabepuffer frei ist. Was die App weitergibt ([EarlyHandover],
     * ohne [early] erst 80 ms vorher), wartet auf der Bildfläche; fasst sie mehr als [surface] nicht, fehlen die ihm auch.
     * [reorder] = so viele hält er für die Reihenfolge zurück: Er gibt erst eins heraus, wenn ein weiteres fertig ist. 0 = er weiß, was als Nächstes dran ist.
     * [passing] = was dort keinen Platz hat, geht ungezeigt weg ([EarlyHandover.passes]), statt ihn aufzuhalten.
     * Die Bildfläche gibt einen Platz schon [latchUs] früher frei, als das Bild zu sehen ist. [worksOn] = er rechnet auch ohne freien Ausgabepuffer am nächsten Bild
     * und braucht ihn erst, um es herauszugeben.
     * Die Bilder [hard] kosten [hardBy]-mal so viel. Bei jedem [stumbles]-ten Bild im Mittel stockt er [stumbleUs] bis doppelt so lang und holt das mit den nächsten wieder auf.
     * Ein Bild, das auf die Bildfläche geht, hält ihn [showUs] auf, sobald es erscheint. [meanwhile] = während er arbeitet, fragt die App alle 5 ms nach, ob er noch eins bekommen soll.
     * Im Vorrat liegt, was bis [aheadUs] nach der Uhr dran ist (bei Sendern wenig: Das nächste Schlüsselbild ist oft noch nicht da).
     * [runUpUs] = gerade geöffnet: Zwei Bilder sind fertig, und die Tonausgabe beginnt mit so viel Stille. [lengthens] = sie dauert an, bis er vorausliegt
     * ([PictureLead]). [coldUs] = so lange dauern dann die ersten, für die er auf der Bildfläche noch nie einen Puffer bekam.
     * [usual] = mit diesem Tempo lief er schon bei einem Sender davor ([LeadKeeper.usualCostUs]).
     * [asMeasured] = jedes Bild kostet im Mittel gleich viel, und es streut wie auf dem Testgerät ([spread]). [coldUs] sind dann Messwerte: genau so lange dauern die ersten,
     * nur wo keiner vorliegt (0), so lange wie jedes andere. [times] = genau so, Bild für Bild, als Vielfaches des Mittels.
     * [firstUs] = auch das Öffnen selbst wie auf dem Gerät: So lange dauert das erste Bild, [coldUs] die danach, und die Stille beginnt mit dem zweiten fertigen.
     */
    private fun play(
        speed: Double, intervalUs: Long = 20_000, refs: Int = 2, gop: Int = 100, slots: Int = 8, outputs: Int = 5, frames: Int = 3_000,
        from: Int = 150, stallAt: Int = -1, stallUs: Long = 0, roomy: Boolean = false, screenUs: Long = 0, freeUs: Long = 80_000,
        pace: Float = 1f, paceFrom: Int = 0, oddAt: IntRange = IntRange.EMPTY, seed: Long = 11,
        brake: Boolean = !roomy, depth: Int = 1, parallel: Int = 1, aheadUs: Long = Long.MAX_VALUE, empties: Boolean = true, flushUs: Long = 0,
        coldStart: Int = 1, seamless: Boolean = true, stream: List<Pair<Int, Char>>? = null, surface: Int = 0, early: Boolean = true, reorder: Int = 0, passing: Boolean = true,
        latchUs: Long = 0, worksOn: Boolean = false, hard: IntRange = IntRange.EMPTY, hardBy: Double = 1.0, stumbles: Int = 0,
        showUs: Long = 0, stumbleUs: Int = 60_000, meanwhile: Boolean = false, runUpUs: Long? = null, lengthens: Boolean = false, coldUs: List<Long> = emptyList(),
        asMeasured: Boolean = false, usual: Double? = null, firstUs: Long = 0, known: EarlyHandover.Places? = null, times: List<Double>? = null,
    ): Result {
        val skip = LateSkip(Codec.H264.mime)
        if (roomy) skip.keeper.parallel = parallel
        usual?.let { skip.keeper.usualCostUs = (intervalUs / it).toLong() }
        val random = java.util.Random(seed)
        val order = ArrayList<Int>()
        if (stream != null) order += stream.map { it.first } else for (group in 0 until frames / refs) {
            order += group * refs + refs - 1
            for (i in 0 until refs - 1) order += group * refs + i
        }
        val kinds = stream?.toMap()
        fun isRef(n: Int) = if (kinds != null) kinds[n] != 'f' else n % refs == refs - 1
        fun isKey(n: Int) = if (kinds != null) kinds[n] == 'K' else isRef(n) && n / refs % (gop / refs) == 0
        val inside = ArrayDeque<Int>()
        /** Wann seine Threads frei werden, und wann welches Bild fertig ist. */
        val threads = LongArray(parallel) { Long.MIN_VALUE }
        val doneAt = HashMap<Int, Long>()
        val waiting = java.util.PriorityQueue<Int>()
        val held = ArrayDeque<Long>()
        val handover = EarlyHandover(known)
        /** Wann die Bilder auf der Bildfläche wirklich zu sehen sind. */
        val places = ArrayList<Long>()
        /** Fertig, aber von der App noch zurückgehalten: bis wann, und welche. */
        val kept = ArrayDeque<Int>()
        var keptAt = Long.MIN_VALUE
        /** Dann beginnt der Ton: Die Stille davor dauert manchmal länger als gedacht. */
        var soundAt = 0L
        fun dueAt(n: Int) = soundAt + minOf(n, paceFrom) * intervalUs + (maxOf(0, n - paceFrom) * intervalUs / pace).toLong()
        var silent = runUpUs != null && lengthens
        /** Für diese Zeit wurden sie weitergegeben. */
        val given = HashMap<Int, Long>()
        /** Alles weitergeben, was bis [until] dran ist. Ergibt, wann das nächste drankommt. */
        fun handOver(until: Long): Long {
            while (kept.isNotEmpty()) {
                val due = dueAt(kept.first())
                // Erst wenn die Tonausgabe sagt, wo der Ton ist, gehen Bilder weiter.
                if (runUpUs != null) keptAt = maxOf(keptAt, HEARD_US - runUpUs)
                if (keptAt > until) return keptAt
                while (true) {
                    val wait = if (early && skip.keeper.tooSlow(if (keptAt < paceFrom * intervalUs) 1f else pace) || (runUpUs ?: 0) > 0 && (silent || skip.keeper.costUs <= 0)) handover.holdUs(keptAt, due - keptAt, 0, 80_000) else due - 80_000 - keptAt
                    if (wait <= 0) break
                    if (keptAt + wait > until) return keptAt + wait
                    keptAt += wait
                }
                given[kept.removeFirst()] = due
                handover.given(due, keptAt)
                places += due
            }
            return Long.MAX_VALUE
        }
        val late = java.util.TreeMap<Int, Long>()
        val decoded = HashSet<Int>()
        var shownAt = Long.MIN_VALUE
        var jumps = 0
        var wasJumping = false
        var next = 0
        val meanCost = intervalUs / speed / pace
        val turnUs = paceFrom * intervalUs
        fun clockAt(us: Long) = (us - soundAt).let { minOf(it, turnUs) + (maxOf(0L, it - turnUs) * pace).toLong() }
        fun paceAt(us: Long) = if (us < turnUs) 1f else pace
        val share = kinds?.let { k -> k.values.count { it != 'f' }.toDouble() / k.size } ?: (1.0 / refs)
        val dear = if (share == 1.0 || asMeasured) 1.0 else 1.25
        val cheap = if (share == 1.0 || asMeasured) 1.0 else (1 - 1.25 * share) / (1 - share)
        // Die Uhr läuft mit dem ersten fertigen Bild los. Mit Threads dauert das, und dann sind gleich mehrere fertig.
        var now = if (runUpUs != null) -runUpUs - (if (firstUs > 0) firstUs + coldUs[0] else 0) else if (parallel == 1) -250_000L else -(meanCost * parallel * dear * coldStart).toLong()
        fun ticking() = if (runUpUs != null) now >= -runUpUs else now > 0
        val lead = PictureLead(0, now / 1000)
        var silentAt = -(runUpUs ?: -now)
        var newestOut = 0L
        var newestOutAt = now
        /** Der Ton-Faden, bis [until]: Die Stille geht weiter, solange der Decoder nicht vorausliegt. */
        fun lengthen(until: Long) {
            while (silent && silentAt <= until) {
                val more = lead.moreUs(newestOut, newestOutAt / 1_000, soundAt - silentAt, soundAt + runUpUs!!, receivedUs = Long.MAX_VALUE)
                if (more == null) silent = false else soundAt += more
                silentAt += 5_000
            }
        }
        var drains = false
        /** Gerade geöffnet bekommt der des Geräts nicht gleich alles, was er annähme. */
        val opening = if (runUpUs != null && !roomy) OpeningFeed() else null
        /** Dann erscheinen die, die auf die Bildfläche gingen, und halten ihn auf. */
        val appears = ArrayDeque<Long>()
        var timesUsed = 0
        /** So viel hat er nach einem Stocken noch aufzuholen. */
        var owedUs = 0L
        /** Das früheste Schlüsselbild im Vorrat ab der genannten Zeit. */
        fun keyFrom(fromUs: Long) = (next until minOf(order.size, next + 400)).firstOrNull {
            isKey(order[it]) && order[it] * intervalUs >= fromUs && (aheadUs == Long.MAX_VALUE || dueAt(order[it]) - aheadUs < now)
        }?.let { order[it] * intervalUs } ?: Long.MIN_VALUE
        var emptied = 0
        fun empty(jumped: Boolean) {
            if (!skip.discards() || !empties) {
                // Liegt das Schlüsselbild bereit, arbeitet er nahtlos weiter ([Splice]).
                if (jumped && roomy) drains = inside.isNotEmpty() && (!seamless || keyFrom(skip.resumeUs) == Long.MIN_VALUE)
                return
            }
            if (brake && held.isNotEmpty()) now = maxOf(now, held.last())
            now += flushUs
            skip.emptied(flushUs)
            inside.clear()
            opening?.emptied()
            // Angefangene rechnet er noch zu Ende, das gehört zu [flushUs].
            threads.fill(now)
            waiting.clear()
            emptied++
        }
        /** Ihm geben, was er nimmt. [working] = an so vielen arbeitet er schon. */
        fun feed(working: Int = 0) {
            lengthen(now)
            // Was noch nicht gesendet ist, kann er nicht bekommen.
            fun arrived() = next < order.size && (aheadUs == Long.MAX_VALUE || dueAt(order[next]) - aheadUs <= now)
            while (!drains && inside.size < slots - working && arrived() && opening?.enough(now / 1_000) != true && !(brake && ticking() && skip.keeper.enough(now, paceAt(now)))) {
                val at = next++
                val n = order[at]
                val gone = skip.skip(n * intervalUs, if (isKey(n)) key else if (isRef(n)) needed else free, isKey(n), FieldPairs.Part.WHOLE,
                    possible = !isKey(n) && ticking(), clockAt(now + screenUs), now, paceAt(now), ::keyFrom)
                val jumped = skip.jumping && !wasJumping
                if (jumped) jumps++
                wasJumping = skip.jumping
                empty(jumped)
                if (gone) continue
                // Alles, worauf es sich bezieht, muss da sein – sonst sind Blöcke zu sehen.
                if (kinds != null) {
                    // Alle Bezugsbilder der Gruppe, die vor ihm hineingehen.
                    val missing = (at - 1 downTo 0).takeWhile { !isKey(order[it + 1]) }.map { order[it] }.filter { isRef(it) && it !in decoded }
                    assertTrue("Bild $n ohne seine Bezugsbilder $missing", missing.isEmpty())
                } else if (!isKey(n)) {
                    val before = n / refs * refs - 1
                    assertTrue("Bild $n ohne sein Bezugsbild $before", before < 0 || before in decoded)
                    if (!isRef(n)) assertTrue("Bild $n ohne das danach", n / refs * refs + refs - 1 in decoded)
                }
                decoded += n
                inside += n
                opening?.queued(n, now / 1_000)
                if (parallel > 1) {
                    val thread = threads.indices.minBy { threads[it] }
                    threads[thread] = maxOf(now, threads[thread]) + (meanCost * parallel * (if (isRef(n)) dear else cheap) * (if (n in hard) hardBy else 1.0) * (if (at < parallel) coldStart else 1) * if (at == 0) 1.0 else 0.75 + random.nextDouble() * 0.5).toLong()
                    doneAt[n] = threads[thread]
                }
            }
        }
        while (true) {
            feed()
            if (!drains && (inside.size < depth || inside.isEmpty()) && next < order.size) {
                now += if (aheadUs == Long.MAX_VALUE) 5_000 else 2_000
                continue
            }
            val n = inside.removeFirstOrNull() ?: break
            if (inside.isEmpty()) drains = false
            fun awaitPlace() {
                while (surface > 0) {
                    lengthen(now)
                    val next = handOver(now)
                    places.removeAll { it - latchUs <= now }
                    if (kept.size + maxOf(0, places.size - surface) < outputs) break
                    now = minOf(next, if (places.size > surface) places.min() - latchUs else Long.MAX_VALUE)
                }
            }
            if (!worksOn) awaitPlace()
            if (parallel > 1) now = maxOf(now, doneAt.getValue(n))
            else {
                // Vor dem Ton war Zeit genug für zwei Bilder: Das erste ist zu sehen, das zweite hält die App zurück, und er steht.
                val at = decoded.size - inside.size - 1
                val ready2 = runUpUs != null && firstUs == 0L && at <= 1 + reorder
                val cold = if (ready2) 0L else if (firstUs > 0 && at <= reorder) firstUs / (reorder + 1) else coldUs.getOrElse(at - (if (firstUs > 0) 1 else 2) - reorder) { 0 }
                // Was auf dem Gerät gemessen ist, enthält alles: die Arbeit, den schweren Anfang und die Streuung.
                val by = if (times != null) times[timesUsed++ % times.size] else if (asMeasured) spread(random.nextDouble()) else 0.75 + random.nextDouble() * 0.5
                val costUs = if (ready2) 0L else if (asMeasured && cold > 0) cold else cold + (meanCost * (if (isRef(n)) dear else cheap) * (if (n in hard) hardBy else 1.0) * by).toLong()
                val sooner = minOf(owedUs, costUs * 6 / 10)
                owedUs -= sooner
                var ready = now + costUs - sooner
                val eachUs = if (times != null) (showUs * by).toLong() else showUs
                while (appears.isNotEmpty() && appears.first() <= ready) {
                    val at = appears.removeFirst()
                    ready += if (at >= now) eachUs else (at + eachUs - now).coerceAtLeast(0)
                }
                if (stumbles > 0 && random.nextInt(stumbles) == 0) (stumbleUs + random.nextInt(stumbleUs)).toLong().let {
                    ready += it
                    owedUs += it
                }
                // Währenddessen fragt die App alle paar Millisekunden nach, ob er noch ein Bild bekommen soll.
                val before = emptied
                while (meanwhile && now + 5_000 < ready && emptied == before) {
                    now += 5_000
                    feed(working = 1)
                }
                if (emptied != before) continue
                now = ready
            }
            if (n == stallAt) now += stallUs
            opening?.returned(n, now / 1_000)
            waiting += n
            while (waiting.isNotEmpty() && if (reorder > 0 && next < order.size) waiting.size > reorder else inside.isEmpty() || waiting.peek()!! < inside.min()) {
                if (worksOn) awaitPlace()
                val done = waiting.poll()!!
                opening?.out(now / 1_000)
                lengthen(now)
                if (done * intervalUs > newestOut) {
                    newestOut = done * intervalUs
                    newestOutAt = now
                }
                while (held.isNotEmpty() && held.first() <= now) held.removeFirst()
                val room = if (roomy) skip.room(outputs, 100, paceAt(now)) else outputs
                if (!roomy && surface == 0 && held.size >= room) now = maxOf(now, held.removeFirst())
                val pts = done * intervalUs
                val due = dueAt(done)
                val ahead = due - now + if (done in oddAt) 500_000 else 0
                var pass = false
                if (surface > 0) {
                    handOver(now)
                    handover.out(now, skip.keeper.costUs)
                    skip.places = if (handover.sure) handover.most else 0
                    skip.keeper.placesAtLeast = handover.most
                    skip.worksOn = handover.sure && handover.worksOn
                    pass = passing && early && kept.isEmpty() && skip.keeper.tooSlow(paceAt(now)) && !skip.farAhead(pts, due - now - handover.nextInUs(now), paceAt(now)) &&
                        handover.passes(now, due - now, skip.keeper.costUs, 80_000)
                    if (!pass) {
                        if (kept.isEmpty()) keptAt = now
                        kept += done
                        handOver(now)
                    }
                }
                if (roomy) skip.keeper.out(pts, now, waiting = held.size >= room - 1, screenUs = screenUs, room = room)
                else skip.keeper.out(pts, now, waiting = if (surface > 0) kept.isNotEmpty() else ahead > 80_000, earlyUs = if (now < 0 && runUpUs == null) Long.MIN_VALUE else ahead, screenUs = screenUs,
                    kept = if (surface > 0) kept.size else held.count { it > now } + if (due - now > freeUs) 1 else 0, passed = pass)
                // Die ersten sagen nichts über sein Tempo.
                if (silent) skip.keeper.interrupt(starting = true)
                val outUs = now
                // Der eigene gibt es heraus und steht dann, bis dafür ein Platz frei ist.
                if (roomy && held.size >= room) held.removeFirst().let {
                    skip.keeper.held(it - now, it)
                    now = maxOf(now, it)
                }
                if (surface == 0 && due - now > freeUs) held += due - freeUs
                skip.out(pts, outUs + screenUs - due)
                if (!pass && skip.show(pts, outUs + screenUs - due, if (shownAt == Long.MIN_VALUE) 0 else outUs - shownAt, outUs, fed = true)) {
                    skip.keeper.given()
                    if (showUs > 0) appears += maxOf(due - 10_000, outUs)
                    late[done] = outUs + screenUs - due
                    shownAt = maxOf(now, due)
                }
            }
            if (empties && ticking() && skip.restLate(clockAt(now + screenUs), now, paceAt(now))) {
                empty(jumped = false)
                drains = false
            } else if (empties && ticking() && skip.recheck(clockAt(now + screenUs), now, paceAt(now), ::keyFrom)) {
                jumps++
                wasJumping = true
                empty(jumped = true)
            }
        }
        // Hinter dem letzten Schlüsselbild kommt keins mehr, bei dem es weitergehen könnte.
        val counted = late.subMap(from, frames - gop)
        if (counted.isEmpty()) return Result(0, 0, 0, frames - gop - from, Long.MAX_VALUE, jumps, 0, Long.MAX_VALUE)
        var stand = 0L
        var last = dueAt(from)
        val parts = IntArray(((dueAt(frames - gop) - last) / PART_US).toInt())
        for ((n, l) in counted) {
            val at = dueAt(n) + maxOf(0L, l)
            stand = maxOf(stand, at - last)
            last = at
            ((at - dueAt(from)) / PART_US).toInt().let { if (it < parts.size) parts[it]++ }
        }
        return Result(counted.values.max(), counted.maxBy { it.value }.key, counted.size, frames - gop - from, stand, jumps, counted.values.count { it > 10_000 },
            late.entries.drop(10).firstOrNull()?.let { dueAt(it.key) + maxOf(0L, it.value) } ?: Long.MAX_VALUE,
            silentUs = soundAt + (runUpUs ?: 0), ahead = given.count { (n, at) -> at < dueAt(n) - 10_000 }, parts = parts.toList())
    }

    /** Alles ausgeben, dann erst prüfen: Eine Änderung an der Vorhersage wirkt meist auf mehrere Fälle. */
    private fun check(cases: List<Pair<String, Result>>, ok: (String, Result) -> Boolean) {
        cases.forEach { (name, result) -> println("$name: $result") }
        val bad = cases.filterNot { (name, result) -> ok(name, result) }
        assertTrue(bad.joinToString("\n") { "${it.first}: ${it.second}" }, bad.isEmpty())
    }

    /**
     * Auch wenn er nur ein Viertel schafft: Was zu sehen ist, passt zum Ton, und das Bild steht nur bis zum nächsten Schlüsselbild, das zu
     * schaffen ist (selten das übernächste).
     */
    @Test
    fun aMuchTooSlowDecoderStaysWithTheSound() {
        for (gop in listOf(50, 100)) check(listOf(0.6, 0.5, 0.48, 0.4, 0.3, 0.25).map { "Decoder $it, Schlüsselbild alle $gop" to play(it, gop = gop) }) { name, now ->
            val speed = name.substringAfter(' ').substringBefore(',').toDouble()
            // Ein Bezugsbild kostet 1,25 Bilder, und vorarbeiten kann er nur ein paar Bilder: Mehr als das ist in langen Gruppen nicht zu holen.
            now.worstUs < 10_000 && now.standUs <= gop * 20_000 + 500_000 && now.share > speed * speed
        }
    }

    /** Ohne entbehrliche Bilder fehlen je Bildgruppe nur so viele, wie der Decoder nicht schafft – kein Halt über die halbe Gruppe. */
    @Test
    fun aStreamWithoutSparePicturesToo() {
        check(listOf(0.97, 0.93, 0.9, 0.85, 0.7, 0.5).map { "$it" to play(it, intervalUs = 40_000, refs = 1, gop = 50, from = 100) }) { name, now ->
            val speed = name.toDouble()
            now.worstUs < 10_000 && now.standUs <= 2_100_000 && now.share > if (speed >= 0.9) speed * 0.95 else speed * speed * 0.8
        }
    }

    /**
     * Der eigene Decoder und der von Windows dürfen vorarbeiten: Dann ist fast jedes Bild zu sehen, das er schafft – auch bei 50 Bildern/s,
     * wo sechs fertige Bilder nur 120 ms reichen.
     */
    @Test
    fun aDecoderWithRoomWorksAhead() {
        val cases = listOf(20_000L, 40_000L).flatMap { interval -> listOf(0.9, 0.7, 0.5).map { Triple(it, interval, (2_000_000 / interval).toInt()) } }
        check(cases.map { (speed, interval, gop) ->
            val few = play(speed, interval, refs = 1, gop = gop, outputs = 6, from = 2 * gop)
            println("Decoder $speed, ${1_000_000 / interval} Bilder/s, nur sechs Plätze: $few")
            "$speed, ${1_000_000 / interval} Bilder/s" to play(speed, interval, refs = 1, gop = gop, outputs = 6, from = 2 * gop, roomy = true)
        }) { name, now -> now.worstUs < 10_000 && now.standUs < 2_000_000 && now.share > name.substringBefore(',').toDouble() * 0.85 }
    }

    /** Auch solange sein Tempo noch nicht gemessen ist, ist kein Bild hinter dem Ton zu sehen, und das elfte kommt nicht später als vorher. */
    @Test
    fun theFirstSecondIsInTimeToo() {
        check(listOf(1.0, 0.9, 0.8, 0.7, 0.6, 0.48, 0.3, 0.2).flatMap { speed -> listOf(20_000L to 2, 20_000L to 1, 40_000L to 2, 40_000L to 1).map { (interval, refs) ->
            "ab dem ersten Bild, Decoder $speed, ${1_000_000 / interval} Bilder/s, jedes $refs. mit Bezug" to
                (1L..20L).map { play(speed, interval, refs = refs, gop = 50, from = 0, frames = 400, seed = it) }.maxBy { it.worstUs }
        } }) { _, now -> now.worstUs < 10_000 }
    }

    /** Ein Hänger ist kein langsamer Decoder: nicht springen. Bis er aufgeholt ist, bleiben die späten Bilder weg. */
    @Test
    fun whoeverKeepsUpNeverJumps() {
        val cases = listOf(1, 2, 3).flatMap { refs ->
            // Ohne entbehrliche Bilder hilft unter Echtzeit nichts anderes als springen. Knapp darüber auch: Er bräuchte Sekunden.
            listOf(0.8, 0.9, 1.0, 1.05, 1.5, 3.0).filter { refs > 1 || it > 1.05 }.map { speed ->
                val runs = (1L..20L).map { play(speed, refs = refs, gop = 96, stallAt = 1_001, stallUs = 300_000, seed = it) }
                println("jedes $refs. mit Bezug, Decoder $speed: ${runs.sumOf { it.lateOnes }} späte Bilder in 20 Läufen, ${runs.count { it.jumps > 0 }}-mal gesprungen, längstens ${runs.maxOf { it.standUs } / 1000} ms")
                "jedes $refs. mit Bezug, Decoder $speed, einmal 300 ms Hänger" to runs
            }
        }
        // Ein Decoder unter Echtzeit holt 300 ms nicht in einer halben Sekunde auf: Dort steht das Bild etwas länger, statt neben dem Ton zu laufen.
        val bad = cases.filterNot { (name, runs) ->
            val slow = "Decoder 0." in name || "Decoder 1.0," in name
            // Ist unter Echtzeit das Schlüsselbild früher da als er mit dem Aufholen fertig, ist der Sprung der kürzere Weg.
            runs.all { (slow || it.jumps == 0) && it.lateOnes == 0 && it.standUs < if (slow) 1_600_000 else 550_000 }
        }
        assertTrue(bad.joinToString("\n") { (name, runs) -> "$name: ${runs.maxBy { it.worstUs }}; ${runs.maxBy { it.standUs }}" }, bad.isEmpty())
    }

    /**
     * Ein Decoder, der mitkommt, aber nur wenige Bilder vorlegen kann: Bei 60 Bildern/s sind drei fertige 50 ms, und 25 davon vergehen bis zum
     * Bildwechsel. Es darf trotzdem keins wegfallen.
     */
    @Test
    fun littleLeadIsNotALateDecoder() {
        val cases = listOf(16_667L to 3, 16_667L to 4, 16_667L to 5, 20_000L to 3, 20_000L to 4, 40_000L to 2, 40_000L to 3).flatMap { (interval, outputs) ->
            listOf(1.15, 1.5, 3.0).flatMap { speed -> listOf(0L, 25_000L).flatMap { screen -> listOf(0L, 80_000L).map { free ->
                "${1_000_000 / interval} Bilder/s, $outputs fertige, Decoder $speed, Schirm $screen, frei $free" to play(speed, interval, slots = 4, outputs = outputs, screenUs = screen, freeUs = free)
            } } }
        }
        // Der Ton stellt die Uhr nach dem Start neu; schneller abspielen; und der eigene Decoder wie der von Windows mit sechs fertigen Bildern.
        val more = listOf(16_667L, 20_000L, 40_000L).flatMap { interval -> listOf(1.15, 1.5, 3.0).flatMap { speed ->
            val name = "${1_000_000 / interval} Bilder/s, Decoder $speed"
            listOf(
                "$name, Uhr neu gestellt" to play(speed, interval, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0, oddAt = 30..32),
                "$name, Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, pace = 2f),
                "$name, mittendrin Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, pace = 2f, paceFrom = 1_000),
                "$name, eigener Decoder, mittendrin Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true, pace = 2f, paceFrom = 1_000),
                "$name, Tempo 1.05" to play(speed, interval, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0, pace = 1.05f),
                "$name, eigener Decoder" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true),
                "$name, jedes Bild mit Bezug" to play(speed, interval, refs = 1, slots = 4, outputs = 3, screenUs = 25_000, freeUs = 0),
                "$name, jedes dritte mit Bezug" to play(speed, interval, refs = 3, gop = 96, slots = 4, outputs = 4, screenUs = 25_000, freeUs = 0),
                "$name, eigener Decoder, jedes Bild mit Bezug" to play(speed, interval, refs = 1, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true),
                "$name, eigener Decoder, Tempo 2" to play(speed, interval, slots = 4, outputs = 6, screenUs = 25_000, freeUs = 0, roomy = true, pace = 2f),
            )
        } }
        check(cases + more) { _, now -> now.share > 0.995 && now.jumps == 0 && now.lateOnes == 0 }
    }

    /** Und ist so einer wirklich zu langsam, bleibt das Bild trotzdem beim Ton. */
    @Test
    fun aSlowDecoderWithLittleLeadStaysWithTheSound() {
        val cases = listOf(16_667L to 4, 20_000L to 3, 20_000L to 4, 20_000L to 6, 40_000L to 3).flatMap { (interval, outputs) ->
            listOf(0.97, 0.9, 0.8, 0.7, 0.5).map { speed ->
                "$speed, ${1_000_000 / interval} Bilder/s, $outputs fertige" to
                    play(speed, interval, gop = (2_000_000 / interval).toInt() / 2 * 2, slots = 4, outputs = outputs, screenUs = 25_000, freeUs = 0)
            }
        }
        // Reichen schon die Bezugsbilder über das hinaus, was er schafft (0.5), kann er mit so wenigen Puffern nach einem Sprung kaum vorarbeiten.
        check(cases) { name, now -> now.lateOnes == 0 && now.share > name.substringBefore(',').toDouble().let { if (it < 0.6) 0.12 else it - 0.13 } }
    }

    /** Kommt jedes Bild zu spät, ohne dass es am Decoder liegt, oder ist kein Schlüsselbild in Reichweite: zeigen, nicht stehen lassen. */
    @Test
    fun picturesThatStayLateAreShown() {
        val skip = LateSkip(Codec.H264.mime)
        val shown = (0 until 100).count { skip.show(it * 20_000L, 40_000, if (it == 0) 0 else 20_000, it * 20_000L, fed = true) }
        assertTrue("nur $shown von 100 gezeigt", shown >= 48)
        val starved = LateSkip(Codec.H264.mime)
        assertTrue((0 until 100).all { starved.show(it * 20_000L, 40_000, 20_000, it * 20_000L, fed = false) })
        // Schlüsselbilder nur alle 10 s: Springen hieße, sekundenlang nichts zu zeigen.
        val rare = play(0.7, intervalUs = 40_000, refs = 1, gop = 250, from = 260, frames = 2_000)
        println("Schlüsselbild alle 10 s, Decoder 0.7: $rare")
        assertTrue("$rare", rare.standUs <= 3_200_000 && rare.worstUs < 3_000_000 && rare.share > 0.45)
    }

    /** Springt die Zeit im Strom oder wird neu verbunden, während bis zu einem Schlüsselbild ausgelassen wird, geht es beim nächsten weiter. */
    @Test
    fun aJumpEndsWhenTheStreamGoesOnElsewhere() {
        for (backUs in longArrayOf(500_000, 60_000_000)) {
            val skip = LateSkip("")
            var now = 0L
            var pts = 100_000_000L
            val inside = ArrayDeque<Long>()
            // Ein Decoder mit halbem Tempo, jedes Bild wird gebraucht: Er muss springen.
            while (!skip.jumping) {
                assertTrue("springt nie", pts < 160_000_000L)
                val key = pts % 2_000_000L == 0L
                if (!skip.skip(pts, ByteArray(8), key, FieldPairs.Part.WHOLE, !key, 100_000_000L + now, now, 1f)) {
                    inside.addLast(pts)
                    if (inside.size > 4) {
                        now += 80_000
                        skip.keeper.out(inside.removeFirst(), now, waiting = false)
                    }
                }
                pts += 40_000
            }
            skip.reset()
            val key = pts - pts % 40_000 - backUs
            assertTrue(skip.skip(key - 40_000, ByteArray(8), false, FieldPairs.Part.WHOLE, false, 0, now, 1f))
            assertFalse("$backUs", skip.skip(key, ByteArray(8), true, FieldPairs.Part.WHOLE, false, 0, now, 1f))
            assertFalse(skip.jumping)
            assertFalse("altes Ziel gilt noch", skip.replaced(key + 40_000))
        }
    }

    /**
     * Filme haben oft nur alle 10 s ein Schlüsselbild. Nach einem Hänger galt deshalb „keins in Reichweite“, und alle Bilder waren zu spät zu sehen,
     * bis er aufgeholt hatte – obwohl das keine Sekunde dauert.
     */
    @Test
    fun aHiccupInAFilmWithRareKeyframes() {
        check(listOf(1, 2, 3).flatMap { refs -> listOf(1.0, 1.2, 1.5, 3.0).filter { refs > 1 || it > 1.2 }.map { speed ->
            "Schlüsselbild alle 10 s, jedes $refs. mit Bezug, Decoder $speed, einmal 300 ms Hänger" to (1L..20L).map {
                play(speed, intervalUs = 40_000, refs = refs, gop = 252, frames = 1_200, stallAt = 601, stallUs = 300_000, seed = it)
            }.maxBy { it.worstUs }
        } }) { _, now -> now.lateOnes == 0 && now.standUs < 1_100_000 && now.share > 0.9 }
    }

    /** Ein Sender geht auf: Im Vorrat liegt noch kein zweites Schlüsselbild, und wie weit es weg ist, weiß niemand. */
    @Test
    fun aChannelWithoutTheNextKeyframeYet() {
        check(listOf(1.0, 0.9, 0.7, 0.6, 0.48, 0.3).flatMap { speed -> listOf(20_000L to 2, 20_000L to 1, 40_000L to 2, 40_000L to 1).map { (interval, refs) ->
            "Sender, Decoder $speed, ${1_000_000 / interval} Bilder/s, jedes $refs. mit Bezug" to (1L..20L).map {
                play(speed, interval, refs = refs, gop = 50, from = 0, frames = 400, aheadUs = 800_000, seed = it)
            }.maxBy { it.worstUs }
        } }) { _, now -> now.worstUs < 10_000 }
    }

    /** Nicht nur in einem Lauf: Kein einziges Bild ist mehr als 10 ms hinter dem Ton zu sehen, auch nicht kurz nach dem Start. */
    @Test
    fun noSinglePictureIsLate() {
        check(listOf(0.97, 0.93, 0.9, 0.85, 0.7).flatMap { speed -> listOf(Triple(40_000L, 1, 50), Triple(20_000L, 1, 50), Triple(20_000L, 2, 100)).map { (interval, refs, gop) ->
            "$speed, ${1_000_000 / interval} Bilder/s, jedes $refs. mit Bezug" to
                (1L..30L).map { play(speed, intervalUs = interval, refs = refs, gop = gop, from = 100, frames = 1_500, seed = it) }.maxBy { it.worstUs }
        } }) { _, now -> now.worstUs < 10_000 }
    }

    /**
     * Ein Sender geht auf, und der Decoder schafft ihn nur halb: Das Bild steht höchstens bis zum nächsten Schlüsselbild, nicht bis zum übernächsten.
     * Gerätetest 31.12., Decoder 47 %, elf Bilder auf Vorrat in ihm: 2,8 s statt 1,2 s bis zum elften Bild.
     */
    @Test
    fun openingAChannelReachesTheNextKeyframe() {
        for (speed in listOf(0.42, 0.45, 0.47)) for (flushUs in listOf(0L, 40_000L)) {
            fun eleventh(brake: Boolean, empties: Boolean) = (1L..30L).map {
                play(speed, gop = 50, from = 0, slots = 11, outputs = 4, frames = 400, seed = it, brake = brake, empties = empties, flushUs = flushUs).elevenUs / 1000
            }.sorted()
            val before = eleventh(brake = false, empties = false)
            val now = eleventh(brake = true, empties = true)
            println("Decoder $speed, Leeren dauert ${flushUs / 1000} ms, elftes Bild: ohne Bremse und Wegwerfen nach ${before[15]} bis ${before.last()} ms, mit nach ${now[15]} bis ${now.last()} ms")
            assertTrue("es geht auch ohne: Der Test prüft nichts", before.last() > 1_900)
            assertTrue("Decoder $speed: $now", now.last() < 1_400)
        }
    }

    /**
     * Der Sender aus dem Rundgang vom 01.01. (1080p50, Schlüsselbild jede Sekunde, elf Bilder auf Vorrat im Decoder): Bei 62 % Tempo waren 74 Bilder in 5 s
     * zu sehen, obwohl allein die Bezugsbilder 125 sind und er sie gerade schafft. Verlangt sind wie dort 60 % dessen, was der Decoder kann.
     */
    @Test
    fun aFastChannelShowsWhatTheDecoderManages() {
        for (speed in listOf(0.62, 0.7, 0.8, 0.9)) {
            fun all(from: Int, frames: Int) = (1L..40L).map { play(speed, gop = 50, from = from, frames = frames, slots = 11, outputs = 4, seed = it, aheadUs = 3_000_000, screenUs = 30_000, freeUs = 50_000) }
            val opening = all(0, 300)
            val later = all(150, 1_200)
            val name = "Decoder $speed: beim Öffnen im Mittel ${opening.sumOf { it.shown } / 40} von 250, später ${later.sumOf { it.shown } / 40} von ${later[0].of}, Halt höchstens ${later.maxOf { it.standUs } / 1000} ms"
            println(name)
            assertTrue(name, opening.sumOf { it.shown } / 40 >= 250 * speed * 0.6 && later.sumOf { it.shown } / 40 >= later[0].of * speed * 0.7)
            assertTrue("$name: zu späte Bilder", (opening + later).all { it.lateOnes == 0 })
        }
    }

    /**
     * Wie im Film auf GitHub: Auch auf das mittlere B-Bild bezieht sich eins, die Bilder kommen also paarweise heraus. Dazu der Decoder des Testgeräts: Er hat nur
     * einen Ausgabepuffer, den er hergibt, und arbeitet erst weiter, wenn er ihn zurückhat. Nach jedem Sprung war das Schlüsselbild bis zu 800 ms vor seiner Zeit
     * fertig, die App hielt es zurück, und er stand: Am 01.01. waren es 35 von 250 Bildern. Wartet es auf der Bildfläche, arbeitet er weiter ([EarlyHandover]).
     * Gezeigt werden muss wie im Gerätetest das meiste dessen, was er schafft – auch das stimmt nur, wenn ein Paar als zwei Bilder zählt: Sonst bleiben von
     * 49 ms je Bezugsbild 12 übrig, der Decoder gilt als schnell genug, und das Bild steht bis zu 1,8 s.
     */
    @Test
    fun aSlowDecoderIsNeverHeldUp() {
        val bad = ArrayList<String>()
        for (speed in listOf(0.33, 0.4, 0.45, 0.5, 0.55, 0.6, 0.65, 0.7, 0.8, 0.9)) {
            fun shown(outputs: Int, surface: Int, early: Boolean, share: Double): Int {
                val runs = (1L..30L).map { play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = outputs, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = film, surface = surface, early = early) }
                val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
                val name = "Decoder $speed, $outputs Ausgabepuffer, $surface auf der Bildfläche${if (early) "" else ", zurückgehalten"}: $shown von 250, Halt höchstens ${runs.maxOf { it.standUs } / 1000} ms"
                println(name)
                if (runs.any { it.lateOnes > 0 }) bad += "$name, zu späte Bilder"
                if (early && (shown < 250 * speed * share || runs.maxOf { it.standUs } > 1_100_000)) bad += name
                return shown
            }
            val kept = shown(outputs = 1, surface = 6, early = false, share = 0.0)
            val now = shown(outputs = 1, surface = 6, early = true, share = 0.6)
            shown(outputs = 4, surface = 6, early = true, share = 0.6)
            // Fasst die Bildfläche nur vier, kann er weniger vorarbeiten.
            shown(outputs = 1, surface = 4, early = true, share = 0.4)
            shown(outputs = 4, surface = 4, early = true, share = 0.6)
            if (speed <= 0.6 && now < 2 * kept) bad += "Decoder $speed: $now statt $kept"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Und wie der Decoder des Testgeräts wirklich: Was für die Reihenfolge noch warten muss, gibt er erst heraus, wenn das nächste fertig ist. Mit dem war er längst
     * fertig, und die Zeit davor ging verloren: Von 29 ms je Bild blieben 14, er galt als doppelt so schnell wie nötig, und 47 von 171 fertigen Bildern kamen
     * zu spät (Gerätetest 01.01., Aufnahme nachgerechnet).
     */
    @Test
    fun aDecoderThatKeepsTheOrderIsNotFaster() {
        val bad = ArrayList<String>()
        for ((stream, reorder) in listOf(film to 2, null to 1)) for (speed in listOf(0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.1, 1.5)) {
            val runs = (1L..30L).map { play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 4, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = 4, reorder = reorder) }
            val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
            val late = runs.sumOf { it.lateOnes }
            val name = "Decoder $speed, hält $reorder zurück, Bilder ${if (stream == null) "einzeln" else "paarweise"}: $shown von 250, $late zu spät, Halt höchstens ${runs.maxOf { it.standUs } / 1000} ms"
            println(name)
            // Ein Schlüsselbild gibt er erst heraus, wenn [reorder] weitere fertig sind: So viel länger steht das Bild nach einem Sprung.
            val stand = 1_100_000 + (reorder * 20_000 * 1.25 / speed).toLong()
            if (late > 0 || shown < 250 * minOf(speed, 1.0) * (if (speed > 1) 0.98 else if (speed < 0.7) 0.7 else 0.8) || runs.maxOf { it.standUs } > stand) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Die Bildfläche des Testgeräts fasst vier Bilder, mehr Puffer hat sein Decoder nicht. Nach jedem Sprung waren sie sofort voll, und er stand 300 bis 450 ms in
     * jeder Sekunde (Gerätetest 01.01., 37 von 250 Bildern). Arbeitet er weiter und lässt dafür ein paar frühe aus, sind mehr Bilder zu sehen, und keins zu spät.
     */
    @Test
    fun aFullScreenDoesNotStopTheDecoder() {
        val bad = ArrayList<String>()
        for ((what, stream) in listOf("Film" to film, "Gerätetest" to deviceTest)) for (places in listOf(4, 6)) for ((screen, latchUs, worksOn) in listOf(
            Triple("Platz frei, wenn es zu sehen ist", 0L, false), Triple("30 ms früher", 30_000L, false), Triple("30 ms früher, und er rechnet weiter", 30_000L, true))) {
            // So viele sind es mindestens, auch im ungünstigsten Fall. Der Film lässt sich leichter kürzen.
            val leasts = if (stream === film) listOf(35, 51, 61, 90, 118, 159, 191, 248, 248) else listOf(28, 41, 53, 66, 84, 119, 150, 248, 248)
            for ((speed, least) in listOf(0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.1, 1.5).zip(leasts)) {
                fun runs(passing: Boolean) = (1L..30L).map {
                    play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = places - 1, reorder = 2,
                        passing = passing, latchUs = latchUs, worksOn = worksOn)
                }
                fun shown(runs: List<Result>) = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
                val before = shown(runs(false))
                val runs = runs(true)
                val now = shown(runs)
                val name = "$what, $places Plätze, $screen, Decoder $speed: $now statt $before von 250, ${runs.sumOf { it.lateOnes }} zu spät, Halt höchstens ${runs.maxOf { it.standUs } / 1000} ms"
                println(name)
                if (runs.any { it.lateOnes > 0 } || now < before * 0.95 || now < least || runs.maxOf { it.standUs } > 1_100_000) bad += name
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Auf dem Testgerät stockt der Decoder alle paar Bilder um 60 bis 120 ms und holt es gleich wieder auf. Nach jedem Stocken sah der Rest der Bildgruppe zu spät aus, und
     * das Bild sprang bis zu 0,96 s weit zum nächsten Schlüsselbild, obwohl die Bilder davor noch 50 bis 120 ms vor ihrer Zeit fertig wurden. Dort waren alle Plätze
     * gleich wieder voll, und er stand (Gerätetest 01.01.: 53 von 250 Bildern).
     */
    @Test
    fun aStumblingDecoderGoesOn() {
        val bad = ArrayList<String>()
        // So viele sind es mindestens, auch im ungünstigsten Fall. Was fehlt, liegt an den vier Plätzen: Stockt er 120 ms und es warten nur Bilder für 80, kommen welche zu spät.
        for ((what, stream, leasts) in listOf(Triple("Film", film, listOf(56, 69, 88, 107, 132, 141, 178, 198, 204)), Triple("Gerätetest", deviceTest, listOf(46, 56, 71, 88, 110, 131, 178, 198, 204)))) {
            for ((screen, latchUs, worksOn) in listOf(Triple("B", 30_000L, false), Triple("C", 30_000L, true))) for ((speed, least) in listOf(0.42, 0.5, 0.6, 0.7, 0.8, 0.9, 1.1, 1.3, 1.6).zip(leasts)) {
                val runs = (1L..30L).map {
                    play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = 3, reorder = 2,
                        latchUs = latchUs, worksOn = worksOn, stumbles = 20)
                }
                val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
                val stands = runs.map { it.standUs / 1000 }
                val name = "$what, $screen, Decoder $speed: $shown von 250, ${runs.sumOf { it.lateOnes }} zu spät, steht im Mittel bis ${stands.average().toInt()}, höchstens ${stands.max()} ms"
                println(name)
                if (runs.any { it.lateOnes > 0 } || shown < least) bad += name
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Ein Decoder, der bei jedem zwanzigsten Bild 0,15 bis 0,3 s stockt, braucht deshalb nicht mehr Bilder auf Vorrat. Die App glaubte das und gab ihm mit jedem Stocken
     * eins mehr, von fünf bis neun. Bei jedem Sprung kamen die alle zu spät heraus (Gerätetest 01.01., 59 von 100 verlangten Bildern).
     */
    @Test
    fun stumblingIsNoReasonForMorePicturesInside() {
        val bad = ArrayList<String>()
        for ((stream, speed, least) in listOf(Triple(film, 1.05, 300), Triple(film, 0.83, 268), Triple(film, 0.735, 232), Triple(deviceTest, 1.05, 287), Triple(deviceTest, 0.83, 255), Triple(deviceTest, 0.735, 203))) {
            val runs = (1L..40L).map {
                play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = 3, reorder = 2,
                    latchUs = 30_000, worksOn = true, stumbles = 20, stumbleUs = 150_000, showUs = if (speed < 0.8) 16_000 else 10_500, flushUs = 30_000, meanwhile = true)
            }
            val shown = runs.sumOf { it.shown } * 1_000 / runs.sumOf { it.of }
            if (shown < least) bad += "${if (stream === film) "Film" else "Gerätetest"} $speed: $shown von 1000 Bildern statt $least"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Ein Bild macht er auch ohne freien Platz noch fertig. Rechnet die App damit, holt sie sich an jedem Schlüsselbild genug Vorlauf: zusammen 1013 statt 987. */
    @Test
    fun thePictureHeWorksOnCountsToo() {
        val shown = listOf(0.55 to 10_000L, 0.6 to 10_000L, 0.8 to 16_000L).map { (speed, showUs) ->
            val runs = (1L..40L).map {
                play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = film, surface = 3, reorder = 2,
                    latchUs = 30_000, worksOn = true, showUs = showUs, flushUs = 30_000, meanwhile = true)
            }
            runs.sumOf { it.shown } * 1_000 / runs.sumOf { it.of }
        }
        assertTrue("$shown von je 1000 Bildern, zusammen ${shown.sum()} statt 1005", shown.sum() >= 1_005)
    }

    /**
     * Nach einer schweren Szene schafft der Decoder wieder alles: Dann sind auch alle Bilder wieder da. Vorher fiel bis zum Ende des Films jedes zweite bis achte weg. Was er
     * in der Szene brauchte, galt weiter, und weil immer so viel wegfiel wie nötig, stand er zwar, aber die Abstände zwischen den Bildern wurden nie kürzer.
     */
    @Test
    fun afterAHardSceneAllPicturesAreBack() {
        val bad = ArrayList<String>()
        fun check(name: String, least: Double = 0.99, one: (Long) -> Result) {
            val runs = (1L..20L).map(one)
            val share = runs.sumOf { it.share } / runs.size
            val line = "$name: ${"%.1f".format(share * 100)} % gezeigt, mindestens ${"%.1f".format(runs.minOf { it.share } * 100)} %, ${runs.sumOf { it.lateOnes }} zu spät"
            println(line)
            if (share < least || runs.any { it.lateOnes > 0 }) bad += line
        }
        for ((what, stream) in listOf("Film" to film, "Gerätetest" to deviceTest)) for (hard in listOf(0.7, 0.5, 0.3)) for (speed in listOf(1.1, 1.3, 2.0)) for (places in listOf(4, 6)) {
            for ((screen, latchUs, worksOn) in listOf(Triple("A", 0L, false), Triple("B", 30_000L, false), Triple("C", 30_000L, true))) {
                check("$what, $places Plätze, $screen, Decoder $hard, dann $speed") {
                    play(speed, gop = 50, from = 1_100, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = places - 1, reorder = 2,
                        latchUs = latchUs, worksOn = worksOn, hard = 200..500, hardBy = speed / hard)
                }
            }
        }
        // Und ganz ohne Bildfläche, mit nur zwei Ausgabepuffern.
        for (speed in listOf(1.15, 1.3, 2.0)) for (outputs in 2..4) check("$outputs fertige, 25 Bilder/s, Decoder 0.7, dann $speed") {
            play(speed, 40_000, slots = 4, outputs = outputs, screenUs = 25_000, freeUs = 0, seed = it, from = 1_000, hard = 500..800, hardBy = speed / 0.7)
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Eine schwere Szene beginnt mitten in der Bildgruppe, und der Decoder fällt von 110 % und mehr auf einen Bruchteil. Der Durchschnitt über 48 Bilder merkte das erst nach gut
     * einer Sekunde. Bis dahin gingen noch alle Bilder hinein und kamen zu spät, das nächste Schlüsselbild wurde knapp verpasst, und das Bild stand im Mittel 1,6 s.
     */
    @Test
    fun aHardSceneHoldsThePictureOnlyBriefly() {
        val bad = ArrayList<String>()
        // Ein Schlüsselbild kommt jede Sekunde. Schafft er auch ohne alles Entbehrliche nicht genug, steht das Bild bis zum nächsten, aber nicht noch eins länger.
        for ((speed, hard) in listOf(1.1 to 0.7, 1.1 to 0.5, 1.5 to 0.7, 1.5 to 0.4, 2.0 to 0.5, 3.0 to 0.9)) {
            for ((what, stream) in listOf("Film" to film, "Gerätetest" to deviceTest)) for (places in listOf(4, 6)) for ((screen, latchUs, worksOn) in listOf(Triple("A", 0L, false), Triple("B", 30_000L, false), Triple("C", 30_000L, true))) {
                val runs = (1..30).map {
                    play(speed, gop = 50, from = 190, frames = 400, slots = 11, outputs = 1, seed = it.toLong(), aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = places - 1, reorder = 2,
                        latchUs = latchUs, worksOn = worksOn, hard = 200 + it..400, hardBy = speed / hard)
                }
                val stands = runs.map { it.standUs / 1000 }
                val line = "$what, $places Plätze, $screen, Decoder $speed, dann $hard: steht ${stands.average().toInt()} ms, höchstens ${stands.max()} ms, ${stands.count { it > 1_100 }} von 30 über 1,1 s, ${runs.sumOf { it.lateOnes }} zu spät"
                println(line)
                if (stands.average() > 950 || stands.count { it > 1_100 } > 6 || runs.any { it.lateOnes > 0 }) bad += line
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Ein Decoder mit [threads] wie der eigene und der von Windows, ein Schlüsselbild je Sekunde, gewertet ab dem ersten Bild. */
    private fun threaded(threads: Int, speed: Double, interval: Long, refs: Int, coldStart: Int = 1, gop: Int = (1_000_000 / interval).toInt() / 2 * 2, runs: Long = 20, seamless: Boolean = true) = (1L..runs).map {
        play(speed, interval, refs = refs, gop = gop, from = 0, slots = threads, outputs = 6, frames = 500, seed = it, roomy = true, depth = threads, parallel = threads,
            flushUs = 20_000, coldStart = coldStart, seamless = seamless)
    }

    /**
     * Ein Rechner mit 4 bis 16 Threads: Jeder arbeitet an einem eigenen Bild, das dauert dann so viel Mal länger, und gleich mehrere werden auf einmal fertig.
     * Bis 0.80.5 galt der Abstand zum vorigen als Arbeitszeit. Nach dem Öffnen und nach jedem Sprung kamen die Bilder deshalb bis zu 2 s zu spät.
     */
    @Test
    fun manyThreadsStayWithTheSoundToo() {
        val bad = ArrayList<String>()
        for (seamless in listOf(true, false)) for (threads in listOf(4, 8, 16)) for (speed in listOf(0.3, 0.38, 0.5, 0.65, 0.8, 0.95)) for ((interval, refs) in listOf(20_000L to 2, 40_000L to 1)) {
            // Mit nur 20 schwankt der Anteil um ein, zwei Prozent, je nachdem, wie schwer die einzelnen Bilder gerade sind.
            val runs = threaded(threads, speed, interval, refs, runs = 200, seamless = seamless)
            val pictureMs = (threads * interval / speed / 1_000).toLong()
            val shown = runs.sumOf { it.shown }.toDouble() / runs.sumOf { it.of }
            val name = "$threads Threads, ${if (seamless) "nahtlos" else "leert sich"}, Decoder $speed, ${1_000_000 / interval} Bilder/s, ein Bild dauert $pictureMs ms: ${"%.1f".format(shown * 100)} % gezeigt, " +
                "${runs.sumOf { it.lateOnes }} späte, Halt höchstens ${runs.maxOf { it.standUs } / 1000} ms"
            println(name)
            // Dauert ein einziges über eine Sekunde, steht das Bild mitunter drei, und dann ist ein spätes besser als keins ([KeyTarget.MAX_WAIT_US]).
            val late = pictureMs < 1_000 && runs.any { it.lateOnes > 0 }
            // Leert er sich vor jedem Schlüsselbild, steht er solange: Mit 16 Threads sind das fast alle Bilder einer Gruppe, gezeigt werden dann im Mittel 18,6 %
            // statt der 19 %. Das betrifft nur H.264 ohne IDR, und dafür ist kein Rechner mit 16 Threads so langsam.
            val share = seamless || threads < 16
            if (late || runs.maxOf { it.standUs } > (2 * pictureMs + 2_000) * 1000 || share && shown < speed * if (pictureMs < 1_000) 0.5 else 0.3) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Die ersten Bilder dauern dreimal so lange (Speicher, Threads anlegen). Wer danach mitkommt, darf beim Öffnen nicht als zu langsam gelten und springen. */
    @Test
    fun aColdStartIsNotASlowDecoder() {
        for (threads in listOf(4, 8, 16)) for (speed in listOf(1.5, 2.0, 3.0)) for ((interval, refs) in listOf(20_000L to 2, 20_000L to 1, 40_000L to 1)) {
            val runs = threaded(threads, speed, interval, refs, coldStart = 3, gop = (4_000_000 / interval).toInt())
            val name = "$threads Threads, Decoder $speed, ${1_000_000 / interval} Bilder/s, jedes $refs. mit Bezug: " +
                "${runs.count { it.jumps > 0 }} von 20 gesprungen, mindestens ${runs.minOf { it.shown }} von ${runs[0].of} gezeigt, ${runs.sumOf { it.lateOnes }} späte"
            println(name)
            assertTrue(name, runs.all { it.jumps == 0 && it.lateOnes == 0 })
        }
    }

    /** Auch wo das Leeren dauert, ist hinterher kein Bild zu spät: Das Schlüsselbild wird danach gewählt. */
    @Test
    fun emptyingADecoderTakesTime() {
        check(listOf(0.9, 0.7, 0.6, 0.48, 0.3).flatMap { speed -> listOf(20_000L to 2, 40_000L to 1).flatMap { (interval, refs) -> listOf(true, false).map { brake ->
            "Leeren dauert 60 ms, Decoder $speed, ${1_000_000 / interval} Bilder/s, ${if (brake) "des Geräts" else "eigener"}" to (1L..20L).map {
                play(speed, interval, refs = refs, gop = 50, from = 0, frames = 600, slots = 11, roomy = !brake, brake = brake, flushUs = 60_000, seed = it)
            }.maxBy { it.worstUs }
        } } }) { _, now -> now.worstUs < 10_000 }
    }

    /** Die Bremse trifft nur, wer nicht nachkommt – auch nicht die, die erst mit neun Bildern etwas herausgeben oder an neun zugleich arbeiten. */
    @Test
    fun theBrakeHarmsNobody() {
        val bad = ArrayList<String>()
        for (depth in listOf(1, 5, 9)) for (parallel in listOf(1, 9)) for (speed in listOf(0.5, 0.7, 0.8, 0.95, 1.1, 1.5, 3.0)) {
            fun all(brake: Boolean) = (1L..10L).map { play(speed, gop = 50, from = 0, slots = 11, outputs = 4, frames = 1_200, seed = it, brake = brake, depth = depth, parallel = parallel) }
            fun share(results: List<Result>) = results.sumOf { it.shown }.toDouble() / results.sumOf { it.of }
            val before = all(false)
            val now = all(true)
            val name = "Decoder $speed, gibt ab $depth heraus, arbeitet an $parallel zugleich: ${"%.3f".format(share(now))} statt ${"%.3f".format(share(before))} der Bilder"
            println(name)
            if (share(now) <= share(before) - if (speed < 0.9) 0.05 else 0.005) bad += name
            if (speed > 0.9 && now.maxOf { it.standUs } > before.maxOf { it.standUs } + 20_000) bad += "$name, Halt ${now.maxOf { it.standUs }}"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Gerade geöffnet, und der Decoder arbeitet erst weiter, wenn die App ihm das fertige Bild abnimmt: Er liegt nur ein Bild voraus, wenn der Ton beginnt. Ohne die
     * Stille davor ([PictureLead]) kam die erste Sekunde fast ganz zu spät (Gerätetest 01.01.: 3 von 50 Bildern).
     *
     * Mit fest 150 ms reichte es danach noch immer nicht: Die ersten drei, vier Bilder nach dem Loslassen kosten 60 bis 400 ms, erst dann sind es 10 bis 25, auch wenn
     * der Decoder vorher eine halbe Sekunde stand (sechs Läufe vom 01.01., nötig wären 177 bis 553 ms gewesen).
     */
    @Test
    fun theFirstSecondRunsToo() {
        val bad = ArrayList<String>()
        for ((start, cold) in listOf("warm" to emptyList(), "bild1" to listOf(57, 95, 85), "bild2" to listOf(130, 136, 20), "bild2, Runde 2" to listOf(112, 96, 130), "bild3" to listOf(278, 414, 119)))
            for ((what, stream) in listOf("Film" to film, "Gerätetest" to deviceTest)) for ((speed, least) in listOf(0.2 to 3, 0.3 to 4, 0.5 to 7, 0.7 to 14, 0.9 to 44, 1.05 to 48, 1.2 to 49, 1.6 to 49)) {
                fun runs(runUpUs: Long, lengthens: Boolean) = (1L..30L).map {
                    play(speed, gop = 50, from = 0, frames = 100, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = 3, reorder = 2,
                        latchUs = 30_000, worksOn = true, runUpUs = runUpUs, lengthens = lengthens, coldUs = cold.map { it * 1_000L }, usual = speed)
                }
                fun List<Result>.mean() = sumOf { it.shown } / size
                val fixed = runs(PictureLead.RUN_UP_US, lengthens = false).mean()
                val now = runs(PictureLead.RUN_UP_US, lengthens = true)
                val late = now.sumOf { it.lateOnes }
                val name = "$start, $what, Decoder $speed: ${now.mean()} von 50 in der ersten Sekunde, mit fester Stille $fixed, $late zu spät, still ${now.sumOf { it.silentUs } / now.size / 1000} ms " +
                    "(höchstens ${now.maxOf { it.silentUs } / 1000}), davor zu sehen ${now.maxOf { it.ahead }}"
                println(name)
                if (now.mean() < least || late > 0) bad += name
            }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Genau wenn der erste Ton kommt, steht der Decoder 90 bis 170 ms still (drei Läufe vom 01.01. mit Mitschrift): Mit 80 ms Vorlauf waren danach alle Bilder zu spät, bis
     * er eine ganze Bildgruppe weiter wieder anfing, zu sehen waren 6 bis 10 von 50. Verlangt ist dasselbe wie auf dem Gerät: 60 % von dem, was sein Tempo hergibt.
     */
    @Test
    fun aStumbleWithTheFirstSoundDoesNotCostTheFirstSecond() {
        val bad = ArrayList<String>()
        for ((start, cold) in listOf("warm" to emptyList(), "bild1" to listOf(57, 95, 85), "bild2" to listOf(130, 136, 20)))
            for (stallUs in listOf(0L, 90_000L, 150_000L)) for (speed in listOf(0.5, 0.62, 0.7, 0.8, 0.9, 1.05, 1.2, 1.6)) {
                val runs = (1L..30L).map {
                    play(speed, gop = 50, from = 0, frames = 100, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = deviceTest, surface = 4, reorder = 2,
                        latchUs = 30_000, worksOn = true, runUpUs = PictureLead.RUN_UP_US, lengthens = true, coldUs = cold.map { it * 1_000L }, stallAt = if (stallUs > 0) 8 else -1, stallUs = stallUs)
                }
                val shown = runs.sumOf { it.shown } / runs.size
                val silentMs = runs.sumOf { it.silentUs } / runs.size / 1000
                val name = "$start, Decoder $speed, steht ${stallUs / 1000} ms: $shown von 50 in der ersten Sekunde, still $silentMs ms"
                println(name)
                // Ein schneller, der schon in Gang ist, beginnt so früh wie bisher.
                if (shown < 50 * minOf(speed, 1.0) * 0.6 || cold.isEmpty() && speed >= 1.2 && silentMs > 240) bad += name
            }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Die erste Sekunde, wie sie auf dem gebremsten Testgerät wirklich abläuft: seine Bildfolge, seine Anlaufzeiten, seine Streuung. Mit dem Stand davor kamen hier auf bild1 15 bis 33,
     * auf bild2 11 bis 25 und auf bild3 5 bis 17 von 50 Bildern, auf dem Gerät 11 bis 26, 7 bis 16 und 3 bis 14. Verlangt ist dasselbe wie dort (SlowPictureTest): 60 % von dem, was sein Tempo
     * hergibt. Ein schneller mit demselben schweren Anfang verliert dabei beim allerersten Mal ein paar Bilder, danach kennt die App ihn ([LeadKeeper.usualCostUs]).
     */
    @Test
    fun theFirstSecondRunsWithTheMeasuredStarts() {
        val bad = ArrayList<String>()
        for (known in listOf(false, true)) for ((device, speed) in listOf("bild1" to 0.72, "bild2" to 0.68, "bild3" to 0.57, "bild1" to 0.85, "bild1" to 1.0, "bild1" to 1.5)) {
            // Jeder Lauf streut anders: Mit denselben Folgen für alle Anläufe zählte eine ungünstige so oft, wie es Anläufe sind.
            val runs = starts.getValue(device).flatMapIndexed { at, gaps -> (1L..30L).map { it + 30 * at }.map { seed ->
                // Was über das gewöhnliche Tempo hinausgeht, kostet der Anfang.
                play(speed, gop = 50, from = 0, frames = 100, slots = 11, outputs = 1, seed = seed, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = 4, reorder = 2,
                    latchUs = 30_000, worksOn = seed % 2 == 0L, runUpUs = PictureLead.RUN_UP_US, lengthens = true, coldUs = gaps.map { it * 1_000L },
                    asMeasured = true, meanwhile = true, flushUs = 20_000, usual = speed.takeIf { known })
            } }
            val least = (50 * minOf(speed, 1.0) * 0.6).toInt()
            val mean = runs.sumOf { it.shown } / runs.size
            val few = runs.count { it.shown < least }
            val name = "$device, Tempo $speed, ${if (known) "schon bekannt" else "zum ersten Mal"}: $mean von 50 in der ersten Sekunde (${runs.minOf { it.shown }} bis ${runs.maxOf { it.shown }}), verlangt $least, $few von ${runs.size} darunter, " +
                "${runs.sumOf { it.lateOnes }} zu spät, still ${runs.sumOf { it.silentUs } / runs.size / 1000} ms (höchstens ${runs.maxOf { it.silentUs } / 1000})"
            println(name)
            if (mean < 50 * minOf(speed, 1.0) * (if (known && speed > 1) 0.96 else 0.8) || few * 200 > runs.size || runs.any { it.lateOnes > 0 }) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Dasselbe mit der Bildfläche, wie sie sich auf dem Testgerät zeigte (36 Anläufe vom 01.01.): Ein Platz wird erst frei, wenn das Bild zu sehen ist, und ohne freien rechnet er
     * nicht weiter. Kennt die App das Tempo des Decoders schon vom Sender davor, müssen es auch so genug Bilder sein ([LeadKeeper.usualCostUs]).
     */
    @Test
    fun aDecoderKnownToBeSlowGetsOnlyWhatItNeeds() {
        val bad = ArrayList<String>()
        for ((device, speed) in listOf("bild1" to 0.72, "bild2" to 0.68, "bild3" to 0.57)) {
            val shown = starts.getValue(device).flatMapIndexed { at, gaps -> (1L..30L).map { seed ->
                val cold = gaps.map { it * 1_000L }
                play(speed, gop = 50, from = 0, frames = 100, slots = 11, outputs = 1, seed = seed + 30 * at, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = 3, reorder = 2,
                    latchUs = 5_000, worksOn = false, runUpUs = PictureLead.RUN_UP_US, lengthens = true, coldUs = cold, firstUs = cold[0] * 3 / 2,
                    asMeasured = true, meanwhile = true, flushUs = 20_000, usual = speed).shown
            } }
            val least = (50 * speed * 0.6).toInt()
            val name = "$device, Tempo $speed: ${shown.average().toInt()} von 50 in der ersten Sekunde (${shown.min()} bis ${shown.max()}), verlangt $least, ${shown.count { it < least }} von ${shown.size} darunter"
            println(name)
            if (shown.count { it < least } * 200 > shown.size) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Nach dem Öffnen weiß die App nicht, wie viele fertige Bilder warten können. Das Bild sprang zu weit, und der Decoder stand zweimal eine halbe Sekunde: 67 von 250 Bildern
     * in den ersten fünf Sekunden (Rundgang 02.01.). Merkt sie es sich vom Sender davor ([UsualPlaces]), sind es mehr, und das Bild steht kürzer. Auch wenn es nicht mehr stimmt,
     * sind es nicht weniger.
     */
    @Test
    fun aDecoderKnownFromBeforeShowsMoreAfterOpening() {
        val bad = ArrayList<String>()
        // So viele waren es mit 50 bis 70 % zusammen, bevor auch das Tempo vom Sender davor mitzählte; ohne die gemerkten Plätze 428, 458, 474 und 482.
        for ((kind, least) in listOf((false to 4) to 451, (false to 6) to 507, (true to 4) to 474, (true to 6) to 499)) {
            val (worksOn, places) = kind
            var unknownShown = 0.0; var knownShown = 0.0; var unknownStand = 0L; var knownStand = 0L
            for ((device, speeds) in listOf("bild1" to listOf(0.72, 0.9, 1.1), "bild2" to listOf(0.55, 0.68, 0.8), "bild3" to listOf(0.45, 0.5, 0.57))) for (speed in speeds) {
                fun of(known: EarlyHandover.Places?) = starts.getValue(device).flatMapIndexed { at, gaps -> (1L..5L).map { seed ->
                    val cold = gaps.map { it * 1_000L }
                    play(speed, gop = 50, from = 50, frames = 350, slots = 11, outputs = 1, seed = seed + 30 * at, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = places - 1, reorder = 2,
                        latchUs = 5_000, worksOn = worksOn, runUpUs = PictureLead.RUN_UP_US, lengthens = true, coldUs = cold, firstUs = cold[0] * 3 / 2,
                        asMeasured = true, meanwhile = true, flushUs = 20_000, usual = speed, known = known)
                } }
                fun shown(runs: List<Result>) = runs.sumOf { it.shown }.toDouble() / runs.size
                fun stand(runs: List<Result>) = runs.sumOf { it.standUs } / runs.size / 1_000
                val (unknown, known, wrong) = listOf(null, EarlyHandover.Places(places, worksOn), EarlyHandover.Places(10 - places, !worksOn)).map { of(it) }
                // Hier springt es. Wer schneller ist, kommt fast ohne aus, wer langsamer ist, nicht weit genug voraus.
                if (speed in 0.5..0.7) {
                    unknownShown += shown(unknown); knownShown += shown(known)
                    unknownStand += stand(unknown); knownStand += stand(known)
                }
                val name = "$places Plätze, rechnet weiter $worksOn, Tempo $speed: ${shown(unknown).toInt()} von 250, steht im Mittel ${stand(unknown)} ms; bekannt ${shown(known).toInt()}, ${stand(known)} ms; " +
                    "falsch gemerkt ${shown(wrong).toInt()}, ${stand(wrong)} ms"
                println(name)
                if (shown(known) < shown(unknown) * 0.98 || shown(wrong) < shown(unknown) * 0.98 || (known + wrong).any { it.lateOnes > 0 }) bad += name
            }
            if (knownShown < least || knownShown <= unknownShown || knownStand > unknownStand * 0.85) bad += "$places Plätze, rechnet weiter $worksOn: mit 50 bis 70 % zusammen $knownShown statt $unknownShown Bilder, verlangt $least, steht $knownStand statt $unknownStand ms"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Nach dem ersten Ton kosten noch einmal drei bis vier Bilder ein Vielfaches. Die App hielt das für sein Tempo: Ein Decoder mit 100 % galt für halb so schnell, und das Bild
     * sprang 0,6 s weit zum nächsten Schlüsselbild, obwohl er gerade aufholte (jedes Bild schneller als das davor: 132, 108, 45, 29 ms, danach 20).
     *
     * Wer mehr als 100 % schafft, holt das immer früher auf, als das Schlüsselbild kommt. Bei genau 100 % geht das nur mit Auslassen, und manchmal ist das Schlüsselbild früher da:
     * Dort darf es springen, aber die halbe Sekunde muss zu sehen sein. Waren es davor 12 Bilder, sind es jetzt mindestens 27.
     *
     * Auch ein bekannter ohne Reserve (90 bis 100 %) bekam alles, weil er beim Sender davor mitkam. Was er verliert, holt er aber nie auf: in 98 von 3000 Anläufen unter 29 Bilder,
     * mindestens 19 ([LeadKeeper.keptAtStartUs]).
     */
    @Test
    fun catchingUpAfterAHardStartIsNoReasonToJump() {
        val bad = ArrayList<String>()
        val cold = listOf<Long>(117, 414, 68, 93, 30, 47, 18, 20, 132, 108, 45, 29).map { it * 1_000 }
        // Die ersten Sekunden mit vielen Anläufen, den ganzen Ablauf (30 s) mit weniger.
        for ((stream, seeds) in listOf(real to 1L..200L, real.take(250) to 201L..1_700L)) for (speed in listOf(0.9, 1.0, 1.1, 1.2, 1.5)) for (known in listOf(false, true)) {
            val runs = seeds.map { seed ->
                play(speed, gop = 50, from = 0, frames = 100, slots = 11, outputs = 1, seed = seed, aheadUs = 3_000_000, screenUs = 24_000, stream = stream, surface = 4, reorder = 2,
                    latchUs = 30_000, worksOn = seed % 2 == 0L, runUpUs = PictureLead.RUN_UP_US, lengthens = true,
                    coldUs = cold, asMeasured = true, meanwhile = true, flushUs = 20_000, usual = speed.takeIf { known })
            }
            val name = "Tempo $speed, ${if (known) "schon bekannt" else "zum ersten Mal"}: ${runs.count { it.jumps > 0 }} von ${runs.size} gesprungen, mindestens ${runs.minOf { it.shown }}, im Mittel ${runs.sumOf { it.shown } / runs.size} von 50 Bildern"
            println(name)
            if (speed > 1.15 && runs.any { it.jumps > 0 } || runs.any { it.shown < 25 }) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Was zählt, sind volle Plätze auf der Bildfläche ([LeadKeeper.placesAtLeast]): Nach einem Sprung lagen auf den vieren auch entbehrliche Bilder, und der Vorlauf reichte halb so weit.
     * Auf dem Testgerät (bild3, Tempo 55 %) blieben so 81 von 250 Bildern, und der Rundgang war rot (93 statt 97).
     * Verlangt ist mehr, als es hier davor waren: bei Tempo 60 % 114, 121, 125 und 119.
     */
    @Test
    fun theScreenIsFilledWithPicturesThatCount() {
        val bad = ArrayList<String>()
        for ((places, leasts) in listOf(3 to listOf(93, 120, 151), 4 to listOf(101, 125, 157), 6 to listOf(110, 130, 161), 8 to listOf(111, 126, 160)))
            for ((speed, least) in listOf(0.5, 0.6, 0.7).zip(leasts)) {
                val runs = (1L..40L).map {
                    play(speed, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = places, reorder = 2,
                        latchUs = 30_000, worksOn = it % 2 == 0L, stumbles = if (it % 4 < 2) 0 else 60, flushUs = 20_000, meanwhile = true, asMeasured = true)
                }
                val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
                val name = "$places Plätze, Tempo $speed: $shown Bilder in 5 s, verlangt $least, ${runs.sumOf { it.jumps } * 5 / 30 / runs.size} Sprünge, längstens ${runs.maxOf { it.standUs } / 1000} ms ohne neues Bild"
                println(name)
                if (shown < least) bad += name
            }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Ein Bild zu zeigen hält den Decoder des Testgeräts auf, und zwar dann, wenn es auf dem Schirm erscheint: Er braucht 24 bis 27 ms für ein Bild, solange keins erscheint, und 10
     * bis 17 mehr für jedes, das dabei zu sehen wird (Gerätetest 02.01., 5400 Bilder). Alle paar Bilder stockt er. Was zu spät ist, zeigt er nicht, und damit holt er auf.
     *
     * Die App rechnete die Kosten dem Bild zu, das er gerade abgegeben hatte. Direkt nach einem Sprung erscheint aber noch keins: Da galt er für schnell genug, bekam wieder
     * entbehrliche Bilder, und der gerade geholte Vorlauf war nach drei Bildern halb weg.
     *
     * Die rechnerisch beste Regel schafft mit denselben Zeiten 130, 88, 106, 112 und 80 Bilder in 5 s. Verlangt werden 92 bis 96 Prozent davon, und fast nie weniger als 60 Prozent
     * dessen, was er zeigen könnte: So viel verlangt auch der Gerätetest in jedem Abschnitt. Vorher waren es 125, 76, 90, 96 und 75, und jeder zehnte Abschnitt lag darunter. Der
     * letzte ist so knapp, dass auch die beste Regel einzelne Abschnitte nicht schafft.
     */
    @Test
    fun aDecoderHeldUpByShowingCatchesUpWithoutIt() {
        val bad = ArrayList<String>()
        for ((decodeMs, showMs, least, fewest) in listOf(listOf(16.5, 13.5, 124.0, 0.5), listOf(20.5, 25.5, 83.0, 2.0), listOf(20.5, 19.5, 101.0, 1.0), listOf(26.5, 11.0, 102.0, 3.5), listOf(32.0, 13.0, 75.0, 9.0))) {
            val runs = (1L..60L).map {
                play(20.0 / decodeMs, gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, seed = it, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = 3, reorder = 2,
                    latchUs = 4_000, stumbles = 30, flushUs = 20_000, meanwhile = true, asMeasured = true, showUs = (showMs * 1_000).toLong())
            }
            val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
            val asked = (0.6 * 250 * 20 / (decodeMs + showMs)).toInt()
            val parts = runs.flatMap { it.parts }
            val few = parts.count { it < asked } * 100.0 / parts.size
            val name = "Dekodieren $decodeMs, Zeigen $showMs ms: $shown Bilder in 5 s (verlangt ${least.toInt()}), %.1f %% der Abschnitte unter $asked, der schwächste ${parts.min()}, ${runs.sumOf { it.lateOnes }} zu spät".format(few)
            println(name)
            if (shown < least || few > fewest || runs.any { it.lateOnes > 0 }) bad += name
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * Mit den Rechenzeiten, die drei Geräte wirklich brauchten, Bild für Bild. Der Nachbau zeigte damit vorher 73, 101 und 128 Bilder in 5 s, die Geräte 82, 102 und 123. Die
     * rechnerisch beste Regel schafft 89, 110 und 129.
     */
    @Test
    fun withTheTimesOfTheDeviceMorePicturesAreShown() {
        val passes = javaClass.getResourceAsStream("/dna/rechenzeiten.txt")!!.use { String(it.readBytes()) }.lines().filter { ';' in it && it[0] != '#' }
            .map { line -> line.substringBefore(';') to line.substringAfter(';').split(' ').map { it.toDouble() } }
        val bad = ArrayList<String>()
        for ((device, decodeMs, showMs, least) in listOf(listOf("A", 27.0, 13.2, 80), listOf("B", 27.0, 10.4, 104), listOf("C", 24.0, 8.0, 125))) {
            val runs = passes.filter { it.first == device }.flatMap { (_, times) ->
                (0 until 5).map { part ->
                    val from = part * times.size / 5
                    play(20 / (decodeMs as Double), gop = 50, from = 150, frames = 1_600, slots = 11, outputs = 1, aheadUs = 3_000_000, screenUs = 24_000, stream = real, surface = 3,
                        reorder = 2, latchUs = 10_000, flushUs = 24_000, meanwhile = true, asMeasured = true, showUs = ((showMs as Double) * 1_000).toLong(),
                        known = EarlyHandover.Places(4, false), times = times.drop(from) + times.take(from))
                }
            }
            val shown = runs.sumOf { it.shown } * 250 / runs.sumOf { it.of }
            println("Gerät $device: $shown Bilder in 5 s, der schwächste Abschnitt ${runs.flatMap { it.parts }.min()}, ${runs.sumOf { it.lateOnes }} zu spät")
            if (shown < least as Int || runs.any { it.lateOnes > 0 }) bad += "Gerät $device: $shown Bilder in 5 s statt $least, ${runs.sumOf { it.lateOnes }} zu spät"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    private companion object {
        const val PART_US = 5_000_000L
        /** So lange nach dem Start sagt die Tonausgabe, wo der Ton ist (gemessen 45 bis 136 ms). */
        const val HEARD_US = 80_000L
    }
}
