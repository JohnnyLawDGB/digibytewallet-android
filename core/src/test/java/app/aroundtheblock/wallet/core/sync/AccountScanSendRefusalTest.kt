package app.aroundtheblock.wallet.core.sync

import android.util.Log
import app.aroundtheblock.wallet.core.CoinSelector
import app.aroundtheblock.wallet.core.DigiDollarPrepareResult
import app.aroundtheblock.wallet.core.PrepareResult
import app.aroundtheblock.wallet.core.RecordingSpendNative
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.send.DigiDollarSendState
import app.aroundtheblock.wallet.core.send.FeeRequest
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * NATIVE-FOREIGN-FAMILIES, design 8.2 and risk 6: a wallet whose account trees are on and whose scan
 * is owed cannot send.
 *
 * The state under test is the one a `false` return of the rebuild, or a process killed after the
 * setting's commit, leaves: `watched_accounts` written, this network's stored history never matched
 * against the new trees, and the wallet still reading as synced. In it every build from the wallet's
 * coins is refused in the one function they all pass ([SpendPreflight.completed]) before the pass,
 * so no coin is read, nothing is built, signed, reserved or published. The app's one entry before
 * the credential prompt asks the same question (`AccountScanSpendEntryTest`, app module).
 *
 * Red arm: [`a gate that answers yes while the scan is owed lets the send through`].
 */
class AccountScanSendRefusalTest {

    @get:Rule val tmp = TemporaryFolder()

    private val native = RecordingSpendNative()
    private var passRuns = 0

