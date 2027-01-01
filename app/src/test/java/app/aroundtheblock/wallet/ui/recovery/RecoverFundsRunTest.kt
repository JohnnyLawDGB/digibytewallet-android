package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.reconcile.DgbNodeClient
import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import app.aroundtheblock.wallet.core.recovery.DerivationProfile
import app.aroundtheblock.wallet.core.recovery.DerivedAddress
import app.aroundtheblock.wallet.core.recovery.DestResolution
import app.aroundtheblock.wallet.core.recovery.DigiDollarScan
import app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService
import app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut
import app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.Move
import app.aroundtheblock.wallet.core.recovery.LegacySweepService
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.recovery.SeedProvider
import app.aroundtheblock.wallet.core.recovery.SweepDestination
import app.aroundtheblock.wallet.ui.recovery.RecoverFundsViewModel.UiState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * What a run of Recover funds hands to the steps that move coins, and what it makes of their answers (KOMODO-PHRASE).
 * The real [RecoverFundsViewModel], driven as the screen drives it; the scan, the asset move and the sweep are
 * stand-ins that note what they were given.
 */
class RecoverFundsRunTest {

    @get:Rule
    val mainStandIn = MainThreadStandIn()

    private val coin = UtxoEntry("cc".repeat(32), 0, 50_000_000L, "Dcoin", 100L)
    private val split = UtxoEntry("dd".repeat(32), 1, 9_000_000L, "Dcoin", 101L)

    private fun found(vararg u: UtxoEntry, dollars: DigiDollarScan.Result? = null) = RecoveryScanService.State.Done(
        listOf(
            RecoveryScanService.ProfileResult(
                DerivationProfile.BUILT_INS.single { it.label == "Legacy DigiByte mobile wallet" },
                listOf("Dcoin"), listOf(DerivedAddress("Dcoin", 0, 0)), u.toList(), emptyMap(),
            ),
        ),
        digiDollar = dollars,
    )

    /** What the server holds, and the scan service's memory of it: a second scan repeats the first until told. */
    private var server = found(coin)
    private var remembered: RecoveryScanService.State.Done? = null
    private var requests = 0
    private val scanned = MutableStateFlow<RecoveryScanService.State>(RecoveryScanService.State.Idle)
    private val scan: RecoveryScanService = mockk(relaxed = true) {
        every { state } returns scanned
        every { forgetAnswers() } answers { remembered = null }
        coEvery { scanFromSeed(any()) } answers {
            val answer = remembered ?: server.also { requests++; remembered = it }
            answer.also { scanned.value = it }
        }
    }

    private val moveResults = ArrayDeque<ForeignAssetTransferService.Result>()
    private val movedToSelf = mutableListOf<Boolean>()
    private val mover: ForeignAssetTransferService = mockk {
        coEvery { moveAssets(any(), any(), any(), any(), any(), any()) } answers {
            movedToSelf += arg<Boolean>(3)
            moveResults.removeFirstOrNull() ?: ForeignAssetTransferService.Result(emptyList())
        }
    }

    private val sweptWithout = mutableListOf<Set<String>>()
    private val sweeper: LegacySweepService = mockk {
        coEvery { sweepFromSeed(any(), any(), any(), any(), any(), any(), any()) } answers {
            sweptWithout += arg<Set<String>>(4)
            LegacySweepService.Result(emptyList())
        }
    }

    private fun made() = RecoverFundsViewModel(
        scanService = scan,
        seedProvider = object : SeedProvider { override fun loadSeed() = ByteArray(64) { 1 } },
        outgoingTxStore = mockk(relaxed = true),
        walletTxPersister = mockk(relaxed = true),
        assetNetworkClient = mockk(relaxed = true),
        assetManager = mockk(relaxed = true),
        nodeClient = mockk<DgbNodeClient>().also { every { it.endpoint() } returns DgbNodeClient.DEFAULT_BASE_URL },
        walletManager = mockk(relaxed = true),
    )

    private fun viewModel() = mainStandIn.track(made()).also { vm ->
        vm.phraseIsValid = { true }
        vm.seedFromPhrase = { _, _ -> ByteArray(64) { 2 } }
        vm.destinationResolver = { DestResolution.Ok("dgb1qdestination") }
        vm.walletAccountBits = { 0 }
        vm.spentOutpoints = { IntArray(it.size) }
        vm.assetMoverOf = { mover }
        vm.sweeperOf = { sweeper }
        vm.fanOutPollMs = 1
    }

