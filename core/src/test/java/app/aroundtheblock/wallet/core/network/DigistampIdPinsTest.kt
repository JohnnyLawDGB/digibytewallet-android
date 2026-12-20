package app.aroundtheblock.wallet.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pin set of DigiStamp's Digi-ID sign-in host (MARKET-SIGNIN-ID-HOST): the live leaf and
 * intermediate, the ISRG backups, and nothing this host has retired. Live-chain agreement is checked
 * by scripts/check-pins-live.sh; the platform copy by PlatformPinSetParityTest.
 */
class DigistampIdPinsTest {

    @Test fun `the host is the sign-in host, exactly`() {
        assertEquals("id.digistamp.co", DigistampIdPins.HOST)
        assertEquals(app.aroundtheblock.wallet.core.digistamp.DigistampUris.SIGN_IN_HOST, DigistampIdPins.HOST)
    }

    @Test fun `pins are the 2026-12-20 live leaf and intermediate plus the ISRG backups`() {
        assertEquals(
            listOf(
                "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=",
                "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=",
                "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=",
                "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=",
                "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=",
                "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=",
            ),
            DigistampIdPins.PINS,
        )
    }

    @Test fun `no pin this host retired is still live`() {
        val overlap = DigistampIdPins.PINS.intersect(DigistampIdPins.RETIRED_PINS.toSet())
        assertTrue("a retired pin is still in PINS: $overlap", overlap.isEmpty())
    }

    @Test fun `the 2026-12-06 renewal's outgoing leaf and YE2 intermediate are retired for this host`() {
        assertEquals(
            listOf("sha256/4dpnWZ66VWKWEIqNBMK+Q1c+aROvD560F9yvVxr6+H4=", "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y="),
            DigistampIdPins.RETIRED_PINS,
        )
    }

    /** The backups are the same ISRG keys for both hosts; a change to one list's is a change to both, and they are DigiScope's roots. */
    @Test fun `both hosts carry the same ISRG backups`() {
        assertEquals(DigistampPins.PINS.takeLast(4), DigistampIdPins.PINS.takeLast(4))
        assertEquals(DigiScopePins.PINS.toSet(), DigistampPins.PINS.takeLast(4).toSet())
    }

    @Test fun `the DigiStamp pinner holds every pin of this host, for this host only`() {
        val pinner = DigistampPins.certificatePinner()
        assertEquals(
            DigistampIdPins.PINS.toSet(),
            pinner.findMatchingPins(DigistampIdPins.HOST).map { "sha256/" + it.hash.base64() }.toSet(),
        )
        assertEquals(
            DigistampPins.PINS.toSet(),
            pinner.findMatchingPins(DigistampPins.HOST).map { "sha256/" + it.hash.base64() }.toSet(),
        )
        assertTrue(pinner.findMatchingPins("x.id.digistamp.co").isEmpty())
        assertTrue(pinner.findMatchingPins("digistamp.co").isEmpty())
    }
}
