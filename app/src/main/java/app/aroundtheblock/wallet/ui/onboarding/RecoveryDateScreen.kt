package app.aroundtheblock.wallet.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteNavy
import java.time.LocalDate

/**
 * RecoveryDateScreen — lets the user pick the approximate wallet creation date.
 * A year first, then optionally a quarter of it: the quarters of the chosen year open under its card,
 * and "any time in that year" stays chosen until a quarter is pressed. The chosen period's start is
 * passed to recoverWallet(), so the SPV scan starts near that point rather than at genesis.
 *
 * Checkpoints are extracted from BRChainParams.h BRMainNetCheckpoints[].
 */
@Composable
fun RecoveryDateScreen(
    navController: NavController,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    var choice by remember { mutableStateOf(RecoveryDateChoice()) }
    val selectedOption = choice.selected
    // NATIVE-FOREIGN-FAMILIES. Plain `remember`, like the date: leaving the screen or recreating it
    // starts both again from nothing chosen, and Start waits for a date.
    var fromOtherApp by remember { mutableStateOf(false) }
    // KS-BIND: the restore writes the wallet record, so its start is where the seed key must be
    // usable (see seedKeyPromptFor). No wallet is open yet, so a prompt locks nothing.
    val context = androidx.compose.ui.platform.LocalContext.current
    val biometricAuth = remember { app.aroundtheblock.wallet.core.security.BiometricAuth() }
    val ksbPromptTitle = stringResource(R.string.app_name_display)
    val ksbPromptSubtitle = stringResource(R.string.ksb_prompt_subtitle)
    // One restore per tap: the prompt opens a gap in which a second tap would start a second one.
    var restoreStarting by remember { mutableStateOf(false) }
    val nowSecs = remember { System.currentTimeMillis() / 1000 }
    // INT-2026-11-19-B: whether the stored PIN is kept is read again as this screen opens, so the
    // step before the write asks on what the device holds now.
    LaunchedEffect(Unit) { viewModel.keepsStoredPin() }
    val afterCurrentPin = rememberCurrentPinStep(viewModel, navController)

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
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Default.CalendarMonth,
                contentDescription = null,
                tint = DigiByteAccent,
                modifier = Modifier.size(48.dp)
            )

            Spacer(Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.restore_date_title),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.restore_date_body),
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFB0BEC5),
                textAlign = TextAlign.Center,
                lineHeight = 20.sp
            )

            Spacer(Modifier.height(32.dp))

            RecoveryDateList(choice, nowSecs) { choice = it }

            Spacer(Modifier.height(20.dp))

            // Honesty banner — the recovery scan starts from the chosen
            // period (a year, or a quarter of one) forward, so any UTXO
            // created before that period (and not yet spent) will not be included in the wallet's balance. If
            // the user picks "I don't remember", the full chain is scanned
            // (slow but complete).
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
                    text = stringResource(R.string.restore_date_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFCC66)
                )
            }

            Spacer(Modifier.height(20.dp))

            OtherAppChoice(checked = fromOtherApp, onChange = { fromOtherApp = it })

            Spacer(Modifier.height(20.dp))

            Button(
                onClick = {
                    // Both answers as they show now, taken together.
                    viewModel.setRecoveryAnswer(selectedOption?.timestamp ?: fullRescanOption.timestamp, fromOtherApp)
                    if (viewModel.mode == OnboardingMode.FIRST_RUN) {
                        if (restoreStarting) return@Button
                        // INT-2026-11-19-B: a flow that keeps the stored PIN took it on the first
                        // screen; it is asked for again here, at the write, only if the app has
                        // left the foreground since.
                        afterCurrentPin {
                            restoreStarting = true
                            // KS-BIND: the probe, the one prompt if needed, and the restore run in the
                            // ViewModel's scope, in one coroutine, so leaving this screen cannot orphan them.
                            viewModel.recoverWallet(
                                seedKeyPromptFor(
                                    biometricAuth,
                                    context as? androidx.fragment.app.FragmentActivity,
                                    ksbPromptTitle, ksbPromptSubtitle,
                                ),
                            ) { success ->
                                restoreStarting = false
                                // The phrase is wiped with a failed restore; its answer goes too.
                                if (!success) fromOtherApp = false
                                if (success) {
                                    navController.navigate("pin_setup") {
                                        popUpTo(ONBOARDING_ROUTE) { inclusive = true }
                                    }
                                }
                            }
                        }
                    } else {
                        // ADD mode: no restore of the running wallet and no PIN setup. The optional
                        // quick start comes first (skipping is its default); then the commit step
                        // writes only the new wallet's record, with the date just stored.
                        navController.navigate(QUICK_START_ROUTE) { launchSingleTop = true }
                    }
                },
                enabled = selectedOption != null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
            ) {
                Text(
                    text = stringResource(R.string.restore_date_start),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            if (uiState is OnboardingUiState.Loading) {
                Spacer(Modifier.height(16.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = DigiByteAccent
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.restore_date_restoring), color = Color(0xFFB0BEC5), fontSize = 14.sp)
                }
            }

            if (uiState is OnboardingUiState.Error) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = (uiState as OnboardingUiState.Error).let {
                        if (it.otherAppRestore) stringResource(R.string.restore_other_app_failed) else it.message
                    },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }

        }
    }
}

