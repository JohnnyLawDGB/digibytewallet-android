package app.aroundtheblock.wallet.ui.onboarding

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.BootGuard
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.LogSafe
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.core.security.PinLayerLockedException
import app.aroundtheblock.wallet.core.security.PinLayerState
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.core.security.fingerprintMayUnlock
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.ui.components.PinCheck
import app.aroundtheblock.wallet.ui.locale.LocaleController
import app.aroundtheblock.wallet.ui.wallets.shownName
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
 * What the right PIN found: nothing wrong, a wallet that needs its own phrase, one that could not be read, or
 * one whose key went with the phone's screen lock, or was not found ([KeyGone]). [offersForgotPin]: "Forgot PIN?" may still be a way on.
 * It is not for a wallet that needs its own phrase (the PIN was right), nor for one whose key is gone: it
 * would take the phrase and could not open the wallet with it.
 */
enum class ClosedWallet(val offersForgotPin: Boolean) { NONE(true), NEEDS_PHRASE(false), UNREADABLE(true), KEY_GONE(false) }

/** What the unlock screen does with the answer to one credential. */
sealed interface UnlockStep {
    /** The wallet is open. */
    data object ToWallet : UnlockStep

    /** Show [text]; [closed] says which ways out to offer with it. */
    data class Say(@StringRes val text: Int, val closed: ClosedWallet = ClosedWallet.NONE) : UnlockStep

    data class AttemptsLeft(val left: Int) : UnlockStep

    /** A cooldown runs until [until] (wall-clock epoch-ms). */
    data class CountDown(val until: Long) : UnlockStep

    /** Wipe-after-N tripped: the wipe PinManager wrote down as owed is run now. */
    data object RunOwedWipe : UnlockStep
}

/**
 * The unlock screen's decisions: what each credential opens, what each answer of the PIN and its key step
 * means, and the ways out of a wallet that does not open (PIN-LAYER). The screen only shows them.
 */
