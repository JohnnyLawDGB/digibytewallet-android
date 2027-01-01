package app.aroundtheblock.wallet.ui.components

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.core.LogSafe
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.core.send.SendAdmission
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.locale.LocaleController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

private const val TAG = "SpendAuth"

/** Which credential a value-moving / identity action must present before it runs. */
enum class AuthMethod { BIOMETRIC, PIN, DENY }

/**
 * Pure policy behind [SpendAuth.authorize].
 *
 * DENY whenever there is no PIN: a biometric alone has nothing to fall through to when the
 * user taps "Use PIN", and a wallet screen without a PIN is not a reachable state after
 * onboarding — so it is treated as the anomaly it is rather than as "nothing to check".
 */
fun authMethodFor(biometricAvailable: Boolean, hasPin: Boolean): AuthMethod = when {
    !hasPin -> AuthMethod.DENY
    biometricAvailable -> AuthMethod.BIOMETRIC
    else -> AuthMethod.PIN
}

/**
 * Pure policy behind [SpendAuth.authorizeSpend]: the prompt is reached only when [mayStart] says so.
 * A question that cannot be answered is a refusal.
 */
fun spendAllowedBeforePrompt(mayStart: () -> Boolean): Boolean = try {
    mayStart()
} catch (e: Exception) {
    false
}

/**
 * TX-QUEUE PR 8: whether a cancel's prompt may open: no account scan owed, and a wallet whose history is complete. The
 * gate may wait on a send (the one being cancelled); it must not be unknown or rebuilding.
 */
fun cancelAllowedBeforePrompt(accountScanAllows: Boolean, gate: SendGate.State): Boolean =
    accountScanAllows && (gate is SendGate.State.Open || gate is SendGate.State.Waiting)

/** Why [cancelAllowedBeforePrompt] refused. */
fun cancelRefusal(accountScanAllows: Boolean): SendAdmission.Answer =
    if (accountScanAllows) SendAdmission.Answer.HistoryIncomplete else SendAdmission.Answer.AccountScan

/**
 * The prompt's negative button reads "Use PIN" (BiometricAuth), and a swipe-away is the
 * same intent on devices that surface it as USER_CANCELED. A sensor that cannot serve —
 * locked out after failed attempts (canAuthenticate() still reports SUCCESS during a
 * lockout, so the prompt opens and fails at once), no enrolment, hardware missing or busy,
 * timed out — also falls through: the in-app PIN is a strictly in-app credential, so
 * reaching it costs nothing, and without this a locked-out user could not send at all.
 * ERROR_CANCELED is the OS abandoning the prompt (screen off, backgrounded): the action is
 * being abandoned, not re-credentialed, so it and every unclassified failure deny.
 */
fun biometricErrorFallsThroughToPin(errorCode: Int): Boolean = when (errorCode) {
    BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_USER_CANCELED,
    BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
    BiometricPrompt.ERROR_NO_BIOMETRICS, BiometricPrompt.ERROR_HW_UNAVAILABLE,
    BiometricPrompt.ERROR_HW_NOT_PRESENT, BiometricPrompt.ERROR_TIMEOUT -> true
    else -> false
}

/**
 * Resolved with hiltViewModel() from inside [rememberSpendAuth] so screens get the gate
 * without PinManager being threaded through AppNavigation.
 */
/**
 * The ONE message every wipe entry point shows when a wipe could not be verified (Settings, the
 * spend dialog, the launch backstop; the unlock screen shows the same string in its own error
 * line). A toast, because the screen that started the wipe is replaced by the unlock or the
 * onboarding route while it runs, so nothing of it is left to draw on. Resolved through
 * [LocaleController] so an application context still reads the language chosen in the app.
 */
fun showWipeIncompleteNotice(context: Context) = showAfterWipeNotice(context, R.string.wipe_incomplete)

/** [text] as a toast, by the same way. */
fun showAfterWipeNotice(context: Context, @androidx.annotation.StringRes text: Int) {
    val localized = LocaleController.wrap(context.applicationContext)
    Handler(Looper.getMainLooper()).post {
        runCatching { Toast.makeText(localized, text, Toast.LENGTH_LONG).show() }
    }
}