/** The years, the quarters of the open one, and "I don't remember". Also used by Settings' search for older coins. */
@Composable
internal fun RecoveryDateList(choice: RecoveryDateChoice, nowSecs: Long, onChoice: (RecoveryDateChoice) -> Unit) {
    // Date range options derived from BRChainParams.h checkpoints
    recoveryDateOptions.forEach { option ->
        val isOpen = choice.isOpen(option)
        RecoveryDateCard(
            option = option,
            isOpen = isOpen,
            chosenPart = choice.selected?.takeIf { it.year == option.year },
            isSelected = choice.cardSelected(option),
            onClick = { onChoice(choice.pressYear(option)) }
        )
        if (isOpen) {
            (listOf(option) + recoveryQuarterOptions(option, nowSecs)).forEach { part ->
                RecoveryPartRow(
                    option = part,
                    isSelected = choice.partSelected(part),
                    onClick = { onChoice(choice.pressPart(part)) }
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }

    // "I don't remember" option — full rescan from genesis
    val isFullRescanSelected = choice.selected == fullRescanOption

    Spacer(Modifier.height(8.dp))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1A1A2E))
            .border(
                1.5.dp,
                if (isFullRescanSelected) DigiByteAccent else Color(0xFF243352),
                RoundedCornerShape(12.dp)
            )
            .selectable(
                selected = isFullRescanSelected,
                role = Role.RadioButton,
                onClick = { onChoice(choice.pressUnsure(fullRescanOption)) }
            )
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.HelpOutline,
                contentDescription = null,
                tint = if (isFullRescanSelected) DigiByteAccent else Color(0xFF546E7A),
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = stringResource(R.string.restore_date_unsure),
                    color = if (isFullRescanSelected) DigiByteAccent else Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
                Text(
                    text = fullRescanOption.subtitleText(),
                    color = Color(0xFF546E7A),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

/** "I don't remember": a scan from the first block. */
internal val fullRescanOption = RecoveryDateOption(
    year = null,
    timestamp = 1389388394L, // DigiByte genesis block timestamp
    span = RecoveryDateOption.Span.FULL_RESCAN,
)

/** The choice about a phrase from another wallet app, off until pressed. */
@Composable
private fun OtherAppChoice(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1A2742))
            .border(1.5.dp, if (checked) DigiByteAccent else Color(0xFF243352), RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = DigiByteAccent, uncheckedColor = Color(0xFF546E7A))
        )
        Spacer(Modifier.width(12.dp))
        Column {
            Text(
                text = stringResource(R.string.restore_other_app_title),
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
            Text(
                text = stringResource(R.string.restore_other_app_body),
                color = Color(0xFFB0BEC5),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun RecoveryDateCard(
    option: RecoveryDateOption,
    isOpen: Boolean,
    chosenPart: RecoveryDateOption?,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) DigiByteNavy else Color(0xFF1A2742))
            .border(
                1.5.dp,
                if (isSelected) DigiByteAccent else Color(0xFF243352),
                RoundedCornerShape(12.dp)
            )
            .semantics {
                if (isOpen) collapse { onClick(); true } else expand { onClick(); true }
            }
            .then(
                // Open, the card only closes itself and the choice is one of the rows under it.
                if (isOpen) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier.selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            )
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isOpen) {
                Icon(
                    imageVector = Icons.Default.ExpandLess,
                    contentDescription = null,
                    tint = DigiByteAccent,
                    modifier = Modifier.size(24.dp)
                )
            } else {
                RadioButton(
                    selected = isSelected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = DigiByteAccent,
                        unselectedColor = Color(0xFF546E7A)
                    )
                )
            }
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    text = option.year?.toString().orEmpty(),
                    color = if (isSelected) Color.White else Color(0xFFB0BEC5),
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = 15.sp
                )
                Text(
                    text = if (isSelected) (chosenPart ?: option).partText() else option.subtitleText(),
                    color = Color(0xFF546E7A),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

/** One choice inside the selected year: the whole year, or one quarter of it. */
@Composable
private fun RecoveryPartRow(
    option: RecoveryDateOption,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp)
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp)
    ) {
        RadioButton(
            selected = isSelected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = DigiByteAccent,
                unselectedColor = Color(0xFF546E7A)
            )
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = option.partText(),
            color = if (isSelected) Color.White else Color(0xFFB0BEC5),
            fontSize = 14.sp
        )
    }
}

