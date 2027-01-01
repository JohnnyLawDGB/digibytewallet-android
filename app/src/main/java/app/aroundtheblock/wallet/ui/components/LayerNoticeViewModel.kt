package app.aroundtheblock.wallet.ui.components

import androidx.lifecycle.ViewModel
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.ui.navigation.WALLET_ROUTE
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * What PIN-LAYER tells an existing user, on the wallet screen of an unlocked wallet only:
 *
 *  - [Shown.ENTER_PIN]: the wallet was opened by fingerprint and the PIN has not been entered since the
 *    update. Asked at each such unlock, and "Not now" always goes on (owner, 2027-01-01).
 *  - [Shown.NOTICE]: once per install, after the PIN that made the key. Until it is answered it is owed, so
 *    a stop before that shows it again (owner, 2026-12-31).
 */
@HiltViewModel
class LayerNoticeViewModel @Inject constructor(
    private val pinManager: PinManager,
    private val wallets: PinLayerWallets,
) : ViewModel() {

    enum class Shown { NOTHING, ENTER_PIN, NOTICE }

    private val _shown = MutableStateFlow(Shown.NOTHING)
    val shown: StateFlow<Shown> = _shown.asStateFlow()

    /** "Not now" was said since the last unlock. */
    private var notNow = false

    suspend fun arrivedAt(route: String?, state: WalletState) {
        if (state !is WalletState.Unlocked) notNow = false
        _shown.value = if (state is WalletState.Unlocked && route == WALLET_ROUTE) owed() else Shown.NOTHING
    }

    private suspend fun owed(): Shown = withContext(Dispatchers.IO) {
        when {
            pinManager.awaitingFirstPin() -> if (notNow) Shown.NOTHING else Shown.ENTER_PIN
            pinManager.layerNoticeOwed() -> Shown.NOTICE
            else -> Shown.NOTHING
        }
    }

    fun notNow() {
        notNow = true
        _shown.value = Shown.NOTHING
    }

    /** The right PIN was entered on the prompt: every wallet is layered now, and the notice may be owed. */
    suspend fun pinEntered() {
        withContext(NonCancellable + Dispatchers.IO) { wallets.layerEvery() }
        _shown.value = owed()
    }

    fun answered() {
        _shown.value = Shown.NOTHING
        pinManager.layerNoticeAnswered()
    }
}
