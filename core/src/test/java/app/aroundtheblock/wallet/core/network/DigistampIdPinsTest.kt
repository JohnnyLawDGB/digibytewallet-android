package app.aroundtheblock.wallet.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pin set of DigiStamp's Digi-ID sign-in host (MARKET-SIGNIN-ID-HOST): the issuer's
 * roots, and nothing this host has retired. Live-chain agreement is checked
 * by scripts/check-pins-live.sh; the platform copy by PlatformPinSetParityTest.
 */
class DigistampIdPinsTest {

    @Test fun `the host is the sign-in host, exactly`() {
        assertEquals("id.digistamp.co", DigistampIdPins.HOST)
        assertEquals(app.aroundtheblock.wallet.core.digistamp.DigistampUris.SIGN_IN_HOST, DigistampIdPins.HOST)
    }

    @Test fun `the pins are the issuer's roots and nothing else`() {
        assertEquals(DigiScopePins.PINS, DigistampIdPins.PINS)
    }

    @Test fun `no pin this host retired is still live`() {
        val overlap = DigistampIdPins.PINS.intersect(DigistampIdPins.RETIRED_PINS.toSet())
        assertTrue("a retired pin is still in PINS: $overlap", overlap.isEmpty())
    }

    @Test fun `every leaf and intermediate this host had pinned is retired for it`() {
        assertEquals(
            listOf(
                "sha256/4dpnWZ66VWKWEIqNBMK+Q1c+aROvD560F9yvVxr6+H4=",
                "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=",
                "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=",
                "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=",
            ),
            DigistampIdPins.RETIRED_PINS,
        )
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
