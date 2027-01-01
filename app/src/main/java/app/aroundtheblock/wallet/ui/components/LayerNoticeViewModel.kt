package app.aroundtheblock.wallet.ui.components

import androidx.lifecycle.ViewModel
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.ui.navigation.WALLET_ROUTE
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * PIN-LAYER (owner, 2026-12-31): told once per install, after the unlock that made the key, on the wallet
 * screen only. Until it is answered it is owed, so a stop before that shows it again.
 */
@HiltViewModel
class LayerNoticeViewModel @Inject constructor(private val pinManager: PinManager) : ViewModel() {
    private val _shown = MutableStateFlow(false)
    val shown: StateFlow<Boolean> = _shown.asStateFlow()

    suspend fun arrivedAt(route: String?, state: WalletState) {
        _shown.value = state is WalletState.Unlocked && route == WALLET_ROUTE &&
            withContext(Dispatchers.IO) { pinManager.layerNoticeOwed() }
    }

    fun answered() {
        _shown.value = false
        pinManager.layerNoticeAnswered()
    }
}
