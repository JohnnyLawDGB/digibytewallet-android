package app.aroundtheblock.wallet.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TX-QUEUE (PR 4): the one definition of "at the tip" (design 5.2), each of its five conditions. */
class SyncTipTest {

    private val cp = 24_600_000L

    private fun at(
        header: Long = cp + 1_000, peer: Long = cp + 1_000, frontier: Long = cp + 1_001,
        rescanning: Boolean = false, band: Boolean = false,
    ) = SyncTip.atTip(header, cp, peer, frontier, rescanning, band)

    @Test fun `all five hold`() = assertTrue(at())

    @Test fun `headers below the newest checkpoint or unread`() {
        assertFalse(at(header = cp - 1, peer = cp - 1, frontier = cp))
        assertFalse(at(header = 0))
    }

    @Test fun `headers more than five blocks behind the peers, or the peers unread`() {
        assertFalse(at(peer = cp + 1_006, frontier = cp + 1_007))
        assertTrue(at(peer = cp + 1_005, frontier = cp + 1_006))
        assertFalse(at(peer = 0))
    }

    @Test fun `headers at the tip and the scan behind - never at the tip`() {
        assertFalse("60,817 blocks unscanned (Note 8, 2026-08-02)", at(frontier = cp + 1_000 - 60_817))
        assertFalse("scanned through peer - 11", at(frontier = cp + 1_000 - 10))
        assertTrue("scanned through peer - 10", at(frontier = cp + 1_000 - 9))
        assertFalse("an unknown frontier is never caught up", at(frontier = 0))
    }

    @Test fun `the bridge's rescan, and an unrecovered band`() {
        assertFalse(at(rescanning = true))
        assertFalse(at(band = true))
    }
}
