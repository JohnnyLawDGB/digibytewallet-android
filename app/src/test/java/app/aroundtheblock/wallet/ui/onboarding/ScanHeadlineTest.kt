package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import app.aroundtheblock.wallet.core.recovery.DerivationProfile
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DS-FAIL-NOT-EMPTY, the restore's "check other formats" result: DigiScope answering 503, timing
 * out or failing its pin on one path while the others answer empty is "could not finish", not
 * "No funds detected yet", and the path that went unasked is marked, not drawn like an empty one.
 */
class ScanHeadlineTest {

    private val profiles = DerivationProfile.BUILT_INS.take(3)

    private fun result(profile: DerivationProfile, reachable: Boolean, sat: Long = 0L) =
        RecoveryScanService.ProfileResult(
            profile = profile,
            addresses = listOf("dgb1q${profile.label.hashCode()}"),
            derivedAddresses = emptyList(),
            utxos = if (sat > 0) listOf(UtxoEntry("a".repeat(64), 0, sat, "dgb1q", 1L)) else emptyList(),
            rawTxs = emptyMap(),
            reachableBackend = reachable,
        )

    private fun done(vararg r: RecoveryScanService.ProfileResult) = RecoveryScanService.State.Done(r.toList())

    @Test fun one_path_unreachable_and_the_rest_empty_is_incomplete_not_none() {
        val s = done(result(profiles[0], true), result(profiles[1], false), result(profiles[2], true))
        assertEquals(ScanHeadline.INCOMPLETE, ScanHeadline.of(s))
    }

    @Test fun the_unreachable_path_is_marked_unchecked() {
        assertTrue(profileUnchecked(result(profiles[1], reachable = false)))
        assertFalse(profileUnchecked(result(profiles[0], reachable = true)))
        // No addresses derived: nothing was to be asked, so nothing went unasked.
        assertFalse(profileUnchecked(result(profiles[1], reachable = false).copy(addresses = emptyList())))
    }

    /** A path cut short at the scan's cap while still in use is not a finished answer: not "No
     *  funds detected" (review of #355). Found money stays found. */
    @Test fun a_capped_scan_with_nothing_found_is_incomplete() {
        val capped = result(profiles[0], true).copy(capped = true)
        assertEquals(ScanHeadline.INCOMPLETE, ScanHeadline.of(done(capped, result(profiles[1], true))))
        assertEquals(ScanHeadline.FOUND, ScanHeadline.of(done(capped, result(profiles[1], true, sat = 5))))
    }

    @Test fun the_other_headlines_are_unchanged() {
        assertEquals(ScanHeadline.UNREACHABLE, ScanHeadline.of(done(result(profiles[0], false), result(profiles[1], false))))
        assertEquals(ScanHeadline.NONE, ScanHeadline.of(done(result(profiles[0], true), result(profiles[1], true))))
        // Money observed is observed, whatever went unasked beside it (the unasked path is marked).
        assertEquals(ScanHeadline.FOUND, ScanHeadline.of(done(result(profiles[0], true, sat = 5), result(profiles[1], false))))
    }
}