@HiltViewModel
class AuthGateViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val pinManager: PinManager,
    private val walletManager: WalletManager,
    val biometricAuth: BiometricAuth,
) : ViewModel() {

    fun hasPin(): Boolean = try { pinManager.hasPin() } catch (e: Exception) {
        Log.e(TAG, "hasPin() failed: ${LogSafe.text(e.message)}")
        false
    }

    /** Off the main thread; run inside [pinCheck], one at a time. */
    suspend fun verifyPin(pin: String): PinVerifyResult = PinCheck.verifyPin(pinManager, pin)

    /** In this ViewModel's scope: a check whose dialog is closed under it still counts, and still wipes. */
    val pinCheck = SinglePinCheck(viewModelScope)

    /** #217 and the owner's 2026-12-31 answer: turned on, and no wrong-PIN cooldown running ([PinManager.fingerprintAllowed]). */
    fun fingerprintAllowed(): Boolean = pinManager.fingerprintAllowed()

    /**
     * Whether a spend-class action may start for the active wallet now: not while an account scan is
     * owed ([AccountScan.sendAllowed], NATIVE-FOREIGN-FAMILIES), and not while the wallet's send gate holds
     * it back (TX-QUEUE, [SendAdmission]): before the history is complete, and, for a spend of this
     * wallet's coins, while the last send has fewer than 3 confirmations. Asked before any credential prompt.
     */
    fun spendMayStart(spendsWalletCoins: Boolean = true, fromRequest: app.aroundtheblock.wallet.core.send.WaitingSend.Id? = null): Boolean =
        admission(spendsWalletCoins, fromRequest) is SendAdmission.Answer.Start

    /** PR 6 (D4): while a send is waiting, nothing starts but that request's own review ([fromRequest]). A store that
     *  cannot be read here lets the question pass to the send order, which refuses on it ([WaitingSendStore.allows]).
     *  [fromRequest] is the identity of the request reviewed: its own review only if it is the request held now. */
    private fun admission(spendsWalletCoins: Boolean, fromRequest: app.aroundtheblock.wallet.core.send.WaitingSend.Id? = null): SendAdmission.Answer {
        val waiting = runCatching { app.aroundtheblock.wallet.service.WaitingSendWatch.store(appContext).read().request }.getOrNull()
        return SendAdmission.answer(
            AccountScan.sendAllowed(appContext), SendGate.read(), spendsWalletCoins,
            waiting = waiting,
            ownRequest = app.aroundtheblock.wallet.core.send.WaitingSends.ownReview(fromRequest, waiting),
        )
    }

    /** What the user must read before this send's prompt ([SendNotices]). */
    suspend fun sendNotices(): List<SendNotice> = withContext(Dispatchers.IO) {
        SendNotices.read(appContext, ActiveWallet.scope(appContext)).filter { it.beforeSend }
    }

    /** The user understood [notices]: this send goes on. A write that does not land only means one is shown again. */
    suspend fun understoodSendNotices(notices: List<SendNotice>) {
        withContext(Dispatchers.IO) { SendNotices.understood(appContext, ActiveWallet.scope(appContext), notices) }
    }

    /** Says why a spend did not start: the account scan's own reason, the send gate's, or the send screen's wait wording. */
    fun showSpendWaits(spendsWalletCoins: Boolean = true, fromRequest: app.aroundtheblock.wallet.core.send.WaitingSend.Id? = null) {
        val localized = LocaleController.wrap(appContext)
        val text = sendWaitMessage(localized, admission(spendsWalletCoins, fromRequest), AccountScan.sendWait(appContext))
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(localized, text, Toast.LENGTH_LONG).show() }
        }
    }

    /** Says why a cancel did not start: the account scan or the history. Never "one is waiting": a waiting send does not
     *  hold a cancel back, and removing it would not help. */
    fun showCancelWaits() {
        val localized = LocaleController.wrap(appContext)
        val text = sendWaitMessage(localized, cancelRefusal(AccountScan.sendAllowed(appContext)), AccountScan.sendWait(appContext))
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(localized, text, Toast.LENGTH_LONG).show() }
        }
    }

    /**
     * TX-QUEUE PR 8: whether a cancel may be asked for now. Not by the send gate, which is closed on the very send a
     * cancel replaces (D6: it starts no new send): only while the history is complete and no account scan is owed. The
     * core asks the same itself (BR_CANCEL_HISTORY_INCOMPLETE).
     */
    fun cancelMayStart(): Boolean = cancelAllowedBeforePrompt(AccountScan.sendAllowed(appContext), SendGate.read())

    /**
     * Wipe-after-N tripped inside a spend dialog. Same sequence as UnlockScreen: PinManager
     * has already persisted pin_wipe_pending, so a kill mid-way is completed by the
     * MainActivity backstop. NonCancellable because the wipe flips the wallet state,
     * AppNavigation then pops this screen (and its ViewModel scope) — the sequence must still
     * run to its end.
     *
     * The PIN store is released by [WalletManager.wipeThenReleasePin], only after a verified
     * wipe. When the wipe could not remove the seed the PIN, its counters and the owed wipe all
     * stay: the wallet is Locked again, AppNavigation routes to the unlock screen, and that
     * screen keeps retrying the wipe instead of taking a PIN. Once the wipe has removed the seed it
     * does not come back: [app.aroundtheblock.wallet.FreshStartAfterWipe] ends this process and starts a fresh one
     * on onboarding, which finishes and reports whatever the wipe left undone.
     */
    fun wipeWallet() {
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                val incomplete = app.aroundtheblock.wallet.FreshStartAfterWipe.afterWipe(appContext, walletManager.wipeThenReleasePin(pinManager))
                if (incomplete) showWipeIncompleteNotice(appContext)
            }
        }
    }
}

