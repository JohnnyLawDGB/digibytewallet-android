package app.aroundtheblock.wallet.core.digiid

import android.util.Log
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A change to how ONE wallet signs in to sites, made in Settings → Digi-ID (COINOMI-DIGIID-APP U2)
 * after the user confirmed and presented the PIN or a biometric: the switch "Coinomi-compatible
 * sign-in" ([Change.CoinomiSignIn]) or the row "Site sign-in keys" ([Change.SiteKeys]). One action
 * for both; each sign-out runs exactly when the identity it was opened with changes, and the order
 * is the point:
 *
 *  1. read the wallet's properties; a value that cannot be read, or a change the properties do not
 *     allow, stops here, nothing touched;
 *  2. only when the DigiScope identity will change (the switch, always; the row, never: it runs
 *     only while DigiScope is signed with the shared identity, which no root touches): end this
 *     wallet's Hub session ([endHubSession]), and from here on the Hub client stores no token from
 *     any login. Not [HubEnd.ENDED]: stop;
 *  3. only when the site-key root will change (the row, always): end this wallet's Market web
 *     session ([endMarketSession]: true only when it was cleared and checked). Not confirmed: stop;
 *  4. ONE commit of the pair and the saved previous root ([commit]);
 *  5. when step 2 ran and the commit landed, the Hub session is ended once more. Belt and braces:
 *     step 2's hold already keeps every login out of the store, so there is nothing for it to find;
 *  6. when step 2 ran, whatever happened after it, the hold on logins is lifted ([releaseHub]).
 *
 * Every sign-out that decides anything comes before the commit, so a step that fails, or a process
 * that dies in between, leaves the old setting with fewer sessions, never a new key signing beside
 * a session the old key opened. A step that throws counts as not confirmed. Nothing here reads which
 * wallet is active: the functions are bound to one wallet by whoever builds this.
 */
