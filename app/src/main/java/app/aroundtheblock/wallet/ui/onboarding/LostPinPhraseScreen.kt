package app.aroundtheblock.wallet.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.Bip39Passphrase
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.ui.components.SecureWindow
import app.aroundtheblock.wallet.ui.components.keyboardPadding
import app.aroundtheblock.wallet.ui.components.pinLockedCountdownMessage
import app.aroundtheblock.wallet.ui.navigation.LOST_PIN_PHRASE_ROUTE
import app.aroundtheblock.wallet.ui.navigation.WALLET_PHRASE_DONE_KEY
import app.aroundtheblock.wallet.ui.navigation.WalletToOpen
import app.aroundtheblock.wallet.ui.navigation.pinThenOpenRoute
import app.aroundtheblock.wallet.ui.navigation.pinSetupRoute
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteRed

/** The lost-PIN check for the navigation graph, which is not handed one. */
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface LostPinEntryPoint {
    fun lostPinRecovery(): LostPinRecovery
}

/**
 * LOST-PIN-PHRASE-FIRST (design `docs/superpowers/specs/2026-11-19-lost-pin-phrase-first-design.md`).
 *
 * A wallet record is stored and the app has no PIN. A new PIN is set only after the recovery phrase
 * of a wallet on this phone (any one, mainnet first). The restore's own word entry and passphrase
 * field; no Skip and no erase button (Q3); Back leaves the app (this screen is the only one on the
 * stack). Screenshots are blocked, as on the restore. A wrong phrase keeps the words and says so; it
 * is not counted and has no cooldown.
 *
 * PIN-LAYER opens the same screen over the unlock screen ([asks]): "Forgot PIN?", where a wrong phrase
 * counts as a wrong PIN, and the repair of a wallet the right PIN does not open. Both can be left again.
 */
