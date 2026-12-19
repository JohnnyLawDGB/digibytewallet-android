package app.aroundtheblock.wallet.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import kotlinx.coroutines.launch

/**
 * Settings → Digi-ID (COINOMI-DIGIID-APP U2): one switch, "Coinomi-compatible sign-in", for the
 * wallet named at the top. Flipping it opens a dialog that says what changes; confirming asks for
 * the PIN or a biometric; only then does the view-model end the sessions and write the setting.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DigiIdSettingsScreen(navController: NavController, viewModel: DigiIdSettingsViewModel = hiltViewModel()) {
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
    val failure by viewModel.failure.collectAsStateWithLifecycle()
    // A change under way is not left half-watched: it ends in seconds, and its result is shown here.
    BackHandler(enabled = running) { }

    val switch = shown?.switch
    val walletName = shown?.walletName
    // What the switch was asked to become, while the dialog about it is open.
    var asking by remember { mutableStateOf<Boolean?>(null) }

    asking?.let { on ->
        val title = stringResource(if (on) R.string.digiid_coinomi_on_title else R.string.digiid_coinomi_off_title)
        val authSubtitle = stringResource(R.string.digiid_auth_subtitle, walletName ?: stringResource(R.string.app_name_display))
        val everySite = shown?.changesEverySite == true
        AlertDialog(
            onDismissRequest = { asking = null },
            containerColor = Color(0xFF1A2742),
            title = { Text(title, color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(stringResource(changeBody(everySite)), color = Color(0xFFB0BEC5))
                    if (everySite) {
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.digiid_change_market_note), color = Color(0xFFFFCC66))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    scope.launch {
                        if (spendAuth.authorize(context as? FragmentActivity, title, authSubtitle)) viewModel.change(on)
                    }
                }) { Text(stringResource(R.string.digiid_change_confirm), color = Color(0xFFFF6D00)) }
            },
            dismissButton = {
                TextButton(onClick = { asking = null }) { Text(stringResource(R.string.common_cancel), color = Color(0xFF8899AA)) }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.set_digiid), color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }, enabled = !running) {
                        Icon(Icons.Default.ArrowBack, stringResource(R.string.common_back), tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0A1628)),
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
            walletName?.let {
                Text(stringResource(R.string.digiid_settings_wallet, it), color = Color(0xFF8899AA), fontSize = 14.sp)
                Spacer(Modifier.height(16.dp))
            }
            val notice = when {
                switch == DigiIdSwitch.UNREADABLE -> R.string.digiid_settings_unreadable
                else -> failure?.let(::failureText)
            }
            notice?.let {
                Text(
                    stringResource(it),
                    color = Color(0xFFFFCC66),
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x33FFAA00), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                )
                Spacer(Modifier.height(16.dp))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1A2742), RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.digiid_coinomi_signin),
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        stringResource(R.string.digiid_coinomi_signin_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF8899AA),
                    )
                }
                Spacer(Modifier.width(12.dp))
                if (running || switch == null) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = Color.White)
                } else {
                    Switch(
                        checked = switch == DigiIdSwitch.ON,
                        // Flipping it changes nothing yet: it opens the dialog about the change.
                        onCheckedChange = { asking = it },
                        enabled = switch.canChange,
                        colors = SwitchDefaults.colors(checkedTrackColor = DigiByteBlue),
                    )
                }
            }
        }
    }
}