@HiltViewModel
class UnlockWalletsViewModel internal constructor(
    private val pinManager: PinManager,
    private val walletManager: WalletManager,
    private val wallets: PinLayerWallets,
    private val switcher: WalletSwitcher,
    private val lostPin: LostPinRecovery,
    /** The wallet in use, from its record. */
    private val restore: () -> Boolean,
    private val current: () -> WalletScope,
    private val defaultName: (Int) -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    @Inject constructor(
        pinManager: PinManager,
        walletManager: WalletManager,
        wallets: PinLayerWallets,
        switcher: WalletSwitcher,
        lostPin: LostPinRecovery,
        @ApplicationContext appContext: Context,
    ) : this(
        pinManager, walletManager, wallets, switcher, lostPin,
        // Restore-crash bracket: BootGuard lives in the app module and restoreFromDisk in core, so the arming
        // is handed over and runs at the start of the restore's risky native window. It is committed before
        // the risky call, so a crash there is seen by BootGuard at the next launch.
        restore = { walletManager.restoreFromDisk(beforeNative = { BootGuard.beginRestore(appContext) }) },
        current = { ActiveWallet.scope(appContext) },
        defaultName = { n -> LocaleController.wrap(appContext).getString(R.string.wallet_default_name, n) },
    )

    /**
     * A PIN typed on the keypad, checked off the main thread. [deviceLock] raises the device-lock prompt
     * and answers whether it was confirmed; [wipeUnfinished]: this screen stood down from a wipe that
     * could not be finished.
     */
    suspend fun enterPin(pin: String, wipeUnfinished: Boolean = false, deviceLock: suspend () -> Boolean): UnlockStep =
        when (val answer = PinCheck.verifyPin(pinManager, pin)) {
            // KeyLost: the PIN is right and the wallets' key is proven gone. A wallet that is not sealed
            // under it still opens; one that is says it needs its phrase.
            PinVerifyResult.Success, PinVerifyResult.KeyLost -> openWallet(byFingerprint = false, wipeUnfinished, deviceLock)
            // Right PIN, and the phone could not open the key now. Nothing was unlocked or lost: try
            // again, never "restore from your phrase".
            PinVerifyResult.KeyNotReady -> UnlockStep.Say(R.string.pin_key_not_ready)
            // Not checked: no attempt was used and no countdown started.
            PinVerifyResult.Unavailable -> UnlockStep.Say(R.string.pin_check_unavailable)
            is PinVerifyResult.Wrong -> answer.lockedUntil?.let { UnlockStep.CountDown(it) }
                ?: UnlockStep.AttemptsLeft((PinManager.FREE_ATTEMPTS + 1) - answer.failCount)
            is PinVerifyResult.LockedOut -> UnlockStep.CountDown(answer.until)
            PinVerifyResult.ShouldWipe -> UnlockStep.RunOwedWipe
        }

    /** A fingerprint whose prompt succeeded. [mayAct] is asked again: a cooldown may have started under it. */
    suspend fun fingerprintAccepted(deviceHasFingerprint: Boolean, wipeUnfinished: Boolean = false, deviceLock: suspend () -> Boolean): UnlockStep? =
        if (mayAct(deviceHasFingerprint)) openWallet(byFingerprint = true, wipeUnfinished, deviceLock) else null

    /**
     * PIN-LAYER: a fingerprint lifts the lock over a wallet this process already opened, when the user has
     * it on and no wrong-PIN cooldown runs. Until the PIN is first entered after the update from 4.1.6 it
     * also opens a wallet whose record is still plain, as it did there ([fingerprintMayUnlock]).
     */
    fun mayAct(deviceHasFingerprint: Boolean): Boolean =
        deviceHasFingerprint && fingerprintMayUnlock(
            seedOpenInProcess = walletManager.isWalletReady(), allowedNow = pinManager.fingerprintAllowed(),
            awaitingFirstPin = pinManager.awaitingFirstPin(), recordPlain = walletManager.pinLayerState() == PinLayerState.NOT_LAYERED,
        )

    /**
     * Opens the wallet in use, off the main thread: the restore can block on the native peer-manager lock.
     * A seed key outside its device-lock window asks [deviceLock] once and tries once more
     * (docs/specs/keystore-auth-binding.md). Cancellation passes through; the next credential finds the
     * wallet loaded. The wrong-entry counts are [PinManager]'s: the right
     * PIN clears them, and a fingerprint only before the PIN was first entered since the update.
     */
    private suspend fun openWallet(byFingerprint: Boolean, wipeUnfinished: Boolean, deviceLock: suspend () -> Boolean, again: Boolean = false): UnlockStep {
        try {
            var pinFirst = false
            val opened = withContext(io) {
                when {
                    // No wallet is stored on this device, so a credential opens nothing, even when this
                    // process still holds the one a wipe that could not be verified took off it.
                    !walletManager.hasSavedWallet() -> false
                    walletManager.isWalletReady() -> { walletManager.unlockFromUi(); true }
                    // From disk only under the rule, asked here again: the open wallet may have gone since.
                    byFingerprint && !mayAct(deviceHasFingerprint = true) -> { pinFirst = true; false }
                    else -> restore()
                }
            }
            return when {
                opened -> {
                    // One data key serves every wallet: the ones still sealed without it are layered now.
                    if (byFingerprint) pinManager.fingerprintOpenedWallet() else layerEvery()
                    UnlockStep.ToWallet
                }
                pinFirst -> UnlockStep.Say(R.string.unlock_subtitle)
                wipeUnfinished -> UnlockStep.Say(R.string.wipe_incomplete)
                // The credential was right and the wallet still did not load: say so and keep the screen,
                // with the other wallets as a way out.
                else -> closed(R.string.unlock_err_failed, ClosedWallet.UNREADABLE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KeystoreUserAuthRequiredException) {
            if (!again && deviceLock()) return openWallet(byFingerprint, wipeUnfinished, deviceLock, again = true)
            return UnlockStep.Say(R.string.unlock_err_failed)
        } catch (e: KeystoreKeyInvalidatedException) {
            // The device lock was removed and the bound key with it: only the written phrase is left, and
            // where to use it depends on whether another wallet may still open.
            runCatching { Log.e(TAG, "wallet key permanently invalidated", e) }
            return UnlockStep.Say(KeyGone.of(e.proven, onlyWallet = readOthers() == false).text, ClosedWallet.KEY_GONE)
        } catch (e: PinLayerLockedException) {
            // The PIN was right and its key step finished, and this record is still closed: it is sealed
            // under another key, or the key is proven lost. Only its phrase brings it back. A step that
            // failed never gets here.
            runCatching { Log.w(TAG, "PIN-LAYER: this wallet record does not open with the PIN key held") }
            return closed(R.string.unlock_pin_layer_locked, ClosedWallet.NEEDS_PHRASE)
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "unlock failed: ${LogSafe.text(t.message)}", t) }
            return UnlockStep.Say(R.string.unlock_err_failed)
        }
    }

    private suspend fun closed(@StringRes text: Int, closed: ClosedWallet): UnlockStep {
        readOthers()
        return UnlockStep.Say(text, closed)
    }

    private val _others = MutableStateFlow<List<OtherWalletRow>>(emptyList())
    val others: StateFlow<List<OtherWalletRow>> = _others.asStateFlow()

    /**
     * Read only after a credential that opens the wallet: the names of the wallets are not shown to someone
     * without one. Whether there is any, or null for a list that could not be read: then none is offered.
     */
    private suspend fun readOthers(): Boolean? {
        val read = withContext(io) {
            try {
                val here = current()
                // The legacy wallet serves both networks: it opens on the one selected now.
                wallets.othersThan(here).map { o ->
                    OtherWalletRow(o.entry.id, o.entry.testnet ?: here.testnet, shownName(o.entry, defaultName), o.needsPhrase)
                }
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "the other wallets could not be read: ${e.javaClass.simpleName}") }
                null
            }
        }
        _others.value = read.orEmpty()
        return read?.isNotEmpty()
    }

    /** Restarts into [row]'s wallet; false when it could not be made the active one (nothing changed). */
    fun open(row: OtherWalletRow): Boolean = runCatching { switcher.open(row.id, row.testnet) }.getOrNull() == WalletSwitcher.Result.RESTARTING

    /** Outlives the screen, which the open wallet replaces; never prompts. */
    private fun layerEvery() {
        viewModelScope.launch { withContext(NonCancellable + io) { wallets.layerEvery() } }
    }

    /** The unlock screen is up: the PIN is asked for, so a phrase proven earlier no longer replaces it. */
    fun askingForThePin() = lostPin.forgetForgottenPinProof()

    private companion object {
        const val TAG = "UnlockWallets"
    }
}