    private fun builder() = TransactionBuilder(
        CoinSelector(), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        beforeSpend = { passRuns++ },
        native = native,
    )

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        native.quotes["tx@100000"] = longArrayOf(23_200, 208)
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        ActiveWallet.resetForTest()
        SpendPreflight.clearSendGate()
    }

    @After fun tearDown() {
        SpendPreflight.clearSendGate()
        ActiveWallet.resetForTest()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        unmockkStatic(Log::class)
    }

    /** The setting written and no rebuild run. */
    private fun owedWallet(scope: WalletScope = WalletScope.legacy(false)) =
        AccountScanFixture(tmp.newFolder(), scope).restoredAndSynced().watch("coinomi_bip44", "coinomi_bip49").scanFloor(20_000_000L)

    /** What a native call that builds, reads coins for, signs or publishes a spend leaves in the record. */
    private fun spendSteps(): List<String> = native.events.filter { e ->
        listOf("create@", "quote ", "outputs", "sign ", "broadcast ", "previewDigiDollar", "sendApprovedDigiDollar").any { e.startsWith(it) }
    }

    @Test fun `the setting written and no rebuild is owed, and a send is not allowed`() {
        val f = owedWallet()
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope))
        assertTrue("precondition: the wallet still reads as synced, which is why the screens would let it send",
            f.sync.getBoolean("has_synced", false))
    }

    @Test fun `a DGB send is refused at review - nothing is built and the pass does not run`() = runTest {
        val f = owedWallet()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }

        val r = builder().prepareTransaction(ADDR, 150_000_000L, FeeRequest.Default)

        assertEquals(PrepareResult.Error(SpendPreflight.NOT_SENT), r)
        assertEquals("a spend step ran for a wallet whose scan is owed", emptyList<String>(), spendSteps())
        assertEquals("the pass read the wallet's coins before the refusal", 0, passRuns)
    }

    @Test fun `a DGB send reviewed before the scan became owed is not signed after`() = runTest {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }
        val ready = builder().prepareTransaction(ADDR, 150_000_000L, FeeRequest.Default)
        assertTrue("precondition: with no account tree the review prepares a send: $ready", ready is PrepareResult.Ready)
        native.events.clear(); passRuns = 0

        f.watch("coinomi_bip44").scanFloor(20_000_000L)   // the setting lands while the confirmation is up
        val r = builder().sendPrepared((ready as PrepareResult.Ready).send)

        assertEquals(TxResult.Error(SpendPreflight.NOT_SENT), r)
        assertEquals(emptyList<String>(), spendSteps())
        assertEquals(0, passRuns)
    }

    @Test fun `a DigiDollar send is refused at review and after the prompt`() = runTest {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }
        val ready = builder().prepareDigiDollar(TD, 500L)
        assertTrue("precondition: $ready", ready is DigiDollarPrepareResult.Ready)
        native.events.clear(); passRuns = 0

        f.watch("coinomi_bip49").scanFloor(20_000_000L)
        val review = builder().prepareDigiDollar(TD, 500L)
        val sent = builder().sendDigiDollar((ready as DigiDollarPrepareResult.Ready).send)

        assertEquals(DigiDollarPrepareResult.Error(SpendPreflight.NOT_SENT), review)
        assertTrue("a DigiDollar transfer went out: $sent", sent is DigiDollarSendState.NotSent)
        assertEquals(emptyList<String>(), spendSteps())
        assertEquals(0, passRuns)
    }

    @Test fun `an asset send's plan is refused in the same function, before its pass`() = runTest {
        val f = owedWallet()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }
        var assetPassRan = false

        // AssetManager.planAssetTransfer: `if (!SpendPreflight.completed(pass)) return notPlanned(...)`,
        // ahead of every coin read (SpendPreflightWiringTest pins that order).
        assertFalse(SpendPreflight.completed { assetPassRan = true })
        assertFalse("the asset layer's pass ran for a wallet whose scan is owed", assetPassRan)
    }

    @Test fun `a gate that cannot answer refuses`() = runTest {
        SpendPreflight.installSendGate { error("the record could not be read") }
        var ran = false
        assertFalse(SpendPreflight.completed { ran = true })
        assertFalse(ran)

        // And a state that cannot be read is a refusal, not a pass.
        val broken = mockk<android.content.Context>()
        every { broken.getSharedPreferences(any(), any()) } throws IllegalStateException("no storage")
        assertFalse(AccountScan.sendAllowed(broken, WalletScope.legacy(false)))
    }

    @Test fun `the gate installed at process start asks for the active wallet`() = runTest {
        val f = owedWallet()
        AccountScan.installSendGate(f.ctx)
        assertTrue(SpendPreflight.isSendGateInstalled)
        var ran = false
        assertFalse("the process's own gate let a send through while the scan is owed", SpendPreflight.completed { ran = true })
        assertFalse(ran)
    }

    @Test fun `another wallet's owed scan refuses nothing here, and this one's refuses on its own stores`() = runTest {
        val other = WalletScope("0123456789abcdef", false)
        val f = AccountScanFixture(tmp.newFolder(), other).restoredAndSynced().watch("coinomi_bip44").scanFloor(20_000_000L)
        assertFalse(AccountScan.sendAllowed(f.ctx, other))
        assertTrue("the legacy wallet on the same device is not owed anything", AccountScan.sendAllowed(f.ctx, WalletScope.legacy(false)))
        assertTrue("its testnet history is another network's", AccountScan.sendAllowed(f.ctx, WalletScope("0123456789abcdef", true)))
    }

    @Test fun `after the rebuild returns true the scan is no longer owed and the wallet no longer reads as synced`() = runTest {
        val f = owedWallet()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }
        assertFalse(SpendPreflight.completed { })

        assertTrue(f.walletManager().rebuildForAccounts(20_000_000L))

        assertEquals(setOf("coinomi_bip44", "coinomi_bip49"), f.covered())
        assertFalse(AccountScan.owed(f.ctx, f.scope))
        assertTrue(SpendPreflight.completed { })
        // From here the refusal is the ordinary one: the wallet is not synced until the scan reaches the tip.
        assertFalse(f.sync.contains("has_synced"))
    }

    @Test fun `a rebuild that returns false leaves the scan owed and the send refused`() = runTest {
        val f = owedWallet()
        SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }

        assertFalse(f.walletManager(stopSync = { error("the session did not stop") }).rebuildForAccounts(20_000_000L))

        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertEquals(emptySet<String>(), f.covered())
        assertFalse(SpendPreflight.completed { })
        assertEquals(PrepareResult.Error(SpendPreflight.NOT_SENT), builder().prepareTransaction(ADDR, 150_000_000L, FeeRequest.Default))
        assertEquals(emptyList<String>(), spendSteps())
    }

    // ── a setting that cannot be read is never "none" ─────────────────────

    @Test fun `a setting that cannot be read refuses every send, synced or not, owed or not`() = runTest {
        for (stored in listOf(true, false)) {
            val f = AccountScanFixture(tmp.newFolder())
            if (stored) f.restoredAndSynced()
            f.record.edit().putStringSet("watched_accounts", mutableSetOf("coinomi_bip44", "a_later_account")).commit()
            val state = AccountScan.state(f.ctx, f.scope)
            assertFalse("precondition: with no account it can name, nothing reads as owed", state.owed)
            assertFalse(state.settingReadable)

            assertFalse("a send is allowed while the wallet does not know whether trees are on", AccountScan.sendAllowed(f.ctx, f.scope))
            SpendPreflight.installSendGate { AccountScan.sendAllowed(f.ctx, f.scope) }
            assertEquals(PrepareResult.Error(SpendPreflight.NOT_SENT), builder().prepareTransaction(ADDR, 150_000_000L, FeeRequest.Default))
            assertEquals(emptyList<String>(), spendSteps())
            assertEquals(0, passRuns)
        }
        assertFalse(AccountScanPolicy.sendAllowed(owed = false, settingReadable = false))
        assertFalse(AccountScanPolicy.historyComplete(owed = false, syncedToTip = true, settingReadable = false))
        assertTrue(AccountScanPolicy.sendAllowed(owed = false, settingReadable = true))
    }

    @Test fun `a sync that starts while the setting cannot be read drops what was covered, so a scan is owed once it reads again`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, setOf("coinomi_bip44"), f.scope))
        assertTrue("precondition: covered, so sends are allowed", AccountScan.sendAllowed(f.ctx, f.scope))

        // The value becomes unreadable; the wallet opens with three trees and a sync starts.
        f.record.edit().putStringSet("watched_accounts", mutableSetOf("coinomi_bip44", "a_later_account")).commit()
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, wasSynced = true, savedTip = 24_000_000L, scope = f.scope))
        assertEquals("history stored without the trees is still recorded as scanned with them", emptySet<String>(), f.covered())
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope))

        // It reads again: the history stored meanwhile was matched without the tree.
        f.watch("coinomi_bip44")
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope))
    }

    @Test fun `a sync start with a readable setting drops nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, setOf("coinomi_bip44"), f.scope))
        AccountScan.coverAtFirstSync(f.ctx, wasSynced = true, savedTip = 24_000_000L, scope = f.scope)
        assertEquals(setOf("coinomi_bip44"), f.covered())
        val none = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        AccountScan.coverAtFirstSync(none.ctx, wasSynced = true, savedTip = 24_000_000L, scope = none.scope)
        assertTrue("a wallet with no account tree had its rebuild record written", !none.rebuild.contains("accounts_covered"))
    }

    // ── red arm ───────────────────────────────────────────────────────────

    @Test fun `a gate that answers yes while the scan is owed lets the send through`() = runTest {
        val f = owedWallet()
        assertTrue("precondition: the scan is owed", AccountScan.owed(f.ctx, f.scope))
        // The unfixed shape: the policy's answer ignored.
        SpendPreflight.installSendGate { AccountScanPolicy.sendAllowed(owed = false) }

        val r = builder().prepareTransaction(ADDR, 150_000_000L, FeeRequest.Default)

        assertTrue("the comparison arm did not build: the cases above could not tell a refusal from a broken fixture", r is PrepareResult.Ready)
        assertTrue(spendSteps().any { it.startsWith("create@") })
        assertEquals(1, passRuns)
    }

    // ── source gates ──────────────────────────────────────────────────────

    private fun code(rel: String): String = File("src/main/java/app/aroundtheblock/wallet/core/$rel").readLines()
        .map { it.substringBefore("//") }
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n")

    @Test fun `the one function every build passes asks the gate before the pass`() {
        val preflight = code("TransactionBuilder.kt").substringAfter("suspend fun completed(").substringBefore("private fun notFinished(")
        val gate = preflight.indexOf("sendGateAllows()")
        val pass = preflight.indexOf("pass()")
        assertTrue("scanner is blind", gate >= 0 && pass >= 0)
        assertTrue("the pass runs before the gate is asked", gate < pass)
    }

    @Test fun `each build entry goes through that function`() {
        val builder = code("TransactionBuilder.kt")
        for ((from, to) in listOf(
            "suspend fun prepareTransaction(" to "suspend fun sendPrepared(",
            "suspend fun sendPrepared(" to "suspend fun prepareDigiDollar(",
            "suspend fun prepareDigiDollar(" to "suspend fun sendDigiDollar(",
            "suspend fun sendDigiDollar(" to "suspend fun awaitDelivery(",
        )) {
            val start = builder.indexOf(from)
            val end = builder.indexOf(to, start + 1)
            assertTrue("scanner is blind: $from", start >= 0 && end > start)
            assertTrue("$from builds without the pre-spend check", builder.substring(start, end).contains("SpendPreflight.completed(beforeSpend)"))
        }
        val plan = code("asset/AssetManager.kt").substringAfter("suspend fun planAssetTransfer(").substringBefore("suspend fun previewAssetTransferFee(")
        assertTrue("the asset plan builds without the pre-spend check", plan.contains("SpendPreflight.completed(pass)"))
    }

    @Test fun `the gate is the policy's answer over the active wallet's stores`() {
        val scan = code("sync/AccountScan.kt")
        val allowed = scan.substringAfter("fun sendAllowed(").substringBefore("fun installSendGate(")
        assertTrue(allowed.contains("state(context, scope).sendAllowed"))
        assertTrue(scan.contains("val sendAllowed: Boolean get() = AccountScanPolicy.sendAllowed(owed, settingReadable)"))
        val install = scan.substringAfter("fun installSendGate(").substringBefore("fun coveredByRebuild(")
        assertTrue(install.contains("SpendPreflight.installSendGate { sendAllowed(app) }"))
        assertTrue("a store is named without the wallet's scope", !scan.contains("getSharedPreferences(\"dgb_"))
    }

    private companion object {
        const val ADDR = "dgb1qrecipient"
        const val TD = "TDrecipientDigiDollarAddress"
    }
}
