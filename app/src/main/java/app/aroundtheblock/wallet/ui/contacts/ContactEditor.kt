package app.aroundtheblock.wallet.ui.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.records.Contact
import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import kotlinx.coroutines.launch

/**
 * The open contact editor of a screen, or none. What was typed stays until the user cancels or a save lands. In memory
 * only: never in the saved instance state. The name always starts empty, or as the user saved it: never as a payment
 * request called itself.
 */
internal class ContactEditorState {
    /** [was]: the contact being changed. [addressFixed]: the address comes from a payment or a form, and is shown, not typed. */
    class Opened(val was: Contact?, val addressFixed: Boolean, val firstSave: Boolean)

    var opened by mutableStateOf<Opened?>(null)
        private set
    var name by mutableStateOf("")
        private set
    var address by mutableStateOf("")
        private set
    var saving by mutableStateOf(false)
        private set
    var failed by mutableStateOf<Save?>(null)
        private set

    val canSave: Boolean get() = opened != null && !saving && UserRecords.isName(name) && address.isNotBlank()

    /** A new contact, typed by hand. */
    fun openNew(read: Read.Known) = open(Opened(null, addressFixed = false, firstSave = read.records.isEmpty), "", "")

    /** A name for the [address] a form or a payment shows. */
    fun openFor(address: String, read: Read.Known) = open(Opened(null, addressFixed = true, firstSave = read.records.isEmpty), "", address)

    fun openEdit(contact: Contact) = open(Opened(contact, addressFixed = false, firstSave = false), contact.name, contact.address)

    private fun open(what: Opened, name: String, address: String) {
        if (saving) return
        opened = what
        this.name = name
        this.address = address
        failed = null
    }

    fun typeName(text: String) { name = UserRecords.cutToName(text); failed = null }

    fun typeAddress(text: String) {
        if (opened?.addressFixed != false) return
        address = text.trim()
        failed = null
    }

    /** The user's Cancel. Not while a save is under way: its answer is owed. */
    fun cancel() { if (!saving) opened = null }

    suspend fun save(onSave: suspend (address: String, name: String, was: Contact?) -> Save) {
        val now = opened
        if (now == null || !canSave) return
        saving = true
        try {
            val did = onSave(address, name, now.was)
            if (did == Save.SAVED) opened = null else failed = did
        } finally {
            saving = false
        }
    }
}

/** The editor's dialog while [state] holds one open. [onSave] answers what became of it. */
@Composable
internal fun ContactEditor(state: ContactEditorState, onSave: suspend (address: String, name: String, was: Contact?) -> Save) {
    val scope = rememberCoroutineScope()
    val opened = state.opened ?: return

    AlertDialog(
        onDismissRequest = state::cancel,
        title = { Text(stringResource(if (opened.was == null) R.string.contact_add else R.string.contact_edit)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = state::typeName,
                    enabled = !state.saving,
                    singleLine = true,
                    label = { Text(stringResource(R.string.contact_name)) },
                    supportingText = { Text(state.name.codePointCount(0, state.name.length).toString() + "/" + UserRecords.MAX_NAME_LEN) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (opened.addressFixed) {
                    Text(stringResource(R.string.contact_address), style = MaterialTheme.typography.labelSmall)
                    Text(state.address, style = MaterialTheme.typography.bodyMedium)   // in full
                } else {
                    OutlinedTextField(
                        value = state.address,
                        onValueChange = state::typeAddress,
                        enabled = !state.saving,
                        label = { Text(stringResource(R.string.contact_address)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (opened.firstSave) Text(stringResource(R.string.note_not_in_phrase), style = MaterialTheme.typography.bodySmall)
                state.failed?.let {
                    Text(
                        text = when (it) {
                            Save.FULL -> stringResource(R.string.contact_full, UserRecords.MAX_CONTACTS)
                            Save.UNAVAILABLE -> stringResource(R.string.contacts_unavailable)
                            Save.INVALID_ADDRESS -> stringResource(R.string.contact_invalid)
                            Save.NAME_IS_ADDRESS -> stringResource(R.string.contact_name_is_address)
                            Save.ADDRESS_TAKEN -> stringResource(R.string.contact_taken)
                            Save.FAILED, Save.SAVED -> stringResource(R.string.contact_not_saved)
                        },
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = state.canSave, onClick = { scope.launch { state.save(onSave) } }) { Text(stringResource(R.string.note_save)) }
        },
        dismissButton = {
            TextButton(onClick = state::cancel, enabled = !state.saving) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
