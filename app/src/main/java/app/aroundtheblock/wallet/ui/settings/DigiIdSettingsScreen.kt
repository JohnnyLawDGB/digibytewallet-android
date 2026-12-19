package app.aroundtheblock.wallet.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.semantics.Role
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
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Change
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.ui.components.rememberSpendAuth
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import kotlinx.coroutines.launch

/**
 * Settings → Digi-ID (COINOMI-DIGIID-APP U2), for the wallet named at the top: the switch
 * "Coinomi-compatible sign-in" and the row "Site sign-in keys". Neither control changes anything
 * when touched: it opens a dialog that says what changes; confirming asks for the PIN or a
 * biometric; only then does the view-model end the sessions and write the setting.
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
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    // Leaving the screen is how a notice is put away; a lock is not leaving (the unlock comes back
    // here and the notice is still shown). A change under way is not left half-watched.
    val leave = {
        viewModel.dismissNotice()
        navController.popBackStack()
        Unit
    }
    BackHandler(enabled = running || notice != null) { if (!running) leave() }

    val switch = shown?.switch
    val walletName = shown?.walletName
    // What was asked for, while the dialog about it is open.
    var asking by remember { mutableStateOf<Change?>(null) }

    asking?.let { change ->
        val title = stringResource(
            when (change) {
                is Change.CoinomiSignIn -> if (change.on) R.string.digiid_coinomi_on_title else R.string.digiid_coinomi_off_title
                is Change.SiteKeys -> R.string.digiid_site_keys_title
            },
        )
        val authSubtitle = stringResource(R.string.digiid_auth_subtitle, walletName ?: stringResource(R.string.app_name_display))
        val everySite = change is Change.CoinomiSignIn && shown?.changesEverySite == true
        AlertDialog(
            onDismissRequest = { asking = null },
            containerColor = Color(0xFF1A2742),
            title = { Text(title, color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    when (change) {
                        is Change.CoinomiSignIn -> {
                            Text(stringResource(changeBody(everySite)), color = Color(0xFFB0BEC5))
                            if (everySite) {
                                Spacer(Modifier.height(12.dp))
                                Text(stringResource(R.string.digiid_change_market_note), color = Color(0xFFFFCC66))
                            }
                        }
                        // The keys change at every site but DigiScope; the text names both sign-outs itself.
                        is Change.SiteKeys -> Text(stringResource(R.string.digiid_site_keys_body), color = Color(0xFFB0BEC5))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    scope.launch {
                        if (spendAuth.authorize(context as? FragmentActivity, title, authSubtitle)) viewModel.change(change)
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
                    IconButton(onClick = leave, enabled = !running) {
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
            val shownNotice = if (switch == DigiIdSwitch.UNREADABLE) DigiIdNotice.UNREADABLE else notice
            shownNotice?.let {
                Text(
                    stringResource(it.text),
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
                        onCheckedChange = { asking = Change.CoinomiSignIn(it) },
                        enabled = switch.canChange,
                        colors = SwitchDefaults.colors(checkedTrackColor = DigiByteBlue),
                    )
                }
            }

            val siteKeys = shown?.siteKeys
            val root = shown?.siteKeyRoot
            if (siteKeys != null && root != null) {
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1A2742), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Text(
                        stringResource(R.string.digiid_site_keys),
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        stringResource(R.string.digiid_site_keys_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF8899AA),
                    )
                    Spacer(Modifier.height(8.dp))
                    for (option in SiteKeyRoot.entries) {
                        val selected = option == root
                        val enabled = siteKeys.canChange && !running
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                // Choosing the other keys changes nothing yet: it opens the dialog about the change.
                                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                                    if (!selected) asking = Change.SiteKeys(option)
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null, enabled = enabled)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(
                                    when (option) {
                                        SiteKeyRoot.DIGIBYTE -> R.string.digiid_site_keys_digibyte
                                        SiteKeyRoot.STANDARD -> R.string.digiid_site_keys_standard
                                    },
                                ),
                                color = if (enabled || selected) Color.White else Color(0xFF8899AA),
                            )
                        }
                    }
                    if (siteKeys == SiteKeysRow.SWITCH_ON) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.digiid_site_keys_locked), color = Color(0xFFFFCC66), fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
