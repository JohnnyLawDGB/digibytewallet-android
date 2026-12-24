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
 *     process that dies before step 3 is confirmed leaves it to the next launch's delete;
 *  3. the Market session is ended and read back ([MarketSessionEnd]): the retained view destroyed,
 *     every cookie removed with the store's answer awaited, the jar flushed, web storage cleared;
 *  4. only when 3 is confirmed: the owner is given back to the active wallet (over the mark of step 2
 *     only, never over a wipe's) and the change is settled.
 *
 * The Market screen opens only for a settled change ([isSettledNow]); a reset that could not be
 * confirmed keeps it closed until a later change settles. A mark that did not land does not stop a
 * confirmed reset: the in-process clear is what the invariant rests on, the mark only covers a
 * process that dies mid-reset.
 *
 * The user signs in to the Market again after a change: the session is part of what is cleared.
 */
internal class MarketTorChange(
    private val forgetNoticeAnswer: () -> Unit,
    private val markWebDataTorChanged: () -> Boolean,
    /** Ends the Market session; true only when confirmed. Runs on the main thread. */
    private val endMarketSession: suspend () -> Boolean,
    private val restoreWebDataOwner: () -> Boolean,
    /** The setting's change count when this process bound the reset: nothing from before exists. */
    initialChange: Long,
) {
    @Volatile private var settled: Long = initialChange
    @Volatile private var failed: Boolean = false

    /** True when [change] is the change the Market state was last reset for, and that reset held. */
    fun isSettled(change: Long): Boolean = !failed && settled == change

    /** Resets the Market for [change]. See the class comment for the order. */
    suspend fun settle(change: Long) {
        attempt("notice answer") { forgetNoticeAnswer(); true }
        val marked = attempt("web data mark", markWebDataTorChanged)
        val ended = try {
            endMarketSession()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "market session: ${t.javaClass.simpleName}")
            false
        }
        if (!ended) {
            failed = true
            Log.w(TAG, "Tor change $change: the Market session was not confirmed ended; the Market stays closed")
            return
        }
        if (marked && !attempt("web data owner", restoreWebDataOwner)) {
            Log.w(TAG, "Tor change $change: owner not given back; the next launch clears the web data again")
        }
        failed = false
        settled = change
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

        /** The Market screen's question: is [change] (the setting's count now) settled? False while unbound. */
        fun isSettledNow(change: Long): Boolean = bound?.isSettled(change) ?: false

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
