package app.aroundtheblock.wallet.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.MarketSessionEnd
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange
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
     * A stored property of the wallet cannot be read by this build (or there is no record to read).
     * The switch is disabled and says why: a setting that cannot be read is never overwritten.
     */
    UNREADABLE(false),
}

/** The dialog's warning: every site when the site-key root changes, DigiScope only when it does not. */
internal fun changeBody(changesEverySite: Boolean): Int =
    if (changesEverySite) R.string.digiid_change_all_sites else R.string.digiid_change_scope_only

/** What the screen says after a change that did not land; null when there is nothing to say. */
internal fun failureText(result: CoinomiSignInChange.Result): Int? = when (result) {
    CoinomiSignInChange.Result.CHANGED, CoinomiSignInChange.Result.ALREADY -> null
    CoinomiSignInChange.Result.UNREADABLE -> R.string.digiid_settings_unreadable
    CoinomiSignInChange.Result.HUB_NOT_ENDED -> R.string.digiid_change_failed_hub
    CoinomiSignInChange.Result.MARKET_NOT_ENDED -> R.string.digiid_change_failed_market
    CoinomiSignInChange.Result.NOT_COMMITTED -> R.string.digiid_change_failed
}

/**
 * Settings → Digi-ID (COINOMI-DIGIID-APP U2), for the wallet this process runs: every collaborator
 * the app passes is that wallet's own (its manager, its Hub client and socket, the app's one
 * WebView session, which launch isolation keeps to the active wallet).
 */
@HiltViewModel
class DigiIdSettingsViewModel internal constructor(
    private val read: () -> WalletIdentityStore.Read,
    private val hasRecord: () -> Boolean,
    /** [CoinomiSignInChange.run]: the sign-outs, then the one commit. */
    private val change: suspend (Boolean) -> CoinomiSignInChange.Result,
    private val walletName: () -> String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    @Inject constructor(
        @ApplicationContext context: Context,
        walletManager: WalletManager,
        digiScopeClient: DigiScopeClient,
        hubWebSocket: HubWebSocket,
    ) : this(
        read = walletManager::identityProperties,
        hasRecord = walletManager::hasSavedWallet,
        change = CoinomiSignInChange(
            read = walletManager::identityProperties,
            // The socket first: it was opened with the token and outlives it unless closed. Then the
            // token is forgotten, erased and read back, and the server is told once.
            endHubSession = {
                hubWebSocket.disconnect()
                digiScopeClient.logoutConfirmed()
            },
            endMarketSession = { withContext(Dispatchers.Main) { MarketSessionEnd.onDevice(context).end() } },
            commit = walletManager::setCoinomiSignIn,
        )::run,
        walletName = { activeWalletShownName(context) },
    )

    /**
     * [changesEverySite]: whether flipping the switch from where it is moves the site-key root, and
     * so the wallet's account at every site and not only at DigiScope.
     */
    data class Shown(val switch: DigiIdSwitch, val changesEverySite: Boolean, val walletName: String?)

    private val _shown = MutableStateFlow<Shown?>(null)

    /** Null until it has been read. */
    val shown: StateFlow<Shown?> = _shown.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _failure = MutableStateFlow<CoinomiSignInChange.Result?>(null)

    /** The last change's result when it did not land; null otherwise. */
    val failure: StateFlow<CoinomiSignInChange.Result?> = _failure.asStateFlow()

    fun refresh() {
        viewModelScope.launch { _shown.value = withContext(io) { readShown() } }
    }

    private fun readShown(): Shown {
        val name = runCatching(walletName).getOrNull()
        val known = try {
            if (hasRecord()) (read() as? WalletIdentityStore.Read.Known)?.properties else null
        } catch (e: Exception) {
            null
        } ?: return Shown(DigiIdSwitch.UNREADABLE, changesEverySite = false, walletName = name)
        val on = known.coinomiSignIn
        return Shown(
            if (on) DigiIdSwitch.ON else DigiIdSwitch.OFF,
            changesEverySite = CoinomiSignInChange.rootChanges(known, on = !on),
            walletName = name,
        )
    }

    /**
     * Turn the switch [on] or off. Called only after the dialog was confirmed and the PIN or a
     * biometric presented (`SpendGateWiringTest`). Nothing runs for a switch that cannot change or
     * that already shows [on].
     */
    fun change(on: Boolean) {
        val now = _shown.value?.switch ?: return
        if (!now.canChange || (now == DigiIdSwitch.ON) == on || _running.value) return
        _running.value = true
        _failure.value = null
        viewModelScope.launch {
            try {
                val result = withContext(io) {
                    try {
                        change.invoke(on)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        // Which step it stopped at is not known; the setting is re-read below.
                        CoinomiSignInChange.Result.NOT_COMMITTED
                    }
                }
                _shown.value = withContext(io) { readShown() }
                _failure.value = result.takeIf { failureText(it) != null }
            } finally {
                _running.value = false
            }
        }
    }
}
