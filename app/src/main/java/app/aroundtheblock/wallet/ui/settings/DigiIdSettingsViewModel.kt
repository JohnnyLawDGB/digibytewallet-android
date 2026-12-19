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

/** Whether the row "Site sign-in keys" can be changed. */
enum class SiteKeysRow(val canChange: Boolean) {
    /** DigiScope is signed with the shared identity: the keys for every other site can be chosen. */
    CAN_CHANGE(true),

    /**
     * DigiScope is signed per-site (Coinomi-compatible sign-in is on, which fixes the keys to
     * Standard). The row shows the keys and says the switch must be off to change them: the design
     * names no pair of the app's own keys with a per-site DigiScope identity, and none is made here.
     */
    SWITCH_ON(false),

    /** As [DigiIdSwitch.UNREADABLE]. */
    UNREADABLE(false),
}

/** What the screen says after a change that did not land, each true for what was actually ended. */
enum class DigiIdNotice(val text: Int) {
    /** Nothing was signed out or written. */
    UNREADABLE(R.string.digiid_settings_unreadable),

    /** Nothing was signed out or written: the row was asked while the switch is on. */
    SWITCH_ON(R.string.digiid_site_keys_locked),

    /** The Hub sign-in could not be removed; the Market was not touched. */
    HUB(R.string.digiid_change_failed_hub),

    /** Signed out of the Hub; the Market sign-in could not be cleared. */
    MARKET(R.string.digiid_change_failed_market),

    /** Signed out of the Hub only; the write did not land. */
    COMMIT(R.string.digiid_change_failed),

    /** Signed out of the Hub and the Market; the write did not land. */
    COMMIT_BOTH(R.string.digiid_change_failed_both),

    /** The change stopped at a step that is not known. The screen shows the setting in force. */
    UNKNOWN(R.string.digiid_change_unknown),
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
    CoinomiSignInChange.Result.MARKET_NOT_ENDED -> DigiIdNotice.MARKET
    CoinomiSignInChange.Result.NOT_COMMITTED -> DigiIdNotice.COMMIT
    CoinomiSignInChange.Result.NOT_COMMITTED_MARKET_ENDED -> DigiIdNotice.COMMIT_BOTH
}

/**
 * Ending this wallet's Hub session on the phone, for a change of its signing identity: the socket
 * first (it was opened with the token and outlives it unless closed); then the token is forgotten,
 * erased and read back, the server is told, and logins are held; then the cached chat messages are
 * deleted, as an ordinary Hub logout deletes them, so the account signed in next never sees the
 * messages cached for this one. Every part is attempted. True only when the erase was confirmed and
 * the cache was cleared.
 */
internal suspend fun endHubSessionOnPhone(
    closeSocket: () -> Unit,
    logoutAndHold: () -> Boolean,
    clearCachedMessages: suspend () -> Unit,
): Boolean {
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
    return closed && erased && cleared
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
    /**
     * The last change's notice. The process's own by default, not this view-model's: a lock replaces
     * the screen and its view-model, and the unlock reopens the screen, where the notice must still
     * be (the user was signed out and has to know the setting did not change).
     */
    private val notices: MutableStateFlow<DigiIdNotice?> = PROCESS_NOTICE,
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

    /** The last change's notice when it did not land; null otherwise. Kept until [dismissNotice] or the next change. */
    val notice: StateFlow<DigiIdNotice?> = notices.asStateFlow()

    /** The user left the screen: the notice has been read. */
    fun dismissNotice() {
        notices.value = null
    }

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
            siteKeys = if (known.digiScopeIdentity == DigiScopeIdentityKind.SHARED) SiteKeysRow.CAN_CHANGE else SiteKeysRow.SWITCH_ON,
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
     */
    fun change(what: Change) {
        if (!offered(what) || _running.value) return
        _running.value = true
        notices.value = null
        viewModelScope.launch {
            try {
                val result = withContext(io) {
                    try {
                        noticeFor(change.invoke(what))
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        // Which step it stopped at is not known, so nothing is claimed about it.
                        DigiIdNotice.UNKNOWN
                    }
                }
                _shown.value = withContext(io) { readShown() }
                notices.value = result
            } finally {
                _running.value = false
            }
        }
    }

    private companion object {
        val PROCESS_NOTICE = MutableStateFlow<DigiIdNotice?>(null)
    }
}
