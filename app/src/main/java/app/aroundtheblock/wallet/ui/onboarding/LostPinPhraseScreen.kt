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
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.ui.components.SecureWindow
import app.aroundtheblock.wallet.ui.components.keyboardPadding
import app.aroundtheblock.wallet.ui.components.pinLockedCountdownMessage
import app.aroundtheblock.wallet.ui.navigation.LOST_PIN_PHRASE_ROUTE
import app.aroundtheblock.wallet.ui.navigation.WALLET_PHRASE_DONE_KEY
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
    var keyGone by remember { mutableStateOf<KeyGone?>(null) }

    val promptTitle = stringResource(R.string.app_name_display)
    val promptSubtitle = stringResource(R.string.lost_pin_prompt_subtitle)
    val resources = context.resources

    LaunchedEffect(state) {
        val done = state as? LostPinPhraseViewModel.State.Done ?: return@LaunchedEffect
        when (val step = phraseStep(done.outcome)) {
            is PhraseStep.Go -> navController.navigate(step.route) {
                popUpTo(if (asks == PhraseAsk.LOST_PIN) LOST_PIN_PHRASE_ROUTE else "unlock") { inclusive = true }
                launchSingleTop = true
            }
            PhraseStep.BackToUnlock -> {
                navController.previousBackStackEntry?.savedStateHandle?.set(WALLET_PHRASE_DONE_KEY, true)
                navController.popBackStack()
            }
            is PhraseStep.Say -> message = listOfNotNull(
                step.text?.let { resources.getString(it) },
                step.lockedUntil?.let { pinLockedCountdownMessage(resources, it) },
            ).joinToString(" ")
            PhraseStep.KeyLost -> keyGone = viewModel.keyGone()
            PhraseStep.Wait -> Unit
        }
        viewModel.consumed()
    }

    val checking = state is LostPinPhraseViewModel.State.Checking
    // Empty for the moment it takes to read: never the other text first.
    val body by androidx.compose.runtime.produceState<Int?>(null, asks) { value = viewModel.body(asks) }
    // The check goes on in the ViewModel: leaving under it would lose its answer.
    androidx.activity.compose.BackHandler(enabled = checking) {}

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0A1628))) {
        keyGone?.let { gone ->
            // The wallet key went with the device lock: the phrase typed here cannot open it, and where it can
            // is said. Opened over the unlock screen, the way back to it is a button.
            KeyGonePage(gone, onBack = { navController.popBackStack(); Unit }.takeIf { asks != PhraseAsk.LOST_PIN })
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
                text = body?.let { stringResource(it) }.orEmpty(),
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

/** The wallet's key is gone with the phone's screen lock: what brings the wallet back, and the way back if there is one. */
@Composable
internal fun KeyGonePage(gone: KeyGone, onBack: (() -> Unit)?) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(gone.text),
            color = Color.White,
            textAlign = TextAlign.Center,
        )
        if (onBack != null) {
            Spacer(Modifier.height(24.dp))
            Button(onClick = onBack, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.common_back))
            }
        }
    }
}
