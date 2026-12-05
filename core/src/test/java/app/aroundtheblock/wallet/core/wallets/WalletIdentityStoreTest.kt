package app.aroundtheblock.wallet.core.wallets

import app.aroundtheblock.wallet.core.InMemoryPrefs
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.digiid.DigiIdSignIn
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.wipeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Digi-ID properties' store (COINOMI-DIGIID-APP A1): three keys in the wallet's own seed-record
 * prefs; absent reads as the upgrade row; a value that is there and cannot be read is never taken
 * for a default; a write touches only its own keys; a refused commit changes nothing in the
 * process's view.
 */
class WalletIdentityStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)
    private val coinomi = WalletIdentityProperties.forRestored(PhraseSource.COINOMI)

    private fun record() = InMemoryPrefs().apply { seed("seed_record_version", 1); seed("wallet_origin", "restored") }

    @Test fun `the key names are the ones the plan fixed`() {
        assertEquals(
            listOf("digiid_site_key_root", "digiid_digiscope_identity", "digiid_previous_site_key_root"),
            WalletIdentityStore.KEYS,
        )
    }

    @Test fun `absent keys read as the upgrade row`() {
        assertEquals(WalletIdentityStore.Read.Known(WalletIdentityProperties.UPGRADE_ROW), WalletIdentityStore.read(InMemoryPrefs()))
        assertEquals(WalletIdentityStore.Read.Known(WalletIdentityProperties.UPGRADE_ROW), WalletIdentityStore.read(record()))
    }

    @Test fun `the watched accounts are read from their own key`() {
        val r = record().apply { seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49")) }
        assertEquals(WalletIdentityStore.Read.Known(WalletIdentityProperties.forRestoredUnasked(both)), WalletIdentityStore.read(r))
    }

    @Test fun `a round trip on the legacy name and on a wallet's own name`() {
        val prefs = InMemoryPrefsFactory()
        val ctx = wipeTestContext(prefs, tmp.newFolder())
        val on = WalletIdentityProperties.forCreated().withCoinomiSignIn(true)
        for (scope in listOf(WalletScope.legacy(false), WalletScope("0123456789abcdef", true))) {
            val name = WalletStores.seedRecordPrefs(scope)
            val store = ctx.getSharedPreferences(name, 0)
            store.edit().putInt("seed_record_version", 1).commit()
            assertTrue(WalletIdentityStore.write(store, on, holdsRecord = true))
            assertEquals(WalletIdentityStore.Read.Known(on), WalletIdentityStore.read(store))
            val durable = prefs.prefsFor(name).durable
            assertEquals("stored as names, never as the core's numbers", "standard", durable["digiid_site_key_root"])
            assertEquals("site", durable["digiid_digiscope_identity"])
            assertEquals("digibyte", durable["digiid_previous_site_key_root"])
        }
        assertEquals(
            "one wallet's properties are not another's",
            WalletIdentityStore.Read.Known(WalletIdentityProperties.UPGRADE_ROW),
            WalletIdentityStore.read(ctx.getSharedPreferences("dgb_wallet_seed_fedcba9876543210", 0)),
        )
    }

    @Test fun `a value that is there and cannot be read is Unreadable, never a default`() {
        val cases = listOf<Pair<String, Any>>(
            "digiid_site_key_root" to "bitcoin",
            "digiid_site_key_root" to "",
            "digiid_site_key_root" to "STANDARD",
            "digiid_site_key_root" to 2,
            "digiid_digiscope_identity" to "per_site",
            "digiid_digiscope_identity" to 1,
            "digiid_previous_site_key_root" to "later",
            "digiid_previous_site_key_root" to true,
            WatchedAccounts.KEY to mutableSetOf("coinomi_bip44", "a_later_account"),
        )
        for ((key, value) in cases) {
            val r = record().apply { seed("digiid_site_key_root", "standard"); seed("digiid_digiscope_identity", "site"); seed(key, value) }
            assertEquals("$key=$value", WalletIdentityStore.Read.Unreadable(setOf(key)), WalletIdentityStore.read(r))
        }
    }

    // ---- readSignIn: what signing depends on (A3, review note (a) on A1) ----------------------------

    @Test fun `signing reads only the two Digi-ID keys, and absent reads as the upgrade row`() {
        assertEquals(
            WalletIdentityStore.SignInRead.Known(DigiIdSignIn(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED)),
            WalletIdentityStore.readSignIn(record()),
        )
        val r = record().apply { seed("digiid_site_key_root", "standard"); seed("digiid_digiscope_identity", "site") }
        assertEquals(WalletIdentityStore.SignInRead.Known(coinomi.signIn), WalletIdentityStore.readSignIn(r))
    }

    /**
     * Decided in A3: a wallet whose `watched_accounts` (the families' key) or saved previous root this build cannot
     * read still signs in, because neither says which key signs. [WalletIdentityStore.read] answers Unreadable for
     * the whole row in both cases, and a signer that used it would refuse every Digi-ID login for the wallet.
     */
    @Test fun `an unreadable watched_accounts or previous root does not stop signing`() {
        val cases = listOf<Pair<String, Any>>(
            WatchedAccounts.KEY to mutableSetOf("coinomi_bip44", "a_later_account"),
            WatchedAccounts.KEY to "coinomi_bip44",
            "digiid_previous_site_key_root" to "later",
        )
        for ((key, value) in cases) {
            val r = record().apply { seed("digiid_site_key_root", "standard"); seed("digiid_digiscope_identity", "site"); seed(key, value) }
            assertEquals("the whole row is unreadable: $key=$value", WalletIdentityStore.Read.Unreadable(setOf(key)), WalletIdentityStore.read(r))
            assertEquals("signing is not: $key=$value", WalletIdentityStore.SignInRead.Known(coinomi.signIn), WalletIdentityStore.readSignIn(r))
        }
    }

    @Test fun `an unreadable Digi-ID key signs nothing, never a default`() {
        val cases = listOf<Pair<String, Any>>(
            "digiid_site_key_root" to "bitcoin",
            "digiid_site_key_root" to 2,
            "digiid_digiscope_identity" to "per_site",
            "digiid_digiscope_identity" to 1,
        )
        for ((key, value) in cases) {
            val r = record().apply { seed("digiid_site_key_root", "standard"); seed("digiid_digiscope_identity", "site"); seed(key, value) }
            assertEquals("$key=$value", WalletIdentityStore.SignInRead.Unreadable(setOf(key)), WalletIdentityStore.readSignIn(r))
        }
        val both = record().apply { seed("digiid_site_key_root", "later"); seed("digiid_digiscope_identity", "later") }
        assertEquals(
            WalletIdentityStore.SignInRead.Unreadable(setOf("digiid_site_key_root", "digiid_digiscope_identity")),
            WalletIdentityStore.readSignIn(both),
        )
    }

    @Test fun `an unreadable value is not overwritten by a write`() {
        val r = record().apply { seed("digiid_site_key_root", "later") }
        val before = HashMap(r.durable)

        assertFalse(WalletIdentityStore.write(r, coinomi, holdsRecord = true))

        assertEquals(before, r.durable)
        assertEquals(before, r.all)
    }

    @Test fun `a write touches no key it does not own`() {
        val r = record().apply {
            seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44"))
            seed(WatchedAccounts.ADDED_LATER_KEY, true)
            seed("encrypted_seed_v2", "ab")
        }
        val others = r.durable.toMap()

        // Its own value says no account trees: the record's set must stay all the same.
        assertTrue(WalletIdentityStore.write(r, WalletIdentityProperties.UPGRADE_ROW.withCoinomiSignIn(true), holdsRecord = true))

        assertEquals(others, r.durable.filterKeys { it !in WalletIdentityStore.KEYS })
    }

    @Test fun `a refused commit changes nothing in the process's view`() {
        val prefs = InMemoryPrefsFactory()
        val r = prefs.prefsFor("dgb_wallet_seed").apply {
            seed("seed_record_version", 1)
            seed("digiid_site_key_root", "standard")
            seed("digiid_digiscope_identity", "shared")
            seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49"))
        }
        val before = HashMap(r.durable)
        prefs.refuseWritesTo("dgb_wallet_seed")

        assertFalse(WalletIdentityStore.write(r, WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, SiteKeyRoot.STANDARD), holdsRecord = true))

        assertEquals("the file changed", before, r.durable)
        assertEquals("the process reads a value the file never took", before, r.all)
    }

    @Test fun `a write to a file with no record is refused`() {
        val r = InMemoryPrefs()
        assertFalse(WalletIdentityStore.write(r, coinomi, holdsRecord = false))
        assertTrue(r.durable.isEmpty())
    }
}
