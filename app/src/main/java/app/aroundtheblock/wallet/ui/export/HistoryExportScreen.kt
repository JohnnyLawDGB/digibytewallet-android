package app.aroundtheblock.wallet.ui.export

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.MainActivity
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.export.HistoryExport.Left
import app.aroundtheblock.wallet.ui.export.HistoryExport.Phase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import javax.inject.Inject

/** Gives the screen the process's one export, which outlives it. */
@HiltViewModel
class HistoryExportViewModel @Inject constructor(val export: HistoryExport) : ViewModel()

/** One line of what is said about an export. */
internal class Line(@StringRes val text: Int, val arg: Any? = null, val warning: Boolean = false)

/** What is said of an export that has ended, line by line. Only [Phase.Saved] says that there is a file. */
internal fun endedLines(ended: Phase.Ended): List<Line> = when (ended) {
    is Phase.Saved -> listOfNotNull(
        Line(R.string.export_saved, ended.rows),
        if (ended.mayBeIncomplete) Line(R.string.export_saved_incomplete, warning = true) else null,
        if (ended.recordsUnread) Line(R.string.export_records_unread, warning = true) else null,
    )
    is Phase.Cancelled -> listOf(Line(R.string.export_cancelled), leftLine(ended.left))
    is Phase.Failed -> listOf(Line(R.string.export_failed, warning = true), leftLine(ended.left))
    Phase.NoPicker -> listOf(Line(R.string.export_no_picker, warning = true))
}

private fun leftLine(left: Left?): Line = when {
    left == null -> Line(R.string.export_nothing_saved)
    left.name == null -> Line(R.string.export_left_unnamed, warning = true)
    else -> Line(R.string.export_left, left.name, warning = true)
}

/** Of an earlier process: its provider may still have deleted the file, or may not. */
internal fun mayBeLeftLine(left: Left): Line =
    if (left.name == null) Line(R.string.export_may_be_left_unnamed, warning = true) else Line(R.string.export_may_be_left, left.name, warning = true)

/** Names the file an earlier process left incomplete, until the user has read it. */
@Composable
fun LeftBeforeNotice(export: HistoryExport) {
    val left by export.leftBefore.collectAsStateWithLifecycle()
    val line = mayBeLeftLine(left ?: return)
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.export_title)) },
        text = { Text(if (line.arg == null) stringResource(line.text) else stringResource(line.text, line.arg)) },
        confirmButton = { TextButton(onClick = export::leftBeforeSeen) { Text(stringResource(R.string.waiting_ok)) } },
    )
}

/** Settings, "Export history". What the file is not (encrypted, erased with the wallet) stands before anything else. */
@Composable
fun HistoryExportScreen(onNavigateBack: () -> Unit, viewModel: HistoryExportViewModel = hiltViewModel()) {
    val export = viewModel.export
    val phase by export.phase.collectAsStateWithLifecycle()
    val activity = LocalContext.current as? MainActivity
    // Null until it is known: nothing is said of the history before.
    val complete by produceState<Boolean?>(null, export) {
        while (true) {
            value = withContext(Dispatchers.IO) { export.historyComplete() }
            delay(COMPLETE_POLL_MS)
        }
    }
    // One tap opens one dialog. The lock that comes with it makes this screen anew, and the button with it.
    var opened by remember { mutableStateOf(false) }
    val leave = { export.dismiss(); onNavigateBack() }
    BackHandler(onBack = leave)

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = leave) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
            }
            Text(stringResource(R.string.export_title), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        }
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Text(
                    stringResource(R.string.export_warning),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = WARNING,
                    modifier = Modifier.padding(16.dp),
                )
            }
            Text(stringResource(R.string.export_about), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.export_add_up), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.export_restore_date), style = MaterialTheme.typography.bodyMedium)
            if (complete == false) Text(stringResource(R.string.export_incomplete_now), style = MaterialTheme.typography.bodyMedium, color = WARNING)
            when (val now = phase) {
                is Phase.Writing -> {
                    Text(stringResource(R.string.export_writing, now.done, now.total), style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(
                        progress = { if (now.total > 0) now.done.toFloat() / now.total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = export::stop) { Text(stringResource(R.string.export_stop)) }
                }
                Phase.Idle, Phase.Choosing, is Phase.Ended -> {
                    if (now is Phase.Ended) for (line in endedLines(now)) {
                        Text(
                            if (line.arg == null) stringResource(line.text) else stringResource(line.text, line.arg),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = if (line.warning) WARNING else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    for (text in listOf(R.string.export_locks, R.string.export_app_closed)) {
                        Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Button(
                        enabled = activity != null && !(opened && now == Phase.Choosing),
                        onClick = { opened = true; activity?.chooseExportFile(HistoryCsv.fileName(Instant.now())) },
                    ) { Text(stringResource(R.string.export_choose)) }
                }
            }
        }
    }
}

private val WARNING = Color(0xFFFFA726)
private const val COMPLETE_POLL_MS = 5_000L
