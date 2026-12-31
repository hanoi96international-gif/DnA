package de.ayutv.data.security

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Alles, was die App ablegt, verschlüsselt mit AES-256-GCM. Aus dem einen Hauptschlüssel des Geräts ([root], 32 zufällige Byte,
 * selbst nur versiegelt gespeichert) entsteht je Zweck ein eigener Schlüssel (HKDF-SHA256).
 *
 * Aufbau: Kennung, 12 Byte Zufall (IV), Geheimtext mit 16 Byte Prüfwert. Der Name der Datei geht in den Prüfwert ein: Eine
 * veränderte oder gegen eine andere vertauschte Datei fällt auf und wird nicht gelesen.
 */
class Seal(root: ByteArray) {
    private val base = root.copyOf()
    private val files = SecretKeySpec(Hkdf.derive(base, "dna-tv files v1"), "AES")

    /** Eigener Schlüssel für einen weiteren Zweck (Aufnahmen …). */
    fun keyFor(purpose: String): ByteArray = Hkdf.derive(base, "dna-tv $purpose")

    fun seal(name: String, plain: ByteArray): ByteArray {
        val iv = ByteArray(IV).also(random::nextBytes)
        val cipher = Cipher.getInstance(GCM)
        cipher.init(Cipher.ENCRYPT_MODE, files, GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC + name.toByteArray())
        return MAGIC + iv + cipher.doFinal(plain)
    }

    /** Klartext; null, wenn die Daten beschädigt, verändert oder von einem anderen Gerät sind. */
    fun open(name: String, data: ByteArray): ByteArray? {
        if (!isSealed(data)) return null
        return try {
            val cipher = Cipher.getInstance(GCM)
            cipher.init(Cipher.DECRYPT_MODE, files, GCMParameterSpec(128, data, MAGIC.size, IV))
            cipher.updateAAD(MAGIC + name.toByteArray())
            cipher.doFinal(data, MAGIC.size + IV, data.size - MAGIC.size - IV)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    companion object {
        private const val GCM = "AES/GCM/NoPadding"
        private const val IV = 12
        /** Kein lesbarer Text beginnt mit einem Nullbyte: So sind Dateien älterer Versionen sicher zu unterscheiden. */
        private val MAGIC = byteArrayOf(0, 'D'.code.toByte(), 'n'.code.toByte(), 'A'.code.toByte(), 1)
        private val random = SecureRandom()

        fun isSealed(data: ByteArray): Boolean = data.size >= MAGIC.size + IV + 16 && MAGIC.indices.all { data[it] == MAGIC[it] }
    }
}

/** HKDF-SHA256 (RFC 5869) für 32 Byte: unabhängige Schlüssel aus einem gemeinsamen Geheimnis. */
object Hkdf {
    fun derive(secret: ByteArray, info: String, salt: ByteArray = ByteArray(32)): ByteArray = derive(secret, info.toByteArray(), salt, 32)

    fun derive(secret: ByteArray, info: ByteArray, salt: ByteArray, size: Int): ByteArray {
        val prk = hmac(salt, secret)
        val out = ByteArray(size)
        var block = ByteArray(0)
        var done = 0
        var n = 1
        while (done < size) {
            block = hmac(prk, block + info + byteArrayOf(n.toByte()))
            val take = minOf(block.size, size - done)
            block.copyInto(out, done, 0, take)
            done += take
            n++
        }
        return out
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, "HmacSHA256")) }.doFinal(data)
}

/**
 * Dateien, die nur diese App lesen kann. Geschrieben wird daneben, auf den Speicher gezwungen und dann getauscht: Ein Abbruch
 * lässt immer die alte oder die neue Fassung zurück, nie eine halbe.
 */
class SealedFiles(val seal: Seal) {
    /** Schreiben und Anhängen derselben Datei nacheinander. */
    private fun lock(file: File): Any = LOCKS[(file.path.hashCode() and Int.MAX_VALUE) % LOCKS.size]

    /** [sync] = false: nicht auf den Speicher warten (Lebenszeichen alle paar Sekunden). */
    fun write(file: File, plain: ByteArray, sync: Boolean = true) = synchronized(lock(file)) { store(file, plain, sync) }

    fun write(file: File, text: String, sync: Boolean = true) = write(file, text.toByteArray(), sync)

    fun append(file: File, text: String) = synchronized(lock(file)) { store(file, (load(file) ?: ByteArray(0)) + text.toByteArray()) }

