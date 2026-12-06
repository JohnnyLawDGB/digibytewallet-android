package app.aroundtheblock.wallet.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.BootGuard
import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * LOST-PIN-PHRASE-FIRST: the phrase screen's work, off the main thread. Holds nothing typed: the
 * screen hands over one byte array for the words and one for the passphrase, and both are zeroed
 * here when the check ends, whatever its outcome. No state of it is saved; a new process asks again.
 */
@HiltViewModel
class LostPinPhraseViewModel @Inject constructor(
    private val lostPin: LostPinRecovery,
    private val walletManager: WalletManager,
    private val switcher: WalletSwitcher,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    sealed class State {
        object Idle : State()
        object Checking : State()
        data class Done(val outcome: LostPinOutcome) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** The screen has acted on an outcome (navigated, or shown its line and the user typed again). */
    fun consumed() {
        if (_state.value is State.Done) _state.value = State.Idle
    }

    /**
     * Checks [phrase] + [passphrase] (NFKD UTF-8, or null) and, on a match, opens the wallet. Takes
     * ownership of both arrays and zeroes them. [deviceCredential] raises the system's device-lock
     * prompt (on the main thread) and answers whether the user confirmed it.
     */
    fun submit(phrase: ByteArray, passphrase: ByteArray?, deviceCredential: suspend () -> Boolean) {
        if (_state.value is State.Checking) {
            phrase.fill(0)
            passphrase?.fill(0)
            return
        }
        _state.value = State.Checking
        viewModelScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val scope = ActiveWallet.scope(appContext)
                    lostPin.prove(
                        mnemonic = phrase,
                        passphrase = passphrase,
                        activeHasWallet = walletManager.hasSavedWallet(),
                        activeId = scope.walletId,
                        activeTestnet = scope.testnet,
                        // The unlock path's own restore, unchanged, inside the restore-crash bracket.
                        openActive = { walletManager.restoreFromDisk(beforeNative = { BootGuard.beginRestore(appContext) }) },
                        deviceCredential = { withContext(Dispatchers.Main) { deviceCredential() } },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { android.util.Log.w(TAG, "lost-PIN check failed: ${t.javaClass.simpleName}") }
                LostPinOutcome.Unchecked
            } finally {
                phrase.fill(0)
                passphrase?.fill(0)
            }
            if (outcome is LostPinOutcome.SwitchTo) {
                // The active wallet did not read; the one whose phrase matched is made active and the
                // app restarts into it. A new process asks for the phrase again: nothing carries over.
                runCatching { switcher.switchTo(outcome.id) }
            }
            _state.value = State.Done(outcome)
        }
    }

    private companion object {
        const val TAG = "LostPinPhrase"
    }
}
