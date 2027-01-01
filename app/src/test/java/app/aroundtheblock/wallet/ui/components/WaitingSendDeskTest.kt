package app.aroundtheblock.wallet.ui.components

import android.content.Context
import android.text.format.DateUtils
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.SendRefusal
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.rules.TransferRuleState
import app.aroundtheblock.wallet.core.asset.send.AssetTransferPlan
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import app.aroundtheblock.wallet.core.model.ApprovedSend
import app.aroundtheblock.wallet.core.model.AssetMetadata
import app.aroundtheblock.wallet.core.model.OwnedAsset
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.service.WaitingSendWatch
import app.aroundtheblock.wallet.ui.asset.AssetViewModel
import app.aroundtheblock.wallet.ui.locale.LocaleController
import app.aroundtheblock.wallet.ui.navigation.WAITING_REVIEW_ROUTE
import app.aroundtheblock.wallet.ui.navigation.waitingReviewRoute
import app.aroundtheblock.wallet.ui.recovery.MainThreadStandIn
import app.aroundtheblock.wallet.ui.wallet.SendViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** TX-QUEUE PR 9: DigiDollar and DigiAsset requests at a send screen, and the asset screen's review of one, run for real. */
class WaitingSendDeskTest {

    @get:Rule val main = MainThreadStandIn()

    private val last = "a".repeat(64)
    private val dollars = WaitingSend(WaitingSend.Kind.DIGIDOLLAR, "DDpayee", 1_250L, 7L, last)
    private val asset = WaitingSend(WaitingSend.Kind.ASSET, "dgb1qpayee", 150L, 7L, last, assetId = "La5x", decimals = 2, assetName = "CHANG")
    private val dgb = WaitingSend(WaitingSend.Kind.DGB, "dgb1qpayee", 150L, 7L, last)

    private val context = mockk<Context>(relaxed = true)
    private val store = mockk<WaitingSendStore>(relaxed = true)
    private var held: WaitingSend? = null
    private var gate: SendGate.State = SendGate.State.Open
    private var atTip = true

    @Before fun setUp() {
        // A string is its resource's number and its arguments: what was said, and with which values.
        every { context.applicationContext } returns context
        every { context.getString(any()) } answers { "${firstArg<Int>()}" }
        every { context.getString(any(), *anyVararg()) } answers { "${firstArg<Int>()} " + secondArg<Array<Any?>>().joinToString(" ") }
        mockkStatic(DateUtils::class)
        every { DateUtils.formatDateTime(any(), any(), any()) } returns "then"
        mockkObject(LocaleController, SendGate, AccountScan, ActiveWallet, WaitingSendWatch, SyncService.Companion, HeldTx)
        every { LocaleController.wrap(any()) } returns context
        every { SendGate.read(any()) } answers { gate }
        every { AccountScan.sendAllowed(any(), any(), any()) } returns true
        every { AccountScan.sendWait(any()) } returns null
        every { ActiveWallet.scope(any()) } returns WalletScope.legacy(false)
        every { WaitingSendWatch.store(any(), any()) } returns store
        every { WaitingSendWatch.identity(any()) } returns "me"
        every { WaitingSendWatch.now(any()) } answers { held?.let { WaitingSends.Status(it, if (gate is SendGate.State.Open) WaitingSends.Phase.READY else WaitingSends.Phase.WAITING, gate) } }
        every { SyncService.atSendTip(any(), any()) } answers { atTip }
        every { HeldTx.read(any<String>()) } returns 0L
        every { store.read() } answers { WaitingSendStore.View(held) }
        every { store.remove(any()) } answers { held = null; true }
    }

    @After fun tearDown() = unmockkAll()

    private fun desk(reviewing: WaitingSend? = null) = WaitingSendDesk(context) { _, _ -> true }.also { d -> reviewing?.let { held = it; d.review(it) } }
    private fun askOf(r: WaitingSend) = WaitingSend.Ask(r.kind, r.payee, r.amount, r.assetId, r.decimals, r.assetName)

    // ── amounts ──

    @Test fun `an amount is always said in its kind's own unit`() {
        assertEquals("0.0000015 DGB", waitingAmount(context, dgb))
        assertEquals("${R.string.send_amount_dd} 12.50", waitingAmount(context, dollars))
        assertEquals("1.5 DigiAsset", waitingAmount(context, asset))
        assertEquals("150 DigiAsset", waitingAmount(context, asset.copy(decimals = 0)))
    }

