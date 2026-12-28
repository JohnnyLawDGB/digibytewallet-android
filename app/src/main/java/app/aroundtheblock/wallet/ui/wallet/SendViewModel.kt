package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.core.LogSafe
import app.aroundtheblock.wallet.core.LogTag

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.core.Delivery
import app.aroundtheblock.wallet.core.DigiDollarPrepareResult
import app.aroundtheblock.wallet.core.PrepareResult
import app.aroundtheblock.wallet.core.PreparedDigiDollar
import app.aroundtheblock.wallet.core.PreparedSend
import app.aroundtheblock.wallet.core.PriceData
import app.aroundtheblock.wallet.core.PriceProvider
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.model.ApprovedSend
import app.aroundtheblock.wallet.core.model.DigiByteUri
import app.aroundtheblock.wallet.core.model.DgbAmount
import app.aroundtheblock.wallet.core.model.SendConfirmation
import app.aroundtheblock.wallet.core.model.UsdCents
import app.aroundtheblock.wallet.core.send.DigiDollarSendState
import app.aroundtheblock.wallet.core.send.FeeQuote
import app.aroundtheblock.wallet.core.send.FeeRequest
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.ui.components.BeforePrompt
import app.aroundtheblock.wallet.ui.components.RequestNoticeStep
import app.aroundtheblock.wallet.ui.components.SendHold
import app.aroundtheblock.wallet.ui.components.WaitingSendDesk
import app.aroundtheblock.wallet.ui.components.ask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale
import javax.inject.Inject

sealed class SendState {
    data object Idle : SendState()
    /**
     * The confirmation is on screen, showing [approved] — the only thing [SendViewModel.send] accepts.
     * [approved] was made from [prepared], the send review built and quoted, and its bytes are what
     * the send signs: the fee shown is the fee signed.
     */
    data class Confirming(val approved: ApprovedSend.Dgb, val prepared: PreparedSend) : SendState()
    /** Signing and broadcasting, then waiting for a peer to take it: "Broadcasting…". */
    data object Sending : SendState()
    /** A peer has taken the transaction: "Sent". */
    data class Success(val txid: String) : SendState()
    /** Broadcast, and no peer has taken it yet: the wallet holds it as pending. It is not "Sent". */
    data class NotYetRelayed(val txid: String) : SendState()
    data class Error(val message: String) : SendState()

    /** TX-QUEUE PR 6 (design 5.4): the offer, a message, or "can no longer be paid", in place of the review. */
    data class Held(val hold: SendHold) : SendState()
}

/** What the custom-fee field says of itself. There is no "below the relay minimum" state: the builder
 *  raises a low custom fee to the floor, and the confirmation shows the fee raised. */
sealed class FeeWarning {
    data object None : FeeWarning()
    /** A custom fee that is not a positive amount: review quotes nothing until it is one. */
    data object ZeroFee : FeeWarning()
}

