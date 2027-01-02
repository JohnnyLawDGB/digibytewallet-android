package app.aroundtheblock.wallet.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.recovery.DerivationProfile
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import java.text.NumberFormat
import java.util.Locale

/**
 * Restore privately, with an optional check of other wallet apps' formats. Sits between phrase
 * entry and the wallet-birth date.
 *
 * NOTHING IS SENT BY DEFAULT. The restored wallet finds this app's own address formats — native
 * (dgb1q…), legacy (D…), Taproot, DigiDollar — with compact-filter sync, on the phone. Funds that
 * another app put on a different derivation path (BIP44 Coinomi/Ledger/Trezor, BIP49, old
 * BreadWallet forks) are invisible to that sync, and finding them means asking a server: the scan
 * derives every profile in [app.aroundtheblock.wallet.core.recovery.DerivationProfile.RECOVERY]
 * and sends those addresses to the reconcile backend. So it runs only when the user asks, after
 * being told exactly that (owner decision 2026-10-05). The same scan stays available later in
 * Settings → Recover funds.
 */
@Composable
fun RecoveryScanScreen(
    navController: NavController,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val scanState by viewModel.scanResults.collectAsStateWithLifecycle()
    val verdict by viewModel.passphraseVerdict.collectAsStateWithLifecycle()
    val onContinue = {
        navController.navigate("recovery_date") {
            popUpTo("recovery_scan") { inclusive = true }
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
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Default.TravelExplore,
                contentDescription = null,
                tint = DigiByteAccent,
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.restore_scan_title),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.restore_scan_body),
                color = Color(0xFFB0BEC5),
                fontSize = 13.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))

            when (val s = scanState) {
                is RecoveryScanService.State.Idle ->
                    OtherFormatsOffer(onScan = { viewModel.runRecoveryScan() })

                is RecoveryScanService.State.Scanning ->
                    ScanningBody(stage = s.stage)

                is RecoveryScanService.State.Failed ->
                    FailedBody(s.reason) { viewModel.runRecoveryScan() }

                is RecoveryScanService.State.Done ->
                    DoneBody(state = s, verdict = verdict)
            }

            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onContinue,
                enabled = scanState !is RecoveryScanService.State.Scanning,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue),
            ) {
                Text(stringResource(R.string.recover_continue), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            }
        }
    }
}

/** The opt-in, and the honest description of what it sends. */
@Composable
private fun OtherFormatsOffer(onScan: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF1A2742), RoundedCornerShape(12.dp))
            .padding(16.dp)
    ) {
        Text(
            stringResource(R.string.restore_other_title),
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.restore_other_body),
            color = Color(0xFFB0BEC5),
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onScan,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.restore_other_check), color = DigiByteAccent) }
    }
}

