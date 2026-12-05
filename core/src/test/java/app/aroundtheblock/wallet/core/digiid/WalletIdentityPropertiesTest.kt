package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind.SHARED
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind.SITE
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot.DIGIBYTE
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot.STANDARD
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-wallet Digi-ID properties (COINOMI-DIGIID-APP A1): the design's six-row table value for
 * value (`docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md`, amended 2026-12-01), and the
 * toggle's transitions from the plan's A1 table.
 */
class WalletIdentityPropertiesTest {

    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)

    private fun row(root: SiteKeyRoot, scope: DigiScopeIdentityKind, watched: Set<WatchedAccount>, previous: SiteKeyRoot? = null) =
        WalletIdentityProperties(root, scope, watched, previous)

    // ── the design's table ────────────────────────────────────────────────

    @Test fun `upgraded from 4_1_x`() = assertEquals(row(DIGIBYTE, SHARED, emptySet()), WalletIdentityProperties.UPGRADE_ROW)

    @Test fun `created on this device`() = assertEquals(row(DIGIBYTE, SHARED, emptySet()), WalletIdentityProperties.forCreated())

    @Test fun `restored, HoldFast or the DigiByte app`() =
        assertEquals(row(DIGIBYTE, SHARED, emptySet()), WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))

    @Test fun `restored, not sure`() =
        assertEquals(row(DIGIBYTE, SHARED, emptySet()), WalletIdentityProperties.forRestored(PhraseSource.NOT_SURE))

    @Test fun `restored, Coinomi`() =
        assertEquals(row(STANDARD, SITE, both), WalletIdentityProperties.forRestored(PhraseSource.COINOMI))

    @Test fun `restored, another wallet (amended 2026-12-01)`() =
        assertEquals(row(STANDARD, SHARED, both), WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))

    @Test fun `no row but Coinomi's is Coinomi-compatible sign-in`() {
        for (source in PhraseSource.entries) {
            assertEquals(source.name, source == PhraseSource.COINOMI, WalletIdentityProperties.forRestored(source).coinomiSignIn)
        }
        assertFalse(WalletIdentityProperties.forCreated().coinomiSignIn)
    }

    @Test fun `a restore that was not asked signs as the app always has and watches what it was given`() {
        assertEquals(row(DIGIBYTE, SHARED, both), WalletIdentityProperties.forRestoredUnasked(both))
        assertEquals(WalletIdentityProperties.UPGRADE_ROW, WalletIdentityProperties.forRestoredUnasked(emptySet()))
    }

    @Test fun `the stored names are the ones the plan fixed`() {
        assertEquals(listOf("digibyte", "standard"), SiteKeyRoot.entries.map { it.storedName })
        assertEquals(listOf("shared", "site"), DigiScopeIdentityKind.entries.map { it.storedName })
    }

    // ── the toggle ────────────────────────────────────────────────────────

    @Test fun `DIGIBYTE+SHARED on, then off`() {
        val on = row(DIGIBYTE, SHARED, emptySet()).withCoinomiSignIn(true)
        assertEquals(row(STANDARD, SITE, emptySet(), previous = DIGIBYTE), on)
        assertEquals(row(DIGIBYTE, SHARED, emptySet()), on.withCoinomiSignIn(false))
    }

    @Test fun `restored as Coinomi, nothing saved, off`() {
        assertEquals(row(STANDARD, SHARED, both), row(STANDARD, SITE, both).withCoinomiSignIn(false))
    }

    @Test fun `STANDARD+SHARED on, then off`() {
        val on = row(STANDARD, SHARED, both).withCoinomiSignIn(true)
        assertEquals(row(STANDARD, SITE, both, previous = STANDARD), on)
        assertEquals(row(STANDARD, SHARED, both), on.withCoinomiSignIn(false))
    }

    @Test fun `the toggle never changes the watched accounts`() {
        val starts = listOf(
            row(DIGIBYTE, SHARED, emptySet()), row(DIGIBYTE, SHARED, both),
            row(STANDARD, SITE, both), row(STANDARD, SITE, both, DIGIBYTE), row(STANDARD, SHARED, setOf(WatchedAccount.COINOMI_BIP49)),
        )
        for (start in starts) for (on in listOf(true, false)) {
            assertEquals("$start on=$on", start.watchedAccounts, start.withCoinomiSignIn(on).watchedAccounts)
        }
    }

    @Test fun `turning on what is on, or off what is off, changes no key that signs`() {
        val on = row(STANDARD, SITE, both, previous = DIGIBYTE)
        assertEquals(on, on.withCoinomiSignIn(true))
        val off = row(DIGIBYTE, SHARED, emptySet())
        assertEquals(off, off.withCoinomiSignIn(false))
        assertTrue(on.coinomiSignIn)
        assertFalse(off.coinomiSignIn)
    }
}