    private fun onMain(block: () -> Unit) {
        (mainStandIn.dispatcher.executor as ExecutorService).submit(block).get(5, TimeUnit.SECONDS)
    }

    private inline fun <reified S : UiState> after(vm: RecoverFundsViewModel, noinline step: () -> Unit): S {
        onMain(step)
        val end = System.currentTimeMillis() + 5_000
        while (vm.state.value !is S && System.currentTimeMillis() < end) Thread.sleep(5)
        onMain { }
        return vm.state.value as? S ?: throw AssertionError("state is ${vm.state.value}; uncaught: ${mainStandIn.escaped}")
    }

    private fun scanOwn(vm: RecoverFundsViewModel): UiState.Findings = after(vm) { vm.classify(vm.lookupServer.value) }
    private fun scanPhrase(vm: RecoverFundsViewModel): UiState.Findings = after(vm) { vm.classifyForeign("words", null, vm.lookupServer.value) }

    private fun phraseRun(vm: RecoverFundsViewModel = viewModel()): UiState.Done {
        scanPhrase(vm)
        return after(vm) { vm.sweepForeign() }
    }

    // ---- where the assets go --------------------------------------------------------------------

    @Test fun `the asset move is told whether the destination is this wallet`() {
        for ((to, self) in listOf(SweepDestination.External("dgb1qoutside") to false, SweepDestination.Native to true)) {
            val vm = viewModel()
            scanOwn(vm)
            val done = after<UiState.Done>(vm) { vm.sweep(to) }
            assertEquals(self, movedToSelf.last())
            assertEquals(!self, done.toOutside)
        }
        phraseRun()
        assertEquals("another phrase always comes into this wallet", listOf(false, true, true), movedToSelf)
    }

    // ---- a scan the user starts -----------------------------------------------------------------

    @Test fun `a tap on Scan asks the server, once, and shows coins that arrived since`() {
        for (go in listOf(::scanOwn, ::scanPhrase)) {
            server = found(coin); remembered = null; requests = 0
            val vm = viewModel()
            assertEquals(listOf(coin), go(vm).findings.flatMap { it.utxos })
            server = found(coin, split)
            onMain { vm.reset() }
            assertEquals(listOf(coin, split), go(vm).findings.flatMap { it.utxos })
            assertEquals("one scan a tap", 2, requests)
        }
    }

    // ---- what the sweep leaves ------------------------------------------------------------------

    /** What a round before the fee split spent is out, or may be: the sweep after the split must not take it. */
    @Test fun `the sweep leaves what the moves before and after the split spent`() {
        moveResults += ForeignAssetTransferService.Result(
            listOf(Move("first:0", 1L, "tx-first", null, spentInputs = listOf("first:0", "fee-first:3"))),
            FanOut.Broadcast(split.txid, 2),
        )
        moveResults += ForeignAssetTransferService.Result(
            listOf(Move("second:0", 1L, "tx-second", null, spentInputs = listOf("second:0", "fee-second:4"))),
        )
        val vm = viewModel()
        scanPhrase(vm)
        server = found(coin, split)
        val done = after<UiState.Done>(vm) { vm.sweepForeign() }

        assertEquals(setOf("first:0", "fee-first:3", "second:0", "fee-second:4"), sweptWithout.single())
        assertEquals(listOf("tx-first", "tx-second"), done.assetMoves.map { it.txid })
    }

    @Test fun `a split that certainly did not go out holds the sweep, and any other failure does not`() {
        moveResults += ForeignAssetTransferService.Result(emptyList(), FanOut.Failed(LegacySweepService.NOT_BUILT_REASON, notSent = true))
        val held = phraseRun()
        assertEquals(listOf(LegacySweepService.HELD_FOR_ASSETS_REASON), held.outcomes.map { it.failureReason })
        assertTrue("the sweep took the DGB the assets need", sweptWithout.isEmpty())
        assertEquals(AssetFanOutNotice(AssetFanOutNotice.Kind.FAILED, reason = LegacySweepService.NOT_BUILT_REASON), assetFanOutNotice(held.assetFanOut, held.outcomes))

        moveResults += ForeignAssetTransferService.Result(emptyList(), FanOut.Failed("not taken"))
        phraseRun()
        assertEquals(1, sweptWithout.size)
    }

    // ---- DigiDollar -----------------------------------------------------------------------------

    private fun dollars(cents: Long, reachable: Boolean) = DigiDollarScan.Result(cents, emptyList(), reachable, unlocatableCents = 0L)

