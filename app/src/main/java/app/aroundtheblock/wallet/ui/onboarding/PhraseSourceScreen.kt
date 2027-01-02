package app.aroundtheblock.wallet.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteNavy

/**
 * "Where is this phrase from?" (COINOMI-DIGIID-APP U1): the restore's question, after the phrase and
 * before the rest of the restore, on the first run and when adding a wallet.
 *
 * The answer decides which Digi-ID identity the restored wallet signs in with, and whether it also
 * watches the account trees other wallet apps use (`WalletIdentityProperties.forRestored`). Nothing
 * is preselected, Continue waits for an answer, and the ViewModel refuses a restore without one. The
 * answer lives in the ViewModel with the phrase, so it survives a recreated screen and goes when the
 * phrase is changed.
 *
 * An answer that watches other accounts cannot be undone later, so the screen says what it does as
 * soon as it is chosen, before Continue ([showsCoinSearchNote]).
 *
 * The question took in the date screen's "This phrase came from another wallet app" tick. The two
 * did not ask the same thing: the tick asked about coins (count the account trees other apps use),
 * the question asks about identity (which Digi-ID key signs). They are one question because a
 * phrase from Coinomi or another wallet needs both, by the owner's decision of 2026-12-01. So one
 * answer now sets two things with different lifetimes: the sign-in can be changed later in Settings,
 * the coin search cannot be turned off. "HoldFast" and "Not sure" set neither; "Not sure" says where
 * the coin search is in Settings.
 *
 * With no phrase held (a failed restore wiped it, before or while this screen shows, or the process
 * was restarted) there is nothing to ask about: the screen goes back to phrase entry
 * ([questionNeedsPhraseEntry]).
 */
@Composable
fun PhraseSourceScreen(
    navController: NavController,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val shown by viewModel.restoreAnswer.collectAsStateWithLifecycle()
    val selected = shown.source
    // No phrase to restore: back to phrase entry, so the user is not led on to a Start that does nothing.
    // Keyed on the decision, so it also runs when a restore fails and wipes the phrase while this
    // screen is showing (Start, then Back, then the failure), not only when the screen opens.
    val phraseHeld by viewModel.restorePhraseHeld.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val needsPhraseEntry = questionNeedsPhraseEntry(phraseHeld, uiState)
    LaunchedEffect(needsPhraseEntry) {
        if (needsPhraseEntry) {
            if (!navController.popBackStack("mnemonic_input", inclusive = false)) {
                navController.navigate("mnemonic_input") { popUpTo(RESTORE_SOURCE_ROUTE) { inclusive = true } }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A1628))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp)
        ) {
            Text(
                text = stringResource(R.string.restore_source_title),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.restore_source_body),
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFB0BEC5),
                lineHeight = 20.sp
            )
            Spacer(Modifier.height(24.dp))

            PhraseSource.entries.forEach { source ->
                PhraseSourceOption(
                    title = source.title(),
                    subtitle = source.subtitle(),
                    isSelected = selected == source,
                    onClick = { viewModel.setPhraseSource(source) }
                )
                Spacer(Modifier.height(10.dp))
            }

            if (showsCoinSearchNote(selected)) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x33FFAA00), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        Icons.Filled.Info,
                        contentDescription = null,
                        tint = Color(0xFFFFAA00),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.restore_source_watch_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFCC66)
                    )
                }
            }

            // A Komodo Wallet phrase restores an empty wallet: its coins are under a key no restore derives.
            if (showsKomodoNote(selected)) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.restore_source_komodo_note, stringResource(R.string.set_recover_other)),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB0BEC5)
                )
            }

            Spacer(Modifier.height(20.dp))

            Button(
                onClick = {
                    if (viewModel.mode == OnboardingMode.FIRST_RUN) {
                        // Next: the restore-privately screen, where the user may opt in to the
                        // other-formats scan, then the wallet-birth date.
                        navController.navigate("recovery_scan") { launchSingleTop = true }
                    } else {
                        // ADD mode goes straight to the birth date: the recovery scan's disclosure does
                        // not say a lookup links this wallet to the others, so it is not offered (F9).
                        navController.navigate("recovery_date") { launchSingleTop = true }
                    }
                },
                enabled = selected != null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
            ) {
                Text(
                    text = stringResource(R.string.restore_source_continue),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun PhraseSource.title(): String = when (this) {
    PhraseSource.HOLDFAST -> stringResource(R.string.restore_source_holdfast, stringResource(R.string.app_name_display))
    PhraseSource.COINOMI -> stringResource(R.string.restore_source_coinomi)
    PhraseSource.OTHER_WALLET -> stringResource(R.string.restore_source_other)
    PhraseSource.NOT_SURE -> stringResource(R.string.restore_source_unsure)
}

@Composable
private fun PhraseSource.subtitle(): String = when (this) {
    PhraseSource.HOLDFAST -> stringResource(R.string.restore_source_holdfast_sub)
    PhraseSource.COINOMI -> stringResource(R.string.restore_source_coinomi_sub)
    PhraseSource.OTHER_WALLET -> stringResource(R.string.restore_source_other_sub)
    // Only "Not sure" names the Settings row that searches for other apps' coins, by that row's own
    // label. A phrase of this app's own is not sent there: missing coins then usually mean the sync
    // has not finished or the date was too late, and that search costs a rescan and cannot be undone.
    PhraseSource.NOT_SURE -> stringResource(R.string.restore_source_unsure_sub, stringResource(R.string.set_watch_accounts))
}

/** One of the four answers: a radio, never a tick, since exactly one is the answer. */
@Composable
private fun PhraseSourceOption(title: String, subtitle: String, isSelected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) DigiByteNavy else Color(0xFF1A2742))
            .border(1.5.dp, if (isSelected) DigiByteAccent else Color(0xFF243352), RoundedCornerShape(12.dp))
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top
    ) {
        RadioButton(
            selected = isSelected,
            onClick = null,
            colors = RadioButtonDefaults.colors(selectedColor = DigiByteAccent, unselectedColor = Color(0xFF546E7A))
        )
        Spacer(Modifier.width(12.dp))
        Column {
            Text(
                text = title,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
            Text(
                text = subtitle,
                color = Color(0xFFB0BEC5),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}
