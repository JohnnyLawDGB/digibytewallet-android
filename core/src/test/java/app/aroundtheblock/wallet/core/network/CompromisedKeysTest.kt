package app.aroundtheblock.wallet.core.network

import io.mockk.every
import io.mockk.mockk
import okhttp3.CertificatePinner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession

/**
 * The list of compromised server keys, derived again from the certificates themselves: the six logged
 * for digiscope.me and the names under it that were inside their dates on 2026-12-20
 * (`src/test/resources/tls/digiscope-ct/`, from the certificate transparency logs).
 */
class CompromisedKeysTest {

    private class Logged(val file: String, val names: Set<String>, val issuer: String, val validTo: String) {
        val certificate: X509Certificate = certificateResource("digiscope-ct/$file")
    }

    private val logged = listOf(
        Logged("api-2026-09-22", setOf("api.digiscope.me"), "int-ye1", "2026-12-21T23:18:00Z"),
        Logged("api-2026-11-22", setOf("api.digiscope.me"), "int-ye1", "2027-02-20T03:57:10Z"),
        Logged("apex-2026-11-01", setOf("digiscope.me", "www.digiscope.me"), "int-ye2", "2027-01-30T18:38:27Z"),
        Logged("electrum-2026-09-29", setOf("electrum.digiscope.me"), "int-ye1", "2026-12-28T09:52:10Z"),
        Logged("electrum-2026-11-28", setOf("electrum.digiscope.me"), "int-ye1", "2027-02-26T13:17:10Z"),
        Logged("play-2026-11-16", setOf("play.digiscope.me"), "int-ye1", "2027-02-14T14:26:32Z"),
    )

    private fun session(certificate: X509Certificate) =
        mockk<SSLSession> { every { peerCertificates } returns arrayOf(certificate) }

    /** GUARD: the files are what the list says they are: genuine Let's Encrypt certificates for these names and dates. */
    @Test fun `GUARD the logged certificates are the issuer's own, for these names and dates`() {
        for (l in logged) {
            l.certificate.verify(certificateResource("letsencrypt/${l.issuer}").publicKey)
            assertEquals(l.file, l.names, l.certificate.subjectAlternativeNames.map { it[1] as String }.toSet())
            assertEquals(l.file, Instant.parse(l.validTo), l.certificate.notAfter.toInstant())
        }
    }

    @Test fun `the list is exactly the keys of the logged certificates`() {
        assertEquals(logged.map { CertificatePinner.pin(it.certificate) }.toSet(), CompromisedKeys.PINS)
        assertEquals("two certificates share the api key, so six certificates are five keys", 5, CompromisedKeys.PINS.size)
    }

    @Test fun `the check every client carries refuses each logged certificate, for the very name it was issued for`() {
        for (l in logged) for (name in l.names) {
            assertThrows("${l.file} is accepted for $name", SSLPeerUnverifiedException::class.java) {
                CompromisedKeys.hostnameVerifier.verify(name, session(l.certificate))
            }
        }
    }

    /**
     * A server proves it holds the key of the FIRST certificate it sends and of no other, so that one
     * decides: a compromised key is refused with its issuer's certificate behind it, and a sound one is
     * not refused for whatever certificate stands after it.
     */
    @Test fun `the server's own certificate decides, whatever stands behind it`() {
        val retired = logged.first().certificate
        val issuer = certificateResource("letsencrypt/int-ye1")
        fun chain(vararg c: X509Certificate) = mockk<SSLSession> { every { peerCertificates } returns arrayOf(*c) }
        val check = CompromisedKeys.refusing(CompromisedKeys.PINS, HostnameVerifier { _, _ -> true })
        assertThrows(SSLPeerUnverifiedException::class.java) { check.verify("api.digiscope.me", chain(retired, issuer)) }
        assertTrue(check.verify("api.digiscope.me", chain(issuer, retired)))
    }

    @Test fun `no host pins a compromised key`() {
        val pinned = DigiScopePins.PINS + DigistampPins.PINS + DigistampIdPins.PINS
        assertEquals(emptySet<String>(), pinned.intersect(CompromisedKeys.PINS))
    }

    /** GUARD: for any other key the answer is the ordinary hostname check's, yes or no. */
    @Test fun `GUARD any other key gets the ordinary hostname answer`() {
        val other = session(certificateResource("letsencrypt/int-ye1"))
        assertTrue(CompromisedKeys.refusing(CompromisedKeys.PINS, HostnameVerifier { _, _ -> true }).verify("example.org", other))
        assertFalse(CompromisedKeys.refusing(CompromisedKeys.PINS, HostnameVerifier { _, _ -> false }).verify("example.org", other))
        assertFalse("the shipped check accepts a certificate that does not name the host",
            CompromisedKeys.hostnameVerifier.verify("example.org", other))
    }
}
