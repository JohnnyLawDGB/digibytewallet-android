package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import app.aroundtheblock.wallet.core.reconcile.WalletOutpointCode
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 9.3: with the account trees on, Recover funds on this wallet's own phrase never offers to
 * sweep an output the wallet already holds; what it does not hold is offered as today. Without the
 * trees the answer is today's, and no path but BIP44 DGB and BIP49 DGB is ever touched.
 */
class RecoveryScanAccountsOverlayTest {

    private fun profile(label: String) = DerivationProfile.BUILT_INS.single { it.label == label }
    private val bip44 = profile("BIP44 DGB")
    private val bip49 = profile("BIP49 DGB (P2SH-wrapped segwit)")
    private val wrongCoin = profile("BIP44 wrong-coin accident")
    private val legacy = profile("Legacy DigiByte mobile wallet")

    private val both = WatchedAccount.bits(WatchedAccount.entries.toSet())

    private fun utxo(n: Int, sat: Long = 1_000_000L) =
        UtxoEntry(n.toString(16).padStart(2, '0').repeat(32), n, sat, "addr$n", 100L)

    private fun result(p: DerivationProfile, vararg u: UtxoEntry) = RecoveryScanService.ProfileResult(
        profile = p,
        addresses = u.map { it.address },
        derivedAddresses = u.mapIndexed { i, x -> DerivedAddress(x.address, 0, i) },
        utxos = u.toList(),
        rawTxs = emptyMap(),
    )

    /** The wallet holds exactly [held] (as "txid|vout"); every other output is not its. */
    private fun walletHolding(vararg held: UtxoEntry): (Array<String>) -> IntArray? {
        val keys = held.map { "${it.txid}|${it.vout}" }.toSet()
        return { lines -> IntArray(lines.size) { if (lines[it] in keys) WalletOutpointCode.IN_BALANCE else WalletOutpointCode.NOT_HELD } }
    }

    @Test fun `accounts on, a BIP44 hit the wallet holds is removed and one it does not hold stays`() {
        val held = utxo(1)
        val further = utxo(2, 7_000L)
        val done = RecoveryScanService.State.Done(listOf(result(bip44, held, further)))
        val out = OwnAccountsOverlay.apply(done, both, walletHolding(held))
        val r = out.done.results.single()
        assertEquals(listOf(further), r.utxos)
        assertEquals(7_000L, out.done.totalBalanceSat)
        assertEquals(listOf(further), out.done.nonNativeWithFunds.single().utxos)
        assertEquals(listOf(bip44.label), out.beyondWindow)
    }

    @Test fun `accounts on, a BIP49 path wholly held by the wallet offers nothing`() {
        val a = utxo(3)
        val b = utxo(4)
        val out = OwnAccountsOverlay.apply(
            RecoveryScanService.State.Done(listOf(result(bip49, a, b))), both, walletHolding(a, b),
        )
        assertTrue(out.done.nonNativeWithFunds.isEmpty())
        assertEquals(0L, out.done.totalBalanceSat)
        assertTrue(out.beyondWindow.isEmpty())
        assertFalse(out.done.anyBackendUnreachable)
    }

    @Test fun `every way the wallet holds or spent an output keeps it out of the offer`() {
        val known = listOf(
            WalletOutpointCode.SPENT, WalletOutpointCode.IN_BALANCE, WalletOutpointCode.HELD,
            WalletOutpointCode.DIGIDOLLAR, WalletOutpointCode.IMMATURE, WalletOutpointCode.PENDING,
        )
        val us = known.indices.map { utxo(10 + it) }.toTypedArray()
        val out = OwnAccountsOverlay.apply(
            RecoveryScanService.State.Done(listOf(result(bip44, *us))), both,
        ) { lines -> IntArray(lines.size) { known[it] } }
        assertTrue(out.done.results.single().utxos.isEmpty())
        // And "not credited" is not held: a coin past the window in a transaction the wallet has.
        val past = utxo(30)
        val out2 = OwnAccountsOverlay.apply(
            RecoveryScanService.State.Done(listOf(result(bip44, past))), both,
        ) { IntArray(1) { WalletOutpointCode.NOT_CREDITED } }
        assertEquals(listOf(past), out2.done.results.single().utxos)
    }

