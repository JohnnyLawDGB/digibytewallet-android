package app.aroundtheblock.wallet.ui.components

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.model.AssetQuantity
import app.aroundtheblock.wallet.core.model.UsdCents
import app.aroundtheblock.wallet.core.send.PayeeScript
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.send.WalletSends
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.service.UnconfirmedSendsWatch
import app.aroundtheblock.wallet.service.WaitingSendWatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

private const val DGB = "DGB"

/** Satoshis in words: "50 DGB". */
private fun dgbAmount(sats: Long): String = BigDecimal.valueOf(sats, 8).stripTrailingZeros().toPlainString() + ' ' + DGB

/**
 * What a request pays, in words and in its kind's own unit: "50 DGB", "$12.50 DigiDollar", "1.5 DigiAsset". The asset's
 * name is never in this text, nor in a sentence that has it: the issuer chose it, and "000 CHANG" would make 5 read as
 * 5 000. It has a line of its own ([assetNameLine]).
 */
internal fun waitingAmount(context: Context, r: WaitingSend, amount: Long = r.amount): String = when (r.kind) {
    WaitingSend.Kind.DGB -> dgbAmount(amount)
    WaitingSend.Kind.DIGIDOLLAR -> context.getString(R.string.send_amount_dd, UsdCents.format(amount))
    WaitingSend.Kind.ASSET ->
        AssetQuantity.format(amount, r.decimals) + ' ' + tokenName(SendMarks.What.ASSET)
}

/** The longest name a confirmation shows whole. It wraps there: a visual cut would take the end off. */
internal const val CONFIRM_NAME_MAX = 48

/** An issuer's name for an asset: quoted and bounded, a cut marked ([WaitingSend.storedName]), or the start of [assetId]
 *  when it has none. For a line or row of its own, never beside an amount. */
internal fun quotedAssetName(name: String, assetId: String, max: Int = WaitingSend.MAX_NAME): String =
    WaitingSend.storedName(name, max).let { if (it.isEmpty()) assetId.take(12) + '…' else '“' + it + '”' }

/** Which asset a request moves, on a line of its own, labelled; null for DGB and DigiDollar. */
internal fun assetNameLine(context: Context, r: WaitingSend): String? =
    if (r.kind != WaitingSend.Kind.ASSET) null
    else context.getString(R.string.as_asset) + ": " +
        quotedAssetName(r.assetName, r.assetId)

/** What an earlier send paid an address ([WaitingSends.Notice.SameAddress]). */
private fun paidAmount(context: Context, n: WaitingSends.Notice.SameAddress): String = when {
    n.what == SendMarks.What.DIGIDOLLAR && n.amount > 0L -> context.getString(R.string.send_amount_dd, UsdCents.format(n.amount))
    n.what == SendMarks.What.DGB -> dgbAmount(n.amount)
    else -> tokenName(n.what)
}

