package app.aroundtheblock.wallet.core.sync

import app.aroundtheblock.wallet.core.sync.AccountScanPolicy.CoverEvent
import app.aroundtheblock.wallet.core.sync.AccountScanPolicy.RescanCover
import app.aroundtheblock.wallet.core.wallets.WatchedAccount.COINOMI_BIP44
import app.aroundtheblock.wallet.core.wallets.WatchedAccount.COINOMI_BIP49
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owed rule of NATIVE-FOREIGN-FAMILIES (design 8.2), every row. */
class AccountScanPolicyTest {

    private val none = emptySet<app.aroundtheblock.wallet.core.wallets.WatchedAccount>()
    private val both = setOf(COINOMI_BIP44, COINOMI_BIP49)

    @Test fun `nothing watched is never owed`() {
        assertFalse(AccountScanPolicy.owed(hasStoredSyncState = true, watched = none, covered = none))
        assertFalse(AccountScanPolicy.owed(hasStoredSyncState = false, watched = none, covered = none))
        assertFalse(AccountScanPolicy.owed(hasStoredSyncState = true, watched = none, covered = both))
    }

    @Test fun `watched and covered is not owed`() {
        assertFalse(AccountScanPolicy.owed(true, both, both))
        assertFalse(AccountScanPolicy.owed(true, setOf(COINOMI_BIP44), both))
    }

    @Test fun `watched, not covered, nothing stored is not owed - the first sync covers it`() {
        assertFalse(AccountScanPolicy.owed(false, both, none))
    }

    @Test fun `watched, not covered, stored state is owed`() {
        assertTrue(AccountScanPolicy.owed(true, both, none))
        assertTrue(AccountScanPolicy.owed(true, setOf(COINOMI_BIP49), none))
    }

    @Test fun `one account covered and two watched is owed`() {
        assertTrue(AccountScanPolicy.owed(true, both, setOf(COINOMI_BIP44)))
        assertTrue(AccountScanPolicy.owed(true, both, setOf(COINOMI_BIP49)))
    }

    @Test fun `a send is allowed exactly when no scan is owed`() {
        for (stored in listOf(true, false)) for (watched in listOf(none, setOf(COINOMI_BIP44), both)) {
            for (covered in listOf(none, setOf(COINOMI_BIP44), both)) {
                val owed = AccountScanPolicy.owed(stored, watched, covered)
                assertEquals(!owed, AccountScanPolicy.sendAllowed(owed))
            }
        }
        assertFalse(AccountScanPolicy.sendAllowed(owed = true))
        assertTrue(AccountScanPolicy.sendAllowed(owed = false))
    }

    @Test fun `history is never complete while a scan is owed`() {
        assertFalse(AccountScanPolicy.historyComplete(owed = true, syncedToTip = true))
        assertFalse(AccountScanPolicy.historyComplete(owed = true, syncedToTip = false))
        assertFalse(AccountScanPolicy.historyComplete(owed = false, syncedToTip = false))
        assertTrue(AccountScanPolicy.historyComplete(owed = false, syncedToTip = true))
    }

    @Test fun `each of the three events covers what is watched and never uncovers`() {
        for (event in CoverEvent.entries) {
            assertEquals(both, AccountScanPolicy.coveredAfter(event, both))
            assertEquals(both, AccountScanPolicy.coveredAfter(event, setOf(COINOMI_BIP49), setOf(COINOMI_BIP44)))
            assertEquals("covered is add-only", both, AccountScanPolicy.coveredAfter(event, none, both))
            assertFalse(AccountScanPolicy.owed(true, both, AccountScanPolicy.coveredAfter(event, both)))
        }
    }

    @Test fun `what a rescan covers - a stored floor must be carried, and no height is ever guessed`() {
        assertEquals(RescanCover.NOTHING_WATCHED, AccountScanPolicy.rescanCover(true, none, none, 0L))
        assertEquals(RescanCover.ALREADY_COVERED, AccountScanPolicy.rescanCover(true, both, both, 0L))
        assertEquals(RescanCover.ALREADY_COVERED, AccountScanPolicy.rescanCover(true, both, both, 1_000L))
        assertEquals(RescanCover.NEEDS_FLOOR, AccountScanPolicy.rescanCover(true, both, none, 1_000L))
        assertEquals(RescanCover.NEEDS_FLOOR, AccountScanPolicy.rescanCover(false, both, setOf(COINOMI_BIP44), 1_000L))
        assertEquals(RescanCover.FROM_BIRTH, AccountScanPolicy.rescanCover(false, both, none, 0L))
        assertEquals("owed with no floor is never covered by a rescan from a guessed height",
            RescanCover.NOT_COVERED, AccountScanPolicy.rescanCover(true, both, none, 0L))
    }
}
