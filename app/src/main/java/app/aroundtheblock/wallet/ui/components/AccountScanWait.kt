package app.aroundtheblock.wallet.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.sync.AccountScan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The text for [wait], or null when sending does not wait for the account scan. */
@StringRes
internal fun sendWaitText(wait: AccountScan.SendWait?): Int? = when (wait) {
    AccountScan.SendWait.UNREADABLE -> R.string.set_watch_accounts_unreadable
    AccountScan.SendWait.SCAN_OWED -> R.string.send_wait_accounts_scan
    AccountScan.SendWait.RESTART -> R.string.set_watch_accounts_restart
    AccountScan.SendWait.SEARCHING -> R.string.set_watch_accounts_running_sub
    null -> null
}

/** Why nothing can be sent while the wallet's account scan is not settled; draws nothing for any other wallet. */
@Composable
fun AccountScanWaitNotice(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val wait by produceState<AccountScan.SendWait?>(null, context) {
        while (true) {
            value = withContext(Dispatchers.IO) { AccountScan.sendWait(context.applicationContext) }
            delay(5_000L)
        }
    }
    val text = sendWaitText(wait) ?: return
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = Color(0xFFFFCC66),
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}
