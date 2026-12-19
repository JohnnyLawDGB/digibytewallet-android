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
        is SendNotice.Removed -> named(notice.send, R.string.send_notice_removed, R.string.send_notice_removed_unnamed)
        is SendNotice.Missing ->
            if (rebuilding) named(notice.send, R.string.send_notice_looking, R.string.send_notice_looking_unnamed)
            else named(notice.send, R.string.send_notice_missing, R.string.send_notice_missing_unnamed)
        SendNotice.Restored -> context.getString(R.string.send_notice_restored)
        SendNotice.Unreadable -> context.getString(R.string.send_notice_unreadable)
    }
}

/** The notices owed before a send. The prompt for the PIN opens only from [onAcknowledge]. */
@Composable
internal fun SendNoticesDialog(notices: List<SendNotice>, onAcknowledge: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.send_notice_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                notices.forEach { Text(sendNoticeText(context, it)) }
            }
        },
        confirmButton = { TextButton(onClick = onAcknowledge) { Text(stringResource(R.string.send_notice_understood)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/**
 * Beside the activity list (design 6.7): sends that have no row of their own there, because the wallet does not
 * hold them. While the history is being rebuilt it says the wallet is still looking, and nothing can be
 * acknowledged. Draws nothing when there is none.
 */
@Composable
fun SendNoticesCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var acknowledged by remember { mutableIntStateOf(0) }
    val shown by produceState<Pair<List<SendNotice>, Boolean>?>(null, context, acknowledged) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val app = context.applicationContext
                when (SendGate.read()) {
                    SendGate.State.Unknown -> null   // no wallet loaded: nothing can be said about a send
                    else -> {
                        val rebuilding = SendGate.read() is SendGate.State.HistoryIncomplete
                        SendNotices.read(app, ActiveWallet.scope(app))
                            .filter { it is SendNotice.Missing || (it is SendNotice.Removed && !rebuilding) } to rebuilding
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
        notices.forEach {
            Text(sendNoticeText(context, it, rebuilding), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFCC66))
        }
        if (!rebuilding) {
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val app = context.applicationContext
                        SendNotices.acknowledge(app, ActiveWallet.scope(app), notices)
                    }
                    acknowledged++
                }
            }) { Text(stringResource(R.string.send_notice_understood)) }
        }
    }
}
