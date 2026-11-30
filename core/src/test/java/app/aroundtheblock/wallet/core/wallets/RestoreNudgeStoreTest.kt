package app.aroundtheblock.wallet.core.wallets

import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.wipeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The restored-but-empty card's closed answer is durable and belongs to one wallet. */
class RestoreNudgeStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val prefs = InMemoryPrefsFactory()
    private val ctx by lazy { wipeTestContext(prefs, tmp.root) }
    private val b = WalletScope("0123456789abcdef", testnet = false)
    private val legacy = WalletScope.legacy(testnet = false)

    @Test fun `a card is open until it is closed, and then stays closed`() {
        assertFalse(RestoreNudgeStore.isClosed(ctx, b))
        assertTrue(RestoreNudgeStore.close(ctx, b))
        assertTrue(RestoreNudgeStore.isClosed(ctx, b))
    }

    @Test fun `closing one wallet's card leaves the other wallet's open`() {
        assertTrue(RestoreNudgeStore.close(ctx, b))
        assertFalse(RestoreNudgeStore.isClosed(ctx, legacy))
        assertTrue(RestoreNudgeStore.close(ctx, legacy))
        assertTrue(RestoreNudgeStore.isClosed(ctx, b))
    }

    @Test fun `the store is on the per-wallet, per-network erase list under its own name`() {
        assertTrue("dgb_restore_nudge" in WalletStores.WALLET_AND_NETWORK_PREFS)
        assertEquals("dgb_restore_nudge", WalletStores.prefsName("dgb_restore_nudge", legacy))
        assertEquals("dgb_restore_nudge_testnet", WalletStores.prefsName("dgb_restore_nudge", WalletScope.legacy(testnet = true)))
        assertEquals("dgb_restore_nudge_0123456789abcdef", WalletStores.prefsName("dgb_restore_nudge", b))
    }

    /** Legacy's one seed serves both networks: a testnet transaction must not close its mainnet card. */
    @Test fun `closing the card on testnet leaves the same wallet's mainnet card open`() {
        assertTrue(RestoreNudgeStore.close(ctx, WalletScope.legacy(testnet = true)))
        assertTrue(RestoreNudgeStore.isClosed(ctx, WalletScope.legacy(testnet = true)))
        assertFalse(RestoreNudgeStore.isClosed(ctx, legacy))
    }

    @Test fun `a write that does not land says so`() {
        prefs.refuseWritesTo(WalletStores.prefsName("dgb_restore_nudge", b))
        assertFalse(RestoreNudgeStore.close(ctx, b))
    }
}