/**
 * The second gate on every action that moves value or signs an identity: DGB / DigiDollar /
 * DigiAsset send, the funds sweep, Digi-ID approve, Hub quick-login, own-node pairing.
 *
 * Biometric first when the device has a STRONG credential; its "Use PIN" button (or a
 * cancel) falls through to the in-app [PinVerifyDialog]. Without biometrics the PIN dialog
 * is the gate. There is no third branch: before this existed, "no biometric" meant the
 * action simply ran.
 *
 * Usage: `val spendAuth = rememberSpendAuth()`, place `spendAuth.Dialogs()` in the screen's
 * tree, then `if (spendAuth.authorize(activity, title, subtitle)) doIt() else cancel()`.
 */
class SpendAuth internal constructor(private val vm: AuthGateViewModel) {

    private class PinRequest(val subtitle: String) {
        val outcome = CompletableDeferred<Boolean>()
    }

    private var pending by mutableStateOf<PinRequest?>(null)

    internal val noticeStep = SendNoticeStep()

    /**
     * [authorize] for an action that spends: a DGB, DigiDollar or DigiAsset send, the sweep, a
     * recovery move. The ONE entry every spend-class action passes before its credential prompt, and
     * where a wallet whose history is not complete is refused ([AuthGateViewModel.spendMayStart]):
     * no prompt is shown, the answer is false, and the caller does what it does for a declined
     * prompt, so nothing is signed. Identity actions (Digi-ID, Hub sign-in, node pairing) spend
     * nothing and keep calling [authorize]. Must be called on Main.
     */
    suspend fun authorizeSpend(
        activity: FragmentActivity?,
        title: String,
        subtitle: String,
        spendsWalletCoins: Boolean = true,
        /** PR 6: the identity of the waiting request this review is of: the one send D4 lets through. */
        fromRequest: app.aroundtheblock.wallet.core.send.WaitingSend.Id? = null,
    ): Boolean {
        if (!spendAllowedBeforePrompt { vm.spendMayStart(spendsWalletCoins, fromRequest) }) {
            Log.w(TAG, "spend action refused before the prompt: the wallet's history is not complete, a send is confirming, or one is waiting")
            vm.showSpendWaits(spendsWalletCoins, fromRequest)
            return false
        }
        // TX-QUEUE PR 5 (design 5.7): the payee may already have been paid. Read now, acknowledged before the prompt.
        if (!noticeStep.pass(vm::sendNotices, vm::understoodSendNotices)) return false
        return authorize(activity, title, subtitle)
    }

    /** True only when the user presented a valid credential. Must be called on Main. */
    suspend fun authorize(activity: FragmentActivity?, title: String, subtitle: String): Boolean {
        val biometricAvailable = activity != null && vm.biometricAuth.canAuthenticate(activity) && vm.fingerprintAllowed()
        return when (authMethodFor(biometricAvailable, vm.hasPin())) {
            AuthMethod.DENY -> {
                Log.w(TAG, "spend action denied: no PIN set on a wallet screen")
                false
            }
            AuthMethod.BIOMETRIC -> when (val r = vm.biometricAuth.authenticate(activity!!, title, subtitle)) {
                // Asked again: a cooldown may have started under the prompt.
                is BiometricResult.Success -> vm.fingerprintAllowed() || awaitPin(subtitle)
                is BiometricResult.Error ->
                    if (biometricErrorFallsThroughToPin(r.errorCode)) awaitPin(subtitle) else false
            }
            AuthMethod.PIN -> awaitPin(subtitle)
        }
    }