@Composable
private fun ScanningBody(stage: String?) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF1A2742), RoundedCornerShape(12.dp))
            .padding(20.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            CircularProgressIndicator(color = DigiByteAccent)
            Spacer(Modifier.height(12.dp))
            Text(
                stage ?: stringResource(R.string.restore_scan_deriving),
                color = Color.White,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.restore_scan_duration),
                color = Color(0xFFB0BEC5),
                fontSize = 12.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
private fun FailedBody(reason: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(Color(0x33FF5252), RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Column {
                Text(stringResource(R.string.restore_scan_failed), color = Color(0xFFFF8A80), fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(reason, color = Color(0xFFB0BEC5), fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.restore_scan_retry), color = DigiByteAccent) }
    }
}

@Composable
private fun DoneBody(
    state: RecoveryScanService.State.Done,
    verdict: app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict.Outcome?,
) {
    val fmt = remember {
        NumberFormat.getNumberInstance(Locale.US).apply {
            minimumFractionDigits = 2
            maximumFractionDigits = 8
        }
    }

    // Headline — total + non-native call-out
    val totalDgb = state.totalBalanceSat / 100_000_000.0
    val nonNativeTotalSat = state.nonNativeWithFunds.sumOf { it.totalSat }
    val nonNativeDgb = nonNativeTotalSat / 100_000_000.0

    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    if (state.totalBalanceSat > 0) Color(0x3348B76D) else Color(0xFF1A2742),
                    RoundedCornerShape(12.dp)
                )
                .padding(16.dp)
        ) {
            Column {
                val headline = ScanHeadline.of(state)
                Text(
                    when (headline) {
                        ScanHeadline.FOUND -> stringResource(R.string.restore_found_title)
                        ScanHeadline.UNREACHABLE -> stringResource(R.string.restore_unreachable_title)
                        ScanHeadline.INCOMPLETE -> stringResource(R.string.rf_couldnt_finish)
                        ScanHeadline.NONE -> stringResource(R.string.restore_none_title)
                    },
                    color = when (headline) {
                        ScanHeadline.FOUND -> Color(0xFF6BE8A3)
                        ScanHeadline.UNREACHABLE, ScanHeadline.INCOMPLETE -> Color(0xFFFFCC66)
                        ScanHeadline.NONE -> Color.White
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when (headline) {
                        ScanHeadline.FOUND -> {
                            val pathsWithFunds = state.results.count { it.totalSat > 0 }
                            pluralStringResource(
                                R.plurals.restore_found_body,
                                pathsWithFunds,
                                fmt.format(totalDgb),
                                pathsWithFunds,
                            )
                        }
                        ScanHeadline.UNREACHABLE ->
                            stringResource(R.string.restore_unreachable_body)
                        ScanHeadline.INCOMPLETE ->
                            if (state.tooLargeProfileLabels.isNotEmpty())
                                stringResource(R.string.rf_path_too_large, state.tooLargeProfileLabels.joinToString(", "))
                            else if (state.unreachableProfileLabels.isNotEmpty())
                                stringResource(R.string.rf_partial_body, state.unreachableProfileLabels.joinToString(", "))
                            else stringResource(R.string.rf_capped_body, state.cappedProfileLabels.joinToString(", "))
                        ScanHeadline.NONE ->
                            stringResource(R.string.restore_none_body)
                    },
                    color = Color(0xFFB0BEC5),
                    fontSize = 13.sp,
                )
                // KOMODO-PHRASE: not looked at, because a passphrase was entered. Not the same as empty.
                if (state.phraseKeySkipped) {
                    Spacer(Modifier.height(8.dp))
                    Text(app.aroundtheblock.wallet.ui.recovery.komodoSkippedText(), color = Color(0xFFFFCC66), fontSize = 12.sp)
                }
                if (state.nonNativeWithFunds.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.restore_nonnative_note, fmt.format(nonNativeDgb)),
                        color = Color(0xFFFFCC66),
                        fontSize = 12.sp,
                    )
                }
                // A path whose window hit the scan's cap while still in use is not a finished
                // answer (4.1.3 G1).
                // Said once: when the cap is the only gap, the body above already says it.
                if (state.cappedProfileLabels.isNotEmpty() &&
                    (headline != ScanHeadline.INCOMPLETE || state.unreachableProfileLabels.isNotEmpty())) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.rf_capped_body, state.cappedProfileLabels.joinToString(", ")),
                        color = Color(0xFFFFCC66),
                        fontSize = 12.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        // Per-profile breakdown
        state.results.forEach { r ->
            ProfileCard(r, fmt)
            Spacer(Modifier.height(10.dp))
        }

        // Set only when a passphrase was entered. Without one, an empty result needs no caveat.
        if (verdict != null && verdict != app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict.Outcome.FOUND) {
            Text(
                stringResource(R.string.restore_pass_nothing_found),
                color = Color(0xFFFFCC66),
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun ProfileCard(
    result: RecoveryScanService.ProfileResult,
    fmt: NumberFormat,
) {
    val hasFunds = result.totalSat > 0
    val unchecked = profileUnchecked(result)
    val dgb = result.totalSat / 100_000_000.0
    Box(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF1A2742), RoundedCornerShape(10.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            // CheckCircle when funds exist; FiberManualRecord (filled dot)
            // when empty so the row reads as informational rather than as
            // a radio button waiting for selection.
            Icon(
                if (hasFunds) Icons.Default.CheckCircle else Icons.Default.FiberManualRecord,
                contentDescription = null,
                tint = when {
                    hasFunds -> DigiByteAccent
                    unchecked -> Color(0xFFFFCC66)
                    else -> Color(0xFF546E7A)
                },
                modifier = Modifier.size(if (hasFunds) 20.dp else 10.dp)
                    .padding(top = if (hasFunds) 0.dp else 5.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    result.profile.label,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    result.profile.description,
                    color = Color(0xFFB0BEC5),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    // An unasked path scanned nothing: its path only, never "N addresses scanned".
                    if (unchecked) result.profile.pathString()
                    else pluralStringResource(
                        R.plurals.restore_addresses_scanned,
                        result.addresses.size,
                        result.profile.pathString(),
                        result.addresses.size,
                    ),
                    color = Color(0xFF546E7A),
                    fontSize = 11.sp,
                )
            }
            if (hasFunds) {
                Text(
                    "${fmt.format(dgb)} DGB",
                    color = DigiByteAccent,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
            } else if (unchecked) {
                // Not asked: never drawn like a path that answered empty (DS-FAIL-NOT-EMPTY).
                Text(
                    stringResource(R.string.restore_profile_unchecked),
                    color = Color(0xFFFFCC66),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

/**
 * The headline of the restore's scan result. Pure, so its rule is tested.
 *
 * DS-FAIL-NOT-EMPTY: a scan with SOME paths unreachable and nothing found on the rest is not
 * "No funds detected": a path that was not asked holds what it holds. Until this only a total
 * outage ([RecoveryScanService.State.Done.allBackendUnreachable]) was told apart, so one path
 * answering 503 while the others came back empty read as a confident none.
 */
internal enum class ScanHeadline { FOUND, UNREACHABLE, INCOMPLETE, NONE;
    companion object {
        fun of(state: RecoveryScanService.State.Done): ScanHeadline = when {
            state.totalBalanceSat > 0 -> FOUND
            state.allBackendUnreachable -> UNREACHABLE
            state.anyBackendUnreachable -> INCOMPLETE
            // Cut short at the cap on a path still in use (4.1.3 G1): not a finished answer either.
            state.cappedProfileLabels.isNotEmpty() -> INCOMPLETE
            else -> NONE
        }
    }
}

/** A profile the scan derived addresses for and could not ask about: "could not be checked",
 *  never shown like an empty one. */
internal fun profileUnchecked(result: RecoveryScanService.ProfileResult): Boolean =
    if (result.addresses.isEmpty()) result.profile.isPhraseKey else !result.reachableBackend
