package app.aroundtheblock.wallet.ui.onboarding

import android.app.Activity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.navigation.NavController
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.ui.components.SecureWindow
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

private const val PIN_LENGTH = 6

private enum class PinStep { ENTER, CONFIRM, BIOMETRIC }

/**
 * The wallet manager for PIN setup's create-or-skip decision. The screen is reached from the
 * onboarding graph and from the lost-PIN start destination, and neither hands it one.
 */
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface PinSetupEntryPoint {
    fun walletManager(): app.aroundtheblock.wallet.core.WalletManager
}

@Composable
fun PinSetupScreen(
    navController: NavController,
    biometricAuth: BiometricAuth,
    viewModel: OnboardingViewModel = hiltViewModel(),
    /**
     * LOST-PIN-PHRASE-FIRST, 4c: store the PIN only. The phrase matched a wallet of the other network
     * and this one holds none, so nothing is created or opened here; the network's onboarding follows,
     * which keeps the PIN just set.
     */
    pinOnly: Boolean = false,
    /** PIN-LAYER, with [pinOnly]: the wallet whose phrase was proven; the app restarts into it once the PIN is stored. */
    openAfter: app.aroundtheblock.wallet.ui.navigation.WalletToOpen? = null,
) {
    // The PIN keypad stays out of screenshots and the task-switcher snapshot (counted holder).
    SecureWindow()
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()
    val walletManager = remember {
        dagger.hilt.android.EntryPointAccessors
            .fromApplication(context.applicationContext, PinSetupEntryPoint::class.java)
            .walletManager()
    }

    // RESTORE-PIN-FIRST: the phrase held was entered, so this step's write is the restore.
    val restoring = remember { viewModel.writesRestore() }

    var step by remember { mutableStateOf(PinStep.ENTER) }
    var firstPin by remember { mutableStateOf("") }
    // Hoisted: the assignments below happen inside event lambdas, which are not composable.
    val pinMismatchMsg = stringResource(R.string.pin_err_mismatch)
    val pinSaveFailedMsg = stringResource(R.string.pin_err_save)
    val walletFailedMsg = stringResource(R.string.pin_err_wallet)
    val ksbPromptTitle = stringResource(R.string.app_name_display)
    val ksbPromptSubtitle = stringResource(R.string.ksb_prompt_subtitle)
    // KS-LOCK-WARN: the no-screen-lock warning, and what to do once it is dismissed.
    var showNoScreenLockNotice by remember { mutableStateOf(false) }
    var afterNotice by remember { mutableStateOf<(() -> Unit)?>(null) }
    var currentInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var biometricAvailable by remember { mutableStateOf(false) }
    var isPinSaving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        biometricAvailable = activity?.let { biometricAuth.canAuthenticate(it) } ?: false
    }

    // While the PIN is saved and the wallet written, Back does nothing: the write goes on in the
    // ViewModel, and a restore that lands under a screen already left would leave its PIN typed
    // for nothing (RESTORE-PIN-FIRST: the restore's write runs here now).
    androidx.activity.compose.BackHandler(enabled = isPinSaving) {}
    // Once the wallet is written, Back leaves the app, as it did when the restore's PIN setup was the
    // only entry left: the screens below (the date screen, the phrase) belong to a setup that is over,
    // and their ViewModel still holds nothing to restore. The onboarding entry stays on the stack only
    // because this screen's ViewModel lives in it.
    var walletWritten by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = walletWritten && !isPinSaving) { activity?.finish() }

    // INT-2026-11-19-B: no onboarding path sets or replaces the app PIN while any wallet record
    // exists. A flow that keeps the stored PIN (it took that PIN on its first screen) shows no
    // keypad here and stores nothing: this step only creates the wallet and goes on. Null until
    // read (off the main thread), as this screen opens.
    val keepsPin by produceState<Boolean?>(initialValue = null) { value = viewModel.keepsStoredPin() }

    // The kept-PIN step's ways forward when it did not go on by itself (KeptPinContent).
    var pinDeclined by remember { mutableStateOf(false) }
    val afterCurrentPin = rememberCurrentPinStep(
        viewModel, navController,
        onDeclined = {
            pinDeclined = true
            isPinSaving = false
        },
    )
    val firstScreenBelow = remember { runCatching { navController.getBackStackEntry(ONBOARDING_ROUTE) }.isSuccess }
    val startOver: () -> Unit = {
        viewModel.resetError()
        navController.popBackStack(ONBOARDING_ROUTE, inclusive = false)
    }

    // What follows the PIN step, with the PIN just stored or the stored one kept.
    val createThenGoOn: () -> Unit = createThenGoOn@{
        if (pinOnly) {
            // 4c: the PIN is stored and there is no wallet on this network to open: its onboarding,
            // which sets no PIN now that one is stored. Everything below pin_setup goes with it.
            isPinSaving = false
            if (openAfter != null) {
                // Not made the active one: the unlock screen offers it beside the closed wallet.
                if (!viewModel.openWallet(openAfter)) {
                    navController.navigate("unlock") { popUpTo(0) { inclusive = true } }
                }
                return@createThenGoOn
            }
            navController.navigate(onboardingRoute(OnboardingMode.FIRST_RUN)) {
                popUpTo(0) { inclusive = true }
            }
            return@createThenGoOn
        }
        // Create the wallet if not already created.
        // The mnemonic is still in the ViewModel
        // from the seed display/verify flow.
        val afterWalletReady: (Boolean) -> Unit = { success ->
            if (success) {
                walletWritten = true
                // Kick off sync on the IO dispatcher — BRPeerManagerConnect
                // opens sockets and can block for seconds on a cold start,
                // which will ANR this callback chain if it runs on Main.
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.aroundtheblock.wallet.core.bridge.NativeBridge.startSync()
                        }
                    }
                    val proceed: () -> Unit = {
                        // The biometric offer belongs to setting a PIN: a flow that keeps the
                        // stored one goes straight on.
                        if (keepsPin != true && biometricAvailable && activity != null) {
                            step = PinStep.BIOMETRIC
                        } else {
                            // Read now, not as composed: the restore that has just ended set it.
                            val dest = if (viewModel.pendingLegacyRecovery.value) "recover_funds" else "wallet"
                            // Pops pin_setup itself and all below it: the start destination may
                            // already be gone (the lost-PIN phrase screen replaced itself with this one).
                            navController.navigate(dest) {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    }
                    // KS-LOCK-WARN: a device with no secure lock screen is warned here
                    // at setup, and again at every cold start while it has none
                    // (MainActivity); Security settings keeps the status line.
                    val status = withContext(Dispatchers.IO) {
                        runCatching { walletManager.seedKeyStatus() }.getOrNull()
                    }
                    // Only now: the keypad stays closed until the wallet exists and
                    // the next screen (or the notice) is decided.
                    isPinSaving = false
                    if (status == app.aroundtheblock.wallet.core.security.SeedKeyStatus.NO_LOCK_SCREEN &&
                        noScreenLockWarningOwed(
                            deviceSecure = false,
                            dismissedThisProcess = NoScreenLockNoticeFlags.dismissedThisProcess,
                            onScreen = NoScreenLockNoticeFlags.onScreen,
                        )
                    ) {
                        // onScreen is set by the dialog's own DisposableEffect, never here: a screen
                        // that left composition before drawing it must not quiet the warning for good.
                        afterNotice = proceed
                        showNoScreenLockNotice = true
                    } else {
                        proceed()
                    }
                }
            } else if (restoring && navController.popBackStack("recovery_date", inclusive = false)) {
                // RESTORE-PIN-FIRST: a restore that did not land goes back to the date screen, which
                // says why, as it did when the restore ran there. The PIN stays stored with no record
                // (as after a failed create): with no record it guards nothing, and the next setup
                // replaces it.
                isPinSaving = false
            } else {
                isPinSaving = false
                errorMessage = walletFailedMsg
                currentInput = ""
                step = PinStep.ENTER
                firstPin = ""
            }
        }
        // Write the wallet unless one is already STORED: a
        // recomposition finds the one written here, and the lost-PIN
        // path opens the one on disk. Never decided by what is loaded
        // in memory — after a wipe in this process that can be the
        // wiped wallet.
        if (walletManager.pinSetupCreatesWallet()) {
            // KS-BIND: the record is written by this create or restore, so this
            // is where the seed key must be usable. Usually the device unlock
            // still covers it and nothing shows; otherwise ONE device-
            // credential prompt, then the write (whatever its outcome),
            // both in the ViewModel's scope so leaving this screen while
            // the prompt is up cannot orphan the write.
            // No wallet is open yet, so the prompt's onStop locks nothing.
            // INT-2026-11-19-B: a flow that keeps the stored PIN took it on the first screen; it
            // is asked for again here, at the write, only if the app has left the foreground
            // since. A flow that has just set its own PIN holds it and is asked nothing.
            afterCurrentPin {
                if (restoring) {
                    // RESTORE-PIN-FIRST: the restore writes its record here, after the PIN, as
                    // the create does. The date screen only chose the date.
                    viewModel.recoverWallet(
                        seedKeyPromptFor(biometricAuth, activity, ksbPromptTitle, ksbPromptSubtitle),
                        afterWalletReady,
                    )
                } else {
                    viewModel.createWallet(
                        seedKeyPromptFor(biometricAuth, activity, ksbPromptTitle, ksbPromptSubtitle),
                        afterWalletReady,
                    )
                }
            }
        } else {
            afterWalletReady(walletManager.isWalletReady())
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A1628))
    ) {
        if (keepsPin == true) {
            // The PIN was taken on the first screen: nothing to enter here unless the write asks
            // for it again (createThenGoOn).
            val start: () -> Unit = {
                errorMessage = null
                pinDeclined = false
                isPinSaving = true
                createThenGoOn()
            }
            LaunchedEffect(Unit) { start() }
            KeptPinContent(
                working = isPinSaving,
                errorMessage = errorMessage,
                // The PIN was not entered: asked again, nothing lost.
                onContinue = start.takeIf { pinDeclined },
                // The write failed and the phrase is gone from memory: back to the first screen.
                onStartOver = startOver.takeIf { firstScreenBelow },
            )
        }
        if (keepsPin == false) {
            when (step) {
                PinStep.ENTER, PinStep.CONFIRM -> {
                    PinEntryContent(
                        step = step,
                        currentInput = currentInput,
                        errorMessage = errorMessage,
                        onDigit = { digit ->
                            if (currentInput.length < PIN_LENGTH) {
                                currentInput += digit
                                errorMessage = null

                                if (currentInput.length == PIN_LENGTH) {
                                    when (step) {
                                        PinStep.ENTER -> {
                                            firstPin = currentInput
                                            currentInput = ""
                                            step = PinStep.CONFIRM
                                        }
                                        PinStep.CONFIRM -> {
                                            if (currentInput == firstPin) {
                                                // No PIN is stored over a stored wallet that is not
                                                // open (LOST-PIN-PHRASE-FIRST): the wallet comes first.
                                                if (pinStoreRefused(pinOnly, walletManager.hasSavedWallet(), walletManager.isWalletReady())) {
                                                    errorMessage = walletFailedMsg
                                                    currentInput = ""
                                                    firstPin = ""
                                                    step = PinStep.ENTER
                                                    return@PinEntryContent
                                                }
                                                isPinSaving = true
                                                viewModel.setPin(currentInput) { pinSuccess ->
                                                    if (pinSuccess) {
                                                        createThenGoOn()
                                                    } else {
                                                        isPinSaving = false
                                                        errorMessage = pinSaveFailedMsg
                                                        currentInput = ""
                                                        step = PinStep.ENTER
                                                        firstPin = ""
                                                    }
                                                }
                                            } else {
                                                errorMessage = pinMismatchMsg
                                                currentInput = ""
                                                firstPin = ""
                                                step = PinStep.ENTER
                                            }
                                        }
                                        else -> {}
                                    }
                                }
                            }
                        },
                        onBackspace = {
                            if (currentInput.isNotEmpty()) {
                                currentInput = currentInput.dropLast(1)
                                errorMessage = null
                            }
                        },
                        isPinSaving = isPinSaving
                    )
                }

                PinStep.BIOMETRIC -> {
                    BiometricOptInContent(
                        onEnable = {
                            scope.launch {
                                if (activity != null) {
                                    val prompt = biometricAuth.authenticate(
                                        activity,
                                        title = context.getString(R.string.pin_biometric_prompt_title),
                                        subtitle = context.getString(R.string.pin_biometric_prompt_subtitle)
                                    )
                                    // #217: on only after a successful prompt. Anything else, and Skip,
                                    // leave the "off" that storing the PIN wrote.
                                    if (prompt is app.aroundtheblock.wallet.core.security.BiometricResult.Success) {
                                        viewModel.turnFingerprintOn()
                                    }
                                }
                                // Wallet already created before reaching biometric step.
                                // Route to RecoverFundsScreen if the recovery scan found
                                // funds on non-native paths; otherwise go straight to wallet.
                                val dest = if (viewModel.pendingLegacyRecovery.value) "recover_funds" else "wallet"
                                navController.navigate(dest) {
                                    popUpTo(0) { inclusive = true }
                                }
                            }
                        },
                        onSkip = {
                            // Same routing logic as onEnable.
                            val dest = if (viewModel.pendingLegacyRecovery.value) "recover_funds" else "wallet"
                            navController.navigate(dest) {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    )
                }
            }
        }

        if (showNoScreenLockNotice) {
            // Leaving this screen with the warning up (backgrounded, lock screen took over) clears
            // onScreen without dismissing it, so MainActivity shows it again at the next unlock.
            androidx.compose.runtime.DisposableEffect(Unit) {
                NoScreenLockNoticeFlags.onScreen = true
                onDispose { NoScreenLockNoticeFlags.onScreen = false }
            }
            val leaveNotice = {
                showNoScreenLockNotice = false
                val next = afterNotice
                afterNotice = null
                next?.invoke()
            }
            NoScreenLockNotice(
                onSetLock = {
                    // The wallet already exists here; going on first means the user comes back to
                    // it (behind its PIN), and MainActivity binds the key once a lock is set.
                    NoScreenLockNoticeFlags.markSentToSettings()
                    leaveNotice()
                    openScreenLockSettings(context)
                },
                onDismiss = {
                    NoScreenLockNoticeFlags.notNow()
                    leaveNotice()
                },
            )
        }
    }
}

/**
 * PIN setup for a flow that keeps the stored app PIN (INT-2026-11-19-B): no keypad and nothing to
 * enter, only the wallet being made, or why it was not. When it is neither working nor done it
 * offers one way forward: [onContinue] after the current PIN was not entered, [onStartOver] after
 * the wallet could not be made.
 */
@Composable
private fun KeptPinContent(
    working: Boolean,
    errorMessage: String?,
    onContinue: (() -> Unit)?,
    onStartOver: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(R.string.wallet_add_pin_note),
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFFB0BEC5),
            textAlign = TextAlign.Center
        )
        errorMessage?.let {
            Spacer(Modifier.height(12.dp))
            Text(
                text = it,
                color = DigiByteRed,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }
        if (working) {
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = DigiByteAccent
            )
        } else {
            val action = if (errorMessage != null) onStartOver else onContinue
            if (action != null) {
                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = action,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
                ) {
                    Text(
                        text = stringResource(if (errorMessage != null) R.string.verify_try_again else R.string.recover_continue),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun PinEntryContent(
    step: PinStep,
    currentInput: String,
    errorMessage: String?,
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    isPinSaving: Boolean
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AnimatedContent(
                targetState = step,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "pin_step_label"
            ) { currentStep ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(
                            if (currentStep == PinStep.ENTER) R.string.pin_set_title
                            else R.string.pin_confirm_title
                        ),
                        style = MaterialTheme.typography.headlineSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = if (currentStep == PinStep.ENTER)
                            stringResource(R.string.pin_set_body)
                        else
                            stringResource(R.string.pin_confirm_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFB0BEC5),
                        textAlign = TextAlign.Center
                    )
                    if (currentStep == PinStep.ENTER) {
                        // PIN-LAYER (owner decision 2026-12-29): said before the PIN is chosen. The PIN
                        // now also locks the wallet's keys, and the recovery phrase is the only way back.
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.pin_layer_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFFB74D),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(Modifier.height(40.dp))

            // PIN dot indicators
            PinDotRow(filledCount = currentInput.length, totalDots = PIN_LENGTH)

            // Error message
            errorMessage?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = it,
                    color = DigiByteRed,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }

            if (isPinSaving) {
                Spacer(Modifier.height(16.dp))
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = DigiByteAccent
                )
            }
        }

        // Numeric keypad
        // While the PIN is being saved and the wallet created, the keypad takes no input: a backspace
        // and a digit would re-enter the CONFIRM branch and start a second create (KS-BIND widened
        // that gap with the seed-key probe and its prompt).
        NumericKeypad(
            onDigit = { if (!isPinSaving) onDigit(it) },
            onBackspace = { if (!isPinSaving) onBackspace() }
        )
    }
}