/**
 * What is chosen and which year is open. Exactly one control shows as selected once anything is: a
 * row of the open year, the closed card that holds the choice, or "I don't remember". Opening a
 * year chooses any time in it unless it already holds the choice; closing it changes nothing chosen.
 */
internal data class RecoveryDateChoice(
    val selected: RecoveryDateOption? = null,
    val openYear: Int? = null,
) {
    fun isOpen(year: RecoveryDateOption) = openYear == year.year
    fun cardSelected(year: RecoveryDateOption) = !isOpen(year) && selected?.year == year.year
    fun partSelected(part: RecoveryDateOption) = selected == part

    fun pressYear(year: RecoveryDateOption) = when {
        isOpen(year) -> copy(openYear = null)
        selected?.year == year.year -> copy(openYear = year.year)
        else -> RecoveryDateChoice(year, year.year)
    }
    fun pressPart(part: RecoveryDateOption) = copy(selected = part)
    fun pressUnsure(unsure: RecoveryDateOption) = RecoveryDateChoice(unsure)
}

// ── Checkpoint data ────────────────────────────────────────────────────────────

/**
 * One wallet-birth choice. [year] is the card's label (null for the full-rescan "I don't remember"
 * choice); [span] picks the localised subtitle, resolved where the card is drawn by [subtitleText].
 * [quarter] is 1 to 4 for a quarter of [year], null for the whole year.
 */
data class RecoveryDateOption(
    val year: Int?,
    val timestamp: Long,  // Unix epoch seconds — passed to recoverWallet()
    val span: Span = Span.FULL_YEAR,
    val quarter: Int? = null,
) {
    enum class Span { ONWARDS, FULL_YEAR, GENESIS, FULL_RESCAN }
}

@Composable
private fun RecoveryDateOption.subtitleText(): String = when (span) {
    RecoveryDateOption.Span.ONWARDS -> stringResource(R.string.restore_date_onwards, year ?: 0)
    RecoveryDateOption.Span.FULL_YEAR -> stringResource(R.string.restore_date_range, year ?: 0)
    RecoveryDateOption.Span.GENESIS -> stringResource(R.string.restore_date_genesis)
    RecoveryDateOption.Span.FULL_RESCAN -> stringResource(R.string.restore_date_unsure_sub)
}