@Composable
fun LostPinPhraseScreen(
    navController: NavController,
    biometricAuth: BiometricAuth,
    asks: PhraseAsk = PhraseAsk.LOST_PIN,
    viewModel: LostPinPhraseViewModel = hiltViewModel(),
) {
    SecureWindow()
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val state by viewModel.state.collectAsStateWithLifecycle()

    var wordCount by remember { mutableIntStateOf(12) }
    val wordStates: MutableList<String> = remember(wordCount) {
        mutableStateListOf<String>().also { list -> repeat(wordCount) { list.add("") } }
    }
    var focusedField by remember { mutableIntStateOf(-1) }
    var passphraseExpanded by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var keyLost by remember { mutableStateOf(false) }

    val promptTitle = stringResource(R.string.app_name_display)
    val promptSubtitle = stringResource(R.string.lost_pin_prompt_subtitle)
    val mismatchMsg = stringResource(R.string.lost_pin_mismatch)
    val uncheckedMsg = stringResource(R.string.lost_pin_unchecked)
    val unreadableMsg = stringResource(R.string.lost_pin_unreadable)
    val resources = context.resources
    val activeUnreadableMsg = stringResource(R.string.lost_pin_active_unreadable)

    LaunchedEffect(state) {
        val done = state as? LostPinPhraseViewModel.State.Done ?: return@LaunchedEffect
        when (val outcome = done.outcome) {
            is LostPinOutcome.Opened -> {
                // The phrase screen is replaced by PIN setup; Back there leaves the app.
                navController.navigate(pinSetupRoute(outcome.pinOnly)) {
                    popUpTo(if (asks == PhraseAsk.LOST_PIN) LOST_PIN_PHRASE_ROUTE else "unlock") { inclusive = true }
                    launchSingleTop = true
                }
            }
            is LostPinOutcome.OpenAfterPin -> {
                // The proven wallet is not the one in use, which stays closed: the PIN, then that wallet.
                navController.navigate(pinThenOpenRoute(WalletToOpen(outcome.id, outcome.testnet))) {
                    popUpTo(if (asks == PhraseAsk.LOST_PIN) LOST_PIN_PHRASE_ROUTE else "unlock") { inclusive = true }
                    launchSingleTop = true
                }
            }
            is LostPinOutcome.Repaired -> {
                navController.previousBackStackEntry?.savedStateHandle?.set(WALLET_PHRASE_DONE_KEY, true)
                navController.popBackStack()
            }
            is LostPinOutcome.WrongPhrase ->
                message = listOfNotNull(mismatchMsg, outcome.lockedUntil?.let { pinLockedCountdownMessage(resources, it) }).joinToString(" ")
            is LostPinOutcome.LockedOut -> message = pinLockedCountdownMessage(resources, outcome.until)
            // The unlock screen runs the wipe that is owed now, as after the last wrong PIN.
            LostPinOutcome.WipeOwed -> navController.popBackStack()
            LostPinOutcome.Mismatch -> message = mismatchMsg
            LostPinOutcome.Unchecked -> message = uncheckedMsg
            LostPinOutcome.Unreadable -> message = unreadableMsg
            LostPinOutcome.ActiveUnreadable -> message = activeUnreadableMsg
            LostPinOutcome.KeyLost -> keyLost = true
            // The app restarts into the matched wallet; nothing to show meanwhile.
            is LostPinOutcome.SwitchTo -> Unit
            // A PIN was set meanwhile, or no record is left: the start decides again.
            LostPinOutcome.NotNeeded -> message = uncheckedMsg
        }
        viewModel.consumed()
    }

    val checking = state is LostPinPhraseViewModel.State.Checking
    // The check goes on in the ViewModel: leaving under it would lose its answer.
    androidx.activity.compose.BackHandler(enabled = checking) {}

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0A1628))) {
        if (keyLost) {
            // The wallet key went with the device lock: only a restore from the phrase recovers it.
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.unlock_device_lock_removed),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }
            return@Box
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .keyboardPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.lost_pin_title),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(
                    when (asks) {
                        PhraseAsk.LOST_PIN -> R.string.lost_pin_body
                        PhraseAsk.FORGOT_PIN -> R.string.forgot_pin_body
                        PhraseAsk.REPAIR -> R.string.wallet_phrase_body
                    }
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFB0BEC5)
            )
            Spacer(Modifier.height(20.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(12, 24).forEach { count ->
                    FilterChip(
                        selected = wordCount == count,
                        onClick = { wordCount = count },
                        label = { Text(stringResource(R.string.onb_words_count, count)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DigiByteBlue,
                            selectedLabelColor = Color.White,
                            containerColor = Color(0xFF1A2742),
                            labelColor = Color(0xFFB0BEC5)
                        )
                    )
                }
            }
            Spacer(Modifier.height(20.dp))

            for (row in 0 until wordCount / 2) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    for (idx in listOf(row * 2, row * 2 + 1)) {
                        WordInputField(
                            index = idx,
                            value = if (idx < wordStates.size) wordStates[idx] else "",
                            onValueChange = { v ->
                                if (idx < wordStates.size) wordStates[idx] = v
                                message = null
                            },
                            onFocused = { focusedField = idx },
                            onSuggestionSelected = { s ->
                                if (idx < wordStates.size) wordStates[idx] = s
                                focusedField = -1
                            },
                            isFocused = focusedField == idx,
                            modifier = Modifier.weight(1f),
                            imeAction = if (idx == wordCount - 1) ImeAction.Done else ImeAction.Next
                        )
                    }
                }
            }

            RestorePassphraseField(
                expanded = passphraseExpanded,
                onExpandedChange = { passphraseExpanded = it },
                passphrase = passphrase,
                onPassphraseChange = { passphrase = it; message = null },
                modifier = Modifier.padding(top = 8.dp),
            )

            message?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = it,
                    color = DigiByteRed,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(24.dp))

            Button(
                onClick = {
                    val words = wordStates.toList().map { it.trim() }
                    if (words.any { it.isBlank() }) {
                        message = context.getString(R.string.restore_err_fill_all, wordCount)
                        return@Button
                    }
                    val invalid = words.filter { !Bip39WordList.isValidWord(it) }
                    if (invalid.isNotEmpty()) {
                        message = context.getString(R.string.restore_err_invalid_words, invalid.take(3).joinToString(", "))
                        return@Button
                    }
                    val normalized = words.joinToString(" ") { it.lowercase() }
                    if (!NativeBridge.isValidMnemonic(normalized)) {
                        message = context.getString(R.string.restore_err_checksum)
                        return@Button
                    }
                    // Only an open, non-empty field counts, as on the restore screen.
                    val entered = passphrase.takeIf { passphraseExpanded && it.isNotEmpty() }
                    if (entered != null && !Bip39Passphrase.isValid(entered)) return@Button
                    message = null
                    // From here the words are bytes the ViewModel owns and zeroes.
                    viewModel.submit(
                        phrase = normalized.toByteArray(Charsets.UTF_8),
                        passphrase = Bip39Passphrase.prepare(entered),
                        asks = asks,
                        deviceCredential = {
                            val a = activity
                            a != null && biometricAuth.authenticateDeviceCredential(a, title = promptTitle, subtitle = promptSubtitle) is BiometricResult.Success
                        },
                    )
                },
                enabled = !checking,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
            ) {
                if (checking) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = DigiByteAccent)
                } else {
                    Text(text = stringResource(R.string.recover_continue), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(20.dp))
            if (asks == PhraseAsk.LOST_PIN) {
                // Q3: no erase button. Someone without the phrase is told plainly what it costs.
                Text(
                    text = stringResource(R.string.lost_pin_no_phrase),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF8FA1B8)
                )
            } else {
                androidx.compose.material3.TextButton(
                    onClick = { navController.popBackStack() },
                    enabled = !checking,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.common_back), color = DigiByteAccent) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
