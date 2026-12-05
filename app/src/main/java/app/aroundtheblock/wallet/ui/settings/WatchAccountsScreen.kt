package app.aroundtheblock.wallet.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ManageSearch
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.components.rememberSpendAuth
import app.aroundtheblock.wallet.ui.onboarding.RecoveryDateChoice
import app.aroundtheblock.wallet.ui.onboarding.RecoveryDateList
import app.aroundtheblock.wallet.ui.onboarding.RecoveryDateOption
import app.aroundtheblock.wallet.ui.onboarding.recoveryDateOptions
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import kotlinx.coroutines.launch

/** The date the flow is given for [option]: null for "I don't remember". */
internal fun scanDateOf(option: RecoveryDateOption): Long? =
    option.timestamp.takeIf { option.span != RecoveryDateOption.Span.FULL_RESCAN }

/** The whole year of [creationSecs], closed; nothing chosen when it is not known. */
internal fun preselectedDate(creationSecs: Long?): RecoveryDateChoice =
    RecoveryDateChoice(creationSecs?.let { c -> recoveryDateOptions.filter { it.timestamp <= c }.maxByOrNull { it.timestamp } })

/** Settings' row about coins from another wallet app; draws nothing for a wallet created here. */
@Composable
internal fun WatchAccountsSettingsRow(navController: NavController, viewModel: WatchAccountsViewModel = hiltViewModel()) {
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    val shown by viewModel.shown.collectAsStateWithLifecycle()
    val row = shown?.row ?: return
    if (row == WatchAccountsRow.HIDDEN) return
    val title = when (row) {
        WatchAccountsRow.ON -> R.string.set_watch_accounts_on
        WatchAccountsRow.LOOKING -> R.string.watch_accounts_running
        else -> R.string.set_watch_accounts
    }
    val subtitle = when (row) {
        WatchAccountsRow.OFFER, WatchAccountsRow.HIDDEN -> stringResource(R.string.set_watch_accounts_sub)
        WatchAccountsRow.ON -> stringResource(R.string.set_watch_accounts_on_sub, shown?.amount.orEmpty())
        WatchAccountsRow.LOOKING -> stringResource(R.string.set_watch_accounts_running_sub)
        WatchAccountsRow.OWED -> stringResource(R.string.set_watch_accounts_owed)
        WatchAccountsRow.RESTART -> stringResource(R.string.set_watch_accounts_restart)
        WatchAccountsRow.UNREADABLE -> stringResource(R.string.set_watch_accounts_unreadable)
    }
    val warns = row == WatchAccountsRow.OWED || row == WatchAccountsRow.RESTART || row == WatchAccountsRow.UNREADABLE
    val onClick: (() -> Unit)? = when {
        row.canStart -> ({ navController.navigate("watch_accounts") { launchSingleTop = true } })
        row == WatchAccountsRow.RESTART -> viewModel::restartApp
        else -> null
    }
    val color = if (warns) Color(0xFFFFCC66) else Color(0xFF8899AA)
    SettingsRowDivider()
    if (onClick == null) {
        SettingsRow(Icons.Default.ManageSearch, Color(0xFF26C6DA), stringResource(title), subtitle, null, color, trailing = {})
    } else {
        SettingsRow(Icons.Default.ManageSearch, Color(0xFF26C6DA), stringResource(title), subtitle, onClick, color)
    }
}

/** When the phrase was first used, what the search costs, the confirmation, the PIN, and how it ended. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchAccountsScreen(navController: NavController, viewModel: WatchAccountsViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val spendAuth = rememberSpendAuth()
    spendAuth.Dialogs()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    val shown by viewModel.shown.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    val result by viewModel.result.collectAsStateWithLifecycle()
    val row = shown?.row
    // Not for a wallet created here, however the route was reached.
    LaunchedEffect(row) { if (row == WatchAccountsRow.HIDDEN) navController.popBackStack() }
    BackHandler(enabled = running) { }

    val nowSecs = remember { System.currentTimeMillis() / 1000 }
    var choice by remember { mutableStateOf(preselectedDate(viewModel.storedCreationTimeSecs)) }
    // The date as it was when Start was pressed: the one the confirmation is about.
    var confirming by remember { mutableStateOf<RecoveryDateOption?>(null) }
    val title = stringResource(R.string.watch_accounts_title)
    val alreadyOn = row == WatchAccountsRow.ON || row == WatchAccountsRow.OWED

    confirming?.let { option ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            containerColor = Color(0xFF1A2742),
            title = { Text(title, color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(stringResource(R.string.watch_accounts_cost), color = Color(0xFFB0BEC5))
                    if (!alreadyOn) {
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.watch_accounts_cannot_undo), color = Color(0xFFFFCC66), fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    scope.launch {
                        if (spendAuth.authorize(context as? FragmentActivity, title, title)) viewModel.start(scanDateOf(option))
                    }
                }) { Text(stringResource(R.string.watch_accounts_start), color = Color(0xFFFF6D00)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.common_cancel), color = Color(0xFF8899AA)) }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }, enabled = !running) {
                        Icon(Icons.Default.ArrowBack, stringResource(R.string.common_back), tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0A1628))
            )
        },
        containerColor = Color(0xFF0A1628),
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
        ) {
            val outcome = when (result) {
                WatchAccountsResult.NOT_STARTED -> R.string.watch_accounts_not_started
                WatchAccountsResult.SCAN_PENDING -> R.string.watch_accounts_on_scan_pending
                WatchAccountsResult.SENDS_PENDING -> R.string.watch_accounts_sends_pending
                WatchAccountsResult.STARTED, null -> null
            }
            val waiting = when (row) {
                WatchAccountsRow.OWED -> R.string.set_watch_accounts_owed
                WatchAccountsRow.RESTART -> R.string.set_watch_accounts_restart
                WatchAccountsRow.UNREADABLE -> R.string.set_watch_accounts_unreadable
                WatchAccountsRow.LOOKING -> R.string.set_watch_accounts_running_sub
                else -> null
            }
            (outcome ?: waiting)?.let {
                Text(
                    stringResource(it),
                    color = Color(0xFFFFCC66),
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x33FFAA00), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                )
                Spacer(Modifier.height(20.dp))
            }
            Text(stringResource(R.string.watch_accounts_when), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Spacer(Modifier.height(16.dp))
            RecoveryDateList(choice, nowSecs) { choice = it }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.restore_date_warning), color = Color(0xFFFFCC66), fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.watch_accounts_cost), color = Color(0xFFB0BEC5), fontSize = 13.sp)
            if (!alreadyOn) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.watch_accounts_cannot_undo), color = Color(0xFFFFCC66), fontSize = 13.sp)
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { confirming = choice.selected },
                enabled = !running && row?.canStart == true && choice.selected != null,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue),
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                } else {
                    Text(stringResource(if (alreadyOn) R.string.watch_accounts_scan_again else R.string.watch_accounts_start))
                }
            }
        }
    }
}
