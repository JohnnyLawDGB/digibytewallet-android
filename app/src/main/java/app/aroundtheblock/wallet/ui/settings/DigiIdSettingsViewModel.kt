package app.aroundtheblock.wallet.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.MarketSessionEnd
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.db.dao.CachedMessageDao
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Change
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.HubEnd
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.hub.HubWebSocket
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import app.aroundtheblock.wallet.ui.wallets.activeWalletShownName
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the "Coinomi-compatible sign-in" switch shows for a wallet. */
enum class DigiIdSwitch(val canChange: Boolean) {
    /** The pair is `STANDARD` + `SITE`. */
    ON(true),

    /** Any other pair this build can read. */
    OFF(true),

    /**
     * The wallet's setting could not be read: a stored value this build does not know, or no record
     * to read. Everything on the screen is disabled and says why: a setting that cannot be read is
     * never overwritten.
     */
    UNREADABLE(false),
}

/** Whether the row "Site sign-in keys" can be changed, and the reason shown when it cannot. */
enum class SiteKeysRow(val canChange: Boolean, val reason: Int?) {
    /** DigiScope is signed with the shared identity: the keys for every other site can be chosen. */
    CAN_CHANGE(true, null),

    /**
     * Coinomi-compatible sign-in is on, which fixes the keys to Standard. The row shows them and
     * says the switch must be off to change them.
     */
    SWITCH_ON(false, R.string.digiid_site_keys_locked),

    /**
     * The app's own keys with a per-site DigiScope identity. No table of the design names this pair
     * and nothing here makes it; a record that holds it gets a reason that is true for it (the switch
     * is already off, so "turn it off" would not be).
     */
    SITE_UNDER_APP_KEYS(false, R.string.digiid_site_keys_unsupported),

    /** As [DigiIdSwitch.UNREADABLE]. */
    UNREADABLE(false, null),
}

/** What the screen says after a change that did not land, each true for what was actually ended. */
enum class DigiIdNotice(val text: Int) {
    /** Nothing was signed out or written. */
    UNREADABLE(R.string.digiid_settings_unreadable),

    /** Nothing was signed out or written: the row was asked while the switch is on. */
    SWITCH_ON(R.string.digiid_site_keys_locked),

    /** The Hub sign-in could not be removed; the Market was not touched. */
    HUB(R.string.digiid_change_failed_hub),

    /** Signed out of the Hub; its saved chat messages could not be cleared. The Market was not touched. */
    HUB_CHAT(R.string.digiid_change_failed_chat),

    /** Signed out of the Hub; the Market sign-in could not be cleared. */
    MARKET(R.string.digiid_change_failed_market),

    /** The Market sign-in could not be cleared; the Hub was not touched (the row). */
    MARKET_ONLY(R.string.digiid_change_failed_market_only),

    /** Signed out of the Hub only; the write did not land. */
    COMMIT(R.string.digiid_change_failed),

    /** Signed out of the Hub and the Market; the write did not land. */
    COMMIT_BOTH(R.string.digiid_change_failed_both),

    /** Signed out of the Market only (the row); the write did not land. */
    COMMIT_MARKET(R.string.digiid_change_failed_market_out),

    /** The change stopped at a step that is not known. The screen shows the setting in force. */
    UNKNOWN(R.string.digiid_change_unknown),
}

/**
 * The last change's notice, for the process and not for a view-model: a lock replaces the screen and
 * its view-model, the unlock reopens the screen, and the notice must still be there (the user was
 * signed out and has to know the setting did not change). It is dropped as soon as the app shows
 * anything but that way back ([digiIdNoticeLeg]), by any route, so it is never shown again later
 * when it may no longer be true.
 */
internal object DigiIdSettingsNotices {
    val current = MutableStateFlow<DigiIdNotice?>(null)
}

/** Where the app is, as far as a notice on Settings → Digi-ID cares. */
enum class DigiIdNoticeLeg { ON_SCREEN, LOCKED, UNLOCKED }

/**
 * The next leg for [route], or null when the notice is to be dropped. The only way a notice
 * outlives its screen is the lock's own path back to it: the screen, the unlock screen that
 * replaced it, the wallet home the unlock lands on, and the screen again (`routeToResumeAfterUnlock`).
 * Any other destination, however it was reached (Back, a tab, a `digiid:` link), drops it. A null
 * route is no destination yet and changes nothing.
 */
