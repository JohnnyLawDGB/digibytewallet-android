package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * TX-QUEUE PR 7: runs what the user taps on an unconfirmed send, one thing at a time for each send, and keeps its
 * result for [SHOW_MS]. One for the process, so the activity list and the details show the same and share the pause: a
 * send that just went out is not sent again until its result is gone.
 */
class SendActions(
    private val scope: CoroutineScope,
    private val tryAgain: (txid: String) -> TryAgain.Result,
    private val rescan: () -> Rescan.Start,
    private val checkAgain: (txid: String) -> ReportedConfirmations.Check,
    /** Where the work runs: native calls, which can block. */
    private val work: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
) {
    sealed interface Result {
        data class Tried(val result: TryAgain.Result) : Result
        data class Rescanned(val result: Rescan.Start) : Result
        data class Checked(val result: ReportedConfirmations.Check) : Result
        /** It threw. Whether anything was done is not known. */
        data object Failed : Result
        /** No answer within [HUNG_MS]. Whether anything was done is not known; it may still come. */
        data object TimedOut : Result
    }

    /** [result] null: under way. */
    data class Status(val action: Action, val result: Result? = null) {
        val mayRun: Boolean get() = when (result) {
            null -> false
            is Result.Tried -> result.result != TryAgain.Result.SENT && result.result != TryAgain.Result.EARLIER_ONLY
            is Result.Rescanned, is Result.Failed, is Result.TimedOut -> true
            is Result.Checked -> result.result != ReportedConfirmations.Check.ASKED
        }
    }

    private val _status = MutableStateFlow<Map<String, Status>>(emptyMap())
    val status: StateFlow<Map<String, Status>> = _status.asStateFlow()

    /** False when it was not started: one is under way on this send, its pause runs, or a rescan is being started. */
    fun run(txid: String, action: Action): Boolean {
        if (action == Action.CANCEL) return false
        val begun = Status(action)
        // This run's own timeout status: a late answer may replace only its own run's, never another's (#356, Codex).
        val timedOut = Status(action, Result.TimedOut)
        synchronized(this) {
            val now = _status.value
            if (now[txid]?.mayRun == false) return false
            if (action == Action.RESCAN && now.values.any { it.action == Action.RESCAN && it.result == null }) return false
            _status.value = now + (txid to begun)
        }
        // A native call that hangs must not leave the buttons dead.
        scope.launch {
            delay(HUNG_MS)
            set { if (it[txid] === begun) it + (txid to timedOut) else it }
        }
        scope.launch {
            val result = kotlinx.coroutines.withContext(work) {
                runCatching {
                    when (action) {
                        Action.TRY_AGAIN -> Result.Tried(tryAgain(txid))
                        Action.RESCAN -> Result.Rescanned(rescan())
                        Action.CHECK_AGAIN -> Result.Checked(checkAgain(txid))
                        Action.CANCEL -> Result.Failed   // never started here: a cancel has its dialog and PIN (CancelSendFlow)
                    }
                }.getOrDefault(Result.Failed)
            }
            val done = Status(action, result)
            // A late answer still says what happened, unless the send has moved on to another action: only this run's
            // own status, under way or timed out, is replaced. Another run's timeout is that run's to replace.
            set { if (it[txid].let { s -> s === begun || s === timedOut }) it + (txid to done) else it }
            delay(SHOW_MS)
            set { if (it[txid] === done) it - txid else it }
        }
        return true
    }

    private fun set(change: (Map<String, Status>) -> Map<String, Status>) = synchronized(this) { _status.update(change) }

    companion object {
        const val SHOW_MS = 60_000L
        const val HUNG_MS = 30_000L
    }
}
