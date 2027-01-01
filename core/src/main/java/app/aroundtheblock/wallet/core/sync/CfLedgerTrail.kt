package app.aroundtheblock.wallet.core.sync

/**
 * CF-WINDOW-RESCAN: which way the scan ledger moved since the one on disk.
 *
 * A ledger says which heights are scanned; its lowest needed height is where the scan resumes. A rebuild
 * of the filter-header chain can move that height back below the one on disk. From then until a ledger
 * from after the move is on disk, the stored one claims heights that are owed another scan ([owed]), and
 * the rebuilt headers must not be stored beside it: a restart would read those heights as scanned.
 *
 * The move is remembered, not re-derived from the newest snapshot: a scan that has caught up again by the
 * time of the flush looks like one that never moved. The snapshot at its lowest is kept, because it can
 * always be stored: it claims less than the file, so it needs no transaction checkpoint before it.
 *
 * A stored ledger that is merely behind (a wallet whose checkpoint is refused keeps a frozen one) claims
 * too little, never too much, and holds nothing back.
 *
 * [stored] reads the ledger on disk, asked once per [CfScanLedgerStore] epoch. Thread-safe.
 */
class CfLedgerTrail(private val stored: () -> ByteArray?) {
    private var epoch: Long? = null
    private var onDisk: Long? = null       // lowest needed height of the ledger on disk; null: none
    private var latest: ByteArray? = null
    private var lowest: ByteArray? = null  // the snapshot at the bottom of a move back that is not on disk

    /** A new snapshot from the core, captured at [snapshotEpoch]. */
    @Synchronized fun note(bytes: ByteArray, snapshotEpoch: Long) {
        if (epoch != snapshotEpoch) {   // first use, or a delete ran: what was known is about another file
            epoch = snapshotEpoch
            lowest = null
            onDisk = runCatching(stored).getOrNull()?.let(CfScanLedgerStore::lowestNeeded)
        }
        latest = bytes
        val at = CfScanLedgerStore.lowestNeeded(bytes) ?: return
        val floor = lowest?.let(CfScanLedgerStore::lowestNeeded) ?: onDisk ?: return
        if (at < floor || (lowest != null && at == floor)) lowest = bytes
    }

    /** The snapshot that must reach the disk before any headers do, or null when nothing is owed. */
    @Synchronized fun owed(): ByteArray? = lowest

    /** [bytes], a snapshot given to [note], is on disk now. */
    @Synchronized fun landed(bytes: ByteArray) {
        val at = CfScanLedgerStore.lowestNeeded(bytes) ?: return
        onDisk = at
        val owed = lowest ?: return
        // The newest snapshot and the owed one are from after the move. Any other may be from before it: then the
        // file is good enough only if it claims no more than the owed one does.
        if (bytes === latest || bytes === owed || at <= (CfScanLedgerStore.lowestNeeded(owed) ?: 0L)) lowest = null
    }
}
