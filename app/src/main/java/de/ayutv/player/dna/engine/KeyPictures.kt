package de.ayutv.player.dna.engine

/**
 * Findet in einem laufenden MPEG-TS die Stellen, an denen ein Player einsteigen kann: Anfang eines Schlüsselbildes, und davor die Spurliste (PAT, PMT), ohne die er es
 * nicht erkennt. Sieht nur die Köpfe der Pakete an, der Strom läuft dafür nicht noch einmal durch den [TsDemuxer].
 */
internal class KeyPictures {
    private val carry = ByteArray(PACKET)
    private var carried = 0
    /** Die beiden letzten Spurlisten (Stellen im Strom). Die vorletzte: Zwischen zweien steht sicher auch eine PMT, egal, welche von beiden der Anbieter zuerst schickt. */
    private var table = NONE
    private var tableBefore = NONE

    /** Hier beginnt der letzte Einstieg, und hier sein Schlüsselbild (Stellen im Strom); [NONE] = noch keins. */
    var entry = NONE; private set
    var picture = NONE; private set

    /** Neue Verbindung: Sie beginnt mit einem ganzen Paket, und ihre Spurliste gilt erst, wenn sie kam. */
    fun connected() {
        carried = 0
        table = NONE
        tableBefore = NONE
    }

    /** Die nächsten [length] Bytes, sie stehen im Strom ab [at]. true = ein neues Schlüsselbild war dabei. */
    fun feed(data: ByteArray, length: Int, at: Long): Boolean {
        val before = picture
        var pos = 0
        if (carried > 0) {
            val take = minOf(PACKET - carried, length)
            System.arraycopy(data, 0, carry, carried, take)
            carried += take
            pos = take
            if (carried < PACKET) return false
            carried = 0
            packet(carry, 0, at + pos - PACKET)
        }
        while (pos < length) {
            if (data[pos] != SYNC) {
                // Nicht am Anfang eines Pakets: bis zum nächsten Syncbyte, das ein Paket weiter wieder eins hat.
                do pos++ while (pos < length && !(data[pos] == SYNC && (pos + PACKET >= length || data[pos + PACKET] == SYNC)))
                continue
            }
            if (length - pos < PACKET) {
                carried = length - pos
                System.arraycopy(data, pos, carry, 0, carried)
                break
            }
            packet(data, pos, at + pos)
            pos += PACKET
        }
        return picture != before
    }

    private fun packet(b: ByteArray, o: Int, at: Long) {
        val b1 = b[o + 1].toInt()
        // Beschädigt, oder hier beginnt nichts.
        if (b1 and 0x80 != 0 || b1 and 0x40 == 0) return
        val pid = ((b1 and 0x1F) shl 8) or (b[o + 2].toInt() and 0xFF)
        if (pid == 0) {
            tableBefore = table
            table = at
            return
        }
        val fields = (b[o + 3].toInt() shr 4) and 3
        if (fields and 1 == 0) return
        val adapted = if (fields == 3) b[o + 4].toInt() and 0xFF else -1
        val from = o + 5 + adapted
        val end = o + PACKET
        // Ein Bild: PES-Kopf mit der Kennung E0 bis EF.
        if (from + 9 > end || b[from].toInt() != 0 || b[from + 1].toInt() != 0 || b[from + 2].toInt() != 1 || b[from + 3].toInt() and 0xF0 != 0xE0) return
        val marked = adapted > 0 && b[o + 5].toInt() and 0x40 != 0
        if (!marked && !parameters(b, from + 9 + (b[from + 8].toInt() and 0xFF), end)) return
        picture = at
        entry = when {
            tableBefore != NONE -> tableBefore
            table != NONE -> table
            else -> at
        }
    }

    /** Nicht jeder Anbieter kennzeichnet sie. Vor jedem Schlüsselbild stehen aber seine Parameter: H.264 SPS, HEVC VPS oder SPS, MPEG-2 Sequenzkopf. */
    private fun parameters(b: ByteArray, from: Int, end: Int): Boolean {
        for (i in from until end - 4) {
            if (b[i].toInt() != 0 || b[i + 1].toInt() != 0 || b[i + 2].toInt() != 1) continue
            val head = b[i + 3].toInt() and 0xFF
            // MPEG-2: Ein Bild ohne Sequenzkopf ist keins. Danach folgen seine Streifen, und die heißen wie die Parameter von H.264 (07, 27 …).
            if (head == 0) return false
            if (head and 0x9F == 7 || head == 0xB3 || (head == 0x40 || head == 0x42) && b[i + 4].toInt() == 1) return true
        }
        return false
    }

    companion object {
        const val NONE = -1L
        private const val PACKET = 188
        private const val SYNC = 0x47.toByte()
    }
}
