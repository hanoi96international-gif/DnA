package de.ayutv.data.parental

import de.ayutv.data.setup.BackupCrypto
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

/**
 * PIN der Kindersicherung, für Fire TV und Windows gleich: Abgelegt wird nur ein Prüfwert mit eigenem Salz und vielen Runden, und wer
 * rät, muss immer länger warten ([Tries]). Bis 0.80.5 ließen sich alle vierstelligen PINs ohne Pause durchprobieren.
 */
object PinLock {
    private const val ROUNDS = 60_000
    private const val MARK = "p2"

    fun hash(pin: String, rounds: Int = ROUNDS, salt: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes)): String =
        listOf(MARK, rounds.toString(), Base64.encode(salt), Base64.encode(BackupCrypto.pbkdf2(pin, salt, rounds))).joinToString(":")

    fun matches(pin: String, stored: String): Boolean {
        if (pin.isEmpty() || stored.isEmpty()) return false
        val parts = stored.split(':')
        if (parts.size == 4 && parts[0] == MARK) return runCatching {
            MessageDigest.isEqual(BackupCrypto.pbkdf2(pin, Base64.decode(parts[2]), parts[1].toInt()), Base64.decode(parts[3]))
        }.getOrDefault(false)
        return MessageDigest.isEqual(stored.toByteArray(), old(pin).toByteArray()) || MessageDigest.isEqual(stored.toByteArray(), pin.toByteArray())
    }

    /** Noch aus einer früheren Fassung (Fire TV: Prüfsumme ohne Salz, Windows: die PIN selbst)? Dann nach der nächsten richtigen Eingabe neu ablegen. */
    fun outdated(stored: String): Boolean = !stored.startsWith("$MARK:")

    private fun old(pin: String) = MessageDigest.getInstance("SHA-256").digest("dna-tv:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Falsche Eingaben: Die ersten [FREE] sind frei, danach 30 Sekunden Pause, bei jeder weiteren doppelt so lange, höchstens eine Viertelstunde.
     * Gespeichert, damit ein Neustart der App nicht von vorn zählt.
     */
    data class Tries(val wrong: Int = 0, val until: Long = 0L) {
        /** So viele Sekunden gilt noch keine Eingabe. Eine zurückgestellte Uhr sperrt nicht länger, als es die Pause vorsieht. */
        fun waitSeconds(now: Long): Long = (until - now).coerceIn(0L, pause(wrong)).let { (it + 999) / 1000 }

        fun failed(now: Long): Tries = (wrong + 1).let { Tries(it, if (it < FREE) 0L else now + pause(it)) }

        override fun toString() = "$wrong:$until"

        companion object {
            const val FREE = 5
            private const val FIRST_MS = 30_000L
            private const val LONGEST_MS = 15 * 60_000L

            private fun pause(wrong: Int): Long = if (wrong < FREE) 0L else minOf(FIRST_MS shl minOf(wrong - FREE, 10), LONGEST_MS)

            fun of(text: String?): Tries = text.orEmpty().split(':').let { p ->
                Tries(p.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: 0, p.getOrNull(1)?.toLongOrNull() ?: 0L)
            }
        }
    }

    fun waitText(seconds: Long): String = "Zu oft falsch: noch " + (if (seconds < 90) "$seconds Sekunden" else "${(seconds + 59) / 60} Minuten") + " warten."
}
