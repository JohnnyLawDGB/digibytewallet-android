package app.aroundtheblock.wallet

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import app.aroundtheblock.wallet.core.digistamp.DigistampUris
import app.aroundtheblock.wallet.ui.digistamp.DigistampWebViewHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Ends the Market's web session where the caller has to KNOW it ended (COINOMI-DIGIID-APP U2): a
 * wallet's site-key root is about to change, and with it the identity it has at both DigiStamp
 * hosts, so the session the old identity opened must be gone before the new one can sign.
 *
 * The wipe's [WebSessionEnd] deliberately does not read the jar back: it cannot wait, and a question
 * put to the cookie store in the next statement is about the state before the removal. This one is
 * a suspend function, so it waits for the store's own answer to the removal and only then asks
 * what each host still has. True only when
 *
 *  - the retained Market view was released (its page holds the session in memory),
 *  - the cookie store answered the removal within [answerWaitMs], the jar was flushed to disk and
 *    web storage was cleared, and
 *  - neither host in [ORIGINS] has a cookie left.
 *
 * The WebView keeps one jar and one storage for the app, and the two DigiStamp hosts are the only
 * origins shown in it, so "the Market's session" is all of it. The jar is cleared whatever the view
 * did. What the read-back cannot see: web storage gives no answer at all, and a cookie scoped to a
 * path under a host is not listed for the host's root. They were removed by the same calls; they
 * are not what the answer rests on.
 *
 * A device with no WebView implementation throws on the first cookie call. This process then never
 * had a view, nothing holds the session's files open, and removing them is the whole job
 * ([removeSessionFiles], read back), as in the wipe. A failure AFTER the store took the removal is
 * different: a WebView is live, its files are not touched, and the answer is false.
 *
 * Must be called on the main thread.
 */
internal class MarketSessionEnd(
    private val releaseRetainedView: () -> Unit,
    /** Starts the removal of every cookie; calls its argument when the store has answered. */
    private val removeCookies: (answered: () -> Unit) -> Unit,
    private val flushCookies: () -> Unit,
    private val clearWebStorage: () -> Unit,
    /** The cookie text the jar holds for a URL, or null. */
    private val cookiesOf: (String) -> String?,
    private val removeSessionFiles: () -> Boolean,
    private val answerWaitMs: Long = ANSWER_WAIT_MS,
) {
    suspend fun end(): Boolean {
        val viewReleased = runCatching { releaseRetainedView() }
            .onFailure { Log.w(TAG, "market session: retained view not released (${it.javaClass.simpleName})") }
            .isSuccess
        val answered = CompletableDeferred<Unit>()
        try {
            removeCookies { answered.complete(Unit) }
        } catch (t: Throwable) {
            Log.w(TAG, "market session: no WebView implementation (${t.javaClass.simpleName}); removing its files")
            return viewReleased && runCatching(removeSessionFiles).getOrDefault(false)
        }
        val cleared = try {
            val told = withTimeoutOrNull(answerWaitMs) { answered.await() } != null
            flushCookies()
            clearWebStorage()
            if (!told) Log.w(TAG, "market session: the cookie store did not answer the removal")
            // Asked only after the store's answer: before it, the jar still shows the old session.
            told && ORIGINS.all { cookiesOf(it).isNullOrBlank() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "market session: not cleared (${t.javaClass.simpleName})")
            false
        }
        if (viewReleased && !cleared) Log.w(TAG, "market session: not confirmed ended")
        return viewReleased && cleared
    }

    companion object {
        private const val TAG = "MarketSessionEnd"

        /** Long enough for a first WebView load on an old phone; a store that says nothing by then is "not ended". */
        const val ANSWER_WAIT_MS = 5_000L

        /** The two DigiStamp hosts the Market shows, as the wallet's one list names them. */
        val ORIGINS: List<String> = listOf(DigistampUris.HOST, DigistampUris.SIGN_IN_HOST).map { "https://$it" }

        /** The routine over this device's WebView. Call [end] on the main thread. */
        fun onDevice(context: Context): MarketSessionEnd {
            val app = context.applicationContext ?: context
            return MarketSessionEnd(
                releaseRetainedView = { DigistampWebViewHost.destroy() },
                removeCookies = { answered -> CookieManager.getInstance().removeAllCookies { answered() } },
                flushCookies = { CookieManager.getInstance().flush() },
                clearWebStorage = { WebStorage.getInstance().deleteAllData() },
                cookiesOf = { url -> CookieManager.getInstance().getCookie(url) },
                removeSessionFiles = {
                    WebSessionIsolation.webDataDirs(app.dataDir, app.cacheDir)
                        .map { !it.exists() || (it.deleteRecursively() && !it.exists()) }.all { it }
                },
            )
        }
    }
}
