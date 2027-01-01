package app.aroundtheblock.wallet.core.sync

/**
 * One flush of the compact-filter state the sync service holds in memory ([CfPendingState]): the scan ledger
 * ([CfScanLedgerStore], behind the transaction-checkpoint gate: the frontier never moves past history that
 * was not saved), then whatever the caller writes in between ([flush]'s `beforeHeaders`, the block window on
 * teardown and before a recreate), then the filter-header chain ([FilterHeaderStore]). Most valuable and
 * smallest first: if a bounded teardown flush runs out of time, it is the multi-MB header chain (a restore
 * optimization) that is left one interval stale.
 *
 * CF-WINDOW-RESCAN: when the filter-header chain is another than the one on disk, the headers go before the
 * ledger, which waits for them; and no headers land while the stored ledger claims what a rebuild voided.
 * [CfPendingState] says why.
 *
 * STORE-DURABILITY: a store write answers [StoreWrite]. Only [StoreWrite.FAILED] means the latest
 * state is not on disk; the service's coalesced writer and its synchronous flush both run this one
 * copy and re-mark their state dirty only then. A snapshot a delete made stale ([StoreWrite.OBSOLETE])
 * is not a failure: it is not retried, and the checkpoint gate (an fsync'd write of its own) is not
 * run for a ledger already known to be stale.
 */
object CfStateFlush {
    data class Outcome(val ledger: StoreWrite, val headers: StoreWrite) {
        val ledgerLanded: Boolean get() = !ledger.failed
        val allLanded: Boolean get() = !ledger.failed && !headers.failed

        companion object {
            /** Nothing was pending, or nothing may be written (a wipe stood the service down). */
            val NOTHING = Outcome(StoreWrite.NONE, StoreWrite.NONE)
        }
    }

    /** A store: whether a delete has made a snapshot of this epoch stale, and its write. */
    class Store(val obsolete: (epoch: Long) -> Boolean, val write: (bytes: ByteArray, epoch: Long) -> StoreWrite) {
        internal fun isObsolete(epoch: Long) = runCatching { obsolete(epoch) }.getOrDefault(false)
        internal fun put(s: CfPendingState.Snapshot, bytes: ByteArray = s.bytes): StoreWrite =
            runCatching { write(bytes, s.epoch) }.getOrDefault(StoreWrite.FAILED)
    }

    /**
     * Saves what [pending] holds. [checkpointGate] is asked only for a ledger that is not already stale, and after
     * that ledger was taken, so the checkpoint covers every transaction its heights gave; a shut gate counts as the
     * ledger failing. [beforeHeaders] runs before the headers, whatever is pending.
     */
    fun flush(
        pending: CfPendingState,
        ledger: Store,
        checkpointGate: () -> Boolean,
        headers: Store,
        beforeHeaders: () -> Unit = {},
    ): Outcome = synchronized(pending.saving) {
        val now = pending.capture()

        fun write(b: ByteArray, of: CfPendingState.Snapshot): StoreWrite =
            ledger.put(of, b).also { pending.ledgerWritten(b, of.epoch, it == StoreWrite.LANDED) }
        fun saveLedger(): StoreWrite {
            val l = now.ledger ?: return StoreWrite.NONE
            if (ledger.isObsolete(l.epoch)) return StoreWrite.OBSOLETE
            if (!runCatching(checkpointGate).getOrDefault(false)) return StoreWrite.FAILED
            return write(l.bytes, l)
        }
        fun saveHeaders(): StoreWrite = (now.headers?.let { headers.put(it) } ?: StoreWrite.NONE)
            .also { if (it != StoreWrite.OBSOLETE) pending.headersWritten(now, landed = it == StoreWrite.LANDED) }
        /** False while the stored ledger still claims what the rebuild voided: nothing may be written beside it. */
        fun settle(): Boolean = pending.bareFor(now).let { it == null || !write(it, now.ledger!!).failed }
            .also { if (!it) pending.unsettled(now) }

        if (!now.otherChain) {
            val l = saveLedger()
            val settled = !l.failed || settle()
            runCatching(beforeHeaders)
            return Outcome(l, if (settled) saveHeaders() else heldBack(now))
        }
        val settled = settle()
        runCatching(beforeHeaders)
        if (!settled) return Outcome(StoreWrite.FAILED, heldBack(now))
        val h = saveHeaders()
        return Outcome(if (h.failed) heldBack(now.ledger) else saveLedger(), h)
    }

    private fun heldBack(now: CfPendingState.Capture) = heldBack(now.headers)
    private fun heldBack(s: CfPendingState.Snapshot?) = if (s == null) StoreWrite.NONE else StoreWrite.FAILED
}
