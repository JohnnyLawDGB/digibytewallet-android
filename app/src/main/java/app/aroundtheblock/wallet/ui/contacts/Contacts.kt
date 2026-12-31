package app.aroundtheblock.wallet.ui.contacts

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.records.Contact
import app.aroundtheblock.wallet.core.records.UserRecordsStore
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** The wallet's notes and contacts as one screen's view model last read them, and the one way it changes them. */
internal class UserRecordsFeed(private val store: UserRecordsStore) {
    private val _read = MutableStateFlow<Read?>(null)

    /** Null until the first read. */
    val read: StateFlow<Read?> = _read.asStateFlow()

    /** A read and the publishing of it are one step, so an older read never replaces a newer one. */
    private val lock = Mutex()

    suspend fun refresh() = withContext(Dispatchers.IO) { lock.withLock { _read.value = store.read() } }

    /** A change that has begun ends, whatever becomes of the screen; what is published is read again after it. */
    suspend fun change(edit: UserRecordsStore.() -> Save): Save =
        withContext(NonCancellable + Dispatchers.IO) { store.edit().also { refresh() } }
}

/** The contacts for the Contacts screen and the two send forms. The send view models have no part in it. */
@HiltViewModel
class ContactsViewModel @Inject constructor(@ApplicationContext app: Context) : ViewModel() {
    private val feed = UserRecordsFeed(UserRecordsStore(app, ActiveWallet.scope(app)))
    val records: StateFlow<Read?> = feed.read

    init { viewModelScope.launch { feed.refresh() } }

    /** Reads them again: the list was opened, and what could not be read before may be readable now. */
    suspend fun refresh() = feed.refresh()

    suspend fun save(address: String, name: String, was: Contact?): Save = feed.change { saveContact(address, name, was) }
    suspend fun delete(contact: Contact): Save = feed.change { deleteContact(contact) }
}

/** The name saved for exactly [address], to be shown beside it and never instead of it; null when there is none, or it
 *  cannot be read now. */
internal fun contactName(read: Read?, address: String): String? = (read as? Read.Known)?.records?.contactOf(address)?.name

/** [contactName] read now, for a place that has no view model of its own. */
internal suspend fun savedContactName(context: Context, address: String): String? = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    contactName(UserRecordsStore(app, ActiveWallet.scope(app)).read(), address)
}

/**
 * The name of an address, in a row above the address's own: quoted, in italics and under words that say it is the
 * user's name for it, so that it is not read as the address. Every approval draws the name with this.
 */
@Composable
internal fun ContactNameRow(name: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            text = stringResource(R.string.contact_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = '“' + name + '”', style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic)
    }
}

/** What the form that opened the picker sends. */
enum class PickFor { DGB, DIGIDOLLAR, ASSET }

enum class PickAnswer {
    USE,
    /** The contact's address is of the other kind: the form would send something else, so the user is asked first. */
    ASK_SWITCH,
    /** Nothing this form sends can go to it. */
    REFUSE,
}

internal fun pickAnswer(sends: PickFor, kind: Contact.Kind): PickAnswer = when {
    sends == PickFor.ASSET -> if (kind == Contact.Kind.DGB) PickAnswer.USE else PickAnswer.REFUSE
    (sends == PickFor.DIGIDOLLAR) == (kind == Contact.Kind.DIGIDOLLAR) -> PickAnswer.USE
    else -> PickAnswer.ASK_SWITCH
}

/**
 * Under a send form's address field: the name saved for the address in it, or "Save to contacts" for one Send takes
 * ([valid]) that has none; and "Choose from contacts", not while a review is being built ([canChoose]). Nothing is offered or saved by itself.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ContactActions(read: Read?, address: String, valid: Boolean, canChoose: Boolean, onSave: (Read.Known) -> Unit, onChoose: () -> Unit) {
    val name = if (valid) contactName(read, address) else null
    Column(modifier = Modifier.fillMaxWidth()) {
        if (name != null) {
            Text(
                stringResource(R.string.contact_saved_as, name),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }
        FlowRow {
            TextButton(onClick = onChoose, enabled = canChoose) { Text(stringResource(R.string.contacts_choose)) }
            if (valid && name == null && read is Read.Known) {
                TextButton(onClick = { onSave(read) }) { Text(stringResource(R.string.contacts_save)) }
            }
        }
    }
}