    @Test fun `the issuer's name is on a line of its own, bounded, and in no sentence with the amount or the payee`() {
        val label = "${R.string.as_asset}: "
        assertNull(assetNameLine(context, dgb))
        assertNull(assetNameLine(context, dollars))
        assertEquals("$label“CHANG”", assetNameLine(context, asset))
        assertEquals("${label}La5x…", assetNameLine(context, asset.copy(assetName = "")))
        // Digits that would run into the amount, a payee's look-alike, a line break, a text-direction override.
        for (name in listOf("000 CHANG", "X to dgb1qevilevilevilevilevil", "A\nto dgb1qevil", "\u202Ekcab")) {
            val r = asset.copy(assetName = name)
            val line = assetNameLine(context, r)!!
            assertTrue(line, line.length <= label.length + 26 && line.none { it == '\n' || it == '\u202E' })
            for (phase in listOf(WaitingSends.Phase.READY, WaitingSends.Phase.WAITING)) for (g in listOf(SendGate.State.Open, SendGate.State.Waiting(last, 1))) {
                assertEquals("$name in the row", waitingRowText(context, WaitingRow(WaitingSends.Status(asset, phase, g), false, false)), waitingRowText(context, WaitingRow(WaitingSends.Status(r, phase, g), false, false)))
            }
            assertEquals("the payee before it, the name alone on its line", listOf("${R.string.waiting_refused_line} 1.5 DigiAsset dgb1qpayee then", line, "${R.string.waiting_refused_body}"), waitingRefusedText(context, r).split('\n'))
        }
    }

    @Test fun `while an account scan holds sends back the row says so, never that the last send is confirming`() {
        fun row(scan: AccountScan.SendWait?, gate: SendGate.State = SendGate.State.Open) =
            waitingRowText(context, WaitingRow(WaitingSends.Status(dgb, WaitingSends.Phase.WAITING, gate, scan), readFirst = false, lastNotConfirmed = true))
        for (scan in AccountScan.SendWait.entries) for (g in listOf(SendGate.State.Open, SendGate.State.Waiting(last, 1))) assertEquals("${sendWaitText(scan)}", row(scan, g))
        assertEquals("${R.string.waiting_row_not_confirmed}", row(null))
        val watch = app.aroundtheblock.wallet.ui.KotlinSourceGate.of(java.io.File("src/main/java/app/aroundtheblock/wallet/service/WaitingSendWatch.kt").readText()).code
        assertTrue("the one place it is asked", watch.contains("SyncService.atSendTip(app, scope), AccountScan.sendWait(app, scope))"))
    }

    @Test fun `every cut of a name is marked and keeps its end, in the confirmation, the row and the sheet`() {
        val names = listOf("DigiByte Genesis Collection #12", "DigiByte Genesis Collection #13")
        assertEquals("the confirmation has room", names.map { "“$it”" }, names.map { quotedAssetName(it, "La5x", CONFIRM_NAME_MAX) })
        val long = names.map { quotedAssetName("A".repeat(40) + it, "La5x", CONFIRM_NAME_MAX) }
        val lines = names.map { assetNameLine(context, asset.copy(assetName = it))!! }
        for (shown in listOf(long, lines)) assertTrue("$shown", shown[0] != shown[1] && shown.all { '…' in it && it.endsWith('”') })
        assertEquals("“CHANG”", quotedAssetName("\u202ECHANG", "La5x", CONFIRM_NAME_MAX))
    }

    @Test fun `an earlier token payment is not said in DGB`() {
        fun said(what: SendMarks.What, amount: Long) = requestNoticeText(context, WaitingSends.Notice.SameAddress(last, amount, 1L, what))
        val line = R.string.waiting_notice_same_address
        assertEquals("$line ${R.string.send_amount_dd} 12.50 then", said(SendMarks.What.DIGIDOLLAR, 1_250L))
        assertEquals("$line DigiDollar then", said(SendMarks.What.DIGIDOLLAR, 0L))
        assertEquals("$line DigiAsset then", said(SendMarks.What.ASSET, 0L))
        assertEquals("$line 0.000007 DGB then", said(SendMarks.What.DGB, 700L))
    }

    @Test fun `what a screen approved is what it asks to store, in the kind's unit`() {
        assertEquals(WaitingSend.Ask(WaitingSend.Kind.DGB, "D1", 150_000_000L), ApprovedSend.dgb("D1", "1.5", 1L, 0L)!!.ask())
        assertEquals(WaitingSend.Ask(WaitingSend.Kind.DIGIDOLLAR, "DD1", 1_250L), ApprovedSend.digiDollar("DD1", "12.50")!!.ask())
        assertEquals(WaitingSend.Ask(WaitingSend.Kind.ASSET, "D1", 150L, "La5x", 2, "CHANG"), ApprovedSend.asset("D1", "La5x", "1.5", 2, 1L, 0L)!!.ask("CHANG"))
    }

    @Test fun `each kind's review opens on its own screen`() {
        assertEquals("asset_send/La5x?address=dgb1qpayee&units=150&waiting=1", waitingReviewRoute(asset))
        assertEquals(WAITING_REVIEW_ROUTE, waitingReviewRoute(dollars))
        assertEquals(WAITING_REVIEW_ROUTE, waitingReviewRoute(dgb))
    }

