package app.aroundtheblock.wallet.core.wallets

import app.aroundtheblock.wallet.core.InMemoryPrefs
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.wipeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The `watched_accounts` setting's store (NATIVE-FOREIGN-FAMILIES, design 8.1): a string set in the
 * wallet's own seed-record prefs; absent is none; add-only; a value that is there and cannot be read
 * is never taken for none; a refused commit changes nothing in the process's view; and a record
 * that was not made by a restore can never get it.
 */
class WatchedAccountsStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun restoredRecord() = InMemoryPrefs().apply { seed("wallet_origin", "restored") }

    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)

    @Test fun `the stored names and the key are the ones the approved documents fixed`() {
        assertEquals("watched_accounts", WatchedAccounts.KEY)
        assertEquals("coinomi_bip44", WatchedAccount.COINOMI_BIP44.storedName)
        assertEquals("coinomi_bip49", WatchedAccount.COINOMI_BIP49.storedName)
        assertEquals("a third account needs its own design", 2, WatchedAccount.entries.size)
    }

    @Test fun `absent reads as none`() {
        assertEquals(WatchedAccounts.Read.Known(emptySet()), WatchedAccounts.read(InMemoryPrefs()))
        assertEquals(WatchedAccounts.Read.Known(emptySet()), WatchedAccounts.read(restoredRecord()))
    }

    @Test fun `a round trip on the legacy name and on a wallet's own name`() {
        val prefs = InMemoryPrefsFactory()
        val ctx = wipeTestContext(prefs, tmp.newFolder())
        val legacy = WalletScope.legacy(false)
        val other = WalletScope("0123456789abcdef", true)
        assertEquals("dgb_wallet_seed", WalletStores.seedRecordPrefs(legacy))
        assertEquals("dgb_wallet_seed_0123456789abcdef", WalletStores.seedRecordPrefs(other))
        for (scope in listOf(legacy, other)) {
            val record = ctx.getSharedPreferences(WalletStores.seedRecordPrefs(scope), 0)
            record.edit().putString("wallet_origin", "restored").commit()
            assertTrue(WatchedAccounts.add(record, setOf(WatchedAccount.COINOMI_BIP49)))
            assertEquals(WatchedAccounts.Read.Known(setOf(WatchedAccount.COINOMI_BIP49)), WatchedAccounts.read(record))
            assertEquals(
                "stored as names, never as the core's numbers",
                setOf("coinomi_bip49"), prefs.prefsFor(WalletStores.seedRecordPrefs(scope)).durable[WatchedAccounts.KEY],
            )
        }
        // One wallet's setting is not another's.
        ctx.getSharedPreferences("dgb_wallet_seed_fedcba9876543210", 0).let {
            assertEquals(WatchedAccounts.Read.Known(emptySet()), WatchedAccounts.read(it))
        }
    }

    @Test fun `add never removes`() {
        val record = restoredRecord()
        assertTrue(WatchedAccounts.add(record, setOf(WatchedAccount.COINOMI_BIP44)))
        assertTrue(WatchedAccounts.add(record, setOf(WatchedAccount.COINOMI_BIP49)))
        assertEquals(WatchedAccounts.Read.Known(both), WatchedAccounts.read(record))
        assertTrue("adding nothing is not a removal", WatchedAccounts.add(record, emptySet()))
        assertTrue(WatchedAccounts.add(record, setOf(WatchedAccount.COINOMI_BIP44)))
        assertEquals(WatchedAccounts.Read.Known(both), WatchedAccounts.read(record))
        assertEquals(setOf("coinomi_bip44", "coinomi_bip49"), record.durable[WatchedAccounts.KEY])
    }

    @Test fun `a value that is there and cannot be read is unreadable, never none, and is not overwritten`() {
        val unknownName = restoredRecord().apply { seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "ledger_bip84")) }
        val wrongType = restoredRecord().apply { seed(WatchedAccounts.KEY, "coinomi_bip44") }
        val number = restoredRecord().apply { seed(WatchedAccounts.KEY, 3) }
        for (record in listOf(unknownName, wrongType, number)) {
            val before = record.durable[WatchedAccounts.KEY]
            assertEquals(WatchedAccounts.Read.Unreadable, WatchedAccounts.read(record))
            assertEquals("an unreadable value opens no account tree", 0, WatchedAccounts.bits(WatchedAccounts.read(record)))
            assertFalse("an unreadable value was overwritten", WatchedAccounts.add(record, both))
            assertEquals(before, record.durable[WatchedAccounts.KEY])
            assertEquals(WatchedAccounts.Read.Unreadable, WatchedAccounts.read(record))
        }
    }

    @Test fun `a refused commit changes nothing in the process's view`() {
        val fresh = restoredRecord().apply { refuseWrites = true }
        assertFalse(WatchedAccounts.add(fresh, both))
        assertEquals("the process reads a setting the file never took", WatchedAccounts.Read.Known(emptySet()), WatchedAccounts.read(fresh))
        assertFalse(fresh.durable.containsKey(WatchedAccounts.KEY))

        val one = restoredRecord()
        assertTrue(WatchedAccounts.add(one, setOf(WatchedAccount.COINOMI_BIP44)))
        one.refuseWrites = true
        assertFalse(WatchedAccounts.add(one, setOf(WatchedAccount.COINOMI_BIP49)))
        assertEquals(WatchedAccounts.Read.Known(setOf(WatchedAccount.COINOMI_BIP44)), WatchedAccounts.read(one))
        assertEquals(setOf("coinomi_bip44"), one.durable[WatchedAccounts.KEY])
    }

    @Test fun `a record that was not made by a restore can never get the setting`() {
        val created = InMemoryPrefs().apply { seed("wallet_origin", "created") }
        val before412 = InMemoryPrefs().apply { seed("encrypted_seed", "00") }   // a record that does not say
        for (record in listOf(created, before412, InMemoryPrefs())) {
            assertFalse(WatchedAccounts.add(record, both))
            assertFalse(record.contains(WatchedAccounts.KEY))
            assertFalse(record.durable.containsKey(WatchedAccounts.KEY))
        }
    }
}
