@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.aroundtheblock.wallet.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import app.aroundtheblock.wallet.ui.components.SecureWindow
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import app.aroundtheblock.wallet.R

/**
 * Displays the recovery seed phrase.
 * FLAG_SECURE prevents screenshots and screen recording for the lifetime of this screen.
 *
 * Access: gated by PIN + biometric in SecuritySettingsScreen before navigating here.
 */
@Composable
fun SeedViewScreen(
    navController: NavController,
    walletManager: WalletManager,
    keyStoreManager: KeyStoreManager,
    biometricAuth: BiometricAuth,
    /** The phrase is on the screen: the "keep your recovery phrase safe" notice has its answer. */
    onPhraseShown: () -> Unit,
) {
    // FLAG_SECURE through the counted holder: a raw clear on leaving would take the flag off the
    // window under any other screen still holding it (the unlock screen when the app locks here).
    SecureWindow()

    /**
     * What this screen shows: the words with the stored BIP39 passphrase when this wallet has one —
     * the whole backup — or, when the passphrase cannot be read, why it cannot (SeedBackupView).
     *
     * Shown WITH the phrase, deliberately. The app holds the passphrase so the wallet can rebuild
     * itself on every restart — which means a user who writes down only the twelve words is
     * holding half a backup while believing it is whole. Revealing the phrase without it would
     * make this screen actively misleading: it is titled "Recovery Phrase" and would be showing
     * something that no longer recovers anything on its own. For the same reason, a passphrase that
     * cannot be read is never shown as "none": the words are not shown either, and the screen asks to
     * try again.
     *
     * Behind the same PIN + biometric gate as the phrase, because it is the same secret material.
     * v2-aware decrypts live in WalletManager (docs/specs/keystore-auth-binding.md) — no raw prefs
     * reads here. Read again on "Try again".
     *
     * SEED-VIEW-AUTH: outside the auth-bound key's device-unlock window the read asks for the device
     * lock with the unlock path's own prompt (BiometricAuth.authenticateDeviceCredential) and reads
     * again once; "Try again" prompts afresh, so a cancelled prompt never wedges the screen.
     *
     * Known, left as the owner's security decision: on API 26-29 the device-credential confirm is a
     * separate activity, so MainActivity.onStop() locks the UI while it is up and the app reroutes to
     * the unlock screen. The words are then shown only on a second visit (the key's window is open by
     * then); a read that lands while locked is discarded (readConfirmingDeviceLock's `unlocked`).
     * Exempting that onStop lock would change the lock policy and is not done here.
     */
    val activity = LocalContext.current as? FragmentActivity
    var attempt by remember { mutableIntStateOf(0) }
    var backup by remember { mutableStateOf<SeedBackupView?>(null) }
    LaunchedEffect(attempt) {
        backup = null
        backup = SeedBackupView.readConfirmingDeviceLock(
            read = {
                withContext(Dispatchers.IO) {
                    SeedBackupView.read(walletManager::decryptStoredPassphrase, walletManager::decryptStoredMnemonic)
                }
            },
            confirmDeviceLock = {
                activity != null && biometricAuth.authenticateDeviceCredential(activity) is BiometricResult.Success
            },
            unlocked = { walletManager.walletState.value is WalletState.Unlocked },
        )
    }

    LaunchedEffect(backup) {
        if ((backup as? SeedBackupView.Shown)?.isPhrase == true) withContext(Dispatchers.IO) { onPhraseShown() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A1628))
    ) {
        TopAppBar(
            title = { Text(stringResource(R.string.seedview_title), color = Color.White) },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Color.White)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0A1628))
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Which wallet's phrase this is: with several wallets, words shown unlabelled are easy to file under the wrong one.
            app.aroundtheblock.wallet.ui.wallets.rememberActiveWalletName()?.let { name ->
                Text(
                    stringResource(R.string.seedview_wallet_name, name),
                    color = Color(0xFFB0BEC5),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
            // Warning banner
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = DigiByteRed.copy(alpha = 0.15f))
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Default.Warning, null, tint = DigiByteRed, modifier = Modifier.size(22.dp))
                    Column {
                        Text(
                            stringResource(R.string.seedview_warn_title),
                            color = DigiByteRed,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.seedview_warn_body),
                            color = Color(0xFFB0BEC5),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            when (val backup = backup) {
                is SeedBackupView.PassphraseUnreadable -> {
                    // The passphrase could not be read: the words alone may not restore this wallet,
                    // so they are not shown as the backup. Say so, and offer to read again.
                    Spacer(Modifier.height(20.dp))
                    Card(
                        shape = RoundedCornerShape(8.dp),
                        colors = CardDefaults.cardColors(containerColor = DigiByteRed.copy(alpha = 0.15f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Text(
                                text = stringResource(R.string.seedview_pass_unreadable_title),
                                color = DigiByteRed,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.seedview_pass_unreadable_body),
                                color = Color(0xFFB0BEC5),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { attempt++ },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DigiByteRed),
                    ) {
                        Text(stringResource(R.string.seedview_pass_retry), color = Color.White)
                    }
                }
                null -> {
                    Spacer(Modifier.height(32.dp))
                    CircularProgressIndicator(color = Color.White)
                }
                is SeedBackupView.DeviceLockNeeded -> SeedViewNotice(
                    title = stringResource(R.string.seedview_device_lock_title),
                    body = stringResource(R.string.seedview_device_lock_body),
                    onRetry = { attempt++ },
                )
                is SeedBackupView.KeyInvalidated -> SeedViewNotice(
                    title = null,
                    body = stringResource(R.string.unlock_device_lock_removed),
                    onRetry = null,
                )
                is SeedBackupView.Shown -> {
                Spacer(Modifier.height(20.dp))

                Text(
                    text = stringResource(R.string.seedview_words_title, backup.words.size),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    text = stringResource(R.string.seedview_write_down),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF8899AA)
                )

                Spacer(Modifier.height(20.dp))

                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    // Weighted, so the grid scrolls inside the space left above the Done button
                    // instead of taking all of it.
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // The passphrase, if there is one, as the grid's FIRST full-width item. The grid is the
                    // screen's only scrolling container, so anything placed after it in the Column was laid
                    // out below the visible area and could not be reached: a backup taken from this screen
                    // held the words without the passphrase they need. Silent when there is none, which is
                    // the case for most wallets, so the screen is unchanged for them.
                    backup.passphrase?.let { storedPassphrase ->
                        item(key = "passphrase", span = { GridItemSpan(maxLineSpan) }) {
                            Card(
                                shape = RoundedCornerShape(8.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2742)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp)) {
                                    Text(
                                        text = stringResource(R.string.pass_enter),
                                        color = Color(0xFF8FA1B8),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = storedPassphrase,
                                        color = Color.White,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 15.sp,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = stringResource(R.string.pass_warn),
                                        color = Color(0xFFFFCC66),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                    itemsIndexed(backup.words) { idx, word ->
                        Card(
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2742))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "${idx + 1}.",
                                    color = Color(0xFF546E7A),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.width(24.dp)
                                )
                                Text(
                                    text = word,
                                    color = Color.White,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 15.sp
                                )
                            }
                        }
                    }
                }
                }
            }

            Spacer(Modifier.height(24.dp))

            Button(
                onClick = { navController.popBackStack() },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1A2742))
            ) {
                Text(stringResource(R.string.seedview_done_hide), color = Color.White)
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

/** A message in place of the phrase, with "Try again" when [onRetry] is given. */
@Composable
private fun SeedViewNotice(title: String?, body: String, onRetry: (() -> Unit)?) {
    Spacer(Modifier.height(20.dp))
    Card(
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = DigiByteRed.copy(alpha = 0.15f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            if (title != null) {
                Text(
                    text = title,
                    color = DigiByteRed,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
            }
            Text(text = body, color = Color(0xFFB0BEC5), style = MaterialTheme.typography.bodySmall)
        }
    }
    if (onRetry != null) {
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = DigiByteRed),
        ) {
            Text(stringResource(R.string.seedview_pass_retry), color = Color.White)
        }
    }
}
