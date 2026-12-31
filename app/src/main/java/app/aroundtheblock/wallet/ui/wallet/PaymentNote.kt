package app.aroundtheblock.wallet.ui.wallet

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore
import kotlinx.coroutines.launch

/** What the note card of one payment shows, from the wallet's records file as last read. */
internal sealed interface NoteCard {
    /** Not read yet: no card, so nothing says "no note" before it is known. */
    data object Hidden : NoteCard

    /** The file cannot be read now: it is said, and nothing can be saved. */
    data object Unavailable : NoteCard

    /** [text] empty: no note. [firstSave]: nothing is saved in this wallet yet, so the editor says where notes are kept. */
    data class Shown(val text: String, val firstSave: Boolean) : NoteCard {
        /** Never the note: this can end up in a log line. */
        override fun toString(): String = javaClass.simpleName
    }

    companion object {
        fun of(read: UserRecordsStore.Read?, txid: String): NoteCard = when (read) {
            null -> Hidden
            UserRecordsStore.Read.Unavailable -> Unavailable
            is UserRecordsStore.Read.Known -> Shown(read.records.notes[txid].orEmpty(), firstSave = read.records.isEmpty)
        }
    }
}

/** A note on one line, for the activity row; null when there is none to show. */
internal fun noteLine(read: UserRecordsStore.Read?, txid: String): String? =
    (read as? UserRecordsStore.Read.Known)?.records?.notes?.get(txid)?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ")

/**
 * The open note editor of the detail screen, or none. Held by the screen and not by the card: what was typed and why it
 * was not saved stay until the user cancels or a save lands, whatever becomes of the card or the payment's row meanwhile.
 * In memory only: never in the saved instance state.
 */
internal class NoteEditorState {
    /** The card as it was when the editor opened; null when none is open. */
    var opened by mutableStateOf<NoteCard.Shown?>(null)
        private set
    var typed by mutableStateOf("")
        private set
    var saving by mutableStateOf(false)
        private set
    var failed by mutableStateOf<UserRecordsStore.Save?>(null)
        private set

    /** Saving now removes the note that is there. */
    val deletes: Boolean get() = opened?.text.orEmpty().isNotEmpty() && !UserRecords.isNote(typed)
    val canSave: Boolean get() = !saving && (UserRecords.isNote(typed) || deletes)

    fun open(card: NoteCard.Shown) {
        opened = card
        typed = card.text
        failed = null
    }

    fun type(text: String) {
        typed = UserRecords.cutToNote(text)
        failed = null
    }

    /** The user's Cancel. Not while a save is under way: its answer is owed. */
    fun cancel() {
        if (!saving) opened = null
    }

    suspend fun save(onSave: suspend (String) -> UserRecordsStore.Save) {
        if (!canSave) return
        saving = true
        try {
            val did = onSave(typed)
            if (did == UserRecordsStore.Save.SAVED) opened = null else failed = did
        } finally {
            saving = false
        }
    }
}

/** The note of one payment on its detail screen. [onEdit] opens the screen's editor on it. */
@Composable
internal fun PaymentNoteCard(card: NoteCard, onEdit: (NoteCard.Shown) -> Unit, modifier: Modifier = Modifier) {
    if (card == NoteCard.Hidden) return
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val text = (card as? NoteCard.Shown)?.text.orEmpty()
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.note_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (card == NoteCard.Unavailable) {
                    Text(stringResource(R.string.note_unavailable), style = MaterialTheme.typography.bodySmall)
                } else if (text.isNotEmpty()) {
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (card is NoteCard.Shown) {
                TextButton(onClick = { onEdit(card) }) {
                    Text(stringResource(if (text.isEmpty()) R.string.note_add else R.string.note_edit))
                }
            }
        }
    }
}

/** The editor's dialog while [state] holds one open. [onSave] answers what became of the text. */
@Composable
internal fun NoteEditor(state: NoteEditorState, onSave: suspend (String) -> UserRecordsStore.Save) {
    val scope = rememberCoroutineScope()
    val opened = state.opened ?: return

    AlertDialog(
        onDismissRequest = state::cancel,
        title = { Text(stringResource(R.string.note_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = state.typed,
                    onValueChange = state::type,
                    enabled = !state.saving,
                    label = { Text(stringResource(R.string.note_field)) },
                    supportingText = {
                        if (state.deletes) Text(stringResource(R.string.note_empty_deletes))
                        else Text(state.typed.codePointCount(0, state.typed.length).toString() + "/" + UserRecords.MAX_NOTE_LEN)
                    },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (opened.firstSave) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.note_not_in_phrase), style = MaterialTheme.typography.bodySmall)
                }
                state.failed?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = when (it) {
                            UserRecordsStore.Save.FULL -> stringResource(R.string.note_full, UserRecords.MAX_NOTES)
                            UserRecordsStore.Save.UNAVAILABLE -> stringResource(R.string.note_unavailable)
                            else -> stringResource(R.string.note_not_saved)
                        },
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = state.canSave,
                onClick = { scope.launch { state.save(onSave) } },
            ) { Text(stringResource(R.string.note_save)) }
        },
        dismissButton = {
            TextButton(onClick = state::cancel, enabled = !state.saving) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
