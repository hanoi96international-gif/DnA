package de.ayutv.data.setup

import de.ayutv.data.parse.Hid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BackupCryptoTest {
    @Test
    fun roundTrip() {
        val text = Hid.s("P0wnQiY7di7hM2YKL0x5ImF3oWgnBTRddno1Kq9oPQIoXiAlNWCYcmYeIF4nIXgopyt+TCZIPDN+N+PK4K337uh0age+")
        val sealed = BackupCrypto.seal(text, Hid.s("FwEnTHlkJ2j1"), iterations = 2_000)
        assertFalse(sealed.data.contains(Hid.s("IwspSD07")))
        assertEquals(text, BackupCrypto.open(sealed, Hid.s("FwEnTHlkJ2j1")))
    }

    @Test(expected = BackupCrypto.WrongPassword::class)
    fun wrongPassword() {
        val sealed = BackupCrypto.seal("x", Hid.s("NgciRSA/cA=="), iterations = 1_000)
        BackupCrypto.open(sealed, Hid.s("Ig8tXjc+"))
    }

    @Test
    fun pbkdf2MatchesJava() {
        val salt = ByteArray(16) { it.toByte() }
        for (iterations in listOf(1, 2, 1_000)) {
            val expected = SecretKeyFactory.getInstance(Hid.s("FCwKaRJkQDO3YQwDIE4HHlZo9j8="))
                .generateSecret(PBEKeySpec(Hid.s("NA8yXiOVoSi3").toCharArray(), salt, iterations, 256)).encoded
            assertArrayEquals(expected, BackupCrypto.pbkdf2(Hid.s("NA8yXiOVoSi3"), salt, iterations))
        }
    }
}