    // ── the offer, the refusal ──

    @Test fun `while the last send confirms, a token send is offered to wait, as what it is`() {
        gate = SendGate.State.Waiting(last, 1)
        for (r in listOf(dollars, asset)) {
            val offer = desk().heldBack(askOf(r)) as SendHold.Offer
            assertEquals(r, offer.request.copy(askedAtMs = r.askedAtMs))
        }
    }

    @Test fun `no offer before the history is complete, and none while one is waiting`() {
        gate = SendGate.State.HistoryIncomplete
        assertTrue(desk().heldBack(askOf(asset)) is SendHold.Notice)
        for (open in listOf(SendGate.State.Open, SendGate.State.Waiting(last, 1))) {
            gate = open
            held = dgb
            val refused = desk().heldBack(askOf(dollars)) as SendHold.Notice
            assertTrue(refused.text, refused.text.startsWith("${R.string.waiting_refused_line} "))
            assertTrue(refused.leave)
        }
    }

    @Test fun `a question that cannot be answered holds back`() {
        every { AccountScan.sendAllowed(any(), any(), any()) } throws IllegalStateException()
        assertTrue(desk().heldBack(askOf(asset)) is SendHold.Notice)
    }

    @Test fun `the one send let through is the review of a request of the same kind and asset`() {
        for (r in listOf(dollars, asset, dgb)) {
            val d = desk(reviewing = r)
            assertNull(d.heldBack(askOf(r)))
            assertNotNull(d.slot(askOf(r)))
            for (other in listOf(dollars, asset, dgb, asset.copy(assetId = "Ua9")).filter { it.kind != r.kind || it.assetId != r.assetId }) {
                assertTrue("${other.kind} in ${r.kind}'s review", d.heldBack(askOf(other)) is SendHold.Notice)
                assertNull("no slot for ${other.kind}", d.slot(askOf(other)))
            }
        }
        atTip = false
        assertTrue("its review needs the tip", desk(reviewing = asset).heldBack(askOf(asset)) is SendHold.Notice)
    }

    @Test fun `before the prompt the request's notices are read first, and Remove takes the request`() = runBlocking {
        // The wallet cannot be read here, so the notice is that it could not check: it must be answered.
        for ((choice, expected) in listOf(
            RequestNoticeChoice.GO_ON to BeforePrompt.GO_ON, RequestNoticeChoice.CANCEL to BeforePrompt.CANCELLED, RequestNoticeChoice.REMOVE to BeforePrompt.REMOVED,
        )) {
            val d = desk(reviewing = dollars)
            val step = RequestNoticeStep()
            var answer: BeforePrompt? = null
            val asking = launch { answer = d.beforePrompt(askOf(dollars), step) { throw AssertionError("$it") } }
            while (step.pending == null && asking.isActive) kotlinx.coroutines.delay(5)
            assertNotNull("the notice was not shown", step.pending)
            assertNull("nothing goes on before the answer", answer)
            step.pending!!.choose(choice)
            asking.join()
            assertEquals(expected, answer)
        }
        verify(exactly = 1) { store.remove(dollars.id) }
    }

    @Test fun `the gate closed since the review - held, and no notice`() = runBlocking {
        gate = SendGate.State.Waiting(last, 2)
        var shown: SendHold? = null
        assertEquals(BeforePrompt.HELD, desk().beforePrompt(askOf(asset), RequestNoticeStep()) { shown = it })
        assertTrue(shown is SendHold.Offer)
    }

    @Test fun `while the last send confirms the DigiDollar form is not held to a balance without its change`() {
        assertTrue(SendViewModel.ddAmountReviewable(1_250L, 0L, gateWaits = true))
        assertFalse(SendViewModel.ddAmountReviewable(1_250L, 0L, gateWaits = false))
        assertTrue(SendViewModel.ddAmountReviewable(1_250L, 1_250L, gateWaits = false))
        assertFalse("a dollar at least", SendViewModel.ddAmountReviewable(99L, 0L, gateWaits = true))
        assertFalse(SendViewModel.ddAmountReviewable(SendViewModel.DD_MAX_CENTS + 1, 0L, gateWaits = true))
    }

    // ── the asset screen's review of a request ──

    private val manager = mockk<AssetManager>(relaxed = true)
    private val owned = MutableStateFlow<List<OwnedAsset>>(emptyList())
    private fun holds(units: Long, decimals: Int = 2) {
        owned.value = listOf(OwnedAsset("La5x", units, AssetMetadata("La5x", "Chang", "CHANG", null, decimals, 0, null, null), 1))
    }

    /** What the issuance fixes; the metadata row's own decimals unless a test tells them apart. */
    private var proven: () -> Int? = { owned.value.firstOrNull()?.metadata?.decimals }

