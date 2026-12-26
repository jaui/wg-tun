package com.github.jaui.wgtun.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The list of CAs wstunnel gets to verify servers with. */
class SystemCertificatesTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** The JVM's own CAs: real certificates without bringing any along. */
    private val authorities: List<X509Certificate> by lazy {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        factory.trustManagers.filterIsInstance<X509TrustManager>().first().acceptedIssuers.take(5)
    }

    @Test
    fun `what is written reads back as the same certificates`() {
        val target = File(folder.root, "ca.pem")

        SystemCertificates.write(authorities.asSequence(), target)

        val read = target.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificates(it)
        }
        assertEquals(authorities, read.toList())
    }

    @Test
    fun `the lines have the length PEM asks for`() {
        val target = File(folder.root, "ca.pem")
        SystemCertificates.write(authorities.asSequence(), target)

        val lines = target.readLines()
        assertTrue(lines.all { it.length <= 64 })
        assertEquals(5, lines.count { it == "-----BEGIN CERTIFICATE-----" })
        assertEquals(5, lines.count { it == "-----END CERTIFICATE-----" })
    }

    @Test
    fun `an earlier list is replaced, not added to`() {
        val target = File(folder.root, "ca.pem")
        SystemCertificates.write(authorities.asSequence(), target)
        SystemCertificates.write(authorities.take(1).asSequence(), target)

        assertEquals(1, target.readLines().count { it == "-----BEGIN CERTIFICATE-----" })
        assertEquals(listOf("ca.pem"), folder.root.list()?.toList())
    }

    @Test
    fun `an empty list is an error rather than a file nothing can be verified with`() {
        val target = File(folder.root, "ca.pem")

        assertThrows(IllegalStateException::class.java) {
            SystemCertificates.write(emptySequence(), target)
        }
        assertFalse(target.exists())
    }
}
