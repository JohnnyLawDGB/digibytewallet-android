package app.aroundtheblock.wallet.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.TryAgain
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSends

/** What the last tap on a send's action came to. [text] null: under way. */
data class SendActionResult(@StringRes val text: Int?)

/** TX-QUEUE PR 7 (design 6.2): the state in the user's words. */
@StringRes
internal fun unconfirmedSendText(state: UnconfirmedSendState): Int = when (state) {
    UnconfirmedSendState.NOT_CONFIRMED -> R.string.send_state_not_confirmed
    UnconfirmedSendState.CANNOT_CHECK -> R.string.send_state_cannot_check
    UnconfirmedSendState.REPORTED_CONFIRMED -> R.string.send_state_reported
    UnconfirmedSendState.CATCHING_UP -> R.string.send_gate_wait_catching_up
}

@StringRes
internal fun tryAgainText(result: TryAgain.Result): Int = when (result) {
    TryAgain.Result.SENT -> R.string.send_again_done
    TryAgain.Result.EARLIER_ONLY -> R.string.send_again_earlier
    TryAgain.Result.NO_PEER -> R.string.send_again_no_peer
    TryAgain.Result.NOT_NOW -> R.string.send_again_not_now
}

@StringRes
internal fun rescanText(started: Boolean): Int = if (started) R.string.send_rescan_started else R.string.send_rescan_not_started

/**
 * Under a send's row and on its details: what the wallet says of a send that has not confirmed, and what can be done
 * (design 6.2). Draws nothing for a send that is confirming as usual. The actions come from [UnconfirmedSendState],
 * so "Cancel this send" (PR 8) is one more of them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnconfirmedSendPanel(
    shown: UnconfirmedSends.Shown?,
    result: SendActionResult?,
    onTryAgain: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (shown == null) return
    var askRescan by remember { mutableStateOf(false) }
    val busy = result != null && result.text == null
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(unconfirmedSendText(shown.state)), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFCC66))
        result?.text?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface) }
        if (shown.actions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            shown.actions.forEach { action ->
                when (action) {
                    UnconfirmedSendState.Action.TRY_AGAIN ->
                        TextButton(onClick = onTryAgain, enabled = !busy) { Text(stringResource(R.string.send_fail_try_again)) }
                    UnconfirmedSendState.Action.RESCAN ->
                        TextButton(onClick = { askRescan = true }, enabled = !busy) { Text(stringResource(R.string.send_rescan)) }
                }
            }
        }
    }
    // Said before every rescan (design 6.6): it lowers what the wallet has verified, and sends wait until that is back.
    if (askRescan) AlertDialog(
        onDismissRequest = { askRescan = false },
        title = { Text(stringResource(R.string.send_rescan)) },
        text = { Text(stringResource(R.string.send_rescan_warning)) },
        confirmButton = { TextButton(onClick = { askRescan = false; onRescan() }) { Text(stringResource(R.string.send_rescan_now)) } },
        dismissButton = { TextButton(onClick = { askRescan = false }) { Text(stringResource(R.string.send_rescan_wait)) } },
    )
}