    @Test fun `accounts off, the result is today's`() {
        val u = utxo(5)
        val done = RecoveryScanService.State.Done(listOf(result(bip44, u), result(bip49, utxo(6))))
        var asked = 0
        val out = OwnAccountsOverlay.apply(done, 0) { asked++; walletHolding(u)(it) }
        assertSame(done, out.done)
        assertEquals(0, asked)
        assertTrue(out.beyondWindow.isEmpty())
    }

    @Test fun `only the tree the wallet counts is filtered`() {
        val a = utxo(7)
        val b = utxo(8)
        val done = RecoveryScanService.State.Done(listOf(result(bip44, a), result(bip49, b)))
        val out = OwnAccountsOverlay.apply(done, WatchedAccount.COINOMI_BIP44.bit, walletHolding(a, b))
        assertTrue(out.done.results[0].utxos.isEmpty())
        assertEquals(listOf(b), out.done.results[1].utxos)
    }

    @Test fun `BIP44 wrong-coin and every other path are never filtered`() {
        val a = utxo(9)
        val b = utxo(10)
        val done = RecoveryScanService.State.Done(listOf(result(wrongCoin, a), result(legacy, b)))
        val out = OwnAccountsOverlay.apply(done, both, walletHolding(a, b))
        assertEquals(listOf(a), out.done.results[0].utxos)
        assertEquals(listOf(b), out.done.results[1].utxos)
        for (p in DerivationProfile.BUILT_INS) {
            val mapped = OwnAccountsOverlay.accountOf(p)
            when (p) {
                bip44 -> assertEquals(WatchedAccount.COINOMI_BIP44, mapped)
                bip49 -> assertEquals(WatchedAccount.COINOMI_BIP49, mapped)
                else -> assertEquals(p.label, null, mapped)
            }
        }
    }

    @Test fun `a wallet that cannot answer offers nothing on its trees and says the path was not checked`() {
        val u = utxo(11)
        val done = RecoveryScanService.State.Done(listOf(result(bip44, u)))
        for (codes in listOf<(Array<String>) -> IntArray?>({ null }, { IntArray(0) }, { error("not loaded") })) {
            val out = OwnAccountsOverlay.apply(done, both, codes)
            assertTrue(out.done.results.single().utxos.isEmpty())
            assertEquals(listOf(bip44.label), out.done.unreachableProfileLabels)
        }
        // A line the wallet could not read: withheld, and the path is not called checked.
        val out = OwnAccountsOverlay.apply(done, both) { IntArray(1) { WalletOutpointCode.UNREADABLE } }
        assertTrue(out.done.results.single().utxos.isEmpty())
        assertEquals(listOf(bip44.label), out.done.unreachableProfileLabels)
    }

    /** CONFLICTED: the wallet holds the making transaction as invalid and counts the output nowhere. */
    @Test fun `a coin the wallet holds only in an invalid transaction is offered like any coin it does not hold`() {
        val u = utxo(12)
        val out = OwnAccountsOverlay.apply(
            RecoveryScanService.State.Done(listOf(result(bip44, u))), both,
        ) { IntArray(1) { WalletOutpointCode.CONFLICTED } }
        assertEquals(listOf(u), out.done.results.single().utxos)
        assertTrue("reported as not checked", out.done.unreachableProfileLabels.isEmpty())
        assertFalse(out.done.anyBackendUnreachable)
        assertEquals(listOf(bip44.label), out.beyondWindow)
    }

    @Test fun `the wallet is asked in its own spelling of each outpoint`() {
        val u = UtxoEntry("AB".repeat(32), 2, 5L, "a", 1L)
        var seen: List<String> = emptyList()
        OwnAccountsOverlay.apply(RecoveryScanService.State.Done(listOf(result(bip44, u))), both) { seen = it.toList(); IntArray(1) }
        assertEquals(listOf("ab".repeat(32) + "|2"), seen)
    }
}