@Composable
private fun RecoveryDateOption.partText(): String = when (quarter) {
    1 -> stringResource(R.string.restore_date_q1, year ?: 0)
    2 -> stringResource(R.string.restore_date_q2, year ?: 0)
    3 -> stringResource(R.string.restore_date_q3, year ?: 0)
    4 -> stringResource(R.string.restore_date_q4, year ?: 0)
    else -> stringResource(R.string.restore_date_any_time, year ?: 0)
}

/**
 * The quarters of [yearOption] that have started by [nowSecs] (none for "I don't remember"); never a
 * future one. Each starts at 00:00 UTC on Jan 1, Apr 1, Jul 1 or Oct 1, and the first quarter is
 * exactly the year's own timestamp (so 2014's is the genesis time).
 *
 * The margin is the year path's: the core scans from the latest checkpoint at least a week older
 * than the timestamp (BRRecoveryBirthCheckpointHeight), so a local date that differs from UTC's does
 * not put a wallet's first transaction below the floor.
 */
internal fun recoveryQuarterOptions(yearOption: RecoveryDateOption, nowSecs: Long): List<RecoveryDateOption> {
    val year = yearOption.year ?: return emptyList()
    return (1..4).map { quarter ->
        val start = LocalDate.of(year, quarter * 3 - 2, 1).toEpochDay() * 86_400L
        RecoveryDateOption(
            year = year,
            timestamp = if (quarter == 1) yearOption.timestamp else start,
            span = yearOption.span,
            quarter = quarter,
        )
    }.filter { it.timestamp <= nowSecs }
}

/**
 * Yearly checkpoint ranges derived from BRMainNetCheckpoints[] in BRChainParams.h.
 * Timestamps represent the START of that year window (the lowest checkpoint ts in that range).
 * The SPV scan starts from this timestamp and works forward.
 *
 * Source timestamps (from BRChainParams.h):
 *   2014: genesis 1389388394 (Jan 10 2014)
 *   2015: block 1380000 → 1447731080 (Nov 2015)  — use Jan 2015 (pre-checkpoint)
 *   2016: block 3000000 → 1472667779 (Sep 2016)   — use Jan 2016
 *   2017: block 4255555 → 1491329321 (Apr 2017)   — use Jan 2017
 *   2018: block 5862666 → 1515304798 (Jan 2018)
 *   2019: block 9000000 → 1562079462 (Jul 2019)   — use Jan 2019
 *   2020: block 10000000 → 1577042521 (Jan 2020)
 *   2021: block 12000000 → 1606947788 (Dec 2020)  — use Jan 2021
 *   2022: block 13510000 → 1629510979 (Aug 2021)  — use Jan 2022
 *   2023: block 16000000 → 1666719839 (Oct 2022)  — use Jan 2023
 *   2024: block 18000000 → 1696633305 (Oct 2023)  — use Jan 2024
 *   2025: block 20000000 → 1726553537 (Sep 2024)  — use Jan 2025
 *   2026: block 21500000 → 1748982571 (Jun 2025)  — use Jan 2026
 */
val recoveryDateOptions: List<RecoveryDateOption> = listOf(
    RecoveryDateOption(
        year = 2026,
        timestamp = 1767225600L,  // 2026-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.ONWARDS,
    ),
    RecoveryDateOption(
        year = 2025,
        timestamp = 1735689600L,  // 2025-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2024,
        timestamp = 1704067200L,  // 2024-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2023,
        timestamp = 1672531200L,  // 2023-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2022,
        timestamp = 1640995200L,  // 2022-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2021,
        timestamp = 1609459200L,  // 2021-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2020,
        timestamp = 1577836800L,  // 2020-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2019,
        timestamp = 1546300800L,  // 2019-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2018,
        timestamp = 1514764800L,  // 2018-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2017,
        timestamp = 1483228800L,  // 2017-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2016,
        timestamp = 1451606400L,  // 2016-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2015,
        timestamp = 1420070400L,  // 2015-01-01 00:00:00 UTC
        span = RecoveryDateOption.Span.FULL_YEAR,
    ),
    RecoveryDateOption(
        year = 2014,
        timestamp = 1389388394L,  // Genesis block timestamp
        span = RecoveryDateOption.Span.GENESIS,
    ),
)
