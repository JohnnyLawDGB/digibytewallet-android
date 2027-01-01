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

/** Why the phrase screen asks for a wallet's phrase. */
enum class PhraseAsk {
    /** A wallet is stored and no PIN is (LOST-PIN-PHRASE-FIRST). */
    LOST_PIN,

    /** "Forgot PIN?": a PIN is stored; every entry counts as a PIN entry, and a new PIN follows. */
    FORGOT_PIN,

    /** The PIN is right and a wallet is sealed under another key: its phrase repairs it, the PIN stays. */
    REPAIR,
}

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

    /** What to say above the words, read off the main thread: it depends on what a new PIN will open. */
    suspend fun body(asks: PhraseAsk): Int = withContext(Dispatchers.IO) { phraseBody(asks, lostPin.beforeFirstPin()) }

    /** What to say of a key proven gone: it depends on whether another wallet is, or may be, on the phone. */
    suspend fun keyGone(): KeyGone = withContext(Dispatchers.IO) { KeyGone.of(proven = true, onlyWallet = lostPin.onlyOneWallet()) }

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
    fun submit(phrase: ByteArray, passphrase: ByteArray?, asks: PhraseAsk = PhraseAsk.LOST_PIN, deviceCredential: suspend () -> Boolean) {
        if (_state.value is State.Checking) {
            phrase.fill(0)
            passphrase?.fill(0)
            return
        }
        _state.value = State.Checking
        viewModelScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val onMain: suspend () -> Boolean = { withContext(Dispatchers.Main) { deviceCredential() } }
                    if (asks == PhraseAsk.REPAIR) return@withContext lostPin.repair(phrase, passphrase, onMain)
                    val scope = ActiveWallet.scope(appContext)
                    lostPin.prove(
                        mnemonic = phrase,
                        passphrase = passphrase,
                        activeHasWallet = walletManager.hasSavedWallet(),
                        activeId = scope.walletId,
                        activeTestnet = scope.testnet,
                        // The unlock path's own restore, unchanged, inside the restore-crash bracket. A
                        // wallet this process already holds (a forgotten PIN after a lock) is only shown.
                        openActive = {
                            if (walletManager.isWalletReady()) {
                                walletManager.unlockFromUi()
                                true
                            } else {
                                walletManager.restoreFromDisk(beforeNative = { BootGuard.beginRestore(appContext) })
                            }
                        },
                        forgotten = asks == PhraseAsk.FORGOT_PIN,
                        deviceCredential = onMain,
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
            val shown = if (outcome is LostPinOutcome.SwitchTo) {
                // The active wallet did not read; the one whose phrase matched is made active and the
                // app restarts into it. A new process asks for the phrase again: nothing carries over.
                // A switch that did not happen says so instead of ending in silence.
                afterSwitch(outcome, runCatching { switcher.switchTo(outcome.id) }.getOrNull())
            } else {
                outcome
            }
            _state.value = State.Done(shown)
        }
    }

    private companion object {
        const val TAG = "LostPinPhrase"
    }
}

/**
 * What the screen shows after a [LostPinOutcome.SwitchTo]: nothing while the app restarts into the
 * matched wallet; otherwise ([result] another answer, or null when the switch threw) the active
 * wallet could not be read and nothing changed.
 */
internal fun afterSwitch(outcome: LostPinOutcome.SwitchTo, result: WalletSwitcher.Result?): LostPinOutcome =
    if (result == WalletSwitcher.Result.RESTARTING) outcome else LostPinOutcome.ActiveUnreadable