    @Test fun `no key or no address for the dollars is not no dollars`() {
        server = found(coin, dollars = dollars(700L, reachable = true))
        for ((key, address) in listOf(null to "dgb1qown", "aa".repeat(32) to null)) {
            val done = phraseRun(viewModel().also { it.digiDollarKey = { key }; it.ownReceiveAddress = { address } })
            assertEquals(700L, done.digiDollar?.cents)
            assertEquals(LegacySweepService.NOT_BUILT_REASON, done.digiDollar?.failureReason)
            assertEquals(listOf(LegacySweepService.HELD_FOR_DIGIDOLLAR_REASON), done.outcomes.map { it.failureReason })
        }
        assertTrue(sweptWithout.isEmpty())
    }

    /** Nothing was found that could not be moved: the screen says "could not be checked" and no more. */
    @Test fun `a failed lookup is not dollars that could not be moved`() {
        server = found(coin, dollars = dollars(0L, reachable = false))
        val done = phraseRun(viewModel().also { it.digiDollarKey = { null } })
        val dd = done.digiDollar!!
        assertNull(dd.failureReason)
        assertEquals(listOf(DigiDollarOutcomeLine.Kind.UNREACHABLE), digiDollarOutcomeLines(dd).map { it.kind })
        assertTrue(done.outcomes.none { it.failureReason == LegacySweepService.HELD_FOR_DIGIDOLLAR_REASON })
        assertEquals("the sweep runs as it does after any unanswered lookup", 1, sweptWithout.size)
    }

    // ---- the native each question is put to -----------------------------------------------------

    /**
     * `classifyOutpoints` has the same shape as `spentOutpoints` and its 1 means "in balance": asked instead, it would
     * drop the wrong coins. So the ViewModel as shipped is asked, and the JVM names the native it reached: the class
     * loads against a library that holds none of the wallet's functions, and the call fails with the native's name.
     */
    @Test fun `each question reaches its own native`() {
        val vm = OwnNatives().loadClass(RecoverFundsViewModel::class.java.name).constructors
            .single { it.parameterCount == 8 }
            .newInstance(scan, mockk<SeedProvider>(), mockk<app.aroundtheblock.wallet.core.OutgoingTxStore>(),
                mockk<app.aroundtheblock.wallet.core.WalletTxPersister>(), mockk<app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient>(),
                mockk<app.aroundtheblock.wallet.core.asset.AssetManager>(),
                mockk<DgbNodeClient>().also { every { it.endpoint() } returns DgbNodeClient.DEFAULT_BASE_URL },
                mockk<app.aroundtheblock.wallet.core.WalletManager>())
        fun reached(seam: String, vararg args: Any): String {
            val ask = vm.javaClass.methods.single { it.name.startsWith("get$seam") }.invoke(vm)
            val call = ask.javaClass.methods.first { it.name == "invoke" && it.parameterCount == args.size && it.returnType == Any::class.java }
            call.isAccessible = true
            val e = runCatching { call.invoke(ask, *args) }.exceptionOrNull()
            val cause = (e as? InvocationTargetException)?.targetException
            assertTrue("$seam ended in $cause", cause is UnsatisfiedLinkError)
            return Regex("""NativeBridge\.(\w+)\(""").find(cause!!.message!!)?.groupValues?.get(1) ?: error("$seam: ${cause.message}")
        }
        assertEquals("spentOutpoints", reached("SpentOutpoints", arrayOf("aa|0")))
        assertEquals("classifyOutpoints", reached("WalletOutpointCodes", arrayOf("aa|0")))
        assertEquals("getDigiDollarTaprootKeyHex", reached("DigiDollarKey"))
        assertEquals("getReceiveAddress", reached("OwnReceiveAddress"))
    }

    /** Loads the ViewModel and the bridge afresh, and gives the bridge a library of the JDK's as its own. */
    private class OwnNatives : ClassLoader(RecoverFundsRunTest::class.java.classLoader) {
        private val own = listOf(RecoverFundsViewModel::class.java.name, "app.aroundtheblock.wallet.core.bridge.NativeBridge")

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (own.none { name == it || name.startsWith("$it$") }) return super.loadClass(name, resolve)
            findLoadedClass(name) ?: getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
                .let { defineClass(name, it, 0, it.size) }
        }

        /** A copy, since one library file belongs to one class loader. */
        override fun findLibrary(libname: String): String {
            val lib = File(System.getProperty("java.home"), "lib/" + System.mapLibraryName("rmi"))
            return File.createTempFile("no-wallet-natives", null).apply { deleteOnExit(); writeBytes(lib.readBytes()) }.path
        }
    }
}
