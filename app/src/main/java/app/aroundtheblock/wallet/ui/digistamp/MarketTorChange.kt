package app.aroundtheblock.wallet.ui.digistamp

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.MarketSessionEnd
import app.aroundtheblock.wallet.WebSessionIsolation
import app.aroundtheblock.wallet.core.tor.TorManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * MARKET-WEBVIEW-TOR: a change of the Tor setting, on or off, starts the Market over.
 *
 * The Market's WebView is retained for the whole process (DigistampWebViewHost), and its session
 * lives in the app's one cookie jar and web storage. Left alone, a page built in one mode would keep
 * running in the other, the session opened in one mode would be the other's, and a Continue given to
 * the Tor notice would outlive the setting it answered. So for every change of the setting
 * ([TorManager.settingChanges]), in this order:
 *
 *  1. the notice's answer is forgotten ([MarketTorNotice.forget]): first, before anything that can
 *     fail or wait;
 *  2. the web data is marked as owned by no wallet ([WebSessionIsolation.markTorChanged]), so a
 *     process that dies before step 4 is confirmed leaves it to the next launch's delete;
 *  3. the WebView's HTTP disk cache is cleared ([DigistampWebViewHost.clearHttpCache]), on the
 *     retained view while it still exists, so BEFORE step 4 destroys it;
 *  4. the Market session is ended and read back ([MarketSessionEnd]): the retained view destroyed,
 *     every cookie removed with the store's answer awaited, the jar flushed, web storage cleared;
 *  5. only when 3 and 4 both held: the owner is given back to the active wallet (over the mark of
 *     step 2 only, never over a wipe's, and only if this launch had verified the web data) and the
 *     change is settled.
 *
 * The Market screen opens only for a settled change ([stateNow]); a reset that could not be
 * confirmed keeps it closed: the screen, entered in [State.FAILED], tries the reset once more
 * ([retryNow]) and says "try again later" only when that fails too. A mark that did not land does not stop a
 * confirmed reset: the in-process clear is what the invariant rests on, the mark only covers a
 * process that dies mid-reset.
 *
 * The user signs in to the Market again after a change: the session is part of what is cleared.
 */
internal class MarketTorChange(
    private val forgetNoticeAnswer: () -> Unit,
    private val markWebDataTorChanged: () -> Boolean,
    /** Clears the WebView's HTTP disk cache; true when the call was made. Runs on the main thread. */
    private val clearHttpCache: () -> Boolean,
    /** Ends the Market session; true only when confirmed. Runs on the main thread. */
    private val endMarketSession: suspend () -> Boolean,
    private val restoreWebDataOwner: () -> Boolean,
    /** The setting's change count when this process bound the reset: nothing from before exists. */
    initialChange: Long,
) {
    /** Where the Market stands for one change of the setting. */
    enum class State {
        /** The Market was started over for this change (or the process has seen no change): it may open. */
        SETTLED,
        /** The change's reset has not finished yet: the Market does not open. */
        PENDING,
        /** The change's reset ran and could not be confirmed: the Market does not open, and says so. */
        FAILED,
    }

    @Volatile private var settled: Long = initialChange
    /** The change whose reset ran and could not be confirmed, if that is the latest reset that ran. */
    @Volatile private var failedChange: Long? = null

    fun state(change: Long): State = when (change) {
        settled -> State.SETTLED
        failedChange -> State.FAILED
        else -> State.PENDING
    }

    /** True when [change] is the change the Market state was last reset for, and that reset held. */
    fun isSettled(change: Long): Boolean = state(change) == State.SETTLED

    /** One reset at a time: the setting's follower and a retry from the screen never interleave. */
    private val running = Mutex()

    /** Resets the Market for [change]. See the class comment for the order. */
    suspend fun settle(change: Long) = running.withLock { settleLocked(change) }

    /**
     * The Market screen was entered while [change]'s reset stands FAILED: try that reset once more,
     * whole, from step 1. Reopening the app often returns to this same process, so "restart" is not a
     * way out the screen can promise; a fresh attempt is. Any other state is left as it is.
     */
    suspend fun retry(change: Long): State {
        if (state(change) == State.FAILED) settle(change)
        return state(change)
    }

    private suspend fun settleLocked(change: Long) {
        attempt("notice answer") { forgetNoticeAnswer(); true }
        val marked = attempt("web data mark", markWebDataTorChanged)
        val cacheCleared = attempt("http cache", clearHttpCache)
        val ended = try {
            endMarketSession()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "market session: ${t.javaClass.simpleName}")
            false
        }
        if (!cacheCleared || !ended) {
            failedChange = change
            Log.w(TAG, "Tor change $change: cache cleared=$cacheCleared, session ended=$ended; the Market stays closed")
            return
        }
        if (marked && !attempt("web data owner", restoreWebDataOwner)) {
            Log.w(TAG, "Tor change $change: owner not given back; the next launch clears the web data again")
        }
        settled = change
        failedChange = null
        Log.i(TAG, "Tor change $change: the Market starts over")
    }

    /** Resets the Market for each change [changes] reports after the one it was bound at. */
    suspend fun follow(changes: Flow<Long>) {
        changes.collect { change -> if (change != settled) settle(change) }
    }

    private fun attempt(what: String, block: () -> Boolean): Boolean = try {
        block()
    } catch (t: Throwable) {
        Log.w(TAG, "$what: ${t.javaClass.simpleName}")
        false
    }

    companion object {
        private const val TAG = "MarketTorChange"

        @Volatile private var bound: MarketTorChange? = null

        /** The Market screen's question: where does [change] (the setting's count now) stand? PENDING while unbound. */
        fun stateNow(change: Long): State = bound?.state(change) ?: State.PENDING

        /** [stateNow] is SETTLED. */
        fun isSettledNow(change: Long): Boolean = stateNow(change) == State.SETTLED

        /** [retry] on the process's reset, on the main thread. PENDING while unbound. */
        suspend fun retryNow(change: Long): State = bound?.retry(change) ?: State.PENDING

        /**
         * Binds the reset to [torManager]'s setting for this process. Called once, from
         * `DigiByteApp.onCreate`, after the launch isolation and before any screen can open the Market.
         * The reset runs on the main thread, where the WebView calls must be made.
         */
        fun bind(context: Context, torManager: TorManager) {
            val app = context.applicationContext ?: context
            val change = MarketTorChange(
                forgetNoticeAnswer = { MarketTorNotice.forget() },
                markWebDataTorChanged = { WebSessionIsolation.markTorChanged(app) },
                clearHttpCache = { DigistampWebViewHost.clearHttpCache(app) },
                endMarketSession = { MarketSessionEnd.onDevice(app).end() },
                restoreWebDataOwner = { WebSessionIsolation.restoreAfterTorChange(app) },
                initialChange = torManager.settingChanges.value,
            )
            bound = change
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                change.follow(torManager.settingChanges)
            }
        }

        /** Test seam: no reset bound, as in a process that never ran [bind]. */
        internal fun unbindForTest() {
            bound = null
        }
    }
}
