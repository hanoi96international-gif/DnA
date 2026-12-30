package de.ayutv.data.net

import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StrongTlsTest {
    @Test
    fun oldVersionsAndWeakSuitesAreNeverOffered() {
        // So bietet es ein Fire TV mit Fire OS 6 an.
        assertArrayEquals(arrayOf("TLSv1.2"), StrongTls.versions(arrayOf("SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2")))
        val offered = arrayOf(
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_256_CBC_SHA", "SSL_RSA_WITH_3DES_EDE_CBC_SHA", "TLS_FALLBACK_SCSV",
        )
        assertArrayEquals(offered.copyOf(2), StrongTls.suites(offered, offered))
    }

    @Test
    fun aRealSocketKeepsTls13AndTls12() {
        val socket = StrongTls.harden(SSLSocketFactory.getDefault().createSocket() as SSLSocket)
        assertArrayEquals(arrayOf("TLSv1.3", "TLSv1.2"), socket.enabledProtocols)
        assertTrue(socket.enabledCipherSuites.toList().toString(), "TLS_AES_256_GCM_SHA384" in socket.enabledCipherSuites)
        assertTrue(socket.enabledCipherSuites.none { "_CBC_" in it || it.startsWith("TLS_RSA_") })
    }
}
