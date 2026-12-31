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
import androidx.compose.runtime.remember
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

/** What was typed, cut to the length a note may have, counted as the store counts it. */
internal fun cutToNote(typed: String): String =
    if (typed.codePointCount(0, typed.length) <= UserRecords.MAX_NOTE_LEN) typed
    else typed.substring(0, typed.offsetByCodePoints(0, UserRecords.MAX_NOTE_LEN))

/**
 * The note of one payment on its detail screen, and its editor. [onSave] answers what became of it.
 * What is typed lives in memory only until it is saved: never in the saved instance state.
 */
@Composable
internal fun PaymentNoteCard(card: NoteCard, onSave: suspend (String) -> UserRecordsStore.Save, modifier: Modifier = Modifier) {
    if (card == NoteCard.Hidden) return
    var editing by remember { mutableStateOf(false) }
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
                TextButton(onClick = { editing = true }) {
                    Text(stringResource(if (text.isEmpty()) R.string.note_add else R.string.note_edit))
                }
            }
        }
    }
    if (editing && card is NoteCard.Shown) NoteEditor(card, onSave, onClose = { editing = false })
}

@Composable
private fun NoteEditor(card: NoteCard.Shown, onSave: suspend (String) -> UserRecordsStore.Save, onClose: () -> Unit) {
    // As it was when the editor opened: a read that ends meanwhile must not change what is said or typed.
    val opened = remember { card }
    var typed by remember { mutableStateOf(opened.text) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<UserRecordsStore.Save?>(null) }
    val scope = rememberCoroutineScope()
    val deletes = opened.text.isNotEmpty() && typed.isBlank()

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(stringResource(R.string.note_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = cutToNote(it); failed = null },
                    enabled = !saving,
                    label = { Text(stringResource(R.string.note_field)) },
                    supportingText = {
                        if (deletes) Text(stringResource(R.string.note_empty_deletes))
                        else Text(typed.codePointCount(0, typed.length).toString() + "/" + UserRecords.MAX_NOTE_LEN)
                    },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (opened.firstSave) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.note_not_in_phrase), style = MaterialTheme.typography.bodySmall)
                }
                failed?.let {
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
                enabled = !saving && (typed.isNotBlank() || deletes),
                onClick = {
                    saving = true
                    scope.launch {
                        val did = onSave(typed)
                        saving = false
                        if (did == UserRecordsStore.Save.SAVED) onClose() else failed = did
                    }
                },
            ) { Text(stringResource(R.string.note_save)) }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !saving) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
