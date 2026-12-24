package app.aroundtheblock.wallet.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import android.content.Context
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.security.BiometricAuth

/**
 * KS-BIND. The device-credential prompt for the step that is about to write a NEW wallet record —
 * PIN setup, after the PIN, for a create and for a first-run restore. The step hands it to
 * [OnboardingViewModel.createWallet] / [OnboardingViewModel.recoverWallet], which run
 * [app.aroundtheblock.wallet.core.prepareSeedKeyThenPrompt] and then the write in ONE coroutine in
 * the ViewModel's scope, so the screen leaving composition while the prompt is up cannot orphan
 * the write.
 *
 * Invariant: on a device with a secure lock screen the record is sealed under the auth-bound key
 * from creation. The bound key opens for 300 s after any device authentication; the keyguard unlock
 * that opened the phone usually still covers this step, so usually nothing is shown. When it does
 * not (the user spent longer than the window writing the phrase down or typing it in), this ONE
 * prompt opens a fresh window and the write follows inside it.
 *
 * Null when there is no activity to show it on: the write then goes ahead without a probe or a
 * prompt and falls back to the legacy key if the window has lapsed. The prompt's outcome does not
 * matter to the write: success opens the window, anything else leaves the seal to fall back.
 * [BiometricAuth.authenticateDeviceCredential] never throws.
 */
fun seedKeyPromptFor(
    biometricAuth: BiometricAuth,
    activity: FragmentActivity?,
    promptTitle: String,
    promptSubtitle: String,
): (suspend () -> Unit)? = activity?.let { a ->
    { biometricAuth.authenticateDeviceCredential(a, title = promptTitle, subtitle = promptSubtitle) }
}

/**
 * KS-LOCK-WARN (replaces KS-BIND's once-per-install notice). A wallet on a phone with no secure
 * screen lock is warned at setup AND at every cold start of the app after that, existing wallets
 * included, until the phone has a lock. "Not now" only quiets it for the rest of this process: the
 * next start of the app shows it again. "Set a screen lock" opens Android's own screen for it; when
 * the user comes back with the wallet open and a lock now set, MainActivity asks
 * [app.aroundtheblock.wallet.core.WalletManager.bindSeedKeyNowIfPending] to move the seed onto the
 * auth-bound key at once (it otherwise moves at the next cold start, as before).
 *
 * The app does not REFUSE to run without a lock: an existing wallet must never be locked out of its
 * funds, and the choice between warning and requiring at setup is the owner's (see the PR and
 * docs/specs/keystore-auth-binding.md, KS-LOCK-WARN).
 */
object NoScreenLockNoticeFlags {
    // Both are snapshot state, so a copy MainActivity has already drawn re-checks them: PIN setup's
    // copy going up, or a "Not now" on it, takes MainActivity's copy down (a create or a first-run restore runs both checks
    // at once, and MainActivity's could otherwise decide before setup's copy is up). Thread-safe.

    /** True while PIN setup has the warning up, so MainActivity does not stack a second copy on it. */
    var onScreen: Boolean by mutableStateOf(false)

    /** "Not now" (or "Set a screen lock") was pressed in this process. Never persisted. */
    var dismissedThisProcess: Boolean by mutableStateOf(false)

    /** The user was sent to Android's screen-lock settings; MainActivity binds the key on return. */
    @Volatile private var sentToSettings: Boolean = false

    fun notNow() { dismissedThisProcess = true }

    fun markSentToSettings() {
        dismissedThisProcess = true
        sentToSettings = true
    }

    /** True once after [markSentToSettings], then false until it is marked again. */
    fun consumeSentToSettings(): Boolean = sentToSettings.also { sentToSettings = false }

    /** For tests only: a fresh process. */
    internal fun resetForTest() {
        onScreen = false
        dismissedThisProcess = false
        sentToSettings = false
    }
}

/**
 * Pure: whether the no-screen-lock warning is owed now. Owed whenever the phone has no secure lock,
 * unless it was put aside in this process or a copy is already on screen. Nothing about it is
 * stored, so a new process (a cold start) always warns again.
 */
fun noScreenLockWarningOwed(deviceSecure: Boolean, dismissedThisProcess: Boolean, onScreen: Boolean): Boolean =
    !deviceSecure && !dismissedThisProcess && !onScreen

/**
 * Opens Android's own screen for setting a lock: the "choose a new screen lock" screen
 * ([DevicePolicyManager.ACTION_SET_NEW_PASSWORD], which any app may start), or the Security settings
 * page where a device does not offer it. When neither starts, says where to go instead
 * ([R.string.ksb_warn_no_settings]) and returns false.
 */
fun openScreenLockSettings(context: Context): Boolean {
    val started = startFirst(
        listOf(
            android.app.admin.DevicePolicyManager.ACTION_SET_NEW_PASSWORD,
            android.provider.Settings.ACTION_SECURITY_SETTINGS,
        ),
    ) { action ->
        context.startActivity(android.content.Intent(action).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    if (!started) {
        android.widget.Toast.makeText(context, R.string.ksb_warn_no_settings, android.widget.Toast.LENGTH_LONG).show()
    }
    return started
}

/**
 * Pure: tries [actions] in order and stops at the first that [start] starts. Any [RuntimeException]
 * from [start] (no activity for it, a refusal, a vendor's own error) moves on to the next; false when
 * none started. Never throws a RuntimeException.
 */
internal fun startFirst(actions: List<String>, start: (String) -> Unit): Boolean =
    actions.any { action ->
        try {
            start(action)
            true
        } catch (e: RuntimeException) {
            false
        }
    }

/**
 * KS-LOCK-WARN. The warning for a phone with no secure screen lock: what that leaves exposed, a
 * button to Android's screen-lock settings and "Not now". Security settings carries the same fact
 * as a status line.
 */
@Composable
fun NoScreenLockNotice(onSetLock: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1A2742),
        icon = { Icon(Icons.Default.LockOpen, contentDescription = null, tint = Color(0xFFFF5252)) },
        title = {
            Text(stringResource(R.string.ksb_warn_title), color = Color.White, fontWeight = FontWeight.Bold)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.ksb_warn_body),
                    color = Color(0xFFB0BEC5),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSetLock) {
                Text(stringResource(R.string.ksb_warn_set_lock), color = Color(0xFFFFAA00), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ksb_warn_later), color = Color(0xFFB0BEC5))
            }
        },
    )
}
