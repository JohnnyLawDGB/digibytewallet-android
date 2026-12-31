package app.aroundtheblock.wallet.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.locale.LocaleController
import app.aroundtheblock.wallet.ui.wallets.shownName
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Another wallet the unlock screen can open instead of the one that does not. */
data class OtherWalletRow(val id: String, val testnet: Boolean, val name: String, val needsPhrase: Boolean)

/**
 * PIN-LAYER: the unlock screen's way out of a wallet that does not open, and the layering of every wallet
 * after a PIN opened one.
 */
@HiltViewModel
class UnlockWalletsViewModel @Inject constructor(
    private val wallets: PinLayerWallets,
    private val switcher: WalletSwitcher,
    private val lostPin: LostPinRecovery,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val _others = MutableStateFlow<List<OtherWalletRow>>(emptyList())
    val others: StateFlow<List<OtherWalletRow>> = _others.asStateFlow()

    /** Read only after a right PIN: the names of the wallets are not shown to someone without it. */
    fun readOthers() {
        viewModelScope.launch {
            _others.value = withContext(Dispatchers.IO) {
                val current = ActiveWallet.scope(appContext)
                val names = LocaleController.wrap(appContext)
                wallets.othersThan(current).map { o ->
                    // The legacy wallet serves both networks: it opens on the one selected now.
                    OtherWalletRow(o.entry.id, o.entry.testnet ?: current.testnet, shownName(o.entry) { n -> names.getString(R.string.wallet_default_name, n) }, o.needsPhrase)
                }
            }
        }
    }

    /** Restarts into [row]'s wallet; false when it could not be made the active one (nothing changed). */
    fun open(row: OtherWalletRow): Boolean = runCatching { switcher.open(row.id, row.testnet) }.getOrNull() == WalletSwitcher.Result.RESTARTING

    /** After a PIN opened the wallet: the others are layered now. Outlives the screen; never prompts. */
    fun layerEvery() {
        viewModelScope.launch { withContext(NonCancellable + Dispatchers.IO) { wallets.layerEvery() } }
    }

    /** The unlock screen is up: the PIN is asked for, so a phrase proven earlier no longer replaces it. */
    fun askingForThePin() = lostPin.forgetForgottenPinProof()
}