fun digiIdNoticeLeg(leg: DigiIdNoticeLeg?, route: String?, digiIdRoute: String, unlockRoute: String, homeRoute: String): DigiIdNoticeLeg? = when {
    route == null -> leg
    route == digiIdRoute -> DigiIdNoticeLeg.ON_SCREEN
    route == unlockRoute && (leg == DigiIdNoticeLeg.ON_SCREEN || leg == DigiIdNoticeLeg.LOCKED) -> DigiIdNoticeLeg.LOCKED
    route == homeRoute && (leg == DigiIdNoticeLeg.LOCKED || leg == DigiIdNoticeLeg.UNLOCKED) -> DigiIdNoticeLeg.UNLOCKED
    else -> null
}

/** The dialog's warning for the switch: every site when the site-key root changes, DigiScope only when it does not. */
internal fun changeBody(changesEverySite: Boolean): Int =
    if (changesEverySite) R.string.digiid_change_all_sites else R.string.digiid_change_scope_only

/** The notice for a change's result; null when there is nothing to say. */
internal fun noticeFor(result: CoinomiSignInChange.Result): DigiIdNotice? = when (result) {
    CoinomiSignInChange.Result.CHANGED, CoinomiSignInChange.Result.ALREADY -> null
    CoinomiSignInChange.Result.UNREADABLE -> DigiIdNotice.UNREADABLE
    CoinomiSignInChange.Result.NOT_ALLOWED -> DigiIdNotice.SWITCH_ON
    CoinomiSignInChange.Result.HUB_NOT_ENDED -> DigiIdNotice.HUB
    CoinomiSignInChange.Result.HUB_CACHE_NOT_CLEARED -> DigiIdNotice.HUB_CHAT
    CoinomiSignInChange.Result.MARKET_NOT_ENDED -> DigiIdNotice.MARKET
    CoinomiSignInChange.Result.MARKET_NOT_ENDED_HUB_UNTOUCHED -> DigiIdNotice.MARKET_ONLY
    CoinomiSignInChange.Result.NOT_COMMITTED -> DigiIdNotice.COMMIT
    CoinomiSignInChange.Result.NOT_COMMITTED_MARKET_ENDED -> DigiIdNotice.COMMIT_BOTH
    CoinomiSignInChange.Result.NOT_COMMITTED_ONLY_MARKET_ENDED -> DigiIdNotice.COMMIT_MARKET
}

/**
 * Ending this wallet's Hub session on the phone, for a change of its DigiScope identity: the socket
 * first (it was opened with the token and outlives it unless closed); then the token is forgotten,
 * erased and read back, the server is told, and logins are held; then the cached chat messages are
 * deleted, as an ordinary Hub logout deletes them, so the account signed in next never sees the
 * messages cached for this one. Every part is attempted. [HubEnd.ENDED] only when all of it was
 * confirmed; [HubEnd.ENDED_CACHE_KEPT] when the user is signed out and only the messages remain.
 */
