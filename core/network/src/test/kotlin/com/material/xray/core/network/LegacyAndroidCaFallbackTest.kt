package com.material.xray.core.network

import java.io.File
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyAndroidCaFallbackTest {

    @Test
    fun `accepts a server chain the system trusts even when the bundle does not`() {
        val system = FixedTrustManager()
        val bundle = FixedTrustManager(serverFailure = CertificateException("Unknown bundled root"))

        AdditiveX509TrustManager(system, bundle).checkServerTrusted(emptyArray(), "RSA")
    }

    @Test
    fun `accepts a server chain only the bundle trusts`() {
        val system = FixedTrustManager(serverFailure = CertificateException("Unknown root"))
        val bundle = FixedTrustManager()

        AdditiveX509TrustManager(system, bundle).checkServerTrusted(emptyArray(), "RSA")
    }

    @Test
    fun `rejects a server chain when neither trust manager accepts it`() {
        val system = FixedTrustManager(serverFailure = CertificateException("Unknown system root"))
        val bundle = FixedTrustManager(serverFailure = CertificateException("Unknown bundled root"))

        assertThrows(CertificateException::class.java) {
            AdditiveX509TrustManager(system, bundle).checkServerTrusted(emptyArray(), "RSA")
        }
    }

    @Test
    fun `Mozilla bundle contains the chain anchor missing from the Android 7 device`() {
        val trustManager = File("../../core/ui/src/main/res/raw/mozilla_ca_bundle.pem").inputStream().use(::loadX509TrustManager)

        assertTrue(
            trustManager.acceptedIssuers.any { certificate ->
                certificate.subjectX500Principal.name.contains("CN=ISRG Root X1")
            },
        )
    }

    private class FixedTrustManager(
        private val serverFailure: CertificateException? = null,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            serverFailure?.let { throw it }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
