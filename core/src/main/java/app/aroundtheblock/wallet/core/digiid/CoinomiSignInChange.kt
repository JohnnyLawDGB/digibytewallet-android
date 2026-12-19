package app.aroundtheblock.wallet.core.digiid

import android.util.Log
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Turning Coinomi-compatible sign-in on or off for ONE wallet (COINOMI-DIGIID-APP U2), after the
 * user confirmed and presented the PIN or a biometric. The order is the point:
 *
 *  1. read the wallet's properties; a value that cannot be read stops here, nothing touched;
 *  2. end this wallet's Hub session ([endHubSession]: true only when its token store was erased and
 *     reads back empty). Not confirmed: stop;
 *  3. only when the site-key root will change, end this wallet's Market web session
 *     ([endMarketSession]: true only when it was cleared and checked). Not confirmed: stop;
 *  4. ONE commit of the pair and the saved previous root ([commit]);
 *  5. the Hub session is ended once more, for a login that ran between step 2 and the commit.
 *
 * Every sign-out comes before the commit, so a step that fails, or a process that dies in between,
 * leaves the old setting with fewer sessions, never a new key signing beside a session the old key
 * opened. A step that throws counts as not confirmed. Nothing here reads which wallet is active:
 * the four functions are bound to one wallet by whoever builds this.
 */
class CoinomiSignInChange(
    private val read: () -> WalletIdentityStore.Read,
    private val endHubSession: () -> Boolean,
    private val endMarketSession: suspend () -> Boolean,
    /** `WalletManager.setCoinomiSignIn`: one checked commit, read back, put back when it did not land. */
    private val commit: (Boolean) -> Boolean,
) {
    enum class Result {
        /** The setting is as asked, and the sessions signed the other way are ended. */
        CHANGED,

        /** It already was as asked. Nothing was signed out and nothing written. */
        ALREADY,

        /** A stored property cannot be read. Nothing was signed out and nothing written. */
        UNREADABLE,

        /** The Hub session could not be confirmed ended. Nothing else was touched; the setting is as it was. */
        HUB_NOT_ENDED,

        /** The Hub session is ended; the Market's could not be confirmed ended. The setting is as it was. */
        MARKET_NOT_ENDED,

        /** The sessions are ended; the write did not land. The setting is as it was. */
        NOT_COMMITTED,
    }

    suspend fun run(on: Boolean): Result = ONE_AT_A_TIME.withLock {
        val current = (attempt("read") { read() } as? WalletIdentityStore.Read.Known)?.properties
            ?: return@withLock Result.UNREADABLE
        val target = current.withCoinomiSignIn(on)
        if (target.signIn == current.signIn) return@withLock Result.ALREADY

        if (attempt("hub session") { endHubSession() } != true) return@withLock Result.HUB_NOT_ENDED
        if (rootChanges(current, on) && attempt("market session") { endMarketSession() } != true) {
            return@withLock Result.MARKET_NOT_ENDED
        }
        if (attempt("commit") { commit(on) } != true) return@withLock Result.NOT_COMMITTED
        // A login that started after step 2 and before the commit was signed with the old identity.
        // Ended here, with the new setting already in force: one still in flight stores nothing, and
        // one that finished in those few moments is erased and revoked. Not a step that can stop the
        // change (it has landed); what it could not confirm is logged.
        if (attempt("hub session after the commit") { endHubSession() } != true) {
            runCatching { Log.w(TAG, "a Hub session opened during the change could not be confirmed ended") }
        }
        Result.CHANGED
    }

    private inline fun <T> attempt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { Log.w(TAG, "$what: ${e.javaClass.simpleName}") }
        null
    }

    companion object {
        private const val TAG = "CoinomiSignInChange"

        /** One change at a time in the process: a second waits and then reads what the first left. */
        private val ONE_AT_A_TIME = Mutex()

        /**
         * Whether turning the switch [on] or off moves [current]'s site-key root, and with it the
         * wallet's identity at every site but DigiScope (the Market's two hosts included).
         */
        fun rootChanges(current: WalletIdentityProperties, on: Boolean): Boolean =
            current.withCoinomiSignIn(on).siteKeyRoot != current.siteKeyRoot
    }
}
