package de.ayutv.desktop.update

import java.io.File
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.util.Base64

/**
 * Unterschrift eines Updates (siehe ci/sign-update.sh). Auf dem Fire TV prüft Android, dass eine neue Fassung vom selben Schlüssel stammt.
 * Windows prüft nichts, und bis 0.80.5 genügte der App die Prüfsumme, die GitHub selbst zur Datei nennt: Wer dort etwas austauschen konnte,
 * konnte beliebige Programme starten lassen. Jetzt zählt allein der geheime Schlüssel.
 */
object UpdateSignature {
    private val ours: PublicKey by lazy {
        UpdateSignature::class.java.getResourceAsStream("/update.crt")!!.use { CertificateFactory.getInstance("X.509").generateCertificate(it).publicKey }
    }

    fun text(version: String, name: String, sha256: String): ByteArray = "DnA-TV-Update\n$version\n$name\n$sha256\n".toByteArray()

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Hat der Schlüssel von DnA-TV genau diese Datei als [version] unterschrieben? [signature]: Base64, wie im Release. */
    fun valid(version: String, name: String, sha256: String, signature: String, key: PublicKey = ours): Boolean = runCatching {
        Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(text(version, name, sha256))
            verify(Base64.getDecoder().decode(signature.trim()))
        }
    }.getOrDefault(false)
}
