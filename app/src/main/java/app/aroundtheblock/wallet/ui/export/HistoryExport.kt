package app.aroundtheblock.wallet.ui.export

import android.util.Log
import app.aroundtheblock.wallet.core.TransactionRows
import app.aroundtheblock.wallet.core.WalletState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.OutputStream

/** The wallet as an export sees it. */
internal interface ExportWallet {
    val state: StateFlow<WalletState>

    /** Names the wallet of this moment: the answer is true for as long as it is still that one, and no wipe has begun. */
    fun hold(): () -> Boolean

    /** The rows as they are now, or null when they cannot be read. */
    suspend fun rows(): HistoryRows?

    /** Whether the history is complete now. Anything that cannot be read is "no". */
    fun historyComplete(): Boolean
}

/** Documents another app keeps for the user, each named by the address the system's dialog gave. */
internal interface ExportDocuments {
    /** Opens [uri] for writing and empties it. */
    fun open(uri: String): OutputStream

    /** True only when it is certain that nothing is in it. */
    fun isEmpty(uri: String): Boolean

    /** Whether it is gone. */
    fun delete(uri: String): Boolean

    /** The name the user knows it by, or null. */
    fun nameOf(uri: String): String?
}

/**
 * The rows of one export, read once: the core's list as the bridge hands it over ([TransactionRows]), newest first, in
 * one string (about 13 MB at 100,000 rows). The file is made from it line by line and is never in memory.
 */
internal class HistoryRows(
    private val list: String,
    /** How many transactions the wallet said it holds. */
    private val held: Int,
    /** Names and notes could not be read: their columns stay empty, and the user is told. */
    val recordsUnread: Boolean,
    /** The CSV line of a row. */
    val line: suspend (TransactionRows.Row) -> String,
) {
    val count: Int = lines().count()

    /** The core left rows out: it could not copy them. */
    val short: Boolean get() = count < held

    /** From the end of the list to its start: oldest first, in exactly the reverse of the core's order. */
    fun lines(): Sequence<String> = sequence {
        var end = list.length
        while (end > 0) {
            val start = list.lastIndexOf('\n', end - 1) + 1
            if (start < end) yield(list.substring(start, end))
            end = start - 1
        }
    }
}

/**
 * The one export under way (Settings, "Export history"). It lives as long as the process and not as long as a screen:
 * the system's save dialog is another app, so opening it locks the wallet and takes the screen away. What was asked for
 * is kept here, and is written once, when the wallet is unlocked again.
 *
 * Nothing is written while the wallet is locked: a lock in the middle stops the writing where it is, and the unlock
 * goes on with it. Nor for another wallet than the one it was asked for, nor once a wipe has begun.
 *
 * What is not finished is not left behind: the document is deleted, or, where its provider cannot do that, named as
 * incomplete ([Left]). [asked], [picked], [stop] and [dismiss] are called on the main thread.
 */
