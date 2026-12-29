package org.tenshu.mail.proxy.imap

import kotlinx.coroutines.runBlocking
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The TLS checks of [JvmImapConnector], against a TLS server in this JVM whose certificate the test
 * makes: one the client trusts, for a name it chooses.
 */
class JvmImapConnectorTlsTest {
    private val servers = mutableListOf<SSLServerSocket>()

    @AfterTest
    fun stop() {
        servers.forEach { it.close() }
    }

    @Test
    fun aTrustedCertificateForTheHostConnects() = runBlocking {
        val tls = Tls("localhost")
        val port = serve(tls)
        val client = ImapClient.connect(JvmImapConnector(tls.clientFactory()), "localhost", port, ImapSecurity.TLS)

        assertTrue(client.has("IMAP4rev1"))
        client.close()
    }

    @Test
    fun aTrustedCertificateForAnotherNameIsRefused() = runBlocking {
        // Signed by a CA the client trusts, but naming another host: what anyone with any valid
        // certificate could present from the middle of the path.
        val tls = Tls("mail.someone-else.example")
        val port = serve(tls)
        val error = assertFailsWith<ImapException> {
            ImapClient.connect(JvmImapConnector(tls.clientFactory()), "localhost", port, ImapSecurity.TLS)
        }
        assertEquals(ImapException.Reason.TLS, error.reason)
    }

    @Test
    fun anUntrustedCertificateIsRefused() = runBlocking {
        val port = serve(Tls("localhost"))
        val error = assertFailsWith<ImapException> {
            // The JVM's own trust store, which has never seen the test's certificate.
            ImapClient.connect(JvmImapConnector(), "localhost", port, ImapSecurity.TLS)
        }
        assertEquals(ImapException.Reason.TLS, error.reason)
    }

    /** Serves one greeting and a `CAPABILITY` answer over TLS; returns the port. */
    private fun serve(tls: Tls): Int {
        val server = tls.serverContext().serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("localhost")) as SSLServerSocket
        servers += server
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val output = socket.getOutputStream()
                    output.write("* OK [CAPABILITY IMAP4rev1] test\r\n".toByteArray())
                    output.flush()
                    socket.getInputStream().read()
                }
            }
        }
        return server.localPort
    }

    /** A certificate for [dnsName], and contexts for a server that presents it and a client that trusts it. */
    private class Tls(dnsName: String) {
        private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        private val certificate: X509Certificate

        init {
            val name = X500Name("CN=$dnsName")
            val now = System.currentTimeMillis()
            val builder = JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(now), Date(now - 3_600_000), Date(now + 86_400_000), name, keys.public,
            ).addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.dNSName, dnsName)))
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)
            certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        }

        fun serverContext(): SSLContext {
            val store = KeyStore.getInstance("PKCS12").apply {
                load(null)
                setKeyEntry("key", keys.private, PASSWORD, arrayOf(certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(store, PASSWORD) }.keyManagers
            return SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        }

        fun clientFactory() = SSLContext.getInstance("TLS").apply {
            val store = KeyStore.getInstance("PKCS12").apply {
                load(null)
                setCertificateEntry("trusted", certificate)
            }
            val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(store) }.trustManagers
            init(null, trustManagers, null)
        }.socketFactory

        private companion object {
            val PASSWORD = "test".toCharArray()
        }
    }
}