    private fun screen(rules: TransferRuleState = TransferRuleState.NONE): AssetViewModel {
        every { manager.getOwnedAssets() } returns owned
        coEvery { manager.transferRuleState(any()) } returns rules
        coEvery { manager.verifyTransferRules(any()) } returns rules
        val coin = UtxoEntity(txid = last, vout = 0, scriptPubKey = ByteArray(0), satoshis = 70_000L, blockHeight = 1L)
        coEvery { manager.previewAssetTransferFee(any(), any(), any(), any()) } returns
            AssetManager.AssetTransferPlanning.Planned(AssetTransferPlan(listOf(coin), emptyList(), emptyList(), ByteArray(0), 70_000L, ByteArray(0)))
        coEvery { manager.provenDecimals(any()) } answers { proven() }
        return main.track(AssetViewModel(manager, mockk(relaxed = true), mockk(relaxed = true), context)).also { it.desk.validPayee = { _, _ -> true } }
    }

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what, test())
    }

    @Test fun `a ready asset request is confirmed at its units, and its send carries the request`() {
        held = asset; holds(200L)
        coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } returns TxResult.Success("t", app.aroundtheblock.wallet.core.Delivery.RELAYED)
        val vm = screen()
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        val approved = vm.approval.value!!
        assertEquals(listOf("dgb1qpayee", 150L, "1.5"), listOf(approved.address, approved.units, approved.amountText))
        assertEquals(asset.id, vm.requestIdOf(approved))
        vm.sendAssetTransfer(approved)
        until("sent") { vm.sendState.value is AssetViewModel.SendState.Success }
        coVerify(exactly = 1) { manager.sendAsset("La5x", 150L, 2, "dgb1qpayee", any(), 70_000L, match { it != null }) }
    }

    /**
     * The wait for a peer (up to 25 s) starts after the wallet has marked the asset's coins spent. The screen must say that
     * it is sending, from the approval, and nothing the user dismisses may look like a cancel of a published send.
     */
    @Test fun `while an asset send waits for a peer the screen says sending, and it cannot be cancelled`() {
        held = asset; holds(200L)
        val peer = kotlinx.coroutines.CompletableDeferred<TxResult>()
        coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } coAnswers { owned.value = emptyList(); peer.await() }
        val vm = screen()
        vm.viewModelScope.launch { vm.selectedAsset.collect {} }   // the screen is on: it reads the held asset
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        val approved = vm.approval.value!!
        tap { vm.sendAssetTransfer(approved) }
        until("the asset is no longer held") { vm.selectedAsset.value == null }
        fun shown() = app.aroundtheblock.wallet.ui.asset.assetSendScreenStateOf(vm.sendState.value, assetLoaded = vm.selectedAsset.value != null)
        assertEquals(app.aroundtheblock.wallet.core.asset.AssetSendScreenState.SENDING, shown())
        for (dismiss in listOf({ vm.cancelConfirm() }, { vm.resetSendState() })) {
            tap(dismiss)
            assertEquals(AssetViewModel.SendState.Sending, vm.sendState.value)
            assertSame("what the screen is drawn from", approved, vm.approval.value)
        }
        peer.complete(TxResult.Success("t", app.aroundtheblock.wallet.core.Delivery.NOT_YET_RELAYED))
        until("the result") { vm.sendState.value == AssetViewModel.SendState.NotYetRelayed("t") }
        assertEquals(app.aroundtheblock.wallet.core.asset.AssetSendScreenState.DONE, shown())
        assertNull(vm.approval.value)
    }

    /** Back does nothing while a send is out, so nothing may leave it out for ever: each end, a throw included, gives Back back. */
    @Test fun `the screen cannot be left while sending, and can be after every end of a send`() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any(), any<String>()) } returns 0
        val relayed = app.aroundtheblock.wallet.core.Delivery.RELAYED
        val ends = listOf<() -> TxResult>(
            { TxResult.Success("t", relayed) }, { TxResult.Success("t") }, { TxResult.Error("no") },
            { TxResult.Refused(SendRefusal.ASSET_HOLDING_UNVERIFIED) }, { TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED) },
            { throw kotlinx.coroutines.CancellationException("a timeout inside the send") }, { throw IllegalStateException("bridge") },
        )
        for ((i, end) in ends.withIndex()) {
            held = asset; holds(200L)
            val go = kotlinx.coroutines.CompletableDeferred<Unit>()
            coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } coAnswers { go.await(); end() }
            val vm = screen()
            fun mayLeave() = app.aroundtheblock.wallet.ui.asset.assetSendScreenStateOf(vm.sendState.value, assetLoaded = true).mayLeave
            vm.open("La5x", review = true)
            until("confirmed $i") { vm.approval.value != null }
            assertTrue(mayLeave())
            tap { vm.sendAssetTransfer(vm.approval.value!!) }
            assertFalse("end $i", mayLeave())
            go.complete(Unit)
            until("end $i gives Back back") { mayLeave() }
            until("and closes the confirmation") { vm.approval.value == null }
            if (i >= ends.size - 2) assertEquals("may have been signed: never a failure", AssetViewModel.SendState.Unsure(), vm.sendState.value)
        }
    }

    @Test fun `Back and the arrow both follow the rule`() {
        val code = app.aroundtheblock.wallet.ui.KotlinSourceGate.of(
            java.io.File("src/main/java/app/aroundtheblock/wallet/ui/asset/AssetSendScreen.kt").readText()).code.replace(Regex("\\s+"), " ")
        assertTrue(code.contains("BackHandler(enabled = !screenState.mayLeave) {}"))
        assertTrue(code.contains("IconButton(onClick = onNavigateBack, enabled = screenState.mayLeave) {"))
    }

    /** No Compose test runs here, so what is drawn during the wait is read from the source. */
    @Test fun `during the wait the dialog is gone and the card is drawn from the approval, ahead of the form and the spinner`() {
        val code = app.aroundtheblock.wallet.ui.KotlinSourceGate.of(
            java.io.File("src/main/java/app/aroundtheblock/wallet/ui/asset/AssetSendScreen.kt").readText()).code.replace(Regex("\\s+"), " ")
        assertTrue(code.contains("if (approved != null && shownAsset != null && sendState !is AssetViewModel.SendState.Sending) { AssetSendConfirmDialog("))
        assertTrue(code.contains("val screenState = assetSendScreenStateOf(sendState, assetLoaded = asset != null)"))
        val card = code.indexOf("AssetSendScreenState.SENDING) { AssetSendingCard(approved,")
        assertTrue(card in 1 until code.indexOf("asset?.let { ownedAsset ->"))
        assertTrue(code.substring(card, code.indexOf("asset?.let { ownedAsset ->")).contains("return@Column"))
        val body = code.substringAfter("private fun AssetSendingCard(").substringBefore("@Composable")
        assertTrue(body.contains("R.string.as_sending)") && body.contains("R.string.as_sending_wait)") && !body.contains("OwnedAsset"))
    }

    @Test fun `only an asset with no transfer rules is confirmed - the request stays`() {
        for ((rules, said) in listOf(TransferRuleState.RULE_BOUND to SendRefusal.RULE_BOUND_ASSET, TransferRuleState.UNKNOWN to SendRefusal.RULES_UNKNOWN)) {
            held = asset; holds(200L)
            val vm = screen(rules)
            vm.open("La5x", review = true)
            until("refused") { vm.sendState.value == AssetViewModel.SendState.Refused(said) }
            assertNull(vm.approval.value)
            assertEquals(asset, held)
        }
        coVerify(exactly = 0) { manager.previewAssetTransferFee(any(), any(), any(), any()) }
    }

    @Test fun `an asset held too little of, or not at all, says how much is missing`() {
        proven = { 2 }
        // With none left there is no form to change the amount on: Remove or Keep only.
        for ((units, missing) in listOf(100L to "0.5", null to "1.5")) {
            held = asset
            if (units == null) owned.value = emptyList() else holds(units)
            val vm = screen()
            vm.open("La5x", review = true)
            until("said") { vm.hold.value != null }
            assertEquals(SendHold.CannotPay("${R.string.waiting_short_token} $missing DigiAsset", changeAmount = units != null), vm.hold.value)
            assertNull(vm.approval.value)
        }
    }

    private val changed = SendHold.CannotPay("${R.string.waiting_asset_changed}", changeAmount = false)

    /** On the screen's own thread, as a tap is. */
    private fun tap(act: () -> Unit) = runBlocking(main.dispatcher) { act() }

    @Test fun `an asset now read at other decimals is not sent on the old number`() {
        held = asset; holds(200L, decimals = 0)
        val vm = screen()
        vm.open("La5x", review = true)
        until("said") { vm.hold.value != null }
        assertEquals(changed, vm.hold.value)
        // "Keep", then Review on the filled form: the same answer, however the form is worded.
        vm.viewModelScope.launch { vm.selectedAsset.collect {} }   // as the form does
        until("the asset is shown") { vm.selectedAsset.value != null }
        for (typed in listOf("150", "1")) {
            tap { vm.closeHold(); assertTrue(vm.requestConfirm("dgb1qpayee", typed)) }
            until("said again") { vm.hold.value != null }
            assertEquals(changed, vm.hold.value)
        }
        assertNull(vm.approval.value)
        coVerify(exactly = 0) { manager.previewAssetTransferFee(any(), any(), any(), any()) }
        assertNull("and it has no slot", vm.desk.slot(askOf(asset).copy(decimals = 0)))
        assertEquals("the request stays", asset, held)
    }

    @Test fun `other decimals are said before a shortage, which would be counted at the wrong scale`() {
        held = asset; holds(100L, decimals = 0)
        val vm = screen()
        vm.open("La5x", review = true)
        until("said") { vm.hold.value != null }
        assertEquals(changed, vm.hold.value)
    }

    @Test fun `decimals that change while the confirmation is up stop the send, in their own words`() {
        held = asset; holds(200L)
        val vm = screen()
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        holds(200L, decimals = 0)
        until("read again") { vm.selectedAsset.value?.metadata?.decimals == 0 }
        tap { vm.sendAssetTransfer(vm.approval.value!!) }
        until("said") { vm.hold.value != null }
        assertEquals(changed, vm.hold.value)
        coVerify(exactly = 0) { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `the asset layer's refusal of the scale is said in the same words`() {
        held = asset; holds(200L)
        coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } answers { proven = { 0 }; TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED) }
        val vm = screen()
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        tap { vm.sendAssetTransfer(vm.approval.value!!) }
        until("said") { vm.hold.value != null }
        assertEquals(changed, vm.hold.value)
        coVerify { manager.sendAsset(any(), any(), 2, any(), any(), any(), match { it.decimals == 2 }) }
    }

    private val unread = SendHold.CannotPay("${R.string.waiting_asset_not_read}", changeAmount = false)

    @Test fun `details not read yet are said as that, before any prompt, and the request stays`() {
        proven = { null }
        for (row in listOf(0, 2)) {   // the row not written yet, and a row nothing has proven
            held = asset; holds(100L, decimals = row)
            val vm = screen(TransferRuleState.UNKNOWN)
            vm.open("La5x", review = true)
            until("said") { vm.hold.value != null }
            assertEquals("row at $row", unread, vm.hold.value)
            vm.viewModelScope.launch { vm.selectedAsset.collect {} }
            until("the asset is shown") { vm.selectedAsset.value != null }
            tap { vm.closeHold(); assertTrue(vm.requestConfirm("dgb1qpayee", "150")) }   // Keep, then Review on the form
            until("said again") { vm.hold.value != null }
            assertEquals("row at $row", unread, vm.hold.value)
            assertNull(vm.approval.value)
            assertEquals(asset, held)
        }
        coVerify(exactly = 0) { manager.previewAssetTransferFee(any(), any(), any(), any()) }
    }

    @Test fun `a holding not detected yet, of an asset not read yet, is not said to be a shortage`() {
        proven = { null }
        held = asset; owned.value = emptyList()
        val vm = screen(TransferRuleState.UNKNOWN)
        vm.open("La5x", review = true)
        until("said") { vm.hold.value != null }
        assertEquals(unread, vm.hold.value)
        assertEquals("the request stays", asset, held)
    }

    @Test fun `a request is confirmed and sent at the issuance's decimals while the row still reads 0`() {
        proven = { 2 }
        held = asset; holds(200L, decimals = 0)
        coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } returns TxResult.Success("t", app.aroundtheblock.wallet.core.Delivery.RELAYED)
        val vm = screen()
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        assertEquals(listOf(150L, "1.5"), vm.approval.value!!.let { listOf(it.units, it.amountText) })
        tap { vm.sendAssetTransfer(vm.approval.value!!) }
        until("sent") { vm.sendState.value is AssetViewModel.SendState.Success }
        // Back on the form, which still reads at 0: not a change of the asset, and not reviewed at that scale either.
        vm.viewModelScope.launch { vm.selectedAsset.collect {} }
        tap { vm.resetSendState(); assertTrue(vm.requestConfirm("dgb1qpayee", "150")) }
        until("said") { vm.hold.value != null }
        assertEquals(unread, vm.hold.value)
    }

    @Test fun `the review waits for the check that reaches the issuance`() {
        var reached: Int? = null
        proven = { reached }
        held = asset; holds(200L, decimals = 0)
        val vm = screen()
        coEvery { manager.transferRuleState(any()) } returns TransferRuleState.UNKNOWN
        coEvery { manager.verifyTransferRules(any()) } answers { reached = 2; TransferRuleState.NONE }
        vm.open("La5x", review = true)
        until("confirmed") { vm.approval.value != null }
        assertEquals("1.5", vm.approval.value!!.amountText)
    }

    @Test fun `the scale is asked again before the PIN`() = runBlocking {
        for ((now, said) in listOf(null to unread, 0 to changed)) {
            proven = { 2 }
            held = asset; holds(200L)
            val vm = screen()
            vm.open("La5x", review = true)
            until("confirmed") { vm.approval.value != null }
            proven = { now }
            // Not asked, the request's notices would be waited on.
            assertEquals(BeforePrompt.HELD, withTimeoutOrNull(5_000L) { vm.beforePrompt(vm.approval.value!!, RequestNoticeStep()) })
            assertEquals(said, vm.hold.value)
            assertNull(vm.approval.value)
        }
    }

    /** The form with the asset on it, as a user has it. */
    private fun form(): AssetViewModel = screen().also { vm ->
        vm.viewModelScope.launch { vm.selectedAsset.collect {} }
        vm.selectAsset("La5x")
        until("the asset is shown") { vm.selectedAsset.value != null }
    }

    // ── an ordinary asset send's scale (ASSET-SEND-SCALE) ──

    private val notRead = SendHold.Notice("${R.string.waiting_asset_not_read}", leave = false)

    @Test fun `an ordinary send is not reviewed at decimals the issuance does not fix, and the row is corrected`() {
        for (fixed in listOf(2, null)) {
            holds(200L, decimals = 0)
            proven = { fixed }
            val vm = form()
            tap { assertTrue(vm.requestConfirm("dgb1qpayee", "150")) }
            until("said") { vm.hold.value != null }
            assertEquals("fixed at $fixed", notRead, vm.hold.value)
            assertNull(vm.approval.value)
        }
        coVerify(exactly = 0) { manager.previewAssetTransferFee(any(), any(), any(), any()) }
        coVerify(atLeast = 2) { manager.applyProvenFacts("La5x") }
    }

    @Test fun `the send screen's check corrects the form before it allows a review, and what was typed is not read again`() {
        holds(200L, decimals = 0)
        proven = { 2 }
        coEvery { manager.applyProvenFacts("La5x") } answers {
            Thread { Thread.sleep(400); holds(200L, decimals = 2) }.start()   // the list gathers changes before it shows them
        }
        val vm = screen()
        val shownWhenAllowed = mutableListOf<Int?>()
        vm.viewModelScope.launch { vm.selectedAsset.collect {} }
        vm.viewModelScope.launch { vm.ruleCheck.collect { if (it.allowsSend) shownWhenAllowed += vm.selectedAsset.value?.metadata?.decimals } }
        vm.requestedQuantity.edited(0)   // typed while the row read 0
        vm.selectAsset("La5x")
        until("corrected") { vm.selectedAsset.value?.metadata?.decimals == 2 && vm.ruleCheck.value.allowsSend }
        until("allowed") { shownWhenAllowed.isNotEmpty() }
        assertEquals(listOf<Int?>(2), shownWhenAllowed)
        tap { assertFalse("150 typed at 0 decimals is not 150.00", vm.requestConfirm("dgb1qpayee", "150")) }
        vm.requestedQuantity.edited(2)
        tap { assertTrue(vm.requestConfirm("dgb1qpayee", "1.5")) }
        until("confirmed") { vm.approval.value != null }
        assertEquals(150L, vm.approval.value!!.units)
    }

    @Test fun `a corrected row that never comes only delays the verdict`() {
        holds(200L, decimals = 0)
        proven = { 2 }
        val vm = form()
        until("the verdict") { vm.ruleCheck.value.allowsSend }
        tap { assertTrue(vm.requestConfirm("dgb1qpayee", "150")) }
        until("said") { vm.hold.value != null }
        assertEquals(notRead, vm.hold.value)
    }

    @Test fun `an ordinary send's scale is asked before the PIN, before the send, and by the asset layer`() = runBlocking {
        fun confirmed(): AssetViewModel {
            proven = { 2 }
            holds(200L)
            return form().also { vm ->
                tap { assertTrue(vm.requestConfirm("dgb1qpayee", "1.5")) }
                until("confirmed") { vm.approval.value != null }
            }
        }
        val atPin = confirmed()
        proven = { null }
        assertEquals(BeforePrompt.HELD, withTimeoutOrNull(5_000L) { atPin.beforePrompt(atPin.approval.value!!, RequestNoticeStep()) })
        assertEquals(notRead, atPin.hold.value)
        assertNull(atPin.approval.value)

        val afterPin = confirmed()
        proven = { 0 }
        tap { afterPin.sendAssetTransfer(afterPin.approval.value!!) }
        until("said") { afterPin.hold.value != null }
        assertEquals(notRead, afterPin.hold.value)
        coVerify(exactly = 0) { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) }

        for (byNow in listOf(0, 2)) {   // and when it reads right again by the time the refusal is said
            val refused = confirmed()
            coEvery { manager.sendAsset(any(), any(), any(), any(), any(), any(), any()) } answers { proven = { byNow }; TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED) }
            tap { refused.sendAssetTransfer(refused.approval.value!!) }
            until("said") { refused.hold.value != null }
            assertEquals("by now $byNow", notRead, refused.hold.value)
        }
        coVerify(exactly = 2) { manager.sendAsset("La5x", 150L, 2, "dgb1qpayee", any(), any(), null) }
    }

    @Test fun `while the last send confirms, the asset form's review is offered and stored as asked, and nothing is planned`() {
        holds(200L)
        gate = SendGate.State.Waiting(last, 1)
        every { store.store(any()) } returns WaitingSendStore.Stored.STORED
        val vm = form()
        tap { assertTrue(vm.requestConfirm("dgb1qpayee", "1.5")) }
        until("offered") { vm.hold.value != null }
        val offer = vm.hold.value as SendHold.Offer
        assertEquals(asset, offer.request.copy(askedAtMs = asset.askedAtMs))
        vm.storeOffered(offer)
        until("stored") { vm.hold.value is SendHold.Notice }
        assertEquals(SendHold.Notice("${R.string.waiting_stored}", leave = true), vm.hold.value)
        verify(exactly = 1) { store.store(offer.request) }
        coVerify(exactly = 0) { manager.previewAssetTransferFee(any(), any(), any(), any()) }
        assertNull(vm.approval.value)
    }

    @Test fun `a request saved from a screen is known to that screen, from before it is written, and to no other`() {
        val saving = WaitingSendDesk(context)
        val below = WaitingSendDesk(context)
        var whileWriting: Boolean? = null
        every { store.store(any()) } answers { whileWriting = saving.savedHere.value; WaitingSendStore.Stored.STORED }
        assertFalse(saving.savedHere.value)
        assertEquals(SendHold.Notice("${R.string.waiting_stored}", leave = true), runBlocking { saving.store(SendHold.Offer(dgb, "", false)) })
        assertEquals("before the store holds it", true, whileWriting)
        assertTrue(saving.savedHere.value)
        assertFalse("a screen below it on the back stack still refuses", below.savedHere.value)
    }

    @Test fun `a double tap on the offer is one request, and both are told it was saved`() {
        var taps = 0
        // What the real store answers: the second finds the first one's request.
        every { store.store(any()) } answers {
            Thread.sleep(50)
            if (++taps == 1) WaitingSendStore.Stored.STORED else WaitingSendStore.Stored.ONE_IS_WAITING
        }
        val desk = WaitingSendDesk(context)
        val offer = SendHold.Offer(dgb, "", false)
        val told = runBlocking { listOf(async { desk.store(offer) }, async { desk.store(offer) }).awaitAll() }
        assertEquals(List(2) { SendHold.Notice("${R.string.waiting_stored}", leave = true) }, told)
        assertTrue(desk.savedHere.value)
        verify(exactly = 1) { store.store(any()) }
    }

    @Test fun `a request that was not saved leaves the entry gate as it was`() {
        for (not in WaitingSendStore.Stored.entries - WaitingSendStore.Stored.STORED) {
            every { store.store(any()) } returns not
            val desk = WaitingSendDesk(context)
            runBlocking { desk.store(SendHold.Offer(dgb, "", false)) }
            assertFalse("$not", desk.savedHere.value)
        }
    }

    @Test fun `a request is never offered at decimals the wallet has not read from the issuance`() {
        gate = SendGate.State.Waiting(last, 1)
        // The row not read yet shows 0 where the issuance says 2; or no issuance has been reached at all.
        for ((shown, proven) in listOf(0 to 2, 2 to null)) {
            holds(200L, decimals = shown)
            val vm = form()
            this.proven = { proven }
            tap { assertTrue(vm.requestConfirm("dgb1qpayee", "1")) }
            until("held back") { vm.hold.value != null }
            assertEquals(SendHold.Notice("${R.string.waiting_asset_unread}", leave = false), vm.hold.value)
        }
    }

    @Test fun `an address that is not one is said first, whatever the gate says`() {
        for (g in listOf(SendGate.State.Open, SendGate.State.Waiting(last, 1))) {
            gate = g; holds(200L)
            val vm = form()
            vm.desk.validPayee = { _, address -> address != "dgb1qtypo" }
            tap { assertTrue(vm.requestConfirm("dgb1qtypo", "1.5")) }
            until("said") { vm.hold.value != null }
            assertEquals(SendHold.Notice("${R.string.send_invalid_dgb}", leave = false), vm.hold.value)
        }
        gate = SendGate.State.Open
        val d = desk(reviewing = dollars).also { it.validPayee = { _, _ -> false } }
        assertEquals("the request's own address", SendHold.CannotPay("${R.string.waiting_address_invalid}", changeAmount = false), d.heldBack(askOf(dollars)))
        assertEquals(SendHold.Notice("${R.string.send_invalid_dd}", leave = false), d.heldBack(askOf(dollars).copy(payee = "DDother")))
    }

    @Test fun `the asset screen reviews no other kind's request, and no other asset's`() {
        for (r in listOf(dgb, dollars, asset.copy(assetId = "Ua9"))) {
            held = r; holds(200L)
            val vm = screen()
            vm.open("La5x", review = true)
            until("said") { vm.hold.value != null }
            assertEquals(SendHold.Notice("${R.string.waiting_gone}", leave = true), vm.hold.value)
            assertNull(vm.fromRequest.value)
        }
    }
}
