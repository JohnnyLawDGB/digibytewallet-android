package app.aroundtheblock.wallet.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R

/**
 * PIN-LAYER: tells an existing user, once, that the PIN now also locks the wallet's keys (owner,
 * 2026-12-31). Closed only by one of its two answers: a tap outside, or Back, is not one.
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
