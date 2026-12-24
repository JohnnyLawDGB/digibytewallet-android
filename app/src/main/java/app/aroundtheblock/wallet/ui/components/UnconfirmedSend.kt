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
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.ReportedConfirmations
import app.aroundtheblock.wallet.core.send.Rescan
import app.aroundtheblock.wallet.core.send.SendActions
import app.aroundtheblock.wallet.core.send.TryAgain
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.service.UnconfirmedSendsWatch
import java.text.NumberFormat

/** TX-QUEUE PR 7 (design 6.2): the state in the user's words. */
@StringRes
internal fun unconfirmedSendText(state: UnconfirmedSendState): Int? = when (state) {
    UnconfirmedSendState.NOT_CONFIRMED -> R.string.send_state_not_confirmed
    UnconfirmedSendState.CANNOT_CHECK -> R.string.send_state_cannot_check
    UnconfirmedSendState.REPORTED_CONFIRMED -> R.string.send_state_reported
    UnconfirmedSendState.CATCHING_UP -> R.string.send_gate_wait_catching_up
    UnconfirmedSendState.CONFIRMING -> null
}

/** PR 8: what a cancel says on a row, naming the send it concerns when the mark knows it. */
internal fun cancelNoteText(context: android.content.Context, note: UnconfirmedSends.CancelNote, about: app.aroundtheblock.wallet.core.send.SendMarks.Mark?): String {
    val what = about?.let(::sentWhat); val payee = about?.payee.orEmpty()
    fun named(known: Int, unknown: Int) = if (what == null || payee.isEmpty()) context.getString(unknown) else context.getString(known, what, shortPayee(payee))
    return when (note) {
        UnconfirmedSends.CancelNote.ONE_OF_TWO -> context.getString(R.string.send_cancel_row_original)
        UnconfirmedSends.CancelNote.CANCELLING -> named(R.string.send_cancel_row, R.string.send_cancel_row_unnamed)
        UnconfirmedSends.CancelNote.SAVING -> context.getString(R.string.send_cancel_saving)
        UnconfirmedSends.CancelNote.REFUSED -> context.getString(R.string.send_cancel_row_refused, context.getString(R.string.set_scan_funds))
        UnconfirmedSends.CancelNote.INTERRUPTED -> context.getString(R.string.send_cancel_interrupted)
    }
}

/** Everything the panel says of the send itself: its state, a server's answer beside it, and the headers to go. */
internal fun unconfirmedSendTexts(context: android.content.Context, shown: UnconfirmedSends.Shown): List<String> = listOfNotNull(
    unconfirmedSendText(shown.state)?.let(context::getString),
    shown.cancel?.let { cancelNoteText(context, it, shown.about) },
    // A cancel that does not confirm may be the cancel of a payment that was already in a block.
    context.getString(R.string.send_cancel_row_late, context.getString(R.string.set_scan_funds)).takeIf {
        shown.cancel == UnconfirmedSends.CancelNote.CANCELLING &&
            (shown.state == UnconfirmedSendState.NOT_CONFIRMED || shown.state == UnconfirmedSendState.CANNOT_CHECK)
    },
    shown.cannotCancel?.let { context.getString(cancelWhyText(it)) },
    context.getString(R.string.send_state_reported).takeIf { shown.reported && shown.state != UnconfirmedSendState.REPORTED_CONFIRMED },
    shown.headersLeft?.let { context.getString(R.string.send_headers_left, NumberFormat.getIntegerInstance().format(it)) },
)

@StringRes
internal fun actionText(action: Action): Int = when (action) {
    Action.TRY_AGAIN -> R.string.send_fail_try_again
    Action.RESCAN -> R.string.send_rescan
    Action.CHECK_AGAIN -> R.string.send_check_again
    Action.CANCEL -> R.string.send_cancel
}

/** What a tap came to. A rescan that runs already says so in the state's own lines. */
@StringRes
internal fun resultText(result: SendActions.Result): Int? = when (result) {
    is SendActions.Result.Tried -> when (result.result) {
        TryAgain.Result.SENT -> R.string.send_again_done
        TryAgain.Result.EARLIER_ONLY -> R.string.send_again_earlier
        TryAgain.Result.PARENT_HELD_BACK -> R.string.send_again_parent
        TryAgain.Result.NO_PEER -> R.string.send_again_no_peer
        TryAgain.Result.NOT_NOW -> R.string.send_again_not_now
    }
    is SendActions.Result.Rescanned -> when (result.result) {
        Rescan.Start.STARTED -> R.string.send_rescan_started
        Rescan.Start.NOT_CONNECTED, Rescan.Start.NOT_STARTED -> R.string.send_rescan_not_started
        Rescan.Start.ALREADY_RUNNING -> null
    }
    is SendActions.Result.Checked -> when (result.result) {
        ReportedConfirmations.Check.ASKED -> R.string.send_check_asked
        ReportedConfirmations.Check.NOT_REACHED -> R.string.send_check_not_reached
        ReportedConfirmations.Check.NOT_ON_CHAIN -> R.string.send_check_not_on_chain
        ReportedConfirmations.Check.UNPROVABLE -> R.string.send_check_unprovable
        ReportedConfirmations.Check.NO_PEER -> R.string.send_check_no_peer
        ReportedConfirmations.Check.NO_ANSWER, ReportedConfirmations.Check.CONFIRMED -> null
    }
    SendActions.Result.Failed -> R.string.send_action_failed
    SendActions.Result.TimedOut -> R.string.send_action_no_answer
}

/** A button may be pressed: nothing is under way for this send, and no pause runs. */
internal fun actionEnabled(status: SendActions.Status?): Boolean = status?.mayRun != false

/**
 * Under a send's row and on its details: what the wallet says of a send that has not confirmed, and what can be done
 * (design 6.2). Draws nothing for a send that is confirming as usual. The actions come from [UnconfirmedSendState],
 * so "Cancel this send" (PR 8) is one more of them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnconfirmedSendPanel(
    shown: UnconfirmedSends.Shown?,
    status: SendActions.Status?,
    onAction: (Action) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (shown == null) return
    val context = LocalContext.current
    var askRescan by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        unconfirmedSendTexts(context, shown).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFCC66)) }
        status?.result?.let(::resultText)?.let {
            Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
        }
        if (shown.actions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            shown.actions.forEach { action ->
                TextButton(
                    onClick = { if (action == Action.RESCAN) askRescan = true else onAction(action) },
                    enabled = actionEnabled(status),
                ) { Text(stringResource(actionText(action))) }
            }
        }
    }
    // Said before every rescan (design 6.6). Gone when a rescan is no longer offered, as when one has started.
    if (askRescan && Action.RESCAN in shown.actions) RescanDialog(
        onDismiss = { askRescan = false },
        onRescan = { askRescan = false; onAction(Action.RESCAN) },
    )
}

@Composable
private fun RescanDialog(onDismiss: () -> Unit, onRescan: () -> Unit) {
    val headers by produceState(0L) { value = withContext(Dispatchers.IO) { UnconfirmedSendsWatch.rescanHeaders() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.send_rescan)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.send_rescan_warning))
                if (headers > 0L) Text(stringResource(R.string.send_headers_left, NumberFormat.getIntegerInstance().format(headers)))
            }
        },
        confirmButton = { TextButton(onClick = onRescan) { Text(stringResource(R.string.send_rescan_now)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.send_rescan_wait)) } },
    )
}
