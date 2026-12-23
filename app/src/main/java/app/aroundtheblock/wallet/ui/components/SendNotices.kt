package app.aroundtheblock.wallet.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

private const val DGB_UNIT = "DGB"
private const val DIGIDOLLAR_NAME = "DigiDollar"
private const val DIGIASSET_NAME = "DigiAsset"

/** What a marked send moved, in words: its DGB amount, or the kind of token. Null: not known. */
internal fun sentWhat(m: SendMarks.Mark): String? = when (m.what) {
    SendMarks.What.DGB -> m.amountSats.takeIf { it > 0L }
        ?.let { BigDecimal.valueOf(it, 8).stripTrailingZeros().toPlainString() + ' ' + DGB_UNIT }
    SendMarks.What.DIGIDOLLAR -> DIGIDOLLAR_NAME
    SendMarks.What.ASSET -> DIGIASSET_NAME
    SendMarks.What.UNKNOWN -> null
}

/** Enough of an address to recognise the payee by. */
internal fun shortPayee(address: String): String =
    if (address.length <= 20) address else address.take(10) + '…' + address.takeLast(6)

/** TX-QUEUE PR 5 (design 5.7): one notice in the user's words. [rebuilding]: the wallet is still looking. */
internal fun sendNoticeText(context: Context, notice: SendNotice, rebuilding: Boolean = false): String {
    fun named(m: SendMarks.Mark, known: Int, unknown: Int): String {
        val what = sentWhat(m)
        return if (what == null || m.payee.isEmpty()) context.getString(unknown)
        else context.getString(known, what, shortPayee(m.payee))
    }
    return when (notice) {
        // A transfer into this wallet has no other person to ask.
        is SendNotice.Removed -> if (notice.send.toSelf) context.getString(R.string.send_notice_removed_self) else named(notice.send, R.string.send_notice_removed, R.string.send_notice_removed_unnamed)
        is SendNotice.Missing ->
            if (rebuilding) named(notice.send, R.string.send_notice_looking, R.string.send_notice_looking_unnamed)
            else if (notice.send.toSelf) context.getString(R.string.send_notice_missing_self)
            else named(notice.send, R.string.send_notice_missing, R.string.send_notice_missing_unnamed)
        is SendNotice.Lost -> if (notice.send.toSelf) context.getString(R.string.send_notice_lost_unnamed) else named(notice.send, R.string.send_notice_lost, R.string.send_notice_lost_unnamed)
        is SendNotice.Later -> named(notice.send, R.string.send_notice_later, R.string.send_notice_later_unnamed)
        is SendNotice.Cancelled -> named(notice.send, R.string.send_notice_cancelled, R.string.send_notice_cancelled_unnamed)
        is SendNotice.Interrupted -> named(notice.send, R.string.send_notice_interrupted, R.string.send_notice_interrupted_unnamed)
        SendNotice.Restored -> context.getString(R.string.send_notice_restored)
        SendNotice.Unreadable -> context.getString(R.string.send_notice_unreadable)
    }
}

/** One request to read [notices]. Only [understood] lets the send go on; leaving the dialog any other way is [dismiss]. */
internal class NoticeRequest(val notices: List<SendNotice>) {
    private val answer = CompletableDeferred<Boolean>()
    fun understood() { answer.complete(true) }
    fun dismiss() { answer.complete(false) }
    suspend fun await(): Boolean = answer.await()

    /** What the dialog shows: every notice, in the user's words. */
    fun texts(context: Context): List<String> = notices.map { sendNoticeText(context, it) }
}

/** TX-QUEUE PR 5 (design 5.7): the step before a spend's prompt: read the notices, wait for the user, go on or not. */
internal class SendNoticeStep {
    var pending by mutableStateOf<NoticeRequest?>(null)
        private set

    /**
     * True when the prompt may open: nothing is owed, or the user said they understood ([understood] is then told).
     * A second request dismisses the first, so no two sends wait on one dialog.
     */
    suspend fun pass(read: suspend () -> List<SendNotice>, understood: suspend (List<SendNotice>) -> Unit): Boolean {
        val notices = read()
        if (notices.isEmpty()) return true
        pending?.dismiss()
        val request = NoticeRequest(notices)
        pending = request
        val goOn = try {
            request.await()
        } finally {
            if (pending === request) pending = null
        }
        if (goOn) understood(notices)
        return goOn
    }
}

/** The notices owed before a send. */
@Composable
internal fun SendNoticesDialog(request: NoticeRequest) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = request::dismiss,
        title = { Text(stringResource(R.string.send_notice_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                request.texts(context).forEach { Text(it) }
            }
        },
        confirmButton = { TextButton(onClick = request::understood) { Text(stringResource(R.string.send_notice_understood)) } },
        dismissButton = { TextButton(onClick = request::dismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/**
 * Beside the activity list (design 6.7): sends that have no row of their own there, because the wallet does not
 * hold them. Each stays until the wallet holds the send again, or the user clears it here: "I understand" before a
 * send does not. While the history is being rebuilt it says the wallet is still looking, and nothing can be
 * cleared. Draws nothing when there is none.
 */
@Composable
fun SendNoticesCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cleared by remember { mutableIntStateOf(0) }
    val shown by produceState<Pair<List<SendNotice>, Boolean>?>(null, context, cleared) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val app = context.applicationContext
                when (SendGate.read()) {
                    SendGate.State.Unknown -> null   // no wallet loaded: nothing can be said about a send
                    else -> {
                        val rebuilding = SendGate.read() is SendGate.State.HistoryIncomplete
                        SendNotices.read(app, ActiveWallet.scope(app))
                            .filter { it is SendNotice.Missing || (!rebuilding && (it is SendNotice.Removed || it is SendNotice.Lost || it is SendNotice.Cancelled || it is SendNotice.Later || it is SendNotice.Interrupted)) } to rebuilding
                    }
                }
            }
            delay(10_000L)
        }
    }
    val (notices, rebuilding) = shown ?: return
    if (notices.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        notices.forEach { notice ->
            Text(sendNoticeText(context, notice, rebuilding), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFCC66))
            // A send cancelled with an earlier one is not decided yet: its card stays until it is.
            if (!rebuilding && notice !is SendNotice.Later && notice !is SendNotice.Interrupted) TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val app = context.applicationContext
                        SendNotices.clearCard(app, ActiveWallet.scope(app), notice)
                    }
                    cleared++
                }
            }) { Text(stringResource(R.string.send_notice_clear)) }
        }
    }
}