@HiltViewModel
class SendViewModel @Inject constructor(
    private val transactionBuilder: TransactionBuilder,
    private val priceProvider: PriceProvider,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) : ViewModel() {

    // ── TX-QUEUE PR 6: the waiting send ───────────────────────────────────

    private val desk = WaitingSendDesk(appContext)

    /** The waiting send this screen reviews (design 5.4 (e)), or null for an ordinary send. */
    val fromRequest: StateFlow<WaitingSend?> = desk.reviewed

    /** The waiting send was saved from this screen ([WaitingSendDesk.savedHere]). */
    val savedHere: StateFlow<Boolean> = desk.savedHere

    private fun localized(): android.content.Context = desk.localized()

    /**
     * The screen opened. [review]: from the waiting send's Review: the form is filled with its payee and amount and the
     * review runs at once, built fresh (design 5.4 (e)). Only a request that is ready is reviewed; any other is said why.
     */
    fun open(review: Boolean) {
        // Once per view model, and only from Idle: the screen's effect runs again on a recreation (a theme or language
        // change, split screen, back from the scanner), and must neither overwrite what the user changed, nor say "this
        // waiting send is no longer here, nothing was sent" after it was sent (design 5.4 (e)).
        if (!opening.claim(review = review, idle = _sendState.value is SendState.Idle)) return
        viewModelScope.launch {
            desk.opened()
            if (!review) return@launch
            val found = desk.toReview { it.kind != WaitingSend.Kind.ASSET }
            if (_sendState.value !is SendState.Idle) return@launch
            val r = when (found) {
                is WaitingSendDesk.Opening.Not -> { _sendState.value = SendState.Held(found.why); return@launch }
                is WaitingSendDesk.Opening.Review -> found.request
            }
            desk.review(r)
            onAddressChanged(r.payee)
            if (r.kind == WaitingSend.Kind.DIGIDOLLAR) {
                onAmountFiatChanged(UsdCents.format(r.amount))
                _ddReviewAsked.value = true
            } else {
                onAmountDgbChanged(DgbAmount.format(r.amount))
                requestConfirm()
            }
        }
    }

    /** [open] runs once per view model ([ReviewOpening]). */
    private val opening = ReviewOpening()

    /** "Send when the last one has confirmed" (design 5.4 (a)). */
    fun storeOffered(offer: SendHold.Offer) {
        viewModelScope.launch { _sendState.value = SendState.Held(desk.store(offer)) }
    }

    /** What stands between the confirmation and the prompt ([WaitingSendDesk.beforePrompt]). Anything but
     *  [BeforePrompt.GO_ON]: the confirmation is closed. */
    internal suspend fun beforePrompt(approved: ApprovedSend.Dgb, step: RequestNoticeStep): BeforePrompt {
        val answer = desk.beforePrompt(approved.ask(), step) { _sendState.value = SendState.Held(it) }
        if (answer == BeforePrompt.REMOVED || answer == BeforePrompt.CANCELLED) cancelConfirm()
        return answer
    }

    /** [beforePrompt] for a DigiDollar send. */
    internal suspend fun beforePrompt(approved: ApprovedSend.DigiDollar, step: RequestNoticeStep): BeforePrompt {
        val answer = desk.beforePrompt(approved.ask(), step) { _sendState.value = SendState.Held(it) }
        if (answer != BeforePrompt.GO_ON) cancelDigiDollar()
        return answer
    }

    /** The identity of the waiting send [approved] is the review of: the one send D4 lets through. */
    fun requestIdOf(approved: ApprovedSend.Dgb): WaitingSend.Id? = desk.ownFor(approved.ask())?.id
    fun requestIdOf(approved: ApprovedSend.DigiDollar): WaitingSend.Id? = desk.ownFor(approved.ask())?.id

    /** "Remove" at review (design 5.4 (f)): the waiting send goes. True when it did. */
    suspend fun removeRequest(): Boolean = desk.remove().also { if (it) _sendState.value = SendState.Idle }

    /** Design 5.4 (f): what the review says when the waiting send's payment cannot be built. */
    private fun cannotPay(message: String, ask: WaitingSend.Ask): SendState? {
        if (desk.ownFor(ask) == null) return null
        if (app.aroundtheblock.wallet.core.send.SendFailure.of(message).kind != app.aroundtheblock.wallet.core.send.SendFailure.Kind.INSUFFICIENT) return null
        // The fee is part of what is short: what spending every coin the wallet can spend would cost (design 5.4 (f)).
        val short = app.aroundtheblock.wallet.core.send.WaitingSends.shortfallNow(ask.amount) ?: 0L
        val text = if (short > 0L) localized().getString(app.aroundtheblock.wallet.R.string.waiting_short, DgbAmount.format(short))
        else localized().getString(app.aroundtheblock.wallet.R.string.waiting_short_fee)
        return SendState.Held(SendHold.CannotPay(text, changeAmount = true))
    }

    /** Design 5.4 (f): a waiting send whose address no longer validates is removed, never sent. */
    private fun addressInvalid() =
        SendState.Held(SendHold.CannotPay(localized().getString(app.aroundtheblock.wallet.R.string.waiting_address_invalid), changeAmount = false))

    /** Destination address — validated on change. */
    val address = MutableStateFlow("")

    /** Is the current address valid? */
    private val _addressValid = MutableStateFlow<Boolean?>(null) // null = not yet validated
    val addressValid: StateFlow<Boolean?> = _addressValid.asStateFlow()

    /** Is the current address valid as a DigiDollar (TD…) address? Computed
     *  alongside [addressValid] since SendScreen reuses one address field
     *  for both DGB and DD send modes. */
    private val _ddAddressValid = MutableStateFlow<Boolean?>(null) // null = not yet validated
    val ddAddressValid: StateFlow<Boolean?> = _ddAddressValid.asStateFlow()

    /** Amount in DGB (user text input). */
    val amountDgb = MutableStateFlow("")

    /** Amount in fiat (user text input or converted). Kept in sync with amountDgb. */
    val amountFiat = MutableStateFlow("")

    /** Whether user has toggled custom fee mode. */
    val isCustomFee = MutableStateFlow(false)

    /** Custom fee input: a TOTAL fee in DGB (text field value). */
    val customFeeInput = MutableStateFlow("")

    /**
     * The custom-fee field's own state. No fee figure is worked out here: the fee of a send is the
     * fee of the transaction review builds for it, which the confirmation shows and the send signs.
     */
    val feeWarning: StateFlow<FeeWarning> = combine(isCustomFee, customFeeInput) { custom, input ->
        if (FeeRequest.of(custom, input) == null) FeeWarning.ZeroFee else FeeWarning.None
    }.stateIn(viewModelScope, SharingStarted.Eagerly, FeeWarning.None)

    /** Review is building and quoting the send. One review at a time. */
    private val _quoting = MutableStateFlow(false)
    val quoting: StateFlow<Boolean> = _quoting.asStateFlow()
    private var quoteJob: Job? = null

    /**
     * The dust line, in satoshis, the amount fell below at the last review — or null. A payment below
     * the smallest output the network relays to its address type is refused before anything is built.
     */
    private val _belowDustSats = MutableStateFlow<Long?>(null)
    val belowDustSats: StateFlow<Long?> = _belowDustSats.asStateFlow()

    /** The fee of the last send review quoted on this screen: where a custom fee starts from. */
    private var lastQuotedFeeSats: Long? = null

    /** Current send flow state. */
    private val _sendState = MutableStateFlow<SendState>(SendState.Idle)
    val sendState: StateFlow<SendState> = _sendState.asStateFlow()

    /** Error message for validation failures shown inline. */
    private val _validationError = MutableStateFlow<String?>(null)
    val validationError: StateFlow<String?> = _validationError.asStateFlow()

    // ── Address validation ────────────────────────────────────────────────

    fun onAddressChanged(value: String) {
        address.value = value.trim()
        _addressValid.value = if (value.isBlank()) null
                              else NativeBridge.isValidAddress(value.trim())
        _ddAddressValid.value = if (value.isBlank()) null
                              else runCatching { NativeBridge.isValidDigiDollarAddress(value.trim()) }.getOrDefault(false)
        _validationError.value = null
        _belowDustSats.value = null
    }

    // ── Amount input ──────────────────────────────────────────────────────

    /**
     * Numbers every edit of either amount field. Each field can be worked out from the other
     * through a price lookup, and the lookup takes time: what it returns belongs to the edit that
     * started it, and may be written only while that edit is still the latest one. Main thread only.
     */
    private var amountEdit = 0L

    /** The last conversion that landed: the price's time, which field was typed, and how to redo it. */
    private class Conversion(val priceAt: Long, val dollarsTyped: Boolean, val redo: () -> Unit)
    private var conversion: Conversion? = null

    /**
     * No price to convert at: none, none younger than an hour ([PriceProvider.MAX_AGE_MS]), or
     * prices off. The dollar field then says "Price unavailable"; DGB entry works as before.
     */
    private val _priceUnavailable = MutableStateFlow(false)
    val priceUnavailable: StateFlow<Boolean> = _priceUnavailable.asStateFlow()

    /**
     * The price to convert at, or null. Sets [priceUnavailable] only while [edit] is still the latest
     * edit: an older keystroke's lookup, landing late, does not overwrite a newer one's answer. A
     * minute's reuse is the provider's.
     */
    private suspend fun freshPrice(edit: Long): PriceData? {
        val price = runCatching { priceProvider.currentPrice() }.getOrNull()
            ?.takeIf { PriceProvider.isFresh(it, System.currentTimeMillis()) }
        if (edit == amountEdit) _priceUnavailable.value = price == null
        return price
    }

    /** The dollar field is on screen: say now whether there is a price, before anything is typed. */
    fun checkPrice() {
        val edit = amountEdit
        viewModelScope.launch { freshPrice(edit) }
    }

    /** A conversion landed at [price]: [recheckPrice] and review redo it once the price is too old. */
    private fun converted(price: PriceData, dollarsTyped: Boolean, redo: () -> Unit) {
        conversion = Conversion(price.updatedAt, dollarsTyped, redo)
    }

    /**
     * Called by the Send screen on resume and every 5 s while it is open. Against the wall clock, not
     * a timer: a timer runs on uptime, which stops in deep sleep, so a figure could outlive its price.
     * Past the hour the conversion is worked out again by its own handler, so no figure on screen
     * outlives its price.
     */
    fun recheckPrice() {
        val c = conversion ?: return
        if (!PriceProvider.isFreshAt(c.priceAt, System.currentTimeMillis())) c.redo()
    }

    fun onAmountDgbChanged(value: String) {
        val edit = ++amountEdit
        amountDgb.value = value
        // The dollars line on screen was worked out from the text BEFORE this edit. It goes now,
        // not when the lookup returns: until the line for this text lands there is no line, so
        // neither the form nor a confirmation can set this amount beside an earlier one's dollars.
        amountFiat.value = ""
        conversion = null
        _validationError.value = null
        _belowDustSats.value = null
        // Read by the parser the send uses. Text that is not an amount gets no line at all.
        if (DgbAmount.toSats(value) == null) return
        viewModelScope.launch {
            val price = freshPrice(edit)
            val preview = price?.let {
                runCatching { UsdCents.previewForDgb(value, it.priceUsd) }.getOrDefault("")
            }.orEmpty()
            // Only for the edit it was worked out for — not after a later one, in either field.
            if (edit == amountEdit) amountFiat.value = preview
            if (edit == amountEdit && price != null && preview.isNotEmpty()) {
                converted(price, dollarsTyped = false) { onAmountDgbChanged(value) }
            }
        }
    }

    fun onAmountFiatChanged(value: String) {
        val edit = ++amountEdit
        amountFiat.value = value
        // The same rule in the other direction, where it decides what can be sent: the DGB amount
        // is what Review reads, and the one on screen was worked out from the dollars text before
        // this edit. It goes now. Until the amount for THIS text lands the DGB field is empty, and
        // Review answers "enter a valid amount" instead of approving an amount for other text.
        amountDgb.value = ""
        conversion = null
        _validationError.value = null
        _belowDustSats.value = null
        if (UsdCents.parse(value) == null) return
        viewModelScope.launch {
            val price = freshPrice(edit)
            val dgbText = price?.let {
                runCatching { UsdCents.dgbTextFor(value, it.priceUsd) }.getOrDefault("")
            }.orEmpty()
            if (edit == amountEdit) amountDgb.value = dgbText
            if (edit == amountEdit && price != null && dgbText.isNotEmpty()) {
                converted(price, dollarsTyped = true) { onAmountFiatChanged(value) }
            }
        }
    }

    // ── QR / URI parsing ─────────────────────────────────────────────────

    /**
     * Parse a scanned QR string (raw address or digibyte: URI) and populate fields.
     */
    fun applyScannedUri(raw: String) {
        val uri = DigiByteUri.parse(raw) ?: return
        onAddressChanged(uri.address)
        uri.amount?.let { applyPrefillAmountSats(it) }
    }

    /** Put a payment request's amount into the DGB field, as the user would have typed it. */
    fun applyPrefillAmountSats(sats: Long) {
        // A DigiDollar destination sends dollars; a DGB amount means nothing there and would
        // otherwise be mirrored into the dollar field at the current price.
        if (_ddAddressValid.value == true) return
        // Activity recreation re-runs the screen's prefill effect; an amount the user already
        // typed or edited wins over what the QR said.
        if (amountDgb.value.isNotBlank()) return
        onAmountDgbChanged(DgbAmount.format(sats))
    }

    // ── Send flow ─────────────────────────────────────────────────────────

    /**
     * Review. This is the one place the amount text is read. It becomes an [ApprovedSend] here, and
     * review builds and quotes the send for it before anything is shown: the confirmation is drawn
     * from the approval, which carries the fee of the transaction built ([ApprovedSend.Dgb.withQuote]),
     * and [send] receives that approval and signs those bytes. Nothing that changes a field afterwards
     * can change what is signed, and the fee shown is the fee signed.
     *
     * A custom fee that is not a positive amount quotes nothing (the field already says "Fee
     * required"). A payment below the dust line of its address type is refused here
     * ([belowDustSats]), and a send the balance cannot cover fails here, before any prompt.
     */
    fun requestConfirm() {
        val addr = address.value

        if (addr.isBlank() || _addressValid.value != true) {
            if (fromRequest.value?.let { it.kind == WaitingSend.Kind.DGB && it.payee == addr } == true) {
                _sendState.value = addressInvalid()
                return
            }
            _validationError.value = "Enter a valid DigiByte address"
            return
        }
        val fee = FeeRequest.of(isCustomFee.value, customFeeInput.value) ?: return
        // A converted amount is only as good as its price. Past the hour (between two of the
        // screen's 5 s rechecks) it is worked out again first: DGB typed, the dollars line goes and review
        // goes on without it; dollars typed, the DGB amount is redone and the next tap reviews it.
        conversion?.let { c ->
            if (!PriceProvider.isFreshAt(c.priceAt, System.currentTimeMillis())) {
                c.redo()
                if (c.dollarsTyped) return
            }
        }
        val typed = ApprovedSend.dgb(
            addr, amountDgb.value, FeeQuote.DEFAULT_FEE_PER_KB, 0L,
            dollarsShown = amountFiat.value,
        )
        if (typed == null) {
            _validationError.value = "Enter a valid amount"
            return
        }

        _belowDustSats.value = null
        quoteJob?.cancel()
        _quoting.value = true
        quoteJob = viewModelScope.launch {
            // TX-QUEUE PR 6 (design 5.4 (a), (b)): the one question every review asks first. Held back: the offer, or
            // why not, in place of the review; nothing is built.
            val held = try {
                kotlinx.coroutines.withContext(Dispatchers.IO) { desk.heldBack(typed.ask()) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _quoting.value = false
                throw e
            }
            if (held != null) {
                _quoting.value = false
                _sendState.value = SendState.Held(held)
                return@launch
            }
            val result = try {
                transactionBuilder.prepareTransaction(typed.address, typed.sats, fee)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "review threw", t)
                PrepareResult.Error(t.message ?: SpendPreflight.NOT_SENT)
            } finally {
                _quoting.value = false
            }
            when (result) {
                is PrepareResult.Ready -> {
                    val prepared = result.send
                    lastQuotedFeeSats = prepared.quote.feeSats
                    // No amount, fee or size: with a timestamp they pick the transaction out on chain (row 30, R7).
                    android.util.Log.i(TAG, "review: quoted at ${prepared.feePerKb}/kB" + if (prepared.quote.raised) " (raised)" else "")
                    _sendState.value = SendState.Confirming(typed.withQuote(prepared.feePerKb, prepared.quote.feeSats), prepared)
                }
                is PrepareResult.BelowDust -> _belowDustSats.value = result.thresholdSats
                is PrepareResult.Error -> _sendState.value = cannotPay(result.message, typed.ask()) ?: SendState.Error(result.message)
            }
        }
    }

    /** The confirmation was dismissed, or the credential prompt was: the prepared send goes with it,
     *  and the next review builds afresh. Nothing native outlived the prompt. */
    fun cancelConfirm() {
        quoteJob?.cancel()
        if (_sendState.value is SendState.Confirming) {
            _sendState.value = SendState.Idle
        }
    }

    /**
     * Execute the send after biometric/pin auth succeeds: sign the prepared bytes and broadcast them.
     */
    private val TAG = "DGB-Send"

    fun send(approved: ApprovedSend.Dgb) {
        // Only the approval that is on screen may be sent, and only once: a second tap, or an
        // approval cancelled while the credential prompt was up, finds nothing to send.
        val confirming = _sendState.value as? SendState.Confirming
        if (confirming?.approved !== approved) {
            android.util.Log.w(TAG, "send ignored: not the approval being confirmed")
            return
        }
        // The approval was made from this prepared send. Were they ever to differ, the confirmation
        // would show one send while another is signed: nothing is sent.
        val prepared = confirming.prepared
        if (prepared.toAddress != approved.address || prepared.amountSats != approved.sats ||
            prepared.feePerKb != approved.feePerKb || prepared.quote.feeSats != approved.feeEstimateSats
        ) {
            android.util.Log.e(TAG, "send refused: the prepared send is not the approval on screen")
            _sendState.value = SendState.Error(SpendPreflight.NOT_SENT)
            return
        }

        _sendState.value = SendState.Sending

        viewModelScope.launch {
            // Every attempt is logged, not just the ones that succeed. A send that fails leaves
            // nothing behind otherwise — no transaction, no store entry, nothing in the activity
            // list — so when someone reports "it just didn't register anywhere" there is nothing
            // to look at. This is the only durable trace a failed attempt produces.
            // The amount, recipient and fee stay out of it: with a timestamp they pick the transaction out on
            // chain (4.1.2 row 7/30, K1). The rate is what a failed attempt's diagnosis needs.
            android.util.Log.i(TAG, "send attempt at ${approved.feePerKb}/kB")
            try {
                // A waiting send's own review carries its request (design 5.3, steps 2 and 7).
                val result = transactionBuilder.sendPrepared(prepared, desk.slot(approved.ask()))
                _sendState.value = when (result) {
                    is TxResult.Success -> if (result.delivery == Delivery.RELAYED) {
                        android.util.Log.i(TAG, "send relayed: ${LogTag.tx(result.txid)}")
                        SendState.Success(result.txid)
                    } else {
                        // Not "Sent": no peer has taken it yet. The wallet holds it and keeps publishing it.
                        android.util.Log.w(TAG, "send broadcast, no peer has taken it yet: ${LogTag.tx(result.txid)}")
                        SendState.NotYetRelayed(result.txid)
                    }
                    is TxResult.Error -> {
                        android.util.Log.w(TAG, "send refused: ${LogSafe.text(result.message)}")
                        SendState.Error(result.message)
                    }
                    is TxResult.Refused -> {
                        // The send gate (TX-QUEUE): another send registered first. The screen shows the gate's
                        // wording. Other typed refusals are asset-only.
                        android.util.Log.w(TAG, "send refused by policy: ${result.reason}")
                        if (result.reason == app.aroundtheblock.wallet.core.SendRefusal.SEND_GATE) {
                            // PR 6 (design 8.4): the gate closed after the review: the offer, not an error.
                            gateRefused(approved.ask())
                        } else {
                            SendState.Error(result.reason.name)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // The screen went away mid-send. Nothing to show — but say so, because the
                // alternative is a send that vanishes from the record entirely.
                android.util.Log.w(TAG, "send cancelled before completing")
                throw e
            } catch (t: Throwable) {
                // Without this the coroutine dies and _sendState stays at Sending forever: the
                // button never re-enables, no outcome is ever shown, and nothing is recorded.
                // A throw must become a visible failure, not a permanent spinner.
                android.util.Log.e(TAG, "send threw", t)
                _sendState.value = SendState.Error(t.message ?: "The transaction could not be sent.")
            }
        }
    }

    /** The gate refused after the review (PR 6, design 8.4): the offer, or why; the gate's own wording when it reads open by now. */
    private suspend fun gateRefused(ask: WaitingSend.Ask): SendState =
        kotlinx.coroutines.withContext(Dispatchers.IO) { desk.heldBack(ask) }?.let { SendState.Held(it) }
            ?: SendState.Error(app.aroundtheblock.wallet.core.send.SendFailure.SEND_GATE_REASON)

    fun resetState() {
        _sendState.value = SendState.Idle
        _validationError.value = null
        _belowDustSats.value = null
    }

    /** Toggle between default and custom fee mode. A custom fee starts from the fee of the last send
     *  review quoted here, when there is one. */
    fun toggleCustomFee() {
        val wasCustom = isCustomFee.value
        isCustomFee.value = !wasCustom
        if (!wasCustom) {
            // Locale-free (DgbAmount, not String.format, which writes a comma under some locales).
            lastQuotedFeeSats?.let { customFeeInput.value = DgbAmount.format(it) }
        }
    }

    // ── DigiDollar send mode ─────────────────────────────────────────────
    // Auto-detected from the destination address: a valid DD… address means a
    // DigiDollar send (SendScreen: effectiveDdMode = ddAddressValid == true).
    // There is no manual DGB/DD toggle — the address type disambiguates.

    /** Live DigiDollar balance in cents — polled on the same 5s cadence as
     *  WalletViewModel's balance poll so the amount validation + available
     *  ceiling stay fresh while this screen is open. */
    private val _ddBalance = MutableStateFlow(0L)
    val ddBalance: StateFlow<Long> = _ddBalance.asStateFlow()

    /** Fill the amount field with MAX sendable DigiDollar — the held balance
     *  clamped to the per-transfer consensus cap so MAX always passes validation. */
    fun setDdAmountToMax() {
        // Through the handler, as if typed: the other field is emptied and the edit is numbered,
        // so nothing worked out for earlier text stays beside it or lands on top of it.
        onAmountFiatChanged(ddCentsToPlainUsd(minOf(_ddBalance.value, DD_MAX_CENTS)))
    }

    /** The last send is confirming. Its DigiDollar change is not in the balance until it confirms (design 1.3), so the
     *  form does not hold an amount against that balance: the review offers to wait, and checks it at its turn (PR 9). */
    private val _ddGateWaits = MutableStateFlow(false)
    val ddGateWaits: StateFlow<Boolean> = _ddGateWaits.asStateFlow()

    /** [open] filled the form with a waiting DigiDollar send: the screen runs its review, once ([takeDigiDollarReview]). */
    private val _ddReviewAsked = MutableStateFlow(false)
    val ddReviewAsked: StateFlow<Boolean> = _ddReviewAsked.asStateFlow()
    fun takeDigiDollarReview(): Boolean = _ddReviewAsked.compareAndSet(true, false)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                _ddGateWaits.value = app.aroundtheblock.wallet.core.send.SendGate.read() is app.aroundtheblock.wallet.core.send.SendGate.State.Waiting
                val cents = runCatching { NativeBridge.getDigiDollarBalance() }.getOrDefault(0L)
                if (cents != _ddBalance.value) _ddBalance.value = cents
                delay(5_000L)
            }
        }
    }

    /** The DigiDollar confirmation on screen: the one approval [sendDigiDollar] accepts, and only once. */
    private val ddConfirmation = SendConfirmation<ApprovedSend.DigiDollar>()

    /** The approval on the confirmation and the transfer review built for it, made together. */
    @Volatile private var ddReviewed: Pair<ApprovedSend.DigiDollar, PreparedDigiDollar>? = null

    /** A DigiDollar review is building the transfer: one review at a time. */
    private val _ddReviewing = MutableStateFlow(false)
    val ddReviewing: StateFlow<Boolean> = _ddReviewing.asStateFlow()

    /** A DigiDollar send is out: from its claim until it ends, whatever its outcome. */
    private val _ddSending = MutableStateFlow(false)
    val ddSending: StateFlow<Boolean> = _ddSending.asStateFlow()

    /**
     * The send after the credential prompt: the builder's, which builds the approved transfer again, has
     * native code sign it only at the approved fee, records and persists it before anything is reported,
     * and reports it sent only when a peer took it ([DigiDollarSendState]). A test replaces it.
     */
    internal var sendDd: suspend (PreparedDigiDollar, TransactionBuilder.RequestSlot?) -> DigiDollarSendState = { send, request -> transactionBuilder.sendDigiDollar(send, request) }

    /**
     * Review the DigiDollar send on the form: build the transfer and read its fee, before the confirmation
     * (the builder runs detection first; nothing is signed). The approval returned carries that fee — the
     * fee of the transfer that will be signed — and is put on the confirmation; the confirmation and
     * [sendDigiDollar] use only it. Null when the form is not sendable, while another DigiDollar review or
     * send is out, or when the transfer cannot be built — then the screen says so ([SendState.Held]).
     */
    suspend fun approveDigiDollar(): ApprovedSend.DigiDollar? {
        if (_ddAddressValid.value != true) {
            if (fromRequest.value?.let { it.kind == WaitingSend.Kind.DIGIDOLLAR && it.payee == address.value } == true) _sendState.value = addressInvalid()
            return null
        }
        val typed = ApprovedSend.digiDollar(address.value, amountFiat.value)?.takeIf { it.cents in DD_MIN_CENTS..DD_MAX_CENTS } ?: return null
        if (_ddSending.value || !_ddReviewing.compareAndSet(false, true)) return null
        try {
            // TX-QUEUE PR 9: the one question every review asks first, before the balance: what the last send pays back is
            // not in it yet. Held back: the offer, or why not, in place of the review; nothing is built.
            val own = desk.ownFor(typed.ask())
            val held = kotlinx.coroutines.withContext(Dispatchers.IO) { desk.heldBack(typed.ask()) }
            if (held != null) {
                _sendState.value = SendState.Held(held)
                return null
            }
            _ddGateWaits.value = false
            _ddBalance.value = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { NativeBridge.getDigiDollarBalance() }.getOrDefault(0L) }
            if (!ddAmountValid(typed.cents, _ddBalance.value)) {
                if (own != null) _sendState.value = SendState.Held(desk.shortOf(own, typed.cents - _ddBalance.value))
                return null
            }
            val prepared = when (val result = transactionBuilder.prepareDigiDollar(typed.address, typed.cents)) {
                is DigiDollarPrepareResult.Ready -> result.send
                is DigiDollarPrepareResult.Error -> {
                    android.util.Log.w(TAG, "DigiDollar review built nothing: ${LogSafe.text(result.message)}")
                    // Not enough DGB for the fee, or no way to leave change of $1.00 or more: the core gives no reason. A dialog,
                    // for an ordinary send too: a toast shows two lines, and the text names both causes.
                    val text = localized().getString(app.aroundtheblock.wallet.R.string.send_dd_not_built)
                    _sendState.value = SendState.Held(if (own != null) SendHold.CannotPay(text, changeAmount = true) else SendHold.Notice(text, leave = false))
                    return null
                }
            }
            val approved = typed.withFee(prepared.feeSats)
            if (!ddConfirmation.open(approved)) return null
            ddReviewed = approved to prepared
            // No amount, fee or change (row 30, R7).
            android.util.Log.i(TAG, "DigiDollar review: ${prepared.inputCount} inputs")
            return approved
        } finally {
            _ddReviewing.value = false
        }
    }

    /** The DigiDollar confirmation was dismissed, or its credential prompt refused: nothing is on screen to
     *  send, and the transfer review built goes with it. Nothing native outlived the prompt. */
    fun cancelDigiDollar() {
        ddReviewed = null
        ddConfirmation.close()
    }

    /**
     * Execute the DigiDollar send the user approved — with the guard [send] has: only the approval
     * on screen, and only once. A second submit while this one is out, or one whose confirmation was
     * closed, finds nothing to send; each send would otherwise be a transfer and a fee of its own.
     *
     * The send is the transfer review built for this approval, at the fee the confirmation showed. It is
     * recorded for retry and persisted before anything is said about it, and it is "Sent" only when a peer
     * has taken it, as for a DGB send; [onNotSent] when nothing went out.
     */
    fun sendDigiDollar(approved: ApprovedSend.DigiDollar, onNotSent: () -> Unit) {
        if (ddConfirmation.claim(approved)) {
            _ddSending.value = true
            viewModelScope.launch {
                val outcome = try {
                    // The transfer review built for this very approval. Were they ever to differ, the
                    // confirmation would show one send while another is signed: nothing is sent.
                    val prepared = ddReviewed?.takeIf { it.first === approved }?.second
                        ?.takeIf { it.address == approved.address && it.cents == approved.cents && it.feeSats == approved.feeSats }
                    if (prepared == null) {
                        android.util.Log.e(TAG, "DigiDollar send refused: no transfer was reviewed for the approval on screen")
                        DigiDollarSendState.NotSent(SpendPreflight.NOT_SENT)
                    } else {
                        android.util.Log.i(TAG, "DigiDollar send attempt")   // no amount, recipient or fee (K1)
                        sendDd(prepared, desk.slot(approved.ask()))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "sendDigiDollar failed", t)
                    DigiDollarSendState.NotSent(t.message ?: SpendPreflight.NOT_SENT)
                } finally {
                    ddReviewed = null
                    ddConfirmation.close()
                    _ddSending.value = false
                }
                when (outcome) {
                    is DigiDollarSendState.Sent -> _sendState.value = SendState.Success(outcome.txid)
                    is DigiDollarSendState.NotYetRelayed -> _sendState.value = SendState.NotYetRelayed(outcome.txid)
                    // TX-QUEUE: the send gate held it back: the offer, or the gate's wording, as for a DGB send.
                    DigiDollarSendState.Refused -> _sendState.value = gateRefused(approved.ask())
                    // Design 5.6: the disk may hold it with no mark; never "nothing was sent".
                    is DigiDollarSendState.NotSent ->
                        if (mayHaveGone(outcome.message)) _sendState.value = SendState.Error(outcome.message)
                        else onNotSent()
                    else -> onNotSent()
                }
            }
            return
        }
        android.util.Log.w(TAG, "DigiDollar send ignored: not the approval on screen, or already sent")
    }

    companion object {
        /** Whether a DigiDollar send that ended with [message] may be on the network, or still go out: the screen
         *  then shows the reason itself, never "nothing was sent" (an unsure take-back, a send held already). */
        internal fun mayHaveGone(message: String): Boolean =
            !app.aroundtheblock.wallet.core.send.SendFailure.of(message).nothingSent

        /** "40.50" USD -> 4050 cents; null unless the text is a whole number of cents. */
        fun parseUsdToCents(s: String): Long? = UsdCents.parse(s)

        /** Consensus max DigiDollar per transfer, in cents ($100,000.00). */
        const val DD_MAX_CENTS = 10_000_000L

        /** Consensus min DigiDollar per transfer, in cents ($1.00). */
        const val DD_MIN_CENTS = 100L

        /** DD send amount valid: within consensus [DD_MIN_CENTS, DD_MAX_CENTS] and <= held balance. */
        fun ddAmountValid(cents: Long, ddBalance: Long): Boolean =
            cents in DD_MIN_CENTS..DD_MAX_CENTS && cents <= ddBalance

        /** Whether the form may ask for a review: [ddAmountValid], or only the transfer's own limits while the last send is
         *  confirming ([gateWaits]): the balance is without that send's change then, and the review only offers to wait. */
        fun ddAmountReviewable(cents: Long, ddBalance: Long, gateWaits: Boolean): Boolean =
            if (gateWaits) cents in DD_MIN_CENTS..DD_MAX_CENTS else ddAmountValid(cents, ddBalance)

        /** cents -> plain "X.XX" for the amount field (5000 -> "50.00"). */
        fun ddCentsToPlainUsd(cents: Long): String = UsdCents.format(cents)

        /** cents -> "$X,XXX.XX" for display (5000 -> "$50.00"). */
        fun formatDdUsd(cents: Long): String =
            NumberFormat.getCurrencyInstance(Locale.US).format(BigDecimal.valueOf(cents, 2))
    }
}

/** TX-QUEUE PR 6 (F2): the Send screen's opening runs once per view model, and only while nothing is under way. */
internal class ReviewOpening {
    private var claimed = false

    /**
     * Whether [SendViewModel.open] may go on. A plain open ([review] false) only notes the wallet and never claims: a
     * review asked after it (G1, the entry dialog's Review) must still open. A review goes on the first time, when
     * [idle]; never after.
     */
    @Synchronized fun claim(review: Boolean, idle: Boolean): Boolean {
        if (!review) return true
        if (claimed) return false
        claimed = true
        return idle
    }
}