class HistoryExport internal constructor(
    private val wallet: ExportWallet,
    private val documents: ExportDocuments,
    /** Runs off the main thread. */
    private val scope: CoroutineScope,
) {
    sealed interface Phase {
        data object Idle : Phase

        /** The system's dialog is open, or was closed in a way nobody was told of: it may be opened again. */
        data object Choosing : Phase

        /** [done] of [total] rows; total is 0 until they are read. */
        data class Writing(val done: Int = 0, val total: Int = 0) : Phase

        sealed interface Ended : Phase
        data class Saved(val rows: Int, val mayBeIncomplete: Boolean, val recordsUnread: Boolean) : Ended
        data class Cancelled(val left: Left? = null) : Ended
        data class Failed(val left: Left? = null) : Ended

        /** There is no app that can show the dialog. */
        data object NoPicker : Ended
    }

    /** A document that holds a part of the history and could not be deleted. [name] is null when it has none to show. */
    data class Left(val name: String?)

    private val _phase = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private var sameWallet: () -> Boolean = { false }
    private var job: Job? = null

    /** Asks the wallet's stores and the core: not for the main thread. */
    fun historyComplete(): Boolean = wallet.historyComplete()

    /** The user asks for an export; true when the dialog may be opened for it. */
    fun asked(): Boolean {
        if (_phase.value is Phase.Writing || wallet.state.value !is WalletState.Unlocked) return false
        sameWallet = wallet.hold()
        _phase.value = Phase.Choosing
        return true
    }

    fun noPicker() { _phase.value = Phase.NoPicker }

    /** The dialog's answer: the document it made, or null when it was closed without one. */
    fun picked(uri: String?) {
        if (_phase.value != Phase.Choosing) {
            // Asked for by nobody any more, or a second answer to one request: there is one export, once.
            if (uri != null) scope.launch { discard(uri, opened = false) }
            return
        }
        if (uri == null) { _phase.value = Phase.Cancelled(); return }
        _phase.value = Phase.Writing()
        val same = sameWallet
        job = scope.launch { _phase.value = export(uri, same) }
    }

    fun stop() { job?.cancel() }

    /** The user has read how it ended. */
    fun dismiss() { if (_phase.value is Phase.Ended) _phase.value = Phase.Idle }

    private suspend fun export(uri: String, same: () -> Boolean): Phase {
        var out: OutputStream? = null
        var opened = false
        try {
            mayWrite(same)
            val completeBefore = wallet.historyComplete()
            val rows = wallet.rows() ?: throw IllegalStateException("the rows cannot be read")
            _phase.value = Phase.Writing(0, rows.count)
            mayWrite(same)
            val file = documents.open(uri).also { out = it }
            opened = true

            val text = StringBuilder(CHUNK + 1_000).append(HistoryCsv.BOM).append(HistoryCsv.HEADER).append(HistoryCsv.EOL)
            suspend fun put() {
                mayWrite(same)
                file.write(text.toString().toByteArray(Charsets.UTF_8))
                text.setLength(0)
            }
            var done = 0
            var unread = false
            for (line in rows.lines()) {
                val row = TransactionRows.parseLine(line)
                if (row == null) unread = true else { text.append(rows.line(row)).append(HistoryCsv.EOL); done++ }
                if (text.length >= CHUNK) {
                    put()
                    _phase.value = Phase.Writing(done, rows.count)
                }
            }
            put()
            file.flush()
            val incomplete = unread || rows.short || !completeBefore || !wallet.historyComplete()
            mayWrite(same)
            out = null
            file.close()   // a provider may only say here that it could not keep it
            return Phase.Saved(done, incomplete, rows.recordsUnread)
        } catch (t: Throwable) {
            return withContext(NonCancellable) {
                runCatching { out?.close() }
                val left = discard(uri, opened)
                if (t is CancellationException) Phase.Cancelled(left) else {
                    runCatching { Log.w(TAG, "not written (${t.javaClass.simpleName})") }
                    Phase.Failed(left)
                }
            }
        }
    }

    /** Returns once the wallet is unlocked. Throws when the export was stopped, or this is no longer its wallet. */
    private suspend fun mayWrite(same: () -> Boolean) {
        coroutineContext.ensureActive()
        val state = wallet.state.first { it !is WalletState.Locked }
        if (state !is WalletState.Unlocked || !same()) throw IllegalStateException("not this wallet any more")
    }

    /**
     * Deletes the document of an export that did not end well. One that was never [opened] goes only when it is
     * certainly empty: the dialog also lets the user choose a file that is already there, and that one is theirs.
     */
    private fun discard(uri: String, opened: Boolean): Left? {
        if (!opened && !runCatching { documents.isEmpty(uri) }.getOrDefault(false)) return null
        if (runCatching { documents.delete(uri) }.getOrDefault(false)) return null
        return Left(runCatching { documents.nameOf(uri) }.getOrNull())
    }

    private companion object {
        const val TAG = "HistoryExport"

        /** Characters gathered before they are written. */
        const val CHUNK = 32 * 1024
    }
}