@Composable
private fun PinDotRow(filledCount: Int, totalDots: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(totalDots) { idx ->
            val filled = idx < filledCount
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(
                        if (filled) DigiByteAccent else Color.Transparent
                    )
                    .border(
                        2.dp,
                        if (filled) DigiByteAccent else Color(0xFF243352),
                        CircleShape
                    )
            )
        }
    }
}

@Composable
private fun NumericKeypad(
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit
) {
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
                                    .clickable { onBackspace() },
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
                                    .clickable { onDigit(key) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = key,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BiometricOptInContent(
    onEnable: () -> Unit,
    onSkip: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Fingerprint,
            contentDescription = null,
            tint = DigiByteAccent,
            modifier = Modifier.size(72.dp)
        )

        Spacer(Modifier.height(24.dp))

        Text(
            text = stringResource(R.string.pin_biometric_ask),
            style = MaterialTheme.typography.headlineSmall,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.pin_biometric_body),
            style = MaterialTheme.typography.bodyLarge,
            color = Color(0xFFB0BEC5),
            textAlign = TextAlign.Center,
            lineHeight = 24.sp
        )

        Spacer(Modifier.height(48.dp))

        Button(
            onClick = onEnable,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
        ) {
            Text(
                text = stringResource(R.string.pin_biometric_enable),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(Modifier.height(16.dp))

        TextButton(
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.pin_biometric_skip),
                color = Color(0xFFB0BEC5),
                fontSize = 15.sp
            )
        }
    }
}

/**
 * LOST-PIN-PHRASE-FIRST: no PIN is stored over a stored wallet that is not open. In PIN-only mode (4c:
 * the phrase matched a wallet of the other network and this one holds none) nothing is opened here, so
 * the wallet's state is not asked and `pin_err_wallet` is never shown.
 */
internal fun pinStoreRefused(pinOnly: Boolean, hasSavedWallet: Boolean, walletReady: Boolean): Boolean =
    !pinOnly && hasSavedWallet && !walletReady