    /**
     * The in-app PIN alone, never a biometric: for the setup flow that starts while a wallet and
     * its PIN are stored, which must take that PIN before it goes on (INT-2026-11-19-B). The same
     * dialog as [authorize] falls through to, so a wrong PIN here counts, cools down and wipes
     * exactly as anywhere else. False with no PIN to ask for. Must be called on Main.
     */
    suspend fun authorizeWithPin(subtitle: String): Boolean {
        if (!vm.hasPin()) {
            Log.w(TAG, "PIN entry denied: no PIN is stored or the PIN store cannot be read")
            return false
        }
        return awaitPin(subtitle)
    }

    /**
     * TX-QUEUE PR 8 (design 6.4): the prompt of "Cancel this send". A cancel is a spend: the PIN or biometric at that
     * moment, through [authorize]. It is not refused by the send gate (the gate waits on the send being cancelled), only
     * while the history is not complete or an account scan is owed ([AuthGateViewModel.cancelMayStart]). No notices: a
     * cancel pays this wallet. Must be called on Main.
     */
    suspend fun authorizeCancel(activity: FragmentActivity?, title: String, subtitle: String): Boolean {
        if (!spendAllowedBeforePrompt { vm.cancelMayStart() }) {
            vm.showCancelWaits()
            return false
        }
        return authorize(activity, title, subtitle)
    }

    /**
     * The prompt of a setup flow: [authorizeWithPin], or [authorize] when not [pinOnly]: adding a wallet before
     * the PIN was ever entered since the update ([app.aroundtheblock.wallet.core.wallets.AddWalletGate]).
     */
    suspend fun authorizeSetup(pinOnly: Boolean, activity: FragmentActivity?, title: String, subtitle: String): Boolean =
        if (pinOnly) authorizeWithPin(subtitle) else authorize(activity, title, subtitle)

    /**
     * Whether [authorizeWithPin] has a PIN to ask for. False with none stored and with a PIN store
     * that cannot be read: its caller tells "refused" from "could not be asked".
     */
    fun pinCanBeAsked(): Boolean = vm.hasPin()

    private suspend fun awaitPin(subtitle: String): Boolean {
        // A second request while one dialog is open (double-tap) resolves the first as denied
        // rather than leaving two callers waiting on one keypad.
        pending?.outcome?.complete(false)
        val req = PinRequest(subtitle)
        pending = req
        try {
            return req.outcome.await()
        } finally {
            if (pending === req) pending = null
        }
    }

    /** Hosts the notices and the PIN dialog; the screen places this once anywhere in its composition. */
    @Composable
    fun Dialogs() {
        noticeStep.pending?.let { SendNoticesDialog(it) }
        val req = pending ?: return
        var input by remember(req) { mutableStateOf("") }
        var error by remember(req) { mutableStateOf<String?>(null) }
        val resources = LocalContext.current.resources
        val incorrectPinMsg = stringResource(R.string.sec_incorrect_pin)

        PinVerifyDialog(
            title = stringResource(R.string.unlock_title),
            subtitle = req.subtitle,
            pinInput = input,
            pinError = error,
            onDigit = { d ->
                if (!vm.pinCheck.running && input.length < PIN_VERIFY_LENGTH) {
                    input += d
                    error = null
                    if (input.length == PIN_VERIFY_LENGTH) {
                        val entered = input
                        vm.pinCheck.launch {
                            input = ""
                            when (val r = vm.verifyPin(entered)) {
                                // The wallet is open; whether another one's key is lost changes nothing here.
                                is PinVerifyResult.Success, is PinVerifyResult.KeyLost -> req.outcome.complete(true)
                                // Right PIN, but its key step failed: never taken for a yes.
                                is PinVerifyResult.KeyNotReady -> error = resources.getString(R.string.pin_key_not_ready)
                                // Not checked, so nothing was counted: say so and keep the keypad open.
                                is PinVerifyResult.Unavailable -> error = resources.getString(R.string.pin_check_unavailable)
                                is PinVerifyResult.Wrong -> error = r.lockedUntil
                                    ?.let { pinLockedCountdownMessage(resources, it) } ?: incorrectPinMsg
                                is PinVerifyResult.LockedOut -> error = pinLockedCountdownMessage(resources, r.until)
                                is PinVerifyResult.ShouldWipe -> {
                                    req.outcome.complete(false)
                                    vm.wipeWallet()
                                }
                            }
                        }
                    }
                }
            },
            onBackspace = { if (input.isNotEmpty()) input = input.dropLast(1) },
            onDismiss = { req.outcome.complete(false) }
        )
    }
}

@Composable
fun rememberSpendAuth(vm: AuthGateViewModel = hiltViewModel()): SpendAuth = remember(vm) { SpendAuth(vm) }