class CoinomiSignInChange(
    private val read: () -> WalletIdentityStore.Read,
    /** Ends the Hub session and holds logins; [HubEnd.ENDED] only when all of it is confirmed. */
    private val endHubSession: suspend () -> HubEnd,
    /** Lifts the hold [endHubSession] set. Called once after every run that ran step 2. */
    private val releaseHub: () -> Unit,
    private val endMarketSession: suspend () -> Boolean,
    /** [committer]: one checked commit, read back, put back when it did not land. */
    private val commit: (Change) -> Boolean,
) {
    /** What Settings may ask for. */
    sealed class Change {
        /** The switch: Coinomi-compatible sign-in on or off ([WalletIdentityProperties.withCoinomiSignIn]). */
        data class CoinomiSignIn(val on: Boolean) : Change()

        /** The row: the site-key root alone ([WalletIdentityProperties.withSiteKeyRoot]). */
        data class SiteKeys(val root: SiteKeyRoot) : Change()

        /** What [current] becomes, or null when this change is not one [current] allows. */
        fun appliedTo(current: WalletIdentityProperties): WalletIdentityProperties? = when (this) {
            is CoinomiSignIn -> current.withCoinomiSignIn(on)
            is SiteKeys -> current.withSiteKeyRoot(root)
        }
    }

    /** What ending the Hub session on the phone came to. */
    enum class HubEnd {
        /** Token erased and read back, and what the session cached on the phone deleted. */
        ENDED,

        /** The token's erase could not be confirmed. */
        NOT_ENDED,

        /** The token is erased and the user signed out; the cached chat messages could not be deleted. */
        ENDED_CACHE_KEPT,
    }

    enum class Result {
        /** The setting is as asked, and the sessions signed the other way are ended. */
        CHANGED,

        /** It already was as asked. Nothing was signed out and nothing written. */
        ALREADY,

        /** A stored property cannot be read. Nothing was signed out and nothing written. */
        UNREADABLE,

        /** Not a change this wallet's setting allows (the row while the switch is on). Nothing touched. */
        NOT_ALLOWED,

        /** The Hub session could not be confirmed ended. Nothing else was touched; the setting is as it was. */
        HUB_NOT_ENDED,

        /** Signed out of the Hub; its cached chat messages could not be deleted. Nothing else was touched; the setting is as it was. */
        HUB_CACHE_NOT_CLEARED,

        /** The Hub session is ended; the Market's could not be confirmed ended. The setting is as it was. */
        MARKET_NOT_ENDED,

        /** The Hub session was not touched (the row); the Market's could not be confirmed ended. The setting is as it was. */
        MARKET_NOT_ENDED_HUB_UNTOUCHED,

        /** The Hub session is ended, the Market's was not touched; the write did not land. The setting is as it was. */
        NOT_COMMITTED,

        /** The Hub and the Market sessions are ended; the write did not land. The setting is as it was. */
        NOT_COMMITTED_MARKET_ENDED,

        /** The Market session is ended, the Hub's was not touched (the row); the write did not land. The setting is as it was. */
        NOT_COMMITTED_ONLY_MARKET_ENDED,
    }

    suspend fun run(change: Change): Result = ONE_AT_A_TIME.withLock {
        val current = (attempt("read") { read() } as? WalletIdentityStore.Read.Known)?.properties
            ?: return@withLock Result.UNREADABLE
        val target = change.appliedTo(current) ?: return@withLock Result.NOT_ALLOWED
        if (target.signIn == current.signIn) return@withLock Result.ALREADY
        val rootMoves = target.siteKeyRoot != current.siteKeyRoot
        // DigiScope's account stays the same only from the shared identity to the shared identity:
        // a per-site one is derived under the root, so it moves with the root as well.
        val hubMoves = !(current.digiScopeIdentity == DigiScopeIdentityKind.SHARED && target.digiScopeIdentity == DigiScopeIdentityKind.SHARED)

        var held = false
        try {
            if (hubMoves) {
                held = true
                when (attempt("hub session") { endHubSession() }) {
                    HubEnd.ENDED -> Unit
                    HubEnd.ENDED_CACHE_KEPT -> return@withLock Result.HUB_CACHE_NOT_CLEARED
                    HubEnd.NOT_ENDED, null -> return@withLock Result.HUB_NOT_ENDED
                }
            }
            if (rootMoves && attempt("market session") { endMarketSession() } != true) {
                return@withLock if (hubMoves) Result.MARKET_NOT_ENDED else Result.MARKET_NOT_ENDED_HUB_UNTOUCHED
            }
            if (attempt("commit") { commit(change) } != true) {
                return@withLock when {
                    !hubMoves -> Result.NOT_COMMITTED_ONLY_MARKET_ENDED
                    rootMoves -> Result.NOT_COMMITTED_MARKET_ENDED
                    else -> Result.NOT_COMMITTED
                }
            }
            // The hold kept every login out of the store, so this finds nothing. Kept as a second
            // line: it cannot stop the change (it has landed), and what it could not confirm is logged.
            if (hubMoves && attempt("hub session after the commit") { endHubSession() } != HubEnd.ENDED) {
                runCatching { Log.w(TAG, "the Hub session could not be confirmed ended after the change") }
            }
            Result.CHANGED
        } finally {
            if (held) attempt("release") { releaseHub() }
        }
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
         * Whether [change] moves [current]'s site-key root, and with it the wallet's identity at every
         * site but DigiScope (the Market's two hosts included). False for a change that is refused.
         */
        fun rootChanges(current: WalletIdentityProperties, change: Change): Boolean =
            change.appliedTo(current)?.let { it.siteKeyRoot != current.siteKeyRoot } ?: false

        /** [commit] over [walletManager]: each change's own writer, one checked commit each. */
        fun committer(walletManager: WalletManager): (Change) -> Boolean = { change ->
            when (change) {
                is Change.CoinomiSignIn -> walletManager.setCoinomiSignIn(change.on)
                is Change.SiteKeys -> walletManager.setSiteKeyRoot(change.root)
            }
        }
    }
}