internal suspend fun endHubSessionOnPhone(
    closeSocket: () -> Unit,
    logoutAndHold: () -> Boolean,
    clearCachedMessages: suspend () -> Unit,
): HubEnd {
    val closed = runCatching { closeSocket() }.isSuccess
    val erased = runCatching { logoutAndHold() }.getOrDefault(false)
    val cleared = try {
        clearCachedMessages()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
    return when {
        !closed || !erased -> HubEnd.NOT_ENDED
        !cleared -> HubEnd.ENDED_CACHE_KEPT
        else -> HubEnd.ENDED
    }
}

/**
 * Settings → Digi-ID (COINOMI-DIGIID-APP U2), for the wallet this process runs: every collaborator
 * the app passes is that wallet's own (its manager, its Hub client, socket and message cache, the
 * app's one WebView session, which launch isolation keeps to the active wallet).
 */
@HiltViewModel
class DigiIdSettingsViewModel internal constructor(
    private val read: () -> WalletIdentityStore.Read,
    private val hasRecord: () -> Boolean,
    /** [CoinomiSignInChange.run]: the sign-outs, then the one commit. */
    private val change: suspend (Change) -> CoinomiSignInChange.Result,
    private val walletName: () -> String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The last change's notice: the process's own by default ([DigiIdSettingsNotices]). */
    private val notices: MutableStateFlow<DigiIdNotice?> = DigiIdSettingsNotices.current,
) : ViewModel() {

    @Inject constructor(
        @ApplicationContext context: Context,
        walletManager: WalletManager,
        digiScopeClient: DigiScopeClient,
        hubWebSocket: HubWebSocket,
        cachedMessageDao: CachedMessageDao,
    ) : this(
        read = walletManager::identityProperties,
        hasRecord = walletManager::hasSavedWallet,
        change = CoinomiSignInChange(
            read = walletManager::identityProperties,
            endHubSession = {
                endHubSessionOnPhone(
                    closeSocket = hubWebSocket::disconnect,
                    logoutAndHold = { digiScopeClient.logoutConfirmed(holdLogins = true) },
                    clearCachedMessages = cachedMessageDao::deleteAll,
                )
            },
            releaseHub = digiScopeClient::releaseLogins,
            endMarketSession = { withContext(Dispatchers.Main) { MarketSessionEnd.onDevice(context).end() } },
            commit = CoinomiSignInChange.committer(walletManager),
        )::run,
        walletName = { activeWalletShownName(context) },
    )

    /**
     * [changesEverySite]: whether flipping the switch from where it is moves the site-key root, and
     * so the wallet's account at every site and not only at DigiScope. [siteKeyRoot] is null only
     * when the setting cannot be read.
     */
    data class Shown(
        val switch: DigiIdSwitch,
        val changesEverySite: Boolean,
        val siteKeys: SiteKeysRow,
        val siteKeyRoot: SiteKeyRoot?,
        val walletName: String?,
    )

    private val _shown = MutableStateFlow<Shown?>(null)

    /** Null until it has been read. */
    val shown: StateFlow<Shown?> = _shown.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** The last change's notice when it did not land; null otherwise. Dropped by the next change, and when the screen is left. */
    val notice: StateFlow<DigiIdNotice?> = notices.asStateFlow()

    fun refresh() {
        viewModelScope.launch { _shown.value = withContext(io) { readShown() } }
    }

    private fun readShown(): Shown {
        val name = runCatching(walletName).getOrNull()
        val known = try {
            if (hasRecord()) (read() as? WalletIdentityStore.Read.Known)?.properties else null
        } catch (e: Exception) {
            null
        } ?: return Shown(DigiIdSwitch.UNREADABLE, changesEverySite = false, SiteKeysRow.UNREADABLE, siteKeyRoot = null, walletName = name)
        val on = known.coinomiSignIn
        return Shown(
            if (on) DigiIdSwitch.ON else DigiIdSwitch.OFF,
            changesEverySite = CoinomiSignInChange.rootChanges(known, Change.CoinomiSignIn(!on)),
            siteKeys = when {
                known.digiScopeIdentity == DigiScopeIdentityKind.SHARED -> SiteKeysRow.CAN_CHANGE
                on -> SiteKeysRow.SWITCH_ON
                else -> SiteKeysRow.SITE_UNDER_APP_KEYS
            },
            siteKeyRoot = known.siteKeyRoot,
            walletName = name,
        )
    }

    /** Whether [what] is something the screen, as last read, lets the user ask for. */
    private fun offered(what: Change): Boolean {
        val now = _shown.value ?: return false
        return when (what) {
            is Change.CoinomiSignIn -> now.switch.canChange && (now.switch == DigiIdSwitch.ON) != what.on
            is Change.SiteKeys -> now.siteKeys.canChange && now.siteKeyRoot != what.root
        }
    }

    /**
     * Make [what]: the switch on or off, or the site keys. Called only after the dialog was confirmed
     * and the PIN or a biometric presented (`SpendGateWiringTest`). Nothing runs for a control that
     * cannot change or that already shows what is asked.
     *
     * A lock while it runs clears this view-model and cancels the change. Sessions may have been ended
     * by then, so the notice is left for the reopened screen on that path too: the change's own answer
     * when it had one, otherwise [DigiIdNotice.UNKNOWN].
     */
    fun change(what: Change) {
        if (!offered(what) || _running.value) return
        _running.value = true
        notices.value = null
        viewModelScope.launch {
            // Until the change answers, which step it stopped at is not known, so nothing is claimed about it.
            var said: DigiIdNotice? = DigiIdNotice.UNKNOWN
            try {
                withContext(io) {
                    try {
                        said = noticeFor(change.invoke(what))
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                    }
                }
                _shown.value = withContext(io) { readShown() }
            } finally {
                notices.value = said
                _running.value = false
            }
        }
    }
}
