@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.aroundtheblock.wallet.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.ui.components.PinVerifyDialog
import app.aroundtheblock.wallet.ui.components.pinLockedCountdownMessage
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R

private const val SEC_PIN_LENGTH = 6

// ── Internal step state for security actions ──────────────────────────────────
private enum class SecurityDialog { None, ChangePinVerify, ChangePinNew, ChangePinConfirm, ViewSeedWarning, ViewSeedPinVerify, FingerprintPinVerify, WipePinVerify, WipeConfirmDialog, WipeAfterNConfirm }

@Composable
fun SecuritySettingsScreen(
    navController: NavController,
    pinManager: PinManager,
    biometricAuth: BiometricAuth,
    walletManager: WalletManager,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val appResources = androidx.compose.ui.platform.LocalContext.current.resources
    val pinChangedMsg = stringResource(R.string.sec_pin_changed)
    val pinChangeFailedMsg = stringResource(R.string.sec_pin_change_failed)
    val pinsMismatchMsg = stringResource(R.string.sec_pins_mismatch)
    val bioRequiredMsg = stringResource(R.string.sec_biometric_required)
    // Hoisted: used inside click/callback lambdas, which are not composable.
    val wipeEnabledMsg = stringResource(R.string.sec_wipe_after_enabled, PinManager.WIPE_THRESHOLD)
    val authViewPhraseMsg = stringResource(R.string.sec_auth_view_phrase)
    val appName = stringResource(R.string.app_name_display)
    // SEED-VIEW-AUTH: the seed-view biometric gate's negative button cancels; it says so.
    val cancelLabel = stringResource(R.string.common_cancel)
    val incorrectPinMsg = stringResource(R.string.sec_incorrect_pin)
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()

    val biometricAvailable = remember {
        activity?.let { biometricAuth.canAuthenticate(it) } ?: false
    }

    var activeDialog by remember { mutableStateOf(SecurityDialog.None) }
    // "View phrase" on the PIN-LAYER notice: this screen's own way to the phrase, gate and all.
    LaunchedEffect(Unit) { if (PhraseViewRequest.take()) activeDialog = SecurityDialog.ViewSeedWarning }
    val fingerprintOn by viewModel.fingerprintOn.collectAsStateWithLifecycle()
    // What the PIN dialog was opened for.
    var fingerprintGoesOn by remember { mutableStateOf(true) }
    val keyNotReadyMsg = stringResource(R.string.pin_key_not_ready)
    val keyLostMsg = stringResource(R.string.sec_pin_change_key_lost)
    val fingerprintTitle = stringResource(R.string.pin_biometric_prompt_title)
    val fingerprintSubtitle = stringResource(R.string.pin_biometric_prompt_subtitle)
    val notSavedMsg = stringResource(R.string.sec_biometric_not_saved)
    var pinInput by remember { mutableStateOf("") }
    var newPinFirst by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var snackMessage by remember { mutableStateOf<String?>(null) }

    // Auto-lock timeout options (ms → label)
    // NOT remember { }: stringResource is composable and cannot be called inside a remember
    // lambda. Building the list each recomposition is four string lookups, and it has to rebuild
    // anyway when the language changes.
    val timeoutOptions = listOf(
        60_000L to stringResource(R.string.sec_autolock_1m),
        5 * 60_000L to stringResource(R.string.sec_autolock_5m),
        15 * 60_000L to stringResource(R.string.sec_autolock_15m),
        30 * 60_000L to stringResource(R.string.sec_autolock_30m),
    )
    val currentTimeout by viewModel.autoLockTimeout.collectAsStateWithLifecycle()
    val wipeAfterNEnabled by viewModel.wipeAfterNEnabled.collectAsStateWithLifecycle()

    // KS-BIND: whether the seed key is bound to the device lock. Read once per visit, off the main
    // thread (it asks the KeyguardManager and the record store); null until it answers.
    val seedKeyStatus by produceState<app.aroundtheblock.wallet.core.security.SeedKeyStatus?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { walletManager.seedKeyStatus() }.getOrNull()
        }
    }

    val wipeResult by viewModel.wipeResult.collectAsStateWithLifecycle()
    LaunchedEffect(wipeResult) {
        if (wipeResult is WipeResult.Success) {
            navController.navigate(app.aroundtheblock.wallet.ui.onboarding.onboardingRoute(app.aroundtheblock.wallet.ui.onboarding.OnboardingMode.FIRST_RUN)) {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(snackMessage) {
        snackMessage?.let {
            snackbarHostState.showSnackbar(it)
            snackMessage = null
        }
    }

    /** Off at once; on through the PIN and then a prompt (#217). */
    fun setFingerprint(on: Boolean) {
        fingerprintGoesOn = on
        if (on || viewModel.pinNeededToTurnFingerprintOff()) activeDialog = SecurityDialog.FingerprintPinVerify
        else if (!viewModel.setFingerprint(false)) snackMessage = notSavedMsg
    }

    fun resetDialogState() {
        // A check that is running answers into the dialog it was started from.
        if (viewModel.pinCheck.running) return
        activeDialog = SecurityDialog.None
        pinInput = ""
        newPinFirst = ""
        pinError = null
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.set_security), color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0A1628))
            )
        },
        containerColor = Color(0xFF0A1628)
    ) { padding ->

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 12.dp)
        ) {
            item {
                SettingsCategory(title = stringResource(R.string.sec_pin_auth)) {
                    SettingsRow(
                        icon = Icons.Default.Pin,
                        iconTint = DigiByteAccent,
                        title = stringResource(R.string.sec_change_pin),
                        subtitle = stringResource(R.string.sec_change_pin_sub),
                        onClick = { activeDialog = SecurityDialog.ChangePinVerify }
                    )
                    SettingsRowDivider()
                    SettingsRow(
                        icon = Icons.Default.Fingerprint,
                        iconTint = DigiByteBlue,
                        title = stringResource(R.string.sec_biometric),
                        subtitle = stringResource(
                            when {
                                !biometricAvailable -> R.string.sec_biometric_no
                                fingerprintOn -> R.string.sec_biometric_on
                                else -> R.string.sec_biometric_off
                            }
                        ),
                        onClick = { if (biometricAvailable) setFingerprint(!fingerprintOn) },
                        trailing = {
                            Switch(
                                checked = biometricAvailable && fingerprintOn,
                                onCheckedChange = { setFingerprint(it) },
                                enabled = biometricAvailable,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = DigiByteAccent,
                                    checkedTrackColor = DigiByteAccent.copy(alpha = 0.4f)
                                )
                            )
                        }
                    )
                    SettingsRowDivider()

                    // Auto-lock timeout dropdown
                    var showTimeoutMenu by remember { mutableStateOf(false) }
                    val currentLabel = timeoutOptions.firstOrNull { it.first == currentTimeout }?.second
                        ?: stringResource(R.string.sec_autolock_custom)
                    Box {
                        SettingsRow(
                            icon = Icons.Default.Timer,
                            iconTint = Color(0xFFFF9800),
                            title = stringResource(R.string.sec_autolock),
                            subtitle = currentLabel,
                            onClick = { showTimeoutMenu = true }
                        )
                        DropdownMenu(
                            expanded = showTimeoutMenu,
                            onDismissRequest = { showTimeoutMenu = false },
                            modifier = Modifier.background(Color(0xFF1A2742))
                        ) {
                            timeoutOptions.forEach { (ms, label) ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            label,
                                            color = if (ms == currentTimeout) DigiByteAccent else Color.White
                                        )
                                    },
                                    onClick = {
                                        viewModel.setAutoLockTimeout(ms)
                                        showTimeoutMenu = false
                                    }
                                )
                            }
                        }
                    }

                    SettingsRowDivider()

                    // Wipe-after-N: destructive, opt-in, default OFF. Enabling requires
                    // an explicit "recovery phrase is backed up" acknowledgement — 10
                    // consecutive wrong PINs then permanently erase the wallet on-device.
                    SettingsRow(
                        icon = Icons.Default.DeleteSweep,
                        iconTint = DigiByteRed,
                        title = stringResource(R.string.sec_wipe_after, PinManager.WIPE_THRESHOLD),
                        subtitle = if (wipeAfterNEnabled)
                                       stringResource(R.string.sec_wipe_after_on_all, PinManager.WIPE_THRESHOLD)
                                   else stringResource(R.string.sec_wipe_after_off),
                        onClick = {
                            if (wipeAfterNEnabled) viewModel.setWipeAfterN(false)
                            else activeDialog = SecurityDialog.WipeAfterNConfirm
                        },
                        trailing = {
                            Switch(
                                checked = wipeAfterNEnabled,
                                onCheckedChange = { checked ->
                                    if (checked) activeDialog = SecurityDialog.WipeAfterNConfirm
                                    else viewModel.setWipeAfterN(false)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = DigiByteRed,
                                    checkedTrackColor = DigiByteRed.copy(alpha = 0.4f)
                                )
                            )
                        }
                    )
                }
            }

            item {
                SettingsCategory(title = stringResource(R.string.sec_recovery_phrase)) {
                    SettingsRow(
                        icon = Icons.Default.Key,
                        iconTint = Color(0xFFFFD700),
                        title = stringResource(R.string.sec_view_phrase),
                        subtitle = stringResource(R.string.sec_view_phrase_sub),
                        onClick = { activeDialog = SecurityDialog.ViewSeedWarning }
                    )
                    seedKeyStatusSubtitle(seedKeyStatus)?.let { (bound, subtitle) ->
                        SettingsRowDivider()
                        SettingsRow(
                            icon = if (bound) Icons.Default.Lock else Icons.Default.LockOpen,
                            iconTint = if (bound) DigiByteAccent else Color(0xFFFFAA00),
                            title = stringResource(R.string.sec_seed_key),
                            subtitle = stringResource(subtitle),
                            onClick = null,
                        )
                    }
                }
            }

            item {
                SettingsCategory(title = stringResource(R.string.sec_danger_zone)) {
                    SettingsRow(
                        icon = Icons.Default.DeleteForever,
                        iconTint = DigiByteRed,
                        title = stringResource(R.string.sec_wipe_wallet),
                        subtitle = stringResource(R.string.sec_wipe_wallet_sub),
                        onClick = { activeDialog = SecurityDialog.WipePinVerify }
                    )
                }
            }
        }

        // ── Dialogs ─────────────────────────────────────────────────────────
        when (activeDialog) {

            SecurityDialog.ChangePinVerify -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_verify_pin),
                    subtitle = stringResource(R.string.sec_verify_pin_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                viewModel.pinCheck.launch {
                                    when (val r = viewModel.verifyPin(pinInput)) {
                                        // The PIN is right, but a wallet still needs its phrase: a change now
                                        // would be refused, so say why instead of taking a new PIN.
                                        is PinVerifyResult.KeyLost -> {
                                            pinError = keyLostMsg; pinInput = ""
                                        }
                                        is PinVerifyResult.Success -> {
                                            pinInput = ""
                                            activeDialog = SecurityDialog.ChangePinNew
                                        }
                                        is PinVerifyResult.KeyNotReady -> {
                                            pinError = keyNotReadyMsg; pinInput = ""
                                        }
                                        is PinVerifyResult.Unavailable -> {
                                            // Not checked, nothing counted: say so and take the PIN again.
                                            pinError = appResources.getString(R.string.pin_check_unavailable); pinInput = ""
                                        }
                                        is PinVerifyResult.LockedOut -> {
                                            pinError = pinLockedCountdownMessage(appResources, r.until); pinInput = ""
                                        }
                                        is PinVerifyResult.ShouldWipe -> {
                                            pinInput = ""; activeDialog = SecurityDialog.None; viewModel.wipeWallet()
                                        }
                                        is PinVerifyResult.Wrong -> {
                                            pinError = incorrectPinMsg; pinInput = ""
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.ChangePinNew -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_new_pin),
                    subtitle = stringResource(R.string.sec_new_pin_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                newPinFirst = pinInput
                                pinInput = ""
                                activeDialog = SecurityDialog.ChangePinConfirm
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.ChangePinConfirm -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_confirm_new_pin),
                    subtitle = stringResource(R.string.sec_confirm_new_pin_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                if (pinInput == newPinFirst) {
                                    val newPin = pinInput
                                    resetDialogState()
                                    scope.launch {
                                        // Success only once the new PIN is on disk; otherwise the old one still opens.
                                        val landed = viewModel.changePin(newPin)
                                        snackMessage = if (landed) pinChangedMsg else pinChangeFailedMsg
                                    }
                                } else {
                                    pinError = pinsMismatchMsg
                                    pinInput = ""
                                    activeDialog = SecurityDialog.ChangePinNew
                                }
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.ViewSeedWarning -> {
                AlertDialog(
                    onDismissRequest = ::resetDialogState,
                    containerColor = Color(0xFF1A2742),
                    title = {
                        Text(
                            stringResource(R.string.sec_view_phrase),
                            color = Color(0xFFFFD700),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = Color(0xFFFFD700),
                                modifier = Modifier.size(32.dp).align(Alignment.CenterHorizontally)
                            )
                            Text(
                                stringResource(R.string.sec_view_phrase_body),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = { activeDialog = SecurityDialog.ViewSeedPinVerify }
                        ) {
                            Text(stringResource(R.string.sec_understand), color = Color(0xFFFFD700))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = ::resetDialogState) {
                            Text(stringResource(R.string.common_cancel), color = Color(0xFF8899AA))
                        }
                    }
                )
            }

            SecurityDialog.ViewSeedPinVerify -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_verify_pin_title),
                    subtitle = stringResource(R.string.sec_verify_pin_view_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                viewModel.pinCheck.launch {
                                    when (val r = viewModel.verifyPin(pinInput)) {
                                        is PinVerifyResult.Success, is PinVerifyResult.KeyLost -> {
                                            pinInput = ""
                                            // Now require biometric
                                            scope.launch {
                                                activeDialog = SecurityDialog.None
                                                if (activity != null && biometricAvailable) {
                                                    val result = biometricAuth.authenticate(
                                                        activity,
                                                        title = appName,
                                                        subtitle = authViewPhraseMsg,
                                                        negativeButtonText = cancelLabel
                                                    )
                                                    if (result is BiometricResult.Success) {
                                                        SeedViewGate.grant()
                                                        navController.navigate("settings_view_seed")
                                                    } else {
                                                        snackMessage = bioRequiredMsg
                                                    }
                                                } else if (!biometricAvailable) {
                                                    // No biometric hardware — PIN alone suffices
                                                    SeedViewGate.grant()
                                                    navController.navigate("settings_view_seed")
                                                }
                                            }
                                        }
                                        is PinVerifyResult.KeyNotReady -> {
                                            pinError = keyNotReadyMsg; pinInput = ""
                                        }
                                        is PinVerifyResult.Unavailable -> {
                                            // Not checked, nothing counted: say so and take the PIN again.
                                            pinError = appResources.getString(R.string.pin_check_unavailable); pinInput = ""
                                        }
                                        is PinVerifyResult.LockedOut -> {
                                            pinError = pinLockedCountdownMessage(appResources, r.until); pinInput = ""
                                        }
                                        is PinVerifyResult.ShouldWipe -> {
                                            pinInput = ""; activeDialog = SecurityDialog.None; viewModel.wipeWallet()
                                        }
                                        is PinVerifyResult.Wrong -> {
                                            pinError = incorrectPinMsg; pinInput = ""
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.FingerprintPinVerify -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_verify_pin_title),
                    subtitle = stringResource(if (fingerprintGoesOn) R.string.sec_biometric_pin_sub else R.string.sec_biometric_off_pin_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                viewModel.pinCheck.launch {
                                    when (val r = viewModel.verifyPin(pinInput)) {
                                        is PinVerifyResult.Success, is PinVerifyResult.KeyLost -> {
                                            pinInput = ""
                                            activeDialog = SecurityDialog.None
                                            // In the screen's scope: a prompt belongs to the screen that is up.
                                            if (!fingerprintGoesOn) {
                                                if (!viewModel.setFingerprint(false)) snackMessage = notSavedMsg
                                            } else scope.launch {
                                                val prompt = activity?.let { biometricAuth.authenticate(it, title = fingerprintTitle, subtitle = fingerprintSubtitle) }
                                                if (prompt is BiometricResult.Success) {
                                                    if (!viewModel.setFingerprint(true)) snackMessage = notSavedMsg
                                                } else {
                                                    snackMessage = bioRequiredMsg
                                                }
                                            }
                                        }
                                        is PinVerifyResult.KeyNotReady -> {
                                            pinError = keyNotReadyMsg; pinInput = ""
                                        }
                                        is PinVerifyResult.Unavailable -> {
                                            // Not checked, nothing counted: say so and take the PIN again.
                                            pinError = appResources.getString(R.string.pin_check_unavailable); pinInput = ""
                                        }
                                        is PinVerifyResult.LockedOut -> {
                                            pinError = pinLockedCountdownMessage(appResources, r.until); pinInput = ""
                                        }
                                        is PinVerifyResult.ShouldWipe -> {
                                            pinInput = ""; activeDialog = SecurityDialog.None; viewModel.wipeWallet()
                                        }
                                        is PinVerifyResult.Wrong -> {
                                            pinError = incorrectPinMsg; pinInput = ""
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.WipePinVerify -> {
                PinVerifyDialog(
                    title = stringResource(R.string.sec_confirm_pin),
                    subtitle = stringResource(R.string.sec_confirm_pin_wipe_sub),
                    pinInput = pinInput,
                    pinError = pinError,
                    onDigit = { d ->
                        if (!viewModel.pinCheck.running && pinInput.length < SEC_PIN_LENGTH) {
                            pinInput += d
                            pinError = null
                            if (pinInput.length == SEC_PIN_LENGTH) {
                                viewModel.pinCheck.launch {
                                    when (val r = viewModel.verifyPin(pinInput)) {
                                        is PinVerifyResult.Success, is PinVerifyResult.KeyLost -> {
                                            pinInput = ""
                                            activeDialog = SecurityDialog.WipeConfirmDialog
                                        }
                                        is PinVerifyResult.KeyNotReady -> {
                                            pinError = keyNotReadyMsg; pinInput = ""
                                        }
                                        is PinVerifyResult.Unavailable -> {
                                            // Not checked, nothing counted: say so and take the PIN again.
                                            pinError = appResources.getString(R.string.pin_check_unavailable); pinInput = ""
                                        }
                                        is PinVerifyResult.LockedOut -> {
                                            pinError = pinLockedCountdownMessage(appResources, r.until); pinInput = ""
                                        }
                                        is PinVerifyResult.ShouldWipe -> {
                                            pinInput = ""; activeDialog = SecurityDialog.None; viewModel.wipeWallet()
                                        }
                                        is PinVerifyResult.Wrong -> {
                                            pinError = incorrectPinMsg; pinInput = ""
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onBackspace = { if (!viewModel.pinCheck.running && pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) },
                    onDismiss = ::resetDialogState
                )
            }

            SecurityDialog.WipeConfirmDialog -> {
                AlertDialog(
                    onDismissRequest = ::resetDialogState,
                    containerColor = Color(0xFF1A2742),
                    title = {
                        Text(stringResource(R.string.sec_wipe_wallet), color = DigiByteRed, fontWeight = FontWeight.Bold)
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                stringResource(R.string.sec_wipe_all_body),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                stringResource(R.string.notes_erased_with_wallet),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                activeDialog = SecurityDialog.None
                                app.aroundtheblock.wallet.ui.export.HistoryExport.userWipes = true
                                viewModel.wipeWallet()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = DigiByteRed)
                        ) {
                            Text(stringResource(R.string.sec_wipe_everything), color = Color.White)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = ::resetDialogState) {
                            Text(stringResource(R.string.common_cancel), color = Color(0xFF8899AA))
                        }
                    }
                )
            }

            SecurityDialog.WipeAfterNConfirm -> {
                var backupAcknowledged by remember { mutableStateOf(false) }
                AlertDialog(
                    onDismissRequest = ::resetDialogState,
                    containerColor = Color(0xFF1A2742),
                    title = {
                        Text(stringResource(R.string.sec_wipe_after, PinManager.WIPE_THRESHOLD), color = DigiByteRed, fontWeight = FontWeight.Bold)
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                stringResource(R.string.sec_wipe_after_body_all, PinManager.WIPE_THRESHOLD),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                stringResource(R.string.notes_erased_with_wallet),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { backupAcknowledged = !backupAcknowledged }
                            ) {
                                Checkbox(
                                    checked = backupAcknowledged,
                                    onCheckedChange = { backupAcknowledged = it },
                                    colors = CheckboxDefaults.colors(checkedColor = DigiByteRed)
                                )
                                Text(
                                    stringResource(R.string.sec_wipe_after_ack),
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    },
                    confirmButton = {
                        Button(
                            enabled = backupAcknowledged,
                            onClick = {
                                viewModel.setWipeAfterN(true)
                                resetDialogState()
                                snackMessage = wipeEnabledMsg
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = DigiByteRed)
                        ) {
                            Text(stringResource(R.string.sec_enable), color = Color.White)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = ::resetDialogState) {
                            Text(stringResource(R.string.common_cancel), color = Color(0xFF8899AA))
                        }
                    }
                )
            }

            SecurityDialog.None -> { /* no dialog */ }
        }
    }
}

/**
 * KS-BIND: the Security-settings status line for the seed key — whether it is bound to the device
 * lock — as (bound, subtitle). Null when there is nothing to say (no wallet, not yet read, or the
 * key could not be asked: UNCHECKED).
 */
internal fun seedKeyStatusSubtitle(status: app.aroundtheblock.wallet.core.security.SeedKeyStatus?): Pair<Boolean, Int>? =
    when (status) {
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.BOUND -> true to R.string.sec_seed_key_bound
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.PENDING -> false to R.string.sec_seed_key_pending
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.NO_LOCK_SCREEN -> false to R.string.sec_seed_key_no_lock
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.LOCK_REMOVED -> false to R.string.sec_seed_key_lock_removed
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.CANNOT_BIND -> false to R.string.sec_seed_key_cannot_bind
        // UNCHECKED: the key could not be asked this visit; no evidence either way, so no line.
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.UNCHECKED,
        app.aroundtheblock.wallet.core.security.SeedKeyStatus.NO_WALLET, null -> null
    }
