package app.aroundtheblock.wallet.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R

/**
 * PIN-LAYER: tells an existing user, once, that the PIN now also locks the wallet's keys (owner,
 * 2026-12-31). Closed only by one of its two buttons: a tap outside, or Back, is no answer. "View phrase"
 * answers it only once the phrase was shown.
 */
@Composable
fun PinLayerNotice(onViewPhrase: () -> Unit, onHaveIt: () -> Unit) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text(stringResource(R.string.pin_layer_notice_title)) },
        text = { Text(stringResource(R.string.pin_layer_notice_body)) },
        confirmButton = { TextButton(onClick = onHaveIt) { Text(stringResource(R.string.pin_layer_notice_have)) } },
        dismissButton = { TextButton(onClick = onViewPhrase) { Text(stringResource(R.string.pin_layer_notice_view)) } },
    )
}

/** An add that was cut short, said after the next unlock: closed only by its button. [created]: with a phrase written down. */
@Composable
fun WalletNotAddedNotice(created: Boolean, onRead: () -> Unit) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text(stringResource(R.string.wallet_not_added_title)) },
        text = { Text(stringResource(if (created) R.string.wallet_not_added_created else R.string.wallet_not_added_restored)) },
        confirmButton = { TextButton(onClick = onRead) { Text(stringResource(R.string.waiting_ok)) } },
    )
}

/** PIN-LAYER: asks for the PIN once after a fingerprint opened the wallet. Never in the way: every way out goes on. */
@Composable
fun FirstPinPrompt(offerNewWallet: Boolean, onEnterPin: () -> Unit, onNotNow: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNotNow,
        title = { Text(stringResource(R.string.first_pin_title)) },
        text = {
            Text(
                stringResource(R.string.first_pin_body) + " " +
                    stringResource(if (offerNewWallet) R.string.first_pin_lost_new_wallet else R.string.first_pin_lost_send)
            )
        },
        confirmButton = { TextButton(onClick = onEnterPin) { Text(stringResource(R.string.unlock_title)) } },
        dismissButton = { TextButton(onClick = onNotNow) { Text(stringResource(R.string.common_not_now)) } },
    )
}