/** When a request was asked, or a send was made, in the phone's own date and time style. */
internal fun waitingTime(context: Context, ms: Long): String = DateUtils.formatDateTime(
    context, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

/** TX-QUEUE PR 6 (design 5.4 (b)): the refusal while a send is waiting, one line and what to do. */
internal fun waitingRefusedText(context: Context, r: WaitingSend): String =
    context.getString(R.string.waiting_refused_line, waitingAmount(context, r), shortPayee(r.payee), waitingTime(context, r.askedAtMs)) +
        assetNameLine(context, r)?.let { '\n' + it }.orEmpty() + '\n' + context.getString(R.string.waiting_refused_body)

/** The first line of the offer (design 5.4 (a)). */
internal fun offerLineText(context: Context, line: WaitingSends.OfferLine, confirmations: Int): String = when (line) {
    WaitingSends.OfferLine.CONFIRMING -> context.getString(R.string.waiting_offer_confirming, confirmations)
    WaitingSends.OfferLine.BEHIND_NO_HEIGHT -> context.getString(R.string.waiting_offer_behind)
    WaitingSends.OfferLine.MARK_LOWERED -> context.getString(R.string.send_gate_wait_catching_up)
    WaitingSends.OfferLine.RESCANNING -> context.getString(R.string.waiting_offer_rescanning, confirmations)
}

/** What the waiting row says (design 5.4 (c), 6.2). */
internal data class WaitingRow(val status: WaitingSends.Status, val readFirst: Boolean, val lastNotConfirmed: Boolean)

internal fun waitingRowText(context: Context, row: WaitingRow): String {
    val r = row.status.request
    val amount = waitingAmount(context, r)
    val payee = shortPayee(r.payee)
    return when (row.status.phase) {
        WaitingSends.Phase.CHECKING -> context.getString(R.string.waiting_row_checking)
        WaitingSends.Phase.SENDING -> context.getString(R.string.send_broadcasting)
        WaitingSends.Phase.READY ->
            if (row.readFirst) context.getString(R.string.waiting_row_read_first)
            else context.getString(R.string.waiting_row_ready, amount, payee)
        WaitingSends.Phase.WAITING -> when {
            // The account scan's reason comes first, as when a send is refused ([sendWaitMessage]).
            row.status.scan != null -> context.getString(sendWaitText(row.status.scan) ?: R.string.send_wait_for_sync)
            row.lastNotConfirmed -> context.getString(R.string.waiting_row_not_confirmed)
            row.status.gate is SendGate.State.Waiting ->
                context.getString(R.string.waiting_row_waiting, amount, payee, (row.status.gate as SendGate.State.Waiting).confirmations)
            else -> context.getString(R.string.waiting_row_waiting_no_count, amount, payee)
        }
    }
}

/** The request's own notices (design 5.7) in the user's words. */
internal fun requestNoticeText(context: Context, n: WaitingSends.Notice): String = when (n) {
    is WaitingSends.Notice.SameAddress ->
        context.getString(R.string.waiting_notice_same_address, paidAmount(context, n), waitingTime(context, n.timeMs))
    WaitingSends.Notice.HistoryRebuilt -> context.getString(R.string.waiting_notice_rebuilt)
    WaitingSends.Notice.CouldNotCheck -> context.getString(R.string.waiting_notice_unchecked)
}

/** The request's notices now; reads the wallet (never on Main). Fails closed: a check that throws says it could not check. */
internal fun requestNotices(r: WaitingSend, payee: String = r.payee, marks: SendMarks.View?): List<WaitingSends.Notice> =
    runCatching { WaitingSends.notices(r, payee, WalletSends.Bridge, marks) { PayeeScript.of(it, NativeBridge::addressToScriptPubKey, NativeBridge::isValidDigiDollarAddress) } }
        .getOrDefault(listOf(WaitingSends.Notice.CouldNotCheck))

/**
 * One poll of everything the row and the banner draw. [unreadableRemoved]: a request that could not be read was
 * removed (said once). [blocked]: why no send can start that the row would otherwise not show (F6): the waiting send's
 * owner, or the "rolled back" marks, cannot be read.
 */
internal data class Polled(
    val row: WaitingRow?,
    val unreadableRemoved: Boolean,
    @androidx.annotation.StringRes val blocked: Int? = null,
    /** The store was read and holds no request. A row that could not be made is not this. */
    val none: Boolean = false,
)

/** F6: what blocks every send without a word on screen, or null. Never on Main. */
@androidx.annotation.StringRes
internal fun blockedReason(ownerReadable: Boolean, marksReadable: Boolean): Int? = when {
    !ownerReadable -> R.string.waiting_blocked_owner
    !marksReadable -> R.string.waiting_blocked_marks
    else -> null
}

/** The marks [requestNotices] asks about cancels. Null when they cannot be read: [SendNotice.Unreadable] is owed then. Never on Main. */
internal fun cancelMarks(context: Context): SendMarks.View? =
    runCatching { SendMarks(context.applicationContext, ActiveWallet.scope(context.applicationContext)).read() }.getOrNull()

/**
 * Whether the review has something to read first: the request's own notices, or one said before every send. A card-only
 * notice (PR 8: "was cancelled") is not in the review, so it does not hold back the ready banner. [owed] null: they
 * could not be read.
 */
internal fun readsFirst(own: List<WaitingSends.Notice>, owed: List<SendNotice>?): Boolean =
    own.isNotEmpty() || owed == null || owed.any { it.beforeSend }

/** Whether [status]'s review has something to read first: the banner is not raised then, and PR 10's notification does not say ready. Never on Main. */
internal fun readsFirst(app: Context, status: WaitingSends.Status): Boolean = readsFirst(
    requestNotices(status.request, marks = cancelMarks(app)),
    runCatching { SendNotices.read(app, ActiveWallet.scope(app)) }.getOrNull(),
)

/** One poll of everything the row and the banner draw. Never on Main. */
private fun readRow(context: Context): Polled {
    val app = context.applicationContext
    val view = WaitingSendWatch.store(app).read()
    val marksReadable = runCatching { RolledBackSends(app, ActiveWallet.scope(app)).all() }.isSuccess
    val blocked = blockedReason(view.readable, marksReadable)
    val unreadable = view.unreadableRemoved
    val status = WaitingSendWatch.now(app) ?: return Polled(null, unreadable, blocked, none = view.readable && view.request == null)
    val readFirst = status.phase == WaitingSends.Phase.READY && readsFirst(app, status)
    val gate = status.gate
    val lastNotConfirmed = gate is SendGate.State.Waiting && runCatching {
        UnconfirmedSendsWatch.of(app).shown.value[gate.txid]?.state.let {
            it == UnconfirmedSendState.NOT_CONFIRMED || it == UnconfirmedSendState.CANNOT_CHECK
        }
    }.getOrDefault(false)
    return Polled(WaitingRow(status, readFirst, lastNotConfirmed), unreadable, blocked)
}

@Composable
private fun rememberWaitingRow(refresh: Int): Polled? {
    val context = LocalContext.current
    val shown by produceState<Polled?>(null, context, refresh) {
        while (true) {
            value = withContext(Dispatchers.IO) { runCatching { readRow(context) }.getOrDefault(Polled(null, false)) }
            delay(5_000L)
        }
    }
    return shown
}

/**
 * TX-QUEUE PR 6 (design 5.4 (c)): the waiting row, at the top of the activity list, above the send it waits for. Tapping
 * it opens the sheet. Also the lines said once: an earlier try that could not be found, a request that could not be
 * read. Draws nothing when no send is waiting.
 */
@Composable
fun WaitingSendCard(onReview: (WaitingSend) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var sheet by remember { mutableStateOf(false) }
    val (row, unreadable, blocked) = rememberWaitingRow(refresh) ?: return
    fun acknowledge() = scope.launch {
        withContext(Dispatchers.IO) { WaitingSendWatch.store(context).acknowledge() }
        refresh++
    }
    if (row == null && !unreadable && blocked == null) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x3300AAFF), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        blocked?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
        if (unreadable) {
            Text(stringResource(R.string.waiting_unreadable_removed), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { acknowledge() }) { Text(stringResource(R.string.waiting_ok)) }
        }
        if (row != null) {
            Text(
                text = waitingRowText(context, row),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().clickable { sheet = true },
            )
            assetNameLine(context, row.status.request)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (row.status.request.notFound) {
                Text(stringResource(R.string.waiting_row_not_found), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (sheet && row != null) {
        WaitingSendSheet(
            row = row,
            onReview = { sheet = false; onReview(row.status.request) },
            onChanged = { refresh++ },
            onDismiss = {
                sheet = false
                if (row.status.request.notFound) acknowledge()
            },
        )
    }
}

/**
 * TX-QUEUE PR 6 (design 5.4 (d)): the "ready" banner on the home screen. Not raised while a notice of 5.7 is owed for
 * the request: the row then says to read it first. The notification (PR 10, `SendNotifications`) then says that it needs a review.
 */
@Composable
fun WaitingSendReadyBanner(onReview: (WaitingSend) -> Unit, modifier: Modifier = Modifier) {
    val row = rememberWaitingRow(0)?.row ?: return
    if (row.status.phase != WaitingSends.Phase.READY || row.readFirst) return
    Text(
        text = stringResource(R.string.waiting_banner_ready),
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x3300CC66), RoundedCornerShape(8.dp))
            .clickable { onReview(row.status.request) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/** The sheet (design 5.4 (c), (g)): the request in full, when it was asked, Review (only when ready) and Remove. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WaitingSendSheet(row: WaitingRow, onReview: () -> Unit, onChanged: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val r = row.status.request
    var confirmRemove by remember { mutableStateOf(false) }
    var removeFailed by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.waiting_sheet_title), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
            Text(waitingAmount(context, r), style = MaterialTheme.typography.titleLarge)
            Text(r.payee, style = MaterialTheme.typography.bodyMedium)   // the full address, never shortened here
            assetNameLine(context, r)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (r.assetId.isNotEmpty()) Text(r.assetId, style = MaterialTheme.typography.bodySmall)   // the name is the issuer's; the id is not
            if (r.note.isNotEmpty()) Text(r.note, style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.waiting_sheet_asked, waitingTime(context, r.askedAtMs)), style = MaterialTheme.typography.bodySmall)
            Text(waitingRowText(context, row), style = MaterialTheme.typography.bodySmall)
            if (removeFailed) Text(stringResource(R.string.waiting_remove_failed), color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.status.phase == WaitingSends.Phase.READY) {
                    TextButton(onClick = onReview) { Text(stringResource(R.string.waiting_review)) }
                }
                // A request that carries a signed txid resolves by the restart table, never by Remove (5.4 (g)).
                if (!r.signed) TextButton(onClick = { confirmRemove = true }) { Text(stringResource(R.string.waiting_remove)) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
    if (confirmRemove) {
        RemoveWaitingSendDialog(
            onRemove = {
                confirmRemove = false
                scope.launch {
                    val removed = withContext(Dispatchers.IO) { WaitingSendWatch.store(context).remove(r.id) }
                    onChanged()
                    if (removed) onDismiss() else removeFailed = true
                }
            },
            onKeep = { confirmRemove = false },
        )
    }
}

/** Design 5.4 (g): no fee, no PIN, nothing on the network. */
@Composable
internal fun RemoveWaitingSendDialog(onRemove: () -> Unit, onKeep: () -> Unit) {
    SensitiveChoiceDialog(
        title = null,
        texts = listOf(stringResource(R.string.waiting_remove_body)),
        confirm = stringResource(R.string.waiting_remove) to onRemove,
        dismiss = stringResource(R.string.waiting_keep) to onKeep,
        onDismissRequest = onKeep,
    )
}

/**
 * The one form of a dialog a send's decision is taken in (PR 6 security review): its own window, obscured touches
 * refused, no screenshots ([SensitiveDialog]). The notices before a send, the waiting send's notices and its removal.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SensitiveChoiceDialog(
    title: String?,
    texts: List<String>,
    confirm: Pair<String, () -> Unit>,
    dismiss: Pair<String, () -> Unit>,
    onDismissRequest: () -> Unit,
) {
    SensitiveDialog(onDismissRequest = onDismissRequest) {
        androidx.compose.material3.Card(shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                title?.let { Text(it, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)) }
                Column(
                    // The buttons are measured first: a short window scrolls the text, it never loses a button.
                    modifier = Modifier.weight(1f, fill = false).heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) { texts.forEach { Text(it) } }
                // Two long labels go on two lines, as in the platform's dialog.
                FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = dismiss.second) { Text(dismiss.first) }
                    TextButton(onClick = confirm.second) { Text(confirm.first) }
                }
            }
        }
    }
}

/**
 * Design 5.4 (b): a send screen opened while a send is waiting is refused before its form, for all three kinds. [onShow]
 * opens the sheet; [onOk] leaves the screen. Reads the request again every 5 s while it is up. Draws nothing when none is waiting.
 *
 * It is about the opening only: once a look finds that nothing waits, the form is the user's and the gate is over. A
 * request found later is the one saved from this form, and its "Saved" must not be covered by "One send is already
 * waiting" (Note 8, 2026-12-26). A second send is still refused at its review (WaitingSendDesk.heldBack, D4).
 */
@Composable
fun WaitingSendEntryGate(onOk: () -> Unit, onReview: (WaitingSend) -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var dismissed by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var over by rememberSaveable { mutableStateOf(false) }
    if (over) return
    // Read again while the gate is up, as the home card does (#365 review): a request that becomes ready while the
    // dialog or its sheet is open must show its Review without leaving the Send screen.
    val row by produceState<WaitingRow?>(null, context, refresh) {
        while (true) {
            val look = withContext(Dispatchers.IO) { runCatching { readRow(context) }.getOrNull() }
            if (look?.none == true) { over = true; break }
            value = look?.row
            delay(5_000L)
        }
    }
    val shown = row ?: return
    if (sheet) {
        WaitingSendSheet(shown, onReview = { sheet = false; dismissed = true; onReview(shown.status.request) }, onChanged = { refresh++ }, onDismiss = { sheet = false })
        return
    }
    if (dismissed) return
    AlertDialog(
        onDismissRequest = onOk,
        text = { Text(waitingRefusedText(context, shown.status.request)) },
        confirmButton = { TextButton(onClick = { sheet = true }) { Text(stringResource(R.string.waiting_show)) } },
        dismissButton = { TextButton(onClick = onOk) { Text(stringResource(R.string.waiting_ok)) } },
    )
}

/** Design 5.4 (a): in place of the review while the last send is confirming. */
@Composable
internal fun WaitingSendOfferDialog(firstLine: String, withBody: Boolean, onStore: () -> Unit, onNotNow: () -> Unit) {
    SensitiveChoiceDialog(
        title = null,
        texts = listOfNotNull(firstLine, if (withBody) stringResource(R.string.waiting_offer_body) else null),
        confirm = stringResource(R.string.waiting_offer_store) to onStore,
        dismiss = stringResource(R.string.common_not_now) to onNotNow,
        onDismissRequest = onNotNow,
    )
}

/** A message with one OK: the request was saved, or why nothing can be sent or stored now. */
@Composable
internal fun WaitingSendMessageDialog(text: String, onOk: () -> Unit) {
    AlertDialog(
        onDismissRequest = onOk,
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onOk) { Text(stringResource(R.string.waiting_ok)) } },
    )
}

/** Design 5.4 (f): the request can no longer be paid. Nothing is signed. */
@Composable
internal fun WaitingSendCannotPayDialog(text: String, changeAmount: Boolean, onChangeAmount: () -> Unit, onRemove: () -> Unit, onClose: () -> Unit) {
    SensitiveChoiceDialog(
        title = null,
        texts = listOf(text),
        confirm = stringResource(R.string.waiting_remove) to onRemove,
        dismiss = if (changeAmount) stringResource(R.string.waiting_change_amount) to onChangeAmount else stringResource(R.string.waiting_keep) to onClose,
        onDismissRequest = onClose,
    )
}

/** What the user chose at the request's notices. */
internal enum class RequestNoticeChoice { GO_ON, REMOVE, CANCEL }

/** One request to read the request's notices (design 5.7). */
internal class RequestNoticeRequest(val notices: List<WaitingSends.Notice>) {
    private val answer = CompletableDeferred<RequestNoticeChoice>()
    fun choose(c: RequestNoticeChoice) { answer.complete(c) }
    suspend fun await(): RequestNoticeChoice = answer.await()
}

/** The step before the PIN prompt of a waiting send's review: its own notices, acknowledged first. */
internal class RequestNoticeStep {
    var pending by mutableStateOf<RequestNoticeRequest?>(null)
        private set

    suspend fun pass(notices: List<WaitingSends.Notice>): RequestNoticeChoice {
        if (notices.isEmpty()) return RequestNoticeChoice.GO_ON
        pending?.choose(RequestNoticeChoice.CANCEL)
        val request = RequestNoticeRequest(notices)
        pending = request
        return try {
            request.await()
        } finally {
            if (pending === request) pending = null
        }
    }
}

/** The same-address notice offers "Pay a second time" and "Remove this send" (5.7); a check that could not be made,
 *  "Go on" and Cancel; the rebuilt notice, "I understand". */
@Composable
internal fun RequestNoticesDialog(request: RequestNoticeRequest) {
    val context = LocalContext.current
    val sameAddress = request.notices.any { it is WaitingSends.Notice.SameAddress }
    val unchecked = request.notices.any { it == WaitingSends.Notice.CouldNotCheck }
    val cancel = { request.choose(RequestNoticeChoice.CANCEL) }
    SensitiveChoiceDialog(
        title = stringResource(R.string.send_notice_title),
        texts = request.notices.map { requestNoticeText(context, it) },
        confirm = stringResource(
            when {
                sameAddress -> R.string.waiting_pay_again
                unchecked -> R.string.waiting_go_on
                else -> R.string.send_notice_understood
            },
        ) to { request.choose(RequestNoticeChoice.GO_ON) },
        dismiss = if (sameAddress) stringResource(R.string.waiting_remove_this) to { request.choose(RequestNoticeChoice.REMOVE) }
        else stringResource(R.string.common_cancel) to cancel,
        onDismissRequest = cancel,
    )
}

/** Design 5.4 (i): before a switch, and in the removal dialog. Null when none is waiting. Never on Main. */
internal fun hasWaitingSend(context: Context, scope: app.aroundtheblock.wallet.core.wallets.WalletScope): Boolean =
    runCatching { app.aroundtheblock.wallet.core.send.WaitingSendStore(context.applicationContext, scope).read().request != null }.getOrDefault(false)
