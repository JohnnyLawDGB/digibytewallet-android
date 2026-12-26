package app.aroundtheblock.wallet.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.model.ApprovedSend
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendAdmission
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.service.WaitingSendWatch
import app.aroundtheblock.wallet.ui.locale.LocaleController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** TX-QUEUE (design 5.4): what a send screen shows in place of the review or the confirmation. Nothing was signed. */
sealed interface SendHold {
    /** (a): the last send is confirming. [request] is what "Send when the last one has confirmed" stores; [text] the
     *  first line; [withBody] whether the 3-confirmations line follows. */
    data class Offer(val request: WaitingSend, val text: String, val withBody: Boolean) : SendHold

    /** One message and OK: the request was stored, or nothing can be sent or stored now. [leave]: OK leaves the screen. */
    data class Notice(val text: String, val leave: Boolean) : SendHold

    /** (f): the waiting send can no longer be paid as asked. */
    data class CannotPay(val text: String, val changeAmount: Boolean) : SendHold
}

/** What came of the steps between a confirmation's Send and the credential prompt. */
enum class BeforePrompt { GO_ON, HELD, REMOVED, CANCELLED }

internal fun ApprovedSend.Dgb.ask() = WaitingSend.Ask(WaitingSend.Kind.DGB, address, sats)
internal fun ApprovedSend.DigiDollar.ask() = WaitingSend.Ask(WaitingSend.Kind.DIGIDOLLAR, address, cents)
internal fun ApprovedSend.Asset.ask(name: String = "") = WaitingSend.Ask(WaitingSend.Kind.ASSET, address, units, assetId, divisibility, name)

/**
 * TX-QUEUE PR 6, shared by the three kinds since PR 9: a send screen's side of the waiting send. It asks whether a send may
 * start, offers to store it, and holds the request the screen reviews. One per view model. Builds, signs and publishes
 * nothing.
 */
