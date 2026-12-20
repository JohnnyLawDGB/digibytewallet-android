package app.aroundtheblock.wallet.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * The Digistamp pin set: the issuer's roots, and no retired pin left live
 * (4.1.3 row 2: the 4.1.2 set still carried a leaf that had been renewed away, so pinning rested on
 * the intermediate alone; since 2026-12-20 no leaf or intermediate is pinned). Live-chain agreement is checked by scripts/check-pins-live.sh.
 */
class DigistampPinsTest {

    @Test fun `no retired pin is still live`() {
        val overlap = DigistampPins.PINS.intersect(DigistampPins.RETIRED_PINS.toSet())
        assertTrue("a retired pin is still in PINS: $overlap", overlap.isEmpty())
    }

    @Test fun `the 2026-08-23 leaf is retired`() {
        assertTrue(DigistampPins.RETIRED_PINS.contains("sha256/APmRUNe9kpbMkhWTnrdA/3y7EIwNGI9MmDKb/DId08I="))
    }

    @Test fun `the 2026-11-15 renewal's outgoing leaf and YE2 intermediate are retired`() {
        assertTrue(DigistampPins.RETIRED_PINS.contains("sha256/4QRqLjH49bkWbXdyanK3jENaFwUIqL2Lr+bXn1Y9Bcw="))
        assertTrue(DigistampPins.RETIRED_PINS.contains("sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y="))
    }

    @Test fun `the 2026-12-06 renewal's outgoing leaf is retired`() {
        assertTrue(DigistampPins.RETIRED_PINS.contains("sha256/xE7728UUKiYra6OrpskzYbD6XjX5dk++KBIBkSgbshY="))
    }

    @Test fun `the 2026-12-06 leaf and YE1 are no longer pinned`() {
        for (pin in listOf("sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=", "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=")) {
            assertTrue("$pin is not retired", pin in DigistampPins.RETIRED_PINS)
        }
    }

    /** The host is pinned to its issuer, not to a certificate: DigiScopePinsTest derives the four roots. */
    @Test fun `the pins are the issuer's roots and nothing else`() {
        assertEquals(DigiScopePins.PINS, DigistampPins.PINS)
    }

    /**
     * A retired pin is not a refused key: a renewal under any of the issuer's intermediates is accepted,
     * YE1 included, which serves the host today, on a key no list has seen.
     */
    @Test fun `a certificate under any of the issuer's intermediates is accepted, and a chain without its roots is refused`() {
        val pinner = DigistampPins.certificatePinner()
        val leaf = certificateResource("digiscope-ct/play-2026-11-16")   // stands in for any new leaf
        for (host in listOf(DigistampPins.HOST, DigistampIdPins.HOST)) {
            for (chain in listOf(listOf("int-ye1", "root-ye"), listOf("int-ye2", "root-ye"), listOf("int-yr1", "root-yr"))) {
                pinner.check(host, listOf(leaf) + chain.map { certificateResource("letsencrypt/$it") })
            }
            assertThrows("$host accepts a chain with none of the roots", SSLPeerUnverifiedException::class.java) {
                pinner.check(host, listOf(leaf, certificateResource("letsencrypt/int-ye1")))
            }
        }
    }

    @Test fun `the pinner holds every pin for this host and the DigiScope pins beside them`() {
        val pins = DigistampPins.certificatePinner().pins
        assertEquals(DigistampPins.PINS.size, pins.count { it.pattern == DigistampPins.HOST })
        assertEquals(DigiScopePins.PINS.size, pins.count { it.pattern == DigiScopePins.HOST })
        assertEquals(DigistampIdPins.PINS.size, pins.count { it.pattern == DigistampIdPins.HOST })
        assertEquals("the pinner holds pins for a host that is not one of the three",
            DigistampPins.PINS.size + DigistampIdPins.PINS.size + DigiScopePins.PINS.size, pins.size)
    }
}
