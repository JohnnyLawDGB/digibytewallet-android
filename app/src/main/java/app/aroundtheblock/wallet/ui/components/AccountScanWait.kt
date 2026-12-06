package app.aroundtheblock.wallet.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendAdmission
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.sync.AccountScan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * TX-QUEUE (design 5.4): why a spend does not start, in the user's words. The account scan's reason first
 * ([scanWait]), then the send gate's: the last send's confirmations, or the history being rebuilt.
 */
internal fun sendWaitMessage(context: android.content.Context, answer: SendAdmission.Answer, scanWait: AccountScan.SendWait?): String =
    when (answer) {
        is SendAdmission.Answer.Wait -> context.getString(R.string.send_gate_wait_confirming, answer.confirmations)
        SendAdmission.Answer.HistoryIncomplete -> context.getString(R.string.send_gate_wait_history)
        else -> context.getString(sendWaitText(scanWait) ?: R.string.send_wait_for_sync)
    }

/** The text for [wait], or null when sending does not wait for the account scan. */
@StringRes
internal fun sendWaitText(wait: AccountScan.SendWait?): Int? = when (wait) {
    AccountScan.SendWait.UNREADABLE -> R.string.set_watch_accounts_unreadable
    AccountScan.SendWait.SCAN_OWED -> R.string.send_wait_accounts_scan
    AccountScan.SendWait.RESTART -> R.string.set_watch_accounts_restart
    AccountScan.SendWait.SEARCHING -> R.string.set_watch_accounts_running_sub
    null -> null
}

/**
 * Why nothing can be sent now: the wallet's account scan is not settled, or the send gate holds sends back
 * (TX-QUEUE: the last send has fewer than 3 confirmations, or the history is being rebuilt). Draws nothing
 * when a send may start.
 */
@Composable
fun AccountScanWaitNotice(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val text by produceState<String?>(null, context) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val app = context.applicationContext
                val scan = AccountScan.sendWait(app)
                val scanText = sendWaitText(scan)
                when {
                    scanText != null -> context.getString(scanText)
                    else -> when (val a = SendAdmission.answer(accountScanAllows = true, gate = SendGate.read())) {
                        SendAdmission.Answer.Start -> null
                        else -> sendWaitMessage(context, a, scan)
                    }
                }
            }
            delay(5_000L)
        }
    }
    val shown = text ?: return
    Text(
        text = shown,
        style = MaterialTheme.typography.bodySmall,
        color = Color(0xFFFFCC66),
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}
