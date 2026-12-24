package app.aroundtheblock.wallet.core.send

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * TX-QUEUE PR 8: the steps of "Cancel this send" as the screens show them, one for the process. The user taps Cancel
 * ([ask]): the figures are worked out ([prepare]) and shown; the user approves and presents the PIN or biometric, and
 * only then is [approve] called with the same figures, which [run] hands to the core. Everything that can be refused
 * is said ([Step.Refused], [Step.Done]); nothing here signs or writes.
 */
class CancelSendFlow(
    private val scope: CoroutineScope,
    private val prepare: suspend (txid: String) -> CancelSend.Prepared,
    private val run: suspend (CancelSend.Plan) -> CancelSend.Outcome,
) {
    sealed interface Step {
        data class Preparing(val txid: String) : Step
        /** [cannotCheck]: asked from "Cannot check yet", which the dialog says in stronger words. */
        data class Ask(val plan: CancelSend.Plan, val cannotCheck: Boolean) : Step
        data class Refused(val txid: String, val why: CancelSend.Why) : Step
        data class Working(val txid: String) : Step
        data class Done(val txid: String, val outcome: CancelSend.Outcome) : Step
    }

    private val _step = MutableStateFlow<Step?>(null)
    val step: StateFlow<Step?> = _step.asStateFlow()

    /** False while another cancel is being prepared or made. */
    fun ask(txid: String, cannotCheck: Boolean): Boolean {
        synchronized(this) {
            val now = _step.value
            if (now is Step.Preparing || now is Step.Working) return false
            _step.value = Step.Preparing(txid)
        }
        scope.launch {
            val ready = runCatching { prepare(txid) }.getOrDefault(CancelSend.Prepared.Refused(CancelSend.Why.NOT_NOW))
            set(Step.Preparing(txid)) {
                when (ready) {
                    is CancelSend.Prepared.Ready -> Step.Ask(ready.plan, cannotCheck)
                    is CancelSend.Prepared.Refused -> Step.Refused(txid, ready.why)
                }
            }
        }
        return true
    }

    /** The user approved [plan] and presented the credential. False unless it is the plan on screen. */
    fun approve(plan: CancelSend.Plan): Boolean {
        synchronized(this) {
            val now = _step.value as? Step.Ask ?: return false
            if (now.plan != plan) return false
            _step.value = Step.Working(plan.txid)
        }
        scope.launch {
            val outcome = runCatching { run(plan) }.getOrDefault(CancelSend.Outcome.Unclear)
            set(Step.Working(plan.txid)) { Step.Done(plan.txid, outcome) }
        }
        return true
    }

    /** The user closed the dialog. A cancel being prepared or made is not stopped by it. */
    fun dismiss() = synchronized(this) {
        val now = _step.value
        if (now !is Step.Working && now !is Step.Preparing) _step.value = null
    }

    private fun set(expected: Step, next: () -> Step) = synchronized(this) { if (_step.value == expected) _step.value = next() }
}