    /** Inhalt; null, wenn es die Datei nicht gibt oder sie nicht (mehr) zu lesen ist. */
    fun read(file: File): ByteArray? = synchronized(lock(file)) { load(file) }

    fun readText(file: File): String? = read(file)?.toString(Charsets.UTF_8)

    private val names by lazy { seal.keyFor("names v1") }

    /**
     * Dateiname für [text]: immer derselbe, aber ohne Rückschluss. Kennungen von Filmen enthalten bei M3U-Playlists die ganze
     * Adresse samt Benutzername und Passwort – sie stand früher so im Namen der Untertitel-Datei.
     */
    fun hiddenName(text: String): String = HIDDEN + Hkdf.hmac(names, text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    /**
     * Dateien älterer Versionen in [dir] umziehen: Der lesbare Teil des Namens (bis zum ersten Punkt) wird verborgen, der Inhalt
     * verschlüsselt, die alte Datei gelöscht. Alter und Endungen bleiben.
     */
    fun hideNames(dir: File) {
        for (file in dir.listFiles().orEmpty()) {
            val base = file.name.substringBefore('.')
            if (!file.isFile || base.isEmpty() || base.startsWith(HIDDEN)) continue
            runCatching {
                val target = File(dir, hiddenName(base) + file.name.substring(base.length))
                val plain = read(file)
                if (plain != null && !target.exists()) {
                    val at = file.lastModified()
                    // Leere Dateien sind Merker und bleiben leer.
                    if (plain.isEmpty()) target.createNewFile() else write(target, plain)
                    target.setLastModified(at)
                }
                file.delete()
            }
        }
    }

    /** Steht in der Datei schon Verschlüsseltes (nicht mehr die lesbare Fassung einer älteren Version)? */
    fun isSealed(file: File): Boolean = runCatching {
        file.inputStream().use { input -> ByteArray(64).let { head -> Seal.isSealed(head.copyOf(input.read(head).coerceAtLeast(0))) } }
    }.getOrDefault(false)

    /**
     * Mit einem Schlüssel verschlüsselt, den es nicht mehr gibt (oder zerstört)? Dann kann sie nie wieder jemand lesen: löschen.
     * true, wenn es so war.
     */
    fun dropIfLost(file: File): Boolean = synchronized(lock(file)) {
        // Erst nur den Anfang ansehen: Aufnahmen sind viele Gigabyte groß.
        if (!isSealed(file)) return false
        // Lässt sich der Speicher gerade nicht lesen, sagt das nichts über den Inhalt.
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return false
        seal.open(file.name, raw) == null && file.delete()
    }

    /** Datei einer älteren Version (noch lesbar) nachträglich verschlüsseln. true, wenn etwas zu tun war. */
    fun protect(file: File): Boolean = synchronized(lock(file)) {
        val raw = runCatching { if (file.isFile) file.readBytes() else null }.getOrNull() ?: return false
        // Leere Dateien sind nur Merker.
        if (raw.isEmpty() || Seal.isSealed(raw)) return false
        val at = file.lastModified()
        store(file, raw)
        // Das Alter zählt weiter (Untertitel und Berichte werden danach aufgeräumt).
        file.setLastModified(at)
        true
    }

    private fun load(file: File): ByteArray? {
        val raw = try {
            if (file.isFile) file.readBytes() else return null
        } catch (e: IOException) {
            return null
        }
        return if (Seal.isSealed(raw)) seal.open(file.name, raw) else raw
    }

    private fun store(file: File, plain: ByteArray, sync: Boolean = true) {
        file.parentFile?.mkdirs()
        val fresh = File(file.path + ".neu")
        try {
            FileOutputStream(fresh).use {
                it.write(seal.seal(file.name, plain))
                if (sync) it.fd.sync()
            }
            if (!fresh.renameTo(file)) {
                // Windows ersetzt beim Umbenennen nicht.
                java.nio.file.Files.move(fresh.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            fresh.delete()
        }
    }

    private companion object {
        val LOCKS = Array(16) { Any() }
        /** So beginnen verborgene Namen; frühere Namen beginnen mit der Nummer der Playlist, also nie so. */
        const val HIDDEN = "x_"
    }
}

/**
 * Fortlaufende Daten (Live-Pause, Vorauspuffer) auf dem Speicher: AES-256-CTR mit einem Schlüssel, den es nur im Arbeitsspeicher
 * gibt. Endet die App, ist die Datei für immer unlesbar. Der Zähler folgt der Stelle im Strom, nicht der in der Datei: Auch wenn
 * der Ring überschrieben wird, kommt kein Schlüsselstrom zweimal vor.
 */
class StreamSeal {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    private val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
    /** [next]: Stelle im Strom, an der [cipher] ohne neues Einrichten weitermachen kann. */
    private class Running(val cipher: Cipher) {
        var next = NOWHERE
    }

    private val running = object : ThreadLocal<Running>() {
        override fun initialValue() = Running(Cipher.getInstance("AES/CTR/NoPadding"))
    }

    /** Entschlüsselnd lesen, was ab dem Anfang mit [apply] verschlüsselt wurde. */
    fun open(source: java.io.InputStream): java.io.InputStream = object : java.io.InputStream() {
        private var position = 0L

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(target: ByteArray, at: Int, size: Int): Int {
            val n = source.read(target, at, size)
            if (n > 0) {
                apply(target, at, n, position)
                position += n
            }
            return n
        }

        override fun available() = source.available()

        override fun close() = source.close()
    }

    /**
     * Ver- oder entschlüsselt [size] Byte ab [at] an Ort und Stelle; [offset] ist die Stelle des ersten Bytes im Strom.
     *
     * Geht es dort weiter, wo derselbe Faden aufhörte, läuft die Verschlüsselung einfach weiter. Bis 0.80.5 wurde sie für jedes Stück neu
     * eingerichtet, und Android sucht dabei jedes Mal den passenden Baustein heraus und legt ihn neu an. Live kommen Stücke von
     * höchstens 8 KB, jedes einmal beim Aufzeichnen und einmal beim Lesen: Das kostete den Stick mehr als das Verschlüsseln selbst.
     */
    fun apply(data: ByteArray, at: Int, size: Int, offset: Long) {
        if (size <= 0) return
        val state = running.get()!!
        if (offset != state.next) seek(state.cipher, offset)
        // Erst wenn alles geklappt hat, darf es dort weitergehen.
        state.next = NOWHERE
        val done = state.cipher.update(data, at, size, data, at)
        // Gibt ein Baustein nicht alles sofort heraus, holt der Abschluss den Rest, und das nächste Stück beginnt neu.
        if (done < size) state.cipher.doFinal(data, at + done) else state.next = offset + size
    }

    private fun seek(cipher: Cipher, offset: Long) {
        val iv = ByteArray(16)
        nonce.copyInto(iv)
        val block = offset / 16
        for (i in 0 until 8) iv[15 - i] = (block ushr (8 * i)).toByte()
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        val skip = (offset % 16).toInt()
        if (skip > 0) cipher.update(ByteArray(skip))
    }

    private companion object {
        const val NOWHERE = -1L
    }
}

/**
 * Die verschlüsselten Dateien dieser App. Den Schlüssel setzt die App als Erstes beim Start (Fire TV und Handy: [Vault], Windows:
 * mit dem Konto des Nutzers versiegelt). Ohne das – nur in Tests – gilt ein Schlüssel, der mit dem Prozess endet.
 */
object SealedStore {
    @Volatile var provider: (() -> SealedFiles)? = null
        set(value) {
            field = value
            opened = null
        }
    @Volatile private var opened: SealedFiles? = null

    val files: SealedFiles
        get() = opened ?: synchronized(this) {
            opened ?: (provider?.invoke() ?: SealedFiles(Seal(ByteArray(32).also { SecureRandom().nextBytes(it) }))).also { opened = it }
        }
}

/** Text einer eigenen, verschlüsselten Datei (auch noch lesbare älterer Versionen). Fehlt sie oder ist sie unlesbar: Fehler. */
fun File.readSealed(): String = SealedStore.files.readText(this) ?: throw IOException("$name nicht lesbar")

fun File.readSealedLines(): List<String> = readSealed().lines().let { if (it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it }

/** Zeilen einer eigenen Datei, die auch fehlen oder unlesbar sein darf: Dann sind es keine, und sie wird neu geschrieben. */
fun File.sealedLines(): List<String> = runCatching { readSealedLines() }.getOrDefault(emptyList())

/** Verschlüsselt speichern (unteilbar, siehe [SealedFiles]). */
fun File.writeSealed(text: String, sync: Boolean = true) = SealedStore.files.write(this, text, sync)

fun File.appendSealed(text: String) = SealedStore.files.append(this, text)
