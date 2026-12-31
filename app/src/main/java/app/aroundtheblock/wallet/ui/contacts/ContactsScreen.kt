package app.aroundtheblock.wallet.ui.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.records.Contact
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import kotlinx.coroutines.launch
import java.text.Collator

/** In the order of the phone's language; two of one name by address, so the order never changes by itself. */
internal fun sortedContacts(contacts: List<Contact>): List<Contact> {
    val names = Collator.getInstance()
    return contacts.sortedWith(Comparator<Contact> { a, b -> names.compare(a.name, b.name) }.thenBy { it.address })
}

/**
 * The contacts of this wallet on this network: list, add, change, delete. From a send form ([pickFor]) a tap on one
 * answers [onPick] with its address, and whether the form now sends the other kind. Every entry shows its full address.
 */
@Composable
fun ContactsScreen(
    onNavigateBack: () -> Unit,
    pickFor: PickFor? = null,
    onPick: (address: String, switchesKind: Boolean) -> Unit = { _, _ -> },
    viewModel: ContactsViewModel = hiltViewModel(),
) {
    val read by viewModel.records.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refresh() }
    val editor = remember { ContactEditorState() }
    var deleting by remember { mutableStateOf<Contact?>(null) }
    var otherKind by remember { mutableStateOf<Contact?>(null) }
    // Over a send form this is not a destination of its own: Back closes it, and the form is as it was.
    BackHandler(enabled = pickFor != null, onBack = onNavigateBack)
    ContactEditor(editor, viewModel::save)
    deleting?.let { DeleteContactDialog(it, viewModel::delete) { deleting = null } }
    otherKind?.let { contact ->
        OtherKindDialog(
            contact, refused = pickFor == PickFor.ASSET,
            onUse = { otherKind = null; onPick(contact.address, true) },
            onClose = { otherKind = null },
        )
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onNavigateBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
            }
            Text(
                stringResource(if (pickFor == null) R.string.contacts_title else R.string.contacts_choose),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f),
            )
            (read as? Read.Known)?.let { known ->
                IconButton(onClick = { editor.openNew(known) }) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.contact_add))
                }
            }
        }
        when (val now = read) {
            null -> Unit   // not read yet: nothing says "none" before it is known
            Read.Unavailable -> Message(R.string.contacts_unavailable)
            is Read.Known -> if (now.records.contacts.isEmpty()) Message(R.string.contacts_empty) else {
                val shown = remember(now) { sortedContacts(now.records.contacts) }
                LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(shown, key = { it.address }) { contact ->
                        ContactRow(
                            contact,
                            onClick = {
                                when (pickFor?.let { pickAnswer(it, contact.kind) }) {
                                    null -> editor.openEdit(contact)
                                    PickAnswer.USE -> onPick(contact.address, false)
                                    PickAnswer.ASK_SWITCH, PickAnswer.REFUSE -> otherKind = contact
                                }
                            },
                            onEdit = { editor.openEdit(contact) },
                            onDelete = { deleting = contact },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
}

@Composable
private fun kindLabel(kind: Contact.Kind): String =
    stringResource(if (kind == Contact.Kind.DIGIDOLLAR) R.string.contact_kind_dd else R.string.contact_kind_dgb)

@Composable
private fun ContactRow(contact: Contact, onClick: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(modifier = Modifier.clickable(onClick = onClick).padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(contact.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                Text(kindLabel(contact.kind), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(contact.address, style = MaterialTheme.typography.bodySmall)   // in full: two may have one name
            }
            IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.contact_edit)) }
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.contact_delete)) }
        }
    }
}

/** A contact of another kind than the form sends: said, and used only when the user says so ([refused]: not at all). */
@Composable
private fun OtherKindDialog(contact: Contact, refused: Boolean, onUse: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(contact.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(contact.address, style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(
                        when {
                            refused -> R.string.contact_not_for_asset
                            contact.kind == Contact.Kind.DIGIDOLLAR -> R.string.contact_switch_dd
                            else -> R.string.contact_switch_dgb
                        },
                    ),
                )
            }
        },
        confirmButton = {
            if (refused) TextButton(onClick = onClose) { Text(stringResource(R.string.waiting_ok)) }
            else TextButton(onClick = onUse) { Text(stringResource(R.string.contact_switch_use)) }
        },
        dismissButton = { if (!refused) TextButton(onClick = onClose) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun DeleteContactDialog(contact: Contact, onDelete: suspend (Contact) -> Save, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.contact_delete_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(contact.name, fontWeight = FontWeight.Medium)
                Text(contact.address, style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.contact_delete_body))
                if (failed) Text(stringResource(R.string.contact_not_deleted), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    val did = onDelete(contact)
                    busy = false
                    if (did == Save.SAVED) onClose() else failed = true
                }
            }) { Text(stringResource(R.string.contact_delete)) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text(stringResource(R.string.common_cancel)) } },
    )
}
