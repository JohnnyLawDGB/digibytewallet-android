package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.reconcile.DgbNodeClient
import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import app.aroundtheblock.wallet.core.reconcile.WalletOutpointCode
import app.aroundtheblock.wallet.core.recovery.DerivationProfile
import app.aroundtheblock.wallet.core.recovery.DerivedAddress
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.recovery.SeedProvider
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Design 9.3 on the Recover funds screen, run on the real ViewModel: with the account trees on, the
 * own phrase is never offered a sweep of what the wallet holds; without them the findings are
 * today's; a foreign phrase is never filtered; and "Count these in this wallet" is offered only to a
 * restored wallet's own phrase with the trees off and a find on BIP44 DGB or BIP49 DGB.
 */
class RecoverFundsAccountsOfferTest {

    @get:Rule
    val mainStandIn = MainThreadStandIn()

    private fun profile(label: String) = DerivationProfile.BUILT_INS.single { it.label == label }
    private val bip44 = profile("BIP44 DGB")
    private val bip49 = profile("BIP49 DGB (P2SH-wrapped segwit)")
    private val legacy = profile("Legacy DigiByte mobile wallet")

    private val heldCoin = UtxoEntry("aa".repeat(32), 0, 50_000_000L, "Dheld", 100L)
    private val furtherCoin = UtxoEntry("bb".repeat(32), 1, 3_000_000L, "Dfar", 100L)

    private fun result(p: DerivationProfile, vararg u: UtxoEntry) = RecoveryScanService.ProfileResult(
        profile = p,
        addresses = u.map { it.address },
        derivedAddresses = u.mapIndexed { i, x -> DerivedAddress(x.address, 0, i) },
        utxos = u.toList(),
        rawTxs = emptyMap(),
    )

    private val node: DgbNodeClient = mockk<DgbNodeClient>().also { every { it.endpoint() } returns DgbNodeClient.DEFAULT_BASE_URL }
    private var asked = 0

    private fun viewModel(
        found: List<RecoveryScanService.ProfileResult>,
        bits: Int,
        restored: Boolean = true,
        setting: WatchedAccounts.Read = WatchedAccounts.Read.Known(emptySet()),
    ): RecoverFundsViewModel {
        val scan: RecoveryScanService = mockk(relaxed = true)
        coEvery { scan.scanFromSeed(any()) } returns RecoveryScanService.State.Done(found)
        val wallet: WalletManager = mockk(relaxed = true)
        every { wallet.wasRestored() } returns restored
        every { wallet.watchedAccounts() } returns setting
        return mainStandIn.track(
            RecoverFundsViewModel(
                scanService = scan,
                seedProvider = object : SeedProvider { override fun loadSeed() = ByteArray(64) { 1 } },
                outgoingTxStore = mockk(relaxed = true),
                walletTxPersister = mockk(relaxed = true),
                assetNetworkClient = mockk(relaxed = true),
                assetManager = mockk(relaxed = true),
                nodeClient = node,
                walletManager = wallet,
            ).also { vm ->
                vm.phraseIsValid = { true }
                vm.seedFromPhrase = { _, _ -> ByteArray(64) { 2 } }
                vm.walletAccountBits = { bits }
                // The wallet holds [heldCoin] and nothing else.
                vm.walletOutpointCodes = { lines ->
                    asked++
                    IntArray(lines.size) {
                        if (lines[it] == "${heldCoin.txid}|${heldCoin.vout}") WalletOutpointCode.IN_BALANCE else WalletOutpointCode.NOT_HELD
                    }
                }
            },
        )
    }

    private fun onMain(block: () -> Unit) {
        (mainStandIn.dispatcher.executor as java.util.concurrent.ExecutorService).submit(block).get(5, TimeUnit.SECONDS)
    }

    private fun findingsOf(vm: RecoverFundsViewModel, foreign: Boolean = false): RecoverFundsViewModel.UiState.Findings {
        onMain { if (foreign) vm.classifyForeign("words", null, vm.lookupServer.value) else vm.classify(vm.lookupServer.value) }
        val end = System.currentTimeMillis() + 5_000
        while (vm.state.value !is RecoverFundsViewModel.UiState.Findings && System.currentTimeMillis() < end) Thread.sleep(10)
        onMain { }
        return vm.state.value as? RecoverFundsViewModel.UiState.Findings ?: throw AssertionError("state is ${vm.state.value}")
    }

    private val both = WatchedAccount.bits(WatchedAccount.entries.toSet())
    private val on = WatchedAccounts.Read.Known(WatchedAccount.entries.toSet())

    @Test fun `trees on, nothing the wallet holds is offered for sweep, and what it does not hold is`() {
        val f = findingsOf(viewModel(listOf(result(bip44, heldCoin, furtherCoin)), both, setting = on))
        val offered = f.findings.flatMap { it.utxos }
        assertEquals(listOf(furtherCoin), offered)
        assertEquals(3_000_000L, f.totalSat)
        assertEquals(listOf(bip44.label), f.beyondWindowPaths)
        assertFalse(f.offerCountHere)
    }

