package app.aroundtheblock.wallet.ui.components

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.CancelSend
import app.aroundtheblock.wallet.core.send.CancelSend.Why
import app.aroundtheblock.wallet.core.send.CancelSendFlow
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.service.UnconfirmedSendsWatch
import kotlinx.coroutines.launch
import java.math.BigDecimal

/** An amount in DGB, every digit the wallet signs. */
internal fun dgbExact(sats: Long): String = BigDecimal.valueOf(sats, 8).stripTrailingZeros().toPlainString()

/** TX-QUEUE PR 8: why a cancel was not made, in the user's words. */
@StringRes
internal fun cancelWhyText(why: Why): Int = when (why) {
    Why.CONFIRMED, Why.LATER_SEND_CONFIRMED -> R.string.send_cancel_why_confirmed
    Why.NOT_HELD, Why.INVALID, Why.CHANGED -> R.string.send_cancel_why_changed
    Why.HISTORY_INCOMPLETE -> R.string.send_gate_wait_history
    Why.NOT_OWN_SEND -> R.string.send_cancel_why_not_own
    Why.NOT_OLDEST -> R.string.send_cancel_why_not_oldest
    Why.CONFLICT -> R.string.send_cancel_why_conflict
    Why.NO_QUALIFYING_INPUT -> R.string.send_cancel_why_no_coin
    Why.DUST -> R.string.send_cancel_why_dust
    Why.NOT_APPROVED -> R.string.send_cancel_why_not_approved
    Why.SIGN_FAILED -> R.string.send_cancel_why_locked
    Why.REPORTED -> R.string.send_cancel_why_reported
    Why.IS_CANCEL -> R.string.send_cancel_why_is_cancel
    Why.NOT_NOTED -> R.string.send_cancel_why_not_noted
    Why.OK, Why.ARGUMENTS, Why.NO_MANAGER, Why.ASSETS_NOT_DETECTED, Why.OUTPUT_NOT_OWN, Why.RESERVED, Why.NO_MEMORY,
    Why.NOT_NOW -> R.string.send_cancel_why_moment
}

/** What the dialog says after the cancel call. Never that the payment was stopped: either one can still confirm. */
internal fun cancelOutcomeTexts(context: Context, outcome: CancelSend.Outcome): List<String> = when (outcome) {
    is CancelSend.Outcome.Sent -> listOf(context.getString(if (outcome.published) R.string.send_cancel_sent else R.string.send_cancel_sent_later))
    is CancelSend.Outcome.Saving -> listOf(context.getString(R.string.send_cancel_saving))
    CancelSend.Outcome.Unclear -> listOf(context.getString(R.string.send_cancel_unclear))
    is CancelSend.Outcome.Refused -> listOf(context.getString(cancelWhyText(outcome.why)), context.getString(R.string.send_cancel_nothing_changed))
}

/** One send in the dialog's words: its amount (or kind) and its payee, as far as they are known. */
internal fun cancelSendLine(m: SendMarks.Mark): String =
    listOfNotNull(sentWhat(m), m.payee.takeIf { it.isNotEmpty() }?.let(::shortPayee)).joinToString(" → ").ifEmpty { m.txid.take(10) + '…' }

/** The lines of the dialog, before the PIN: what it costs, what it cannot do, and who is not paid. */
internal fun cancelAskTexts(context: Context, ask: CancelSendFlow.Step.Ask): List<String> = buildList {
    val plan = ask.plan
    if (sentWhat(plan.send) != null || plan.send.payee.isNotEmpty()) add(context.getString(R.string.send_cancel_what, cancelSendLine(plan.send)))
    add(context.getString(R.string.send_cancel_body))
    add(context.getString(R.string.send_cancel_cost, dgbExact(plan.fee), dgbExact(plan.amount)))
    if (plan.later.isNotEmpty()) {
        add(context.resources.getQuantityString(R.plurals.send_cancel_later, plan.later.size, plan.later.size))
        plan.later.forEach { add("• " + cancelSendLine(it)) }
    }
    if (ask.cannotCheck) add(context.getString(R.string.send_cancel_cannot_check))
    add(context.getString(R.string.send_cancel_warn))
}

/**
 * Hosts "Cancel this send" on a screen: the figures, the PIN, then what was done. Placed once in each screen that offers
 * Cancel; the steps belong to the process ([UnconfirmedSendsWatch.cancels]), so a cancel being made outlives the screen.
 */
@Composable
fun CancelSendDialogs() {
    val context = LocalContext.current
    val flow = remember { UnconfirmedSendsWatch.cancels(context) }
    val step by flow.step.collectAsStateWithLifecycle()
    val spendAuth = rememberSpendAuth()
    val scope = rememberCoroutineScope()
    var authorising by remember { mutableStateOf(false) }
    // A dialog that is not answered does not wait for a later screen: leaving closes it.
    DisposableEffect(flow) { onDispose { flow.dismiss() } }
    spendAuth.Dialogs()
    val title = stringResource(R.string.send_cancel)
    when (val s = step) {
        null -> Unit
        is CancelSendFlow.Step.Preparing, is CancelSendFlow.Step.Working -> AlertDialog(
            onDismissRequest = {},
            title = { Text(title) },
            text = { CircularProgressIndicator() },
            confirmButton = {},
        )
        is CancelSendFlow.Step.Ask -> if (!authorising) AlertDialog(
            onDismissRequest = flow::dismiss,
            title = { Text(title) },
            text = { Lines(cancelAskTexts(context, s)) },
            confirmButton = {
                TextButton(onClick = {
                    authorising = true
                    scope.launch {
                        try {
                            val subtitle = context.getString(R.string.send_cancel_auth)
                            if (spendAuth.authorizeCancel(context as? FragmentActivity, title, subtitle)) flow.approve(s.plan)
                        } finally {
                            authorising = false
                        }
                    }
                }) { Text(stringResource(R.string.send_cancel)) }
            },
            dismissButton = { TextButton(onClick = flow::dismiss) { Text(stringResource(R.string.send_cancel_keep)) } },
        )
        is CancelSendFlow.Step.Refused -> Result(title, listOf(stringResource(cancelWhyText(s.why)), stringResource(R.string.send_cancel_nothing_changed)), flow::dismiss)
        is CancelSendFlow.Step.Done -> Result(title, cancelOutcomeTexts(context, s.outcome), flow::dismiss)
    }
}

@Composable
private fun Lines(lines: List<String>) {
    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        lines.forEach { Text(it) }
    }
}

@Composable
private fun Result(title: String, lines: List<String>, onDone: () -> Unit) = AlertDialog(
    onDismissRequest = onDone,
    title = { Text(title) },
    text = { Lines(lines) },
    confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.common_done)) } },
)
