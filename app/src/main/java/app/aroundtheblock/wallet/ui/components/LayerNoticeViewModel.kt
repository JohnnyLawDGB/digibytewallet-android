package app.aroundtheblock.wallet.ui.components

import android.content.Context
import androidx.lifecycle.ViewModel
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.FirstPinPolicy
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.ui.navigation.WALLET_ROUTE
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
 *  - [Shown.ENTER_PIN_OR_SEND], [Shown.ENTER_PIN_OR_NEW_WALLET]: the wallet was opened by fingerprint and the PIN has not been entered since the
 *    update. Asked at each such unlock, and "Not now" always goes on (owner, 2027-01-01).
 *  - [Shown.WALLET_NOT_ADDED], [Shown.WALLET_NOT_RESTORED]: an add was cut short by a lock or the end of the app,
 *    so no screen could say it. Before anything else, until it was read.
 *  - [Shown.NOTICE]: once per install, after the PIN that made the key. Until it is answered it is owed, so
 *    a stop before that shows it again (owner, 2026-12-31).
 */
@HiltViewModel
class LayerNoticeViewModel internal constructor(
    private val pinManager: PinManager,
    private val wallets: PinLayerWallets,
    /** Whether a wallet can be added here, and its phrase would be taken under "Forgot PIN?". */
    private val newWalletHelps: () -> Boolean,
    private val offerNewWallet: Boolean,
    /** The add the user has not been told was cut short, and that they now were. */
    private val interruptedAdd: () -> WalletOrigin?,
    private val interruptedAddTold: () -> Unit,
) : ViewModel() {

    @Inject constructor(
        pinManager: PinManager,
        wallets: PinLayerWallets,
        registry: WalletRegistry,
        @ApplicationContext appContext: Context,
    ) : this(
        pinManager, wallets,
        newWalletHelps = { newWalletHelps(registry, ActiveWallet.scope(appContext).testnet) },
        offerNewWallet = FirstPinPolicy.OFFER_NEW_WALLET && FirstPinPolicy.ADD_WALLET_BY_FINGERPRINT,
        interruptedAdd = registry::interruptedAdd,
        interruptedAddTold = { registry.interruptedAddTold() },
    )

    /** ENTER_PIN asks for the PIN and names a way for someone who no longer knows it. */
    enum class Shown { NOTHING, ENTER_PIN_OR_SEND, ENTER_PIN_OR_NEW_WALLET, NOTICE, WALLET_NOT_ADDED, WALLET_NOT_RESTORED }

    private val _shown = MutableStateFlow(Shown.NOTHING)
    val shown: StateFlow<Shown> = _shown.asStateFlow()

    /** "Not now" was said since the last unlock. */
    private var notNow = false

    suspend fun arrivedAt(route: String?, state: WalletState) {
        if (state !is WalletState.Unlocked) notNow = false
        _shown.value = if (state is WalletState.Unlocked && route == WALLET_ROUTE) owed() else Shown.NOTHING
    }

    private suspend fun owed(): Shown = withContext(Dispatchers.IO) {
        val notAdded = runCatching(interruptedAdd).getOrNull()
        when {
            notAdded == WalletOrigin.CREATED -> Shown.WALLET_NOT_ADDED
            notAdded == WalletOrigin.RESTORED -> Shown.WALLET_NOT_RESTORED
            pinManager.awaitingFirstPin() -> when {
                notNow -> Shown.NOTHING
                offerNewWallet && runCatching(newWalletHelps).getOrDefault(false) -> Shown.ENTER_PIN_OR_NEW_WALLET
                else -> Shown.ENTER_PIN_OR_SEND
            }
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

    /** The user read that the wallet was not added; what else is owed comes next. */
    suspend fun notAddedRead() {
        withContext(NonCancellable + Dispatchers.IO) { runCatching(interruptedAddTold) }
        _shown.value = owed()
    }

    /**
     * "View phrase" is no answer yet: the notice leaves the screen and comes back with the wallet screen, until the
     * phrase was really shown ([PinManager.layerNoticeAnswered], from the phrase screen) or [answered].
     */
    fun viewingPhrase() {
        _shown.value = Shown.NOTHING
    }

    /** "I have it". */
    fun answered() {
        _shown.value = Shown.NOTHING
        pinManager.layerNoticeAnswered()
    }
}

/**
 * A slot is free on this network, and "Forgot PIN?" would take the new wallet's phrase: a testnet one is
 * refused there while the phone holds a mainnet wallet.
 */
internal fun newWalletHelps(registry: WalletRegistry, testnet: Boolean): Boolean =
    registry.canReserve(testnet) && !(testnet && registry.list(false).isNotEmpty())