    @Test fun `trees on, a path the wallet wholly holds offers no sweep at all`() {
        val f = findingsOf(viewModel(listOf(result(bip49, heldCoin)), both, setting = on))
        assertTrue(f.findings.isEmpty())
        assertTrue(f.beyondWindowPaths.isEmpty())
    }

    @Test fun `trees off, the findings are today's and the wallet is not asked`() {
        asked = 0
        val f = findingsOf(viewModel(listOf(result(bip44, heldCoin, furtherCoin), result(legacy, heldCoin)), 0))
        assertEquals(listOf(listOf(heldCoin, furtherCoin), listOf(heldCoin)), f.findings.map { it.utxos })
        assertEquals(0, asked)
        assertTrue(f.beyondWindowPaths.isEmpty())
    }

    /** A sweep already on its way from here: its coins are not counted or offered a second time. */
    @Test fun `a coin this wallet already spends is not offered again, on either tab`() {
        for (foreign in listOf(false, true)) {
            val vm = viewModel(listOf(result(legacy, heldCoin, furtherCoin)), 0).also { vm ->
                // Another wallet's coins: the codes say NOT_HELD of them, spent or not.
                vm.walletOutpointCodes = { lines -> IntArray(lines.size) { WalletOutpointCode.NOT_HELD } }
                vm.spentOutpoints = { lines -> IntArray(lines.size) { if (lines[it] == "${heldCoin.txid}|${heldCoin.vout}") 1 else 0 } }
            }
            val f = findingsOf(vm, foreign)
            assertEquals(listOf(furtherCoin), f.findings.flatMap { it.utxos })
            assertEquals(furtherCoin.amountSatoshi, f.totalSat)
        }
    }

    @Test fun `a foreign phrase is never filtered by what this wallet holds`() {
        asked = 0
        val f = findingsOf(viewModel(listOf(result(bip44, heldCoin)), both, setting = on), foreign = true)
        assertEquals(listOf(heldCoin), f.findings.flatMap { it.utxos })
        assertEquals(0, asked)
        assertFalse(f.offerCountHere)
    }

    @Test fun `count here is offered for a restored wallet's own BIP44 or BIP49 find with the trees off`() {
        assertTrue(findingsOf(viewModel(listOf(result(bip44, furtherCoin)), 0)).offerCountHere)
        assertTrue(findingsOf(viewModel(listOf(result(bip49, furtherCoin)), 0)).offerCountHere)
    }

    @Test fun `and nowhere else`() {
        // A created wallet.
        assertFalse(findingsOf(viewModel(listOf(result(bip44, furtherCoin)), 0, restored = false)).offerCountHere)
        // The trees already on, also while their scan is owed (loaded without them).
        assertFalse(findingsOf(viewModel(listOf(result(bip44, furtherCoin)), 0, setting = on)).offerCountHere)
        // A setting that cannot be read.
        assertFalse(findingsOf(viewModel(listOf(result(bip44, furtherCoin)), 0, setting = WatchedAccounts.Read.Unreadable)).offerCountHere)
        // A find on another path only.
        assertFalse(findingsOf(viewModel(listOf(result(legacy, furtherCoin)), 0)).offerCountHere)
        // A foreign phrase.
        assertFalse(findingsOf(viewModel(listOf(result(bip44, furtherCoin)), 0), foreign = true).offerCountHere)
    }

    @Test fun `the re-scan after an asset split goes through the same filter`() {
        val code = KotlinSourceGate.of(
            File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsViewModel.kt").readText(),
        ).code
        assertTrue(code.contains("current = if (isForeign) unspentHere(rescanned).allWithFunds else ownOffer(rescanned).done.nonNativeWithFunds"))
        // Every own-phrase answer is offered through ownOffer: no other read of nonNativeWithFunds of a raw scan.
        assertEquals(listOf("o.nonNativeWithFunds"), Regex("""\b\w+\.nonNativeWithFunds""").findAll(code).map { it.value }.distinct()
            .filter { it != "done.nonNativeWithFunds" }.toList())
    }

    /** The English text promises only what holds: the wallet counts what its search reaches. */
    @Test fun `the offer and the label say what the wallet really counts`() {
        val xml = File("src/main/res/values/strings_wallet.xml").readText()
        fun en(key: String) = Regex("""<string name="$key">([^<]*)</string>""").find(xml)!!.groupValues[1]
        val sub = en("recover_count_here_sub")
        assertFalse(sub, sub.contains("this wallet spends them"))
        assertTrue(sub, sub.contains("within its search") && sub.contains("still offers"))
        val beyond = en("recover_beyond_window")
        assertTrue(beyond, beyond.contains("date you chose") && beyond.contains("not finished"))
        // Examples, not a closed list: a coin the wallet holds only in an invalid transaction fits none.
        assertTrue(beyond, beyond.contains("For example:"))
    }

    /** The offer only navigates: the flow behind it asks for the date and the PIN, and sends nothing. */
    @Test fun `count here opens the account-trees flow and nothing else`() {
        val screen = KotlinSourceGate.of(
            File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsScreen.kt").readText(),
        )
        val body = screen.calls("FindingsBody").single().named.getValue("onCountHere")
        assertEquals(
            """if (s.offerCountHere) ({ navController.navigate("watch_accounts") { launchSingleTop = true } }) else null""",
            body,
        )
    }
}
