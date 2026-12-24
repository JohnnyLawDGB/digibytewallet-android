package app.aroundtheblock.wallet.ui.components

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.SendGate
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

/** What a request pays, in words: "50 DGB". */
internal fun waitingAmount(sats: Long): String = BigDecimal.valueOf(sats, 8).stripTrailingZeros().toPlainString() + ' ' + DGB

/** When a request was asked, or a send was made, in the phone's own date and time style. */
internal fun waitingTime(context: Context, ms: Long): String = DateUtils.formatDateTime(
    context, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

/** TX-QUEUE PR 6 (design 5.4 (b)): the refusal while a send is waiting, one line and what to do. */
internal fun waitingRefusedText(context: Context, r: WaitingSend): String =
    context.getString(R.string.waiting_refused_line, waitingAmount(r.amountSats), shortPayee(r.payee), waitingTime(context, r.askedAtMs)) +
        '\n' + context.getString(R.string.waiting_refused_body)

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
    val amount = waitingAmount(r.amountSats)
    val payee = shortPayee(r.payee)
    return when (row.status.phase) {
        WaitingSends.Phase.CHECKING -> context.getString(R.string.waiting_row_checking)
        WaitingSends.Phase.SENDING -> context.getString(R.string.send_broadcasting)
        WaitingSends.Phase.READY ->
            if (row.readFirst) context.getString(R.string.waiting_row_read_first)
            else context.getString(R.string.waiting_row_ready, amount, payee)
        WaitingSends.Phase.WAITING -> when {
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
        context.getString(R.string.waiting_notice_same_address, waitingAmount(n.amountSats), waitingTime(context, n.timeMs))
    WaitingSends.Notice.HistoryRebuilt -> context.getString(R.string.waiting_notice_rebuilt)
}

/** The request's notices now; reads the wallet (never on Main). */
internal fun requestNotices(r: WaitingSend, payee: String = r.payee): List<WaitingSends.Notice> =
    runCatching { WaitingSends.notices(r, payee, WalletSends.Bridge) { NativeBridge.addressToScriptPubKey(it) } }.getOrDefault(emptyList())

/** One poll of everything the row and the banner draw. Never on Main. */
private fun readRow(context: Context): Pair<WaitingRow?, Boolean> {
    val app = context.applicationContext
    val unreadable = WaitingSendWatch.store(app).read().unreadableRemoved
    val status = WaitingSendWatch.now(app) ?: return null to unreadable
    val readFirst = status.phase == WaitingSends.Phase.READY && (
        requestNotices(status.request).isNotEmpty() ||
            runCatching { SendNotices.read(app, ActiveWallet.scope(app)).isNotEmpty() }.getOrDefault(true)
        )
    val gate = status.gate
    val lastNotConfirmed = gate is SendGate.State.Waiting && runCatching {
        UnconfirmedSendsWatch.of(app).shown.value[gate.txid]?.state.let {
            it == UnconfirmedSendState.NOT_CONFIRMED || it == UnconfirmedSendState.CANNOT_CHECK
        }
    }.getOrDefault(false)
    return WaitingRow(status, readFirst, lastNotConfirmed) to unreadable
}

@Composable
private fun rememberWaitingRow(refresh: Int): Pair<WaitingRow?, Boolean>? {
    val context = LocalContext.current
    val shown by produceState<Pair<WaitingRow?, Boolean>?>(null, context, refresh) {
        while (true) {
            value = withContext(Dispatchers.IO) { runCatching { readRow(context) }.getOrDefault(null to false) }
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
fun WaitingSendCard(onReview: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var sheet by remember { mutableStateOf(false) }
    val (row, unreadable) = rememberWaitingRow(refresh) ?: return
    fun acknowledge() = scope.launch {
        withContext(Dispatchers.IO) { WaitingSendWatch.store(context).acknowledge() }
        refresh++
    }
    if (row == null && !unreadable) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x3300AAFF), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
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
            if (row.status.request.notFound) {
                Text(stringResource(R.string.waiting_row_not_found), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (sheet && row != null) {
        WaitingSendSheet(
            row = row,
            onReview = { sheet = false; onReview() },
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
 * the request: the row then says to read it first. The notification is PR 10's.
 */
@Composable
fun WaitingSendReadyBanner(onReview: () -> Unit, modifier: Modifier = Modifier) {
    val (row, _) = rememberWaitingRow(0) ?: return
    if (row == null || row.status.phase != WaitingSends.Phase.READY || row.readFirst) return
    Text(
        text = stringResource(R.string.waiting_banner_ready),
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x3300CC66), RoundedCornerShape(8.dp))
            .clickable(onClick = onReview)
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
            Text(waitingAmount(r.amountSats), style = MaterialTheme.typography.titleLarge)
            Text(r.payee, style = MaterialTheme.typography.bodyMedium)   // the full address, never shortened here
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
                    val removed = withContext(Dispatchers.IO) { WaitingSendWatch.store(context).remove() }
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
    AlertDialog(
        onDismissRequest = onKeep,
        text = { Text(stringResource(R.string.waiting_remove_body)) },
        confirmButton = { TextButton(onClick = onRemove) { Text(stringResource(R.string.waiting_remove)) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.waiting_keep)) } },
    )
}

/**
 * Design 5.4 (b): a send screen opened while a send is waiting is refused before its form, for all three kinds. [onShow]
 * opens the sheet; [onOk] leaves the screen. Checks once, when the screen opens. Draws nothing when none is waiting.
 */
@Composable
fun WaitingSendEntryGate(onOk: () -> Unit, onReview: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var dismissed by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    val row by produceState<WaitingRow?>(null, context, refresh) {
        value = withContext(Dispatchers.IO) { runCatching { readRow(context).first }.getOrNull() }
    }
    val shown = row ?: return
    if (sheet) {
        WaitingSendSheet(shown, onReview = { sheet = false; dismissed = true; onReview() }, onChanged = { refresh++ }, onDismiss = { sheet = false })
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
    AlertDialog(
        onDismissRequest = onNotNow,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(firstLine)
                if (withBody) Text(stringResource(R.string.waiting_offer_body))
            }
        },
        confirmButton = { TextButton(onClick = onStore) { Text(stringResource(R.string.waiting_offer_store)) } },
        dismissButton = { TextButton(onClick = onNotNow) { Text(stringResource(R.string.common_not_now)) } },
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
    AlertDialog(
        onDismissRequest = onClose,
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onRemove) { Text(stringResource(R.string.waiting_remove)) } },
        dismissButton = if (changeAmount) ({ TextButton(onClick = onChangeAmount) { Text(stringResource(R.string.waiting_change_amount)) } }) else null,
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

/** The same-address notice offers "Pay a second time" and "Remove this send" (5.7); the rebuilt notice, "I understand". */
@Composable
internal fun RequestNoticesDialog(request: RequestNoticeRequest) {
    val context = LocalContext.current
    val sameAddress = request.notices.any { it is WaitingSends.Notice.SameAddress }
    AlertDialog(
        onDismissRequest = { request.choose(RequestNoticeChoice.CANCEL) },
        title = { Text(stringResource(R.string.send_notice_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { request.notices.forEach { Text(requestNoticeText(context, it)) } }
        },
        confirmButton = {
            TextButton(onClick = { request.choose(RequestNoticeChoice.GO_ON) }) {
                Text(stringResource(if (sameAddress) R.string.waiting_pay_again else R.string.send_notice_understood))
            }
        },
        dismissButton = {
            if (sameAddress) TextButton(onClick = { request.choose(RequestNoticeChoice.REMOVE) }) { Text(stringResource(R.string.waiting_remove_this)) }
            else TextButton(onClick = { request.choose(RequestNoticeChoice.CANCEL) }) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Design 5.4 (i): before a switch, and in the removal dialog. Null when none is waiting. Never on Main. */
internal fun hasWaitingSend(context: Context, scope: app.aroundtheblock.wallet.core.wallets.WalletScope): Boolean =
    runCatching { app.aroundtheblock.wallet.core.send.WaitingSendStore(context.applicationContext, scope).read().request != null }.getOrDefault(false)
