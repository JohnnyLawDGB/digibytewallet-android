package app.aroundtheblock.wallet.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.AppRestart
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.settings.BalancePrivacyPrefs
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.ui.recovery.formatSatToDgb
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The account trees in Settings, for the active wallet on the network this process runs. */
@HiltViewModel
class WatchAccountsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val walletManager: WalletManager,
) : ViewModel() {

    /** [amount]: what is still on the older addresses, as shown; masked when balances are hidden. */
    data class Shown(val row: WatchAccountsRow, val amount: String = "")

    private val _shown = MutableStateFlow<Shown?>(null)

    /** Null until it has been read. */
    val shown: StateFlow<Shown?> = _shown.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _result = MutableStateFlow<WatchAccountsResult?>(null)
    val result: StateFlow<WatchAccountsResult?> = _result.asStateFlow()

    /** The choice the date list opens with: the year of the wallet's stored creation time. */
    val storedCreationTimeSecs: Long? get() = runCatching { walletManager.storedCreationTimeSecs() }.getOrNull()

    fun refresh() {
        viewModelScope.launch { _shown.value = withContext(Dispatchers.IO) { readShown() } }
    }

    private fun readShown(): Shown {
        val row = try {
            val scope = ActiveWallet.scope(context)
            val synced = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE)
                .getBoolean("has_synced", false)
            watchAccountsRow(walletManager.wasRestored(), walletManager.watchedAccounts(), AccountScan.sendWait(context, scope), synced)
        } catch (e: Exception) {
            WatchAccountsRow.UNREADABLE
        }
        if (row != WatchAccountsRow.ON) return Shown(row)
        val amount = if (BalancePrivacyPrefs.isHidden(context)) {
            "•••• DGB"
        } else {
            formatSatToDgb(runCatching { NativeBridge.accountsBalance() }.getOrDefault(0L))
        }
        return Shown(row, amount)
    }

    /**
     * Run the flow once, after the PIN. In the process's own scope: once the rebuild has cleared the old
     * data the app must restart, also when this screen is left.
     */
    fun start(dateSecs: Long?) {
        if (_shown.value?.row?.canStart != true || !inFlight.compareAndSet(false, true)) return
        _running.value = true
        _result.value = null
        processScope.launch {
            try {
                val result = WatchAccountsFlow(
                    heightFor = walletManager::accountScanHeight,
                    add = walletManager::addWatchedAccounts,
                    rebuild = walletManager::rebuildForAccounts,
                    recorded = { AccountScan.state(context).let { it.watched to it.covered } },
                ).run(dateSecs)
                _result.value = result
                _shown.value = readShown()
                if (result == WatchAccountsResult.STARTED) {
                    withContext(Dispatchers.Main) { AppRestart.restart(context) }
                } else {
                    _running.value = false
                    // The rebuild may have stopped the sync before it gave up.
                    if (result == WatchAccountsResult.SCAN_PENDING) requestSyncResumeNearTip(context)
                }
            } finally {
                inFlight.set(false)
            }
        }
    }

    fun restartApp() = AppRestart.restart(context)

    private companion object {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val inFlight = AtomicBoolean(false)
    }
}
