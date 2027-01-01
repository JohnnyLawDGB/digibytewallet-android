package app.aroundtheblock.wallet.ui.onboarding

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backspace
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.ui.components.SecureWindow
import app.aroundtheblock.wallet.ui.navigation.WALLET_PHRASE_DONE_KEY
import app.aroundtheblock.wallet.ui.navigation.walletPhraseRoute
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UNLOCK_PIN_LENGTH = 6

/**
 * How many times this screen retries an owed wipe before it stops holding itself for it. A wipe
 * that will not complete must not be a screen that never opens: at the bound the screen either
 * offers onboarding, when no wallet record is left on the device, or takes the PIN again over the
 * wallet that is still there. The wipe stays owed either way — the launch backstop and each later
 * entry to this screen retry it — so the bound costs a retry, not the wipe.
 */
private const val OWED_WIPE_HOLD_ATTEMPTS = 3

/** Format a remaining-lockout duration (ms) as M:SS for the countdown. */
private fun formatLockCountdown(remainingMs: Long): String {
    val totalSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(0L) // round up
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

/**
 * The unlock screen's countdown, on the monotonic clock. PinManager says when a cooldown ends as a
 * wall-clock epoch-ms; [endOnMonotonicClock] turns that into an end on `SystemClock.elapsedRealtime()`
 * once, as it arrives, and from then on the screen reads only the monotonic clock: changing the date can
 * neither bring the keypad back before the cooldown is over nor keep it disabled after.
 */
internal object LockCountdown {
    /** Where a cooldown that ends at wall-clock [untilWallMs] ends on the monotonic clock, from both clocks
     *  read now; 0 when there is none or it has already ended. */
    fun endOnMonotonicClock(untilWallMs: Long, nowWallMs: Long, nowElapsedMs: Long): Long =
        if (untilWallMs > nowWallMs) nowElapsedMs + (untilWallMs - nowWallMs) else 0L

    /** The time left at [nowElapsedMs] of a countdown that ends at [endElapsedMs]; 0 once it has ended. */
    fun leftMs(endElapsedMs: Long, nowElapsedMs: Long): Long = (endElapsedMs - nowElapsedMs).coerceAtLeast(0L)
}

@Composable
fun UnlockScreen(
    navController: NavController,
    pinManager: PinManager,
    biometricAuth: BiometricAuth,
    walletManager: WalletManager,
    unlockWallets: UnlockWalletsViewModel = hiltViewModel(),
) {
    // The PIN keypad stays out of screenshots and the task-switcher snapshot (counted holder).
    SecureWindow()
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()

    // Hoisted: these are assigned inside event lambdas, which are not composable.
    val repairedMsg = stringResource(R.string.wallet_phrase_done)
    val wipingMsg = stringResource(R.string.unlock_wiping)
    val wipeIncompleteMsg = stringResource(R.string.wipe_incomplete)
    val attemptsLeftFmt = stringResource(R.string.unlock_attempts_left)
    var currentInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    // Said in a neutral colour: a wallet's phrase was just accepted.
    var infoMessage by remember { mutableStateOf<String?>(null) }
    // PIN-LAYER: the right PIN did not open the wallet in use. NEEDS_PHRASE offers its phrase; both offer
    // the other wallets, so a wallet that does not open can always be left again.
    var closedWallet by remember { mutableStateOf(ClosedWallet.NONE) }
    val otherWallets by unlockWallets.others.collectAsStateWithLifecycle()
    // Persisted PIN rate-limit (PinManager). lockEndsAt is where the running cooldown ends on the
    // monotonic clock (0 = not locked), converted once from the wall-clock end PinManager reports
    // (LockCountdown); nowTick, on the same clock, drives the live M:SS countdown, so a date change
    // neither ends the countdown early nor holds the keypad. Both survive a process restart because
    // PinManager persists the lockout in dgb_pin_store — currentLockout() rehydrates it on enter (below).
    var lockEndsAt by remember { mutableStateOf(0L) }
    var nowTick by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    val isLocked = LockCountdown.leftMs(lockEndsAt, nowTick) > 0L

    /** Counts down to a cooldown PinManager says ends at wall-clock [untilWallMs]. */
    fun countDownTo(untilWallMs: Long) {
        nowTick = SystemClock.elapsedRealtime()
        lockEndsAt = LockCountdown.endOnMonotonicClock(untilWallMs, System.currentTimeMillis(), nowTick)
    }
    // True while unlockFromUi()/restoreFromDisk() are running in the background.
    // restoreFromDisk() calls NativeBridge.stopSync(), which takes the native
    // peer-manager lock (PEER_GUARD) — the keepalive sweep can hold that lock for
    // up to ~K×10s pinging half-dead sockets, so this work must run off the main
    // thread (this was the ANR trace's attemptUnlock → unlockFromUi/restoreFromDisk
    // → stopSync path). The keypad/biometric button are disabled and a brief
    // "Unlocking…" indicator is shown while this is in flight.
    var isUnlocking by remember { mutableStateOf(false) }
    // Whether a fingerprint may act is the ViewModel's rule (UnlockWalletsViewModel.mayAct).
    val deviceHasFingerprint = remember { activity?.let { biometricAuth.canAuthenticate(it) } ?: false }
    val biometricAvailable = remember(isLocked) { unlockWallets.mayAct(deviceHasFingerprint) }
    // True while an owed wipe is running, so a second entry cannot start another beside it.
    var isWiping by remember { mutableStateOf(false) }
    // Attempts this screen has made at an owed wipe, and whether it has stood down (below).
    var owedWipeAttempts by remember { mutableStateOf(0) }
    var owedWipeStoodDown by remember { mutableStateOf(false) }

    // A wipe is OWED from the moment wipe-after-N trips (PinManager persists pin_wipe_pending)
    // until WalletManager.wipeThenReleasePin finds the seed verifiably gone. While it is owed this
    // screen takes no PIN and no biometric — every attempt, and every entry to the screen, retries
    // the wipe — and because the PIN store is released only after a verified wipe, PIN setup is
    // never offered over a wallet that was not wiped.
    //
    // The hold is BOUNDED, and that bound comes first: a store that will not take its write must
    // never add up to a device that can no longer be opened at all. After
    // OWED_WIPE_HOLD_ATTEMPTS attempts that could not be verified, the screen asks
    // WalletManager.releaseOwedWipeIfNoWalletIsLeft and then either offers onboarding (no wallet
    // record is left for the owed wipe to hold this screen for) or stands down and takes the PIN
    // again over the wallet that is still there. The wipe stays owed either way, so the launch
    // backstop and every later entry to this screen retry it.
    fun owedWipeHoldsTheScreen(): Boolean = !owedWipeStoodDown && pinManager.isWipePending()

    suspend fun runOwedWipe() {
        if (isWiping) return
        isWiping = true
        currentInput = ""
        errorMessage = wipingMsg
        try {
            // The wipe and its hand-over run to their end even if this screen goes away meanwhile.
            // Once the wipe has removed the seed it does not come back from the hand-over: this
            // process ends and a fresh one starts on onboarding, which finishes and reports whatever
            // the wipe left undone. Everything below is for a wipe that could not remove the seed.
            val incomplete = app.aroundtheblock.wallet.FreshStartAfterWipe.wipeThenHandOver(context) {
                walletManager.wipeThenReleasePin(pinManager)
            }
            if (!incomplete) return
            owedWipeAttempts++
            val walletGone = walletManager.walletState.value is app.aroundtheblock.wallet.core.WalletState.NoWallet
            if (walletGone) {
                // No wallet is left here for a credential to open, so onboarding; leaving this
                // screen takes its error line with it, hence the notice.
                app.aroundtheblock.wallet.ui.components.showWipeIncompleteNotice(context)
                navController.navigate(onboardingRoute(OnboardingMode.FIRST_RUN)) {
                    popUpTo(0) { inclusive = true }
                }
                return
            }
            errorMessage = wipeIncompleteMsg
            if (owedWipeAttempts >= OWED_WIPE_HOLD_ATTEMPTS) {
                val nothingLeft = withContext(Dispatchers.IO) {
                    walletManager.releaseOwedWipeIfNoWalletIsLeft(pinManager)
                }
                if (nothingLeft) {
                    app.aroundtheblock.wallet.ui.components.showWipeIncompleteNotice(context)
                    navController.navigate(onboardingRoute(OnboardingMode.FIRST_RUN)) {
                        popUpTo(0) { inclusive = true }
                    }
                } else {
                    // The wallet is still here and still opens with its PIN. Stand down so it can.
                    owedWipeStoodDown = true
                }
            }
        } finally {
            isWiping = false
        }
    }

    // Shared unlock body of the three entry points below (automatic fingerprint, its button, the PIN).
    // What a credential opens, and what each answer means, is UnlockWalletsViewModel's; this shows it.
    // isUnlocking stays up until the attempt has ended, device-lock prompt included, so neither a second
    // PIN check nor a second unlock can start beside it, and it always comes down in `finally`.
    suspend fun performUnlockAndNavigate(ask: suspend () -> UnlockStep?) {
        isUnlocking = true
        infoMessage = null
        try {
            when (val step = ask()) {
                null -> Unit
                UnlockStep.ToWallet -> navController.navigate("wallet") {
                    popUpTo("unlock") { inclusive = true }
                }
                is UnlockStep.Say -> {
                    errorMessage = context.getString(step.text)
                    closedWallet = step.closed
                }
                is UnlockStep.AttemptsLeft -> errorMessage = attemptsLeftFmt.format(step.left)
                is UnlockStep.CountDown -> {
                    countDownTo(step.until)
                    errorMessage = null // the countdown text takes over
                }
                // The PIN store is released by wipeThenReleasePin, only after a verified wipe.
                UnlockStep.RunOwedWipe -> runOwedWipe()
            }
        } finally {
            isUnlocking = false
            // However the attempt ended, the entry it was made with is spent. Left full, the
            // keypad ignores every later digit, so after a cancelled device-lock prompt the PIN
            // could never be entered again in this process (UnlockPinEntry).
            currentInput = UnlockPinEntry.afterUnlockEnded(currentInput)
        }
    }

    /** The system's device-lock prompt, for a seed key outside its window. */
    suspend fun confirmDeviceLock(): Boolean =
        activity != null && biometricAuth.authenticateDeviceCredential(activity) is BiometricResult.Success

    /** The fingerprint prompt, and what it opens. */
    suspend fun promptFingerprint(on: FragmentActivity) {
        if (biometricAuth.authenticate(on) !is BiometricResult.Success) return
        // No credential opens a wallet whose wipe is owed and still held.
        if (owedWipeHoldsTheScreen()) { runOwedWipe(); return }
        performUnlockAndNavigate { unlockWallets.fingerprintAccepted(deviceHasFingerprint, owedWipeStoodDown, ::confirmDeviceLock) }
    }

    // Attempt biometric automatically on first composition if it may act now (fingerprintMayAct).
    LaunchedEffect(Unit) {
        unlockWallets.askingForThePin()
        if (navController.currentBackStackEntry?.savedStateHandle?.remove<Boolean>(WALLET_PHRASE_DONE_KEY) == true) {
            infoMessage = repairedMsg
        }
        // An owed wipe comes first: retry it on entry instead of prompting for anything.
        if (owedWipeHoldsTheScreen()) { runOwedWipe(); return@LaunchedEffect }
        // No wallet is stored for a credential to open, so onboarding — for instance when the task
        // is brought back, with this screen on it, in the fresh process a verified wipe started.
        if (!walletManager.hasSavedWallet()) {
            navController.navigate(onboardingRoute(OnboardingMode.FIRST_RUN)) {
                popUpTo(0) { inclusive = true }
            }
            return@LaunchedEffect
        }
        if (biometricAvailable && activity != null) promptFingerprint(activity)
    }

    // Rehydrate a persisted lockout on enter (survives force-stop / process restart).
    LaunchedEffect(Unit) {
        val until = pinManager.currentLockout()
        if (until > 0L) countDownTo(until)
    }

    // Live countdown on the monotonic clock: tick while locked, then re-enable the keypad automatically.
    LaunchedEffect(lockEndsAt) {
        if (lockEndsAt > 0L) {
            while (LockCountdown.leftMs(lockEndsAt, SystemClock.elapsedRealtime()) > 0L) {
                nowTick = SystemClock.elapsedRealtime()
                delay(500)
            }
            lockEndsAt = 0L
            nowTick = SystemClock.elapsedRealtime()
            errorMessage = null
        }
    }

    fun attemptUnlock(pin: String) {
        // While a wipe is owed and this screen still holds itself for it, the entry is not checked
        // against the PIN at all — so it can neither unlock the wallet nor touch the attempt
        // counters — it retries the wipe.
        if (owedWipeHoldsTheScreen()) {
            currentInput = ""
            scope.launch { runOwedWipe() }
            return
        }
        // One check at a time: each runs Argon2id, off the main thread, and a second tap must neither
        // start another nor be counted.
        if (isUnlocking) return
        isUnlocking = true
        scope.launch { performUnlockAndNavigate { unlockWallets.enterPin(pin, owedWipeStoodDown, ::confirmDeviceLock) } }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A1628))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Scrolls when it does not fit (a closed wallet's ways out), so the keypad is always there.
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                HoldFastLogoHeader()

                Spacer(Modifier.height(40.dp))

                Text(
                    text = stringResource(R.string.unlock_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.unlock_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFB0BEC5),
                    textAlign = TextAlign.Center
                )

                Spacer(Modifier.height(32.dp))

                // PIN dot row
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(UNLOCK_PIN_LENGTH) { idx ->
                        val filled = idx < currentInput.length
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(if (filled) DigiByteAccent else Color.Transparent)
                                .border(2.dp, if (filled) DigiByteAccent else Color(0xFF243352), CircleShape)
                        )
                    }
                }

                if (isLocked) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(
                            R.string.unlock_locked,
                            formatLockCountdown(LockCountdown.leftMs(lockEndsAt, nowTick)),
                        ),
                        color = Color(0xFFFF9800),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                } else errorMessage?.let {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = it,
                        color = DigiByteRed,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }

                infoMessage?.takeIf { errorMessage == null && !isLocked }?.let {
                    Spacer(Modifier.height(12.dp))
                    Text(text = it, color = Color.White, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }

                if (closedWallet != ClosedWallet.NONE && !isUnlocking) {
                    ClosedWalletWaysOut(
                        closed = closedWallet,
                        others = otherWallets,
                        onEnterPhrase = { navController.navigate(walletPhraseRoute(forgotten = false)) { launchSingleTop = true } },
                        onOpen = { row -> if (!unlockWallets.open(row)) errorMessage = context.getString(R.string.wallet_switcher_failed) },
                    )
                }

                if (isUnlocking) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = DigiByteAccent
                        )
                        Text(
                            text = stringResource(R.string.unlock_unlocking),
                            color = Color(0xFFB0BEC5),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // Biometric button
                if (biometricAvailable && !isLocked) {
                    Spacer(Modifier.height(24.dp))
                    IconButton(
                        enabled = !isUnlocking,
                        onClick = {
                            scope.launch {
                                if (activity != null) promptFingerprint(activity)
                            }
                        },
                        modifier = Modifier.size(56.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Fingerprint,
                            contentDescription = stringResource(R.string.unlock_biometrics_cd),
                            tint = if (isUnlocking) Color(0xFF546E7A) else DigiByteAccent,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }
            }

            // "Forgot PIN?" (owner, 2026-12-31): a phrase in place of the PIN. Not during a cooldown, which
            // the check itself refuses too.
            TextButton(
                enabled = !isLocked && !isUnlocking && !isWiping,
                onClick = { navController.navigate(walletPhraseRoute(forgotten = true)) { launchSingleTop = true } },
            ) {
                Text(stringResource(R.string.unlock_forgot_pin), color = if (!isLocked && !isUnlocking) DigiByteAccent else Color(0xFF546E7A))
            }

            // Numeric keypad
            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("", "0", "⌫")
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                rows.forEach { row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        row.forEach { key ->
                            when (key) {
                                "" -> Spacer(Modifier.size(72.dp))
                                "⌫" -> {
                                    Box(
                                        modifier = Modifier
                                            .size(72.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = !isLocked && !isUnlocking) {
                                                if (currentInput.isNotEmpty()) {
                                                    currentInput = currentInput.dropLast(1)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Backspace,
                                            contentDescription = stringResource(R.string.pin_backspace),
                                            tint = Color(0xFFB0BEC5),
                                            modifier = Modifier.size(26.dp)
                                        )
                                    }
                                }
                                else -> {
                                    Box(
                                        modifier = Modifier
                                            .size(72.dp)
                                            .clip(CircleShape)
                                            .background(Color(0xFF1A2742))
                                            .border(1.dp, Color(0xFF243352), CircleShape)
                                            .clickable(enabled = !isLocked && !isUnlocking) {
                                                when (val press = UnlockPinEntry.press(currentInput, key, UNLOCK_PIN_LENGTH)) {
                                                    UnlockPinEntry.Press.Ignored -> Unit
                                                    is UnlockPinEntry.Press.Typed -> {
                                                        currentInput = press.entry
                                                        errorMessage = null
                                                    }
                                                    is UnlockPinEntry.Press.Complete -> {
                                                        currentInput = press.entry
                                                        errorMessage = null
                                                        attemptUnlock(press.entry)
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = key,
                                            fontSize = 24.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (!isLocked && !isUnlocking) Color.White else Color(0xFF546E7A)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * PIN-LAYER: the ways on from a wallet the PIN does not open: its own phrase, and every other wallet on
 * the phone, those that open first.
 */
@Composable
private fun ClosedWalletWaysOut(
    closed: ClosedWallet,
    others: List<OtherWalletRow>,
    onEnterPhrase: () -> Unit,
    onOpen: (OtherWalletRow) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (closed == ClosedWallet.NEEDS_PHRASE) {
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.Button(onClick = onEnterPhrase) { Text(stringResource(R.string.unlock_enter_its_phrase)) }
        }
        if (others.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.unlock_other_wallets), color = Color(0xFFB0BEC5), style = MaterialTheme.typography.labelMedium)
            others.forEach { row ->
                TextButton(onClick = { onOpen(row) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (row.testnet) stringResource(R.string.unlock_wallet_testnet, row.name) else row.name, color = DigiByteAccent)
                        if (row.needsPhrase) {
                            Text(stringResource(R.string.wallet_needs_phrase), color = Color(0xFFFF9800), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}
