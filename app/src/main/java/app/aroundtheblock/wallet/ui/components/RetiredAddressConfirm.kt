package app.aroundtheblock.wallet.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.RetiredDepositAddresses
import app.aroundtheblock.wallet.ui.theme.DigiByteRed

/** Whether Send may be pressed for [address]: always for an ordinary address, for a retired one only once [confirmed]. */
fun retiredSendAllowed(address: String, confirmed: Boolean): Boolean =
    confirmed || !RetiredDepositAddresses.isRetired(address)

/**
 * In a send's confirmation: when [address] is one of DigiScope's retired deposit addresses, a warning and a box the
 * user must tick before Send is enabled ([retiredSendAllowed]). Shows nothing for any other address.
 */
@Composable
fun RetiredAddressConfirm(
    address: String,
    confirmed: Boolean,
    onConfirmedChange: (Boolean) -> Unit,
) {
    if (!RetiredDepositAddresses.isRetired(address)) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = DigiByteRed.copy(alpha = 0.12f)),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.send_retired_title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = DigiByteRed,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = stringResource(R.string.send_retired_body), style = MaterialTheme.typography.bodySmall)
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(value = confirmed, role = Role.Checkbox, onValueChange = onConfirmedChange),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = confirmed,
                    onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = DigiByteRed),
                )
                Text(text = stringResource(R.string.send_retired_confirm), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
