package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.recovery.DigiDollarScan
import app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DS-FAIL-NOT-EMPTY: Recover funds says "No recoverable funds found" only over a scan that
 * answered every question. In DigiScope's stage 1 the DigiDollar lookup answers 503, times out or
 * fails its pin: [DigiDollarScan.Result.reachable] is then false (or the scan carries no result at
 * all), and the screen showed the amber "DigiDollar could not be checked" card with the green
 * "No recoverable funds found" under it.
 */
class EmptyFindingsTest {

    private fun dd(cents: Long = 0L, reachable: Boolean = true) =
        DigiDollarScan.Result(cents = cents, holdings = emptyList(), reachable = reachable, unlocatableCents = 0L)

    @Test fun an_unchecked_digidollar_lookup_is_not_none_found() {
        val v = EmptyFindings.of(emptyList(), emptyList(), verdict = null, digiDollar = dd(reachable = false))
        assertEquals(EmptyFindings.DIGIDOLLAR_UNCHECKED, v)
        assertTrue(v.incomplete)
    }

    /** An entered phrase whose DigiDollar lookup threw carries no result: shown as unchecked. */
    @Test fun a_foreign_scan_with_no_digidollar_result_shows_it_unchecked() {
        val shown = foreignDigiDollarShown(null)
        assertEquals(false, shown?.reachable)
        assertEquals(EmptyFindings.DIGIDOLLAR_UNCHECKED, EmptyFindings.of(emptyList(), emptyList(), null, shown))
        // A result the scan did make is shown as it is.
        assertEquals(dd(), foreignDigiDollarShown(dd()))
    }

    /** The passphrase hint ("nothing found with this passphrase") is a complete-scan answer too. */
    @Test fun the_passphrase_hint_waits_for_digidollar() {
        assertEquals(EmptyFindings.DIGIDOLLAR_UNCHECKED,
            EmptyFindings.of(emptyList(), emptyList(), PassphraseScanVerdict.Outcome.NONE_ANYWHERE, dd(reachable = false)))
    }

    @Test fun every_question_answered_is_none_found() {
        assertEquals(EmptyFindings.NONE_FOUND, EmptyFindings.of(emptyList(), emptyList(), null, dd()))
        // The own-wallet tab carries no DigiDollar result on purpose (those dollars are this
        // wallet's own): nothing was left unasked on this screen's account.
        assertEquals(EmptyFindings.NONE_FOUND, EmptyFindings.of(emptyList(), emptyList(), null, null))
        assertFalse(EmptyFindings.NONE_FOUND.incomplete)
        assertEquals(EmptyFindings.PASSPHRASE_TYPO,
            EmptyFindings.of(emptyList(), emptyList(), PassphraseScanVerdict.Outcome.NONE_ANYWHERE, dd()))
    }

    @Test fun unreached_and_capped_paths_stay_incomplete() {
        assertEquals(EmptyFindings.PATHS_UNCHECKED, EmptyFindings.of(listOf("BIP49"), emptyList(), null, dd()))
        assertEquals(EmptyFindings.PATHS_CAPPED, EmptyFindings.of(emptyList(), listOf("BIP84"), null, dd()))
        assertEquals(EmptyFindings.PATHS_UNCHECKED, EmptyFindings.of(listOf("BIP49"), emptyList(), null, dd(reachable = false)))
    }

    /**
     * The verdict's own `incomplete` decides between "typo" and "could not finish" (it is computed
     * in the ViewModel from the same scan): it must count an unchecked DigiDollar lookup.
     */
    @Test fun the_passphrase_verdict_counts_digidollar_as_incomplete() {
        assertTrue(scanIncomplete(emptyList(), emptyList(), dd(reachable = false)))
        assertTrue(scanIncomplete(emptyList(), emptyList(), null))
        assertFalse(scanIncomplete(emptyList(), emptyList(), dd()))
        assertEquals(PassphraseScanVerdict.Outcome.INCOMPLETE,
            PassphraseScanVerdict.of(0L, null, scanIncomplete(emptyList(), emptyList(), foreignDigiDollarShown(null))))
    }
}
