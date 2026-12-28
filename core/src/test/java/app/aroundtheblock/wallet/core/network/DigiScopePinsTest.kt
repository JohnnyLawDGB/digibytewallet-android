package app.aroundtheblock.wallet.core.network

import okhttp3.CertificatePinner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Regression guard for the recurring "stale digiscope cert pin" bug.
 *
 * The DigiAsset "metadata offline" outage (v3.10.16) and an earlier "Scan for
 * missing funds" outage both had the same cause: a rotated cert left a dead pin
 * live in a client. These tests fail loudly if a retired pin is ever left in
 * [DigiScopePins.PINS], and lock the current values so an accidental edit is
 * caught in CI rather than on a user's device.
 */
class DigiScopePinsTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `no retired pin is still live`() {
        val overlap = DigiScopePins.PINS.intersect(DigiScopePins.RETIRED_PINS.toSet())
        assertTrue(
            "A retired (dead) cert pin is still present in PINS: $overlap. " +
                "Rotating a pin means moving the old value into RETIRED_PINS, not leaving it live.",
            overlap.isEmpty(),
        )
    }

    /** The issuer's roots, as Let's Encrypt publishes them (letsencrypt.org/certificates, read 2026-12-20). */
    private val roots = listOf("root-ye", "root-yr", "isrg-root-x2", "isrgrootx1")

    private fun issuer(file: String) = certificateResource("letsencrypt/$file")

    @Test
    fun `the pins are exactly the issuer's roots, derived from its published certificates`() {
        assertEquals(roots.map { CertificatePinner.pin(issuer(it)) }, DigiScopePins.PINS)
    }

    /**
     * Any certificate the issuer gives the host is accepted: every intermediate it lists, active or
     * backup, ECDSA or RSA, under each chain it publishes, down to the shortest one a device that
     * trusts the new roots would build. The pins never name a leaf or an intermediate, so the leaf
     * here is only a stand-in (the pinner looks for a pinned key anywhere in the chain).
     */
    @Test
    fun `every chain the issuer publishes is accepted`() {
        val leaf = certificateResource("digiscope-ct/play-2026-11-16")
        val chains = listOf("int-ye1", "int-ye2", "int-ye3").flatMap { i ->
            listOf(listOf(i, "root-ye"), listOf(i, "root-ye-by-x2", "isrg-root-x2"), listOf(i, "root-ye-by-x2", "root-x2-by-x1", "isrgrootx1"))
        } + listOf("int-yr1", "int-yr2", "int-yr3").flatMap { i ->
            listOf(listOf(i, "root-yr"), listOf(i, "root-yr-by-x1", "isrgrootx1"))
        }
        val refused = chains.filter { chain ->
            // The files do form a chain: each is signed by the next.
            chain.zipWithNext { a, b -> issuer(a).verify(issuer(b).publicKey) }
            runCatching { DigiScopePins.certificatePinner().check(DigiScopePins.HOST, listOf(leaf) + chain.map(::issuer)) }.isFailure
        }
        assertEquals("the issuer's own chains are refused", emptyList<List<String>>(), refused)
    }

    @Test
    fun `a certificate from another authority is refused`() {
        val other = HeldKey(tmp.root, "other").certificate
        assertThrows(SSLPeerUnverifiedException::class.java) {
            DigiScopePins.certificatePinner().check(DigiScopePins.HOST, listOf(other))
        }
    }

    @Test
    fun `the old server's leaf and the intermediate are retired as pins`() {
        for (f in listOf("digiscope-ct/api-2026-11-22", "letsencrypt/int-ye1")) {
            assertTrue("$f is not retired", CertificatePinner.pin(certificateResource(f)) in DigiScopePins.RETIRED_PINS)
        }
    }

    @Test
    fun `every pin is a well-formed sha256 pin`() {
        (DigiScopePins.PINS + DigiScopePins.RETIRED_PINS).forEach {
            assertTrue("malformed pin: $it", it.startsWith("sha256/") && it.length > 12)
        }
    }

    @Test
    fun `certificatePinner builds and pins exactly the current set`() {
        val pinner = DigiScopePins.certificatePinner()
        assertNotNull(pinner)
        assertEquals(DigiScopePins.PINS.size, pinner.pins.size)
    }
}