internal class WaitingSendDesk(
    private val appContext: Context,
    /** Whether an address is one of the kind's; a JVM test stands in for the bridge. */
    internal var validPayee: (WaitingSend.Kind, String) -> Boolean = { kind, address ->
        if (kind == WaitingSend.Kind.DIGIDOLLAR) NativeBridge.isValidDigiDollarAddress(address) else NativeBridge.isValidAddress(address)
    },
) {

    private val _reviewed = MutableStateFlow<WaitingSend?>(null)

    /** The waiting send this screen reviews (design 5.4 (e)), or null for an ordinary send. */
    val reviewed: StateFlow<WaitingSend?> = _reviewed.asStateFlow()

    private val _savedHere = MutableStateFlow(false)

    /** The waiting send was saved from this screen, so its entry gate (5.4 (b), for a screen opened while one waits) does
     *  not speak: it covered "Saved" with "One send is already waiting" (Note 8, 2026-12-26). True before the store is
     *  written, so no look of the gate falls between; for this screen only, never one below it on the back stack. */
    val savedHere: StateFlow<Boolean> = _savedHere.asStateFlow()

    /** The wallet this screen was opened for (design 7.2): storing, approving and removing check it is still the one. */
    private var openedFor: String? = null

    fun localized(): Context = LocaleController.wrap(appContext)

    private fun store() = WaitingSendWatch.store(appContext, openedFor)

    /** Fixed at the first open: a plain open may run again on a recreation, and a form kept across a wallet switch must
     *  still be the old wallet's, never store its payee into the new wallet. */
    suspend fun opened() = withContext(Dispatchers.IO) {
        if (openedFor == null) openedFor = WaitingSendWatch.identity(appContext)
    }

    sealed interface Opening {
        data class Review(val request: WaitingSend) : Opening
        data class Not(val why: SendHold.Notice) : Opening
    }

    /** The request to review now: one this screen can review ([mine]: its kind, its asset) and that is ready (design
     *  5.3). Any other is said why. The caller then says [review]. */
    suspend fun toReview(mine: (WaitingSend) -> Boolean): Opening = withContext(Dispatchers.IO) {
        val status = WaitingSendWatch.now(appContext)
        val r = status?.request?.takeIf(mine)
            ?: return@withContext Opening.Not(SendHold.Notice(localized().getString(R.string.waiting_gone), leave = true))
        if (WaitingSends.reviewOpens(status.phase)) return@withContext Opening.Review(r)
        val why = if (status.phase == WaitingSends.Phase.WAITING) {
            (heldBack(askOf(r), own = r) as? SendHold.Notice)?.text ?: localized().getString(R.string.send_gate_wait_catching_up)
        } else {
            localized().getString(R.string.waiting_row_checking)
        }
        Opening.Not(SendHold.Notice(why, leave = true))
    }

    fun review(r: WaitingSend) { _reviewed.value = r }

    private fun askOf(r: WaitingSend) = WaitingSend.Ask(r.kind, r.payee, r.amount, r.assetId, r.decimals, r.assetName)

    /** The request this screen reviews, when [ask] can be its review: of its kind, and for an asset its asset at its
     *  scale. A form whose address was changed to another kind's is a new send, and D4 refuses it. */
    fun ownFor(ask: WaitingSend.Ask): WaitingSend? = _reviewed.value?.takeIf { it.isOf(ask) && it.decimals == ask.decimals }

    /** The reviewed request's asset, read at other decimals than the request was asked at: its units are not what the user
     *  asked, so it is never sent, whatever the form now holds. Null when [ask] is not that. */
    fun scaleChanged(ask: WaitingSend.Ask): SendHold? =
        _reviewed.value?.takeIf { it.isOf(ask) && it.decimals != ask.decimals }?.let { detailsChanged() }

    fun detailsChanged(): SendHold = SendHold.CannotPay(localized().getString(R.string.waiting_asset_changed), changeAmount = false)

    /** The asset's issuance has not been read yet: nothing says the request is wrong, so Keep and a later try. */
    fun detailsUnread(): SendHold = SendHold.CannotPay(localized().getString(R.string.waiting_asset_not_read), changeAmount = false)

    /** An address that is not one of the kind's is said before anything about waiting (design 5.4 (f) for the request's own). */
    private fun invalidPayee(ask: WaitingSend.Ask): SendHold? = when {
        validPayee(ask.kind, ask.payee) -> null
        _reviewed.value?.let { it.isOf(ask) && it.payee == ask.payee } == true ->
            SendHold.CannotPay(localized().getString(R.string.waiting_address_invalid), changeAmount = false)
        ask.kind == WaitingSend.Kind.DIGIDOLLAR -> SendHold.Notice(localized().getString(R.string.send_invalid_dd), leave = false)
        else -> SendHold.Notice(localized().getString(R.string.send_invalid_dgb), leave = false)
    }

    /**
     * What the screen shows in place of the review when a send may not start (design 5.4): the offer while the last
     * send is confirming (an ordinary send only: a waiting send's own review is never stored again), else why not.
     * Null when the send may start. A question that cannot be answered holds back. Never on Main.
     */
    fun heldBack(ask: WaitingSend.Ask, own: WaitingSend? = ownFor(ask)): SendHold? = try {
        scaleChanged(ask) ?: invalidPayee(ask) ?: heldBackNow(ask, own)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SendHold.Notice(localized().getString(R.string.send_wait_for_sync), leave = false)
    } catch (e: LinkageError) {
        SendHold.Notice(localized().getString(R.string.send_wait_for_sync), leave = false)
    }

    private fun heldBackNow(ask: WaitingSend.Ask, own: WaitingSend?): SendHold? {
        val scope = ActiveWallet.scope(appContext)
        val waiting = store().read().request
        // The request this screen reviews, by its identity: never "some request is held".
        val answer = SendAdmission.answer(
            AccountScan.sendAllowed(appContext), SendGate.read(), waiting = waiting, ownRequest = WaitingSends.ownReview(own?.id, waiting),
        )
        return when (answer) {
            // A waiting send's own review also needs the wallet at the tip (design 5.3: "ready" is the gate open AND the tip).
            SendAdmission.Answer.Start ->
                if (own != null && !SyncService.atSendTip(appContext, scope)) {
                    SendHold.Notice(localized().getString(R.string.send_gate_wait_catching_up), leave = false)
                } else null
            is SendAdmission.Answer.Wait -> {
                // Behind a cancel: the send it cancels is the one that may have paid this payee. Told now, while the
                // cancel's mark is certainly there; the same-address notice then needs no mark later.
                val behind = cancelMarks(appContext)?.cancelMadeBy(answer.txid)?.txid ?: answer.txid
                val request = if (_reviewed.value != null || own != null) null
                else WaitingSend.of(ask, behind, System.currentTimeMillis(), validPayee)
                if (request == null) {
                    SendHold.Notice(sendWaitMessage(localized(), answer, scanWait = null), leave = false)
                } else {
                    val line = WaitingSends.offerLine(
                        answer, HeldTx.read(answer.txid),
                        atTip = SyncService.atSendTip(appContext, scope),
                        rescanning = UserRescan.PROCESS.from() != null,
                    )
                    SendHold.Offer(
                        request,
                        offerLineText(localized(), line, answer.confirmations),
                        withBody = line == WaitingSends.OfferLine.CONFIRMING || line == WaitingSends.OfferLine.BEHIND_NO_HEIGHT,
                    )
                }
            }
            // History not complete (no offer: the wallet does not know what it would wait behind), the account scan,
            // or one already waiting (D4).
            else -> SendHold.Notice(
                sendWaitMessage(localized(), answer, AccountScan.sendWait(appContext)),
                leave = answer is SendAdmission.Answer.OneWaiting,
            )
        }
    }

    private val storing = Mutex()
    private var saved: WaitingSend? = null

    /** "Send when the last one has confirmed" (design 5.4 (a)): stores the request. No PIN; nothing is signed. A second
     *  tap before the first is answered gets the first one's answer, never "one is already waiting" about itself. */
    suspend fun store(offer: SendHold.Offer): SendHold.Notice = storing.withLock {
        if (saved == offer.request) return@withLock SendHold.Notice(localized().getString(R.string.waiting_stored), leave = true)
        _savedHere.value = true
        val stored = withContext(Dispatchers.IO) { store().store(offer.request) }
        if (stored == WaitingSendStore.Stored.STORED) saved = offer.request else _savedHere.value = false
        val text = localized().getString(
            when (stored) {
                WaitingSendStore.Stored.STORED -> R.string.waiting_stored
                WaitingSendStore.Stored.ONE_IS_WAITING -> R.string.waiting_store_one_waiting
                WaitingSendStore.Stored.NOT_WRITTEN -> R.string.waiting_store_failed
            },
        )
        SendHold.Notice(text, leave = stored == WaitingSendStore.Stored.STORED)
    }

    /**
     * Between the confirmation and the credential prompt. The gate is asked again: closed since the review, the screen
     * shows [held] (the offer, not an error; design 8.4). Then a waiting send's own notices for this review's payee,
     * acknowledged first (design 5.7).
     */
    suspend fun beforePrompt(ask: WaitingSend.Ask, step: RequestNoticeStep, held: (SendHold) -> Unit): BeforePrompt {
        withContext(Dispatchers.IO) { heldBack(ask) }?.let { held(it); return BeforePrompt.HELD }
        val r = ownFor(ask) ?: return BeforePrompt.GO_ON
        return when (step.pass(withContext(Dispatchers.IO) { requestNotices(r, ask.payee, cancelMarks(appContext)) })) {
            RequestNoticeChoice.GO_ON -> BeforePrompt.GO_ON
            RequestNoticeChoice.REMOVE -> if (remove()) BeforePrompt.REMOVED else BeforePrompt.CANCELLED
            RequestNoticeChoice.CANCEL -> BeforePrompt.CANCELLED
        }
    }

    /** "Remove" at review (design 5.4 (f), 5.7): the waiting send this screen reviews goes. True when it did. */
    suspend fun remove(): Boolean {
        val id = _reviewed.value?.id ?: return false
        return withContext(Dispatchers.IO) { store().remove(id) }.also { if (it) _reviewed.value = null }
    }

    /** The order's request slot (design 5.3, steps 2 and 7) for [ask]'s send; null when it is no request's review. Only
     *  on the request this screen reviews: one stored since is never written over. */
    fun slot(ask: WaitingSend.Ask): TransactionBuilder.RequestSlot? {
        val own = ownFor(ask) ?: return null
        val id = own.id
        val store = store()
        return object : TransactionBuilder.RequestSlot {
            override fun signed(txid: String, payee: String, amount: Long, fee: Long): Boolean = store.setSigned(id, txid, payee, amount, fee)
            override fun sent(txid: String) { store.sent(txid) }
            override fun notSent(txid: String) { store.clearSigned(txid) }
            override val decimals: Int = own.decimals
        }
    }

    /** Design 5.4 (f): [missing] of a token request's amount is not held any more. [changeAmount]: there is some left. */
    fun shortOf(r: WaitingSend, missing: Long, changeAmount: Boolean = true): SendHold = localized().let {
        SendHold.CannotPay(it.getString(R.string.waiting_short_token, waitingAmount(it, r, missing)), changeAmount)
    }
}

/** What a send screen shows for a [SendHold], the same for the three kinds. [onClose]: back to the form as it is. */
@Composable
internal fun SendHoldDialogs(hold: SendHold?, onStore: (SendHold.Offer) -> Unit, onClose: () -> Unit, onLeave: () -> Unit, onRemove: () -> Unit) {
    when (hold) {
        is SendHold.Offer -> WaitingSendOfferDialog(hold.text, hold.withBody, onStore = { onStore(hold) }, onNotNow = onClose)
        is SendHold.Notice -> WaitingSendMessageDialog(hold.text) { onClose(); if (hold.leave) onLeave() }
        is SendHold.CannotPay -> WaitingSendCannotPayDialog(hold.text, hold.changeAmount, onChangeAmount = onClose, onRemove = onRemove, onClose = onClose)
        null -> Unit
    }
}
