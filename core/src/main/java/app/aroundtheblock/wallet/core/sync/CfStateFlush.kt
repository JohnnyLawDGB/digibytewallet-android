package app.aroundtheblock.wallet.core.sync

/**
 * One flush of the compact-filter state the sync service holds in memory: the scan ledger
 * ([CfScanLedgerStore], behind the transaction-checkpoint gate: the frontier never moves past history
 * that was not saved), then whatever the caller writes in between ([flush]'s `beforeHeaders`, the
 * block window on teardown and before a recreate), then the filter-header chain ([FilterHeaderStore]).
 * Most valuable and smallest first: if a bounded teardown flush runs out of time, it is the
 * multi-MB header chain (a restore optimization) that is left one interval stale.
 *
 * CF-WINDOW-RESCAN: no headers land while a ledger that moved BACK is not on disk ([CfLedgerTrail]). The
 * stored ledger then claims heights that are owed another scan, and new headers beside it would make a
 * restart read them as scanned. Such a ledger passes a shut checkpoint gate, at its lowest: it claims less
 * than the file, so no unsaved history is claimed. A ledger that only moved forward and did not land holds
 * nothing back: the older one beside newer headers claims too little, never too much.
 *
 * STORE-DURABILITY: a store write answers [StoreWrite]. Only [StoreWrite.FAILED] means the latest
 * state is not on disk; the service's coalesced writer and its synchronous flush both run this one
 * copy and re-mark their state dirty only then. A snapshot a delete made stale ([StoreWrite.OBSOLETE])
 * is not a failure: it is not retried, and the checkpoint gate (an fsync'd write of its own) is not
 * run for a ledger already known to be stale.
 */
object CfStateFlush {
    /** A pending ledger: its bytes, whether a delete has made it stale since it was captured, the store's
     *  write, and what the service's snapshots so far say about the file ([CfLedgerTrail]). */
    class PendingLedger(
        val bytes: ByteArray,
        val trail: CfLedgerTrail,
        val obsolete: () -> Boolean,
        val write: (ByteArray) -> StoreWrite,
    ) {
        internal fun store(b: ByteArray): StoreWrite =
            runCatching { write(b) }.getOrDefault(StoreWrite.FAILED).also { if (it == StoreWrite.LANDED) trail.landed(b) }
    }

    data class Outcome(val ledger: StoreWrite, val headers: StoreWrite) {
        val ledgerLanded: Boolean get() = !ledger.failed
        val allLanded: Boolean get() = !ledger.failed && !headers.failed

        companion object {
            /** Nothing was pending, or nothing may be written (a wipe stood the service down). */
            val NOTHING = Outcome(StoreWrite.NONE, StoreWrite.NONE)
        }
    }

    /**
     * [ledger] / [headers] are null when nothing of that kind is pending. [checkpointGate] is asked
     * only for a pending ledger that is not already stale; a shut gate counts as the ledger failing.
     * [beforeHeaders] runs after the ledger and before the headers, whatever is pending.
     * [headers] is not run, and counts as failed, while a ledger that moved back is still not on disk.
     */
    fun flush(
        ledger: PendingLedger?,
        checkpointGate: () -> Boolean,
        headers: (() -> StoreWrite)?,
        beforeHeaders: () -> Unit = {},
    ): Outcome {
        val ledgerResult = when {
            ledger == null -> StoreWrite.NONE
            runCatching(ledger.obsolete).getOrDefault(false) -> StoreWrite.OBSOLETE
            runCatching(checkpointGate).getOrDefault(false) -> ledger.store(ledger.bytes)
            else -> StoreWrite.FAILED
        }
        // The latest did not land (still FAILED, to be retried): the one at the bottom of a move back may.
        if (ledger != null && ledgerResult.failed) ledger.trail.owed()?.let(ledger::store)
        val held = ledger != null && ledgerResult != StoreWrite.OBSOLETE && ledger.trail.owed() != null
        runCatching(beforeHeaders)
        val headersResult = when {
            headers == null -> StoreWrite.NONE
            held -> StoreWrite.FAILED
            else -> runCatching(headers).getOrDefault(StoreWrite.FAILED)
        }
        return Outcome(ledgerResult, headersResult)
    }
}
