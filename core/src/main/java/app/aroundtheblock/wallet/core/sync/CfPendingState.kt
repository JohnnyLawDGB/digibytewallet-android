package app.aroundtheblock.wallet.core.sync

/**
 * CF-WINDOW-RESCAN: the scan ledger and the filter headers the core handed over and that are not on disk yet.
 *
 * INVARIANT: the stored ledger never claims a height that neither the stored filter headers nor the saved
 * transactions back.
 *
 * A ledger claims every height up to its requested one, except its holes: the next start does not look at those
 * again. What can make a claim untrue is a rebuild of the filter-header chain: what was judged from some height up
 * was judged on headers that are gone. The core says so by opening those heights again, in the next ledger it hands
 * over. That is a MOVE, and its [Capture.bottom] is the lowest height opened. A rebuild above everything judged opens
 * nothing; the new headers show it, because they do not carry on the ones before ([FilterHeaderStore.continues]).
 *
 * So a save takes both states in one step ([capture]: they then belong to one chain) and [CfStateFlush] writes them
 * in an order that is true after every single write:
 *  - one chain since the stored headers: the ledger, then the headers. What the ledger claims above the stored
 *    headers, if the save ends between the two, the core drops when it restores it.
 *  - a rebuild: first, if the file claims anything from the bottom up, a BARE ledger, which claims what is below the
 *    lowest height the move or the file still needs, and nothing else. It claims nothing the file did not, so it
 *    needs no transaction checkpoint. Then the headers, then the new ledger. Each waits for the one before.
 *
 * A stored ledger that is merely behind (a wallet whose checkpoint is refused keeps a frozen one) holds no headers
 * back.
 *
 * [note], [noteHeaders]: called by the core's callbacks under its own lock; they never wait for a save. The saves
 * take turns on [saving]. [storedLedger] reads the ledger on disk.
 */
class CfPendingState(private val storedLedger: () -> ByteArray?) {
    /** Bytes the core handed over, and the epoch of their store then: a delete since makes them stale. */
    class Snapshot(val bytes: ByteArray, val epoch: Long)

    /** Both states at one moment; whether the chain was rebuilt since the headers on disk were taken, and the lowest
     *  height that opened again. [settles]: with [headers] on disk, neither is so any more. */
    internal class Capture(
        val ledger: Snapshot?, val headers: Snapshot?, val rebuilt: Boolean, val bottom: Long?, val settles: Boolean,
    )

    /** Held for one whole save, its checkpoint included. */
    internal val saving = Any()

    private var ledger: Snapshot? = null
    private var headers: Snapshot? = null
    private var file: ByteArray? = null      // the ledger on disk, as of [fileEpoch]
    private var fileEpoch: Long? = null
    private var rebuilt = false
    private var bottom: Long? = null

    @get:Synchronized val hasLedger: Boolean get() = ledger != null

    /** A new ledger from the core. */
    @Synchronized fun note(bytes: ByteArray, epoch: Long) {
        if (fileEpoch != epoch) {   // first use, or a delete ran
            fileEpoch = epoch
            file = read()
            ledger = null
        }
        val before = ledger?.bytes ?: file
        ledger = Snapshot(bytes, epoch)
        val opened = before?.let { CfScanLedgerStore.lowestOpened(it, bytes) } ?: return
        bottom = minOf(bottom ?: opened, opened)
    }

    /** New filter headers from the core. */
    @Synchronized fun noteHeaders(bytes: ByteArray, epoch: Long) {
        // The first of a session may belong to another chain than the file: nothing here knows.
        if (headers.let { it == null || !FilterHeaderStore.continues(it.bytes, bytes) }) rebuilt = true
        headers = Snapshot(bytes, epoch)
    }

    /** The stored ledger was deleted, or its wallet is gone: what was handed over is not to be written. */
    @Synchronized fun dropLedger() { ledger = null }

    @Synchronized fun dropHeaders() { headers = null }

    @Synchronized internal fun capture(): Capture {
        // The headers may still be the old chain's: then this save takes the claims back, and the new chain's headers
        // will show the rebuild themselves.
        val c = Capture(ledger, headers, rebuilt || bottom != null, bottom, settles = headers != null)
        if (c.settles) { rebuilt = false; bottom = null }
        return c
    }

    /** How the headers of [c] fared: until they are on disk, its move stays. */
    @Synchronized internal fun headersSaved(c: Capture, landed: Boolean) {
        if (!c.settles || landed) return
        rebuilt = rebuilt || c.rebuilt
        bottom = listOfNotNull(bottom, c.bottom).minOrNull()
    }

    /** The bare ledger [c] needs on disk before anything else, or null when the file claims nothing from its bottom up. */
    @Synchronized internal fun bareFor(c: Capture): ByteArray? {
        val had = file ?: return null
        val moved = c.bottom ?: return null
        if (c.ledger == null || moved > CfScanLedgerStore.requested(had)) return null
        val lowest = minOf(moved, CfScanLedgerStore.lowestNeeded(had))
        // Surfaced heights stay surfaced: below the bottom they would read as scanned.
        val abandoned = listOf(had, c.ledger.bytes).map(CfScanLedgerStore::abandonedBelow).filter { it <= lowest }.maxOrNull() ?: 0L
        return CfScanLedgerStore.bare(minOf(CfScanLedgerStore.start(had), lowest), lowest, abandoned)
    }

    /** [bytes] were given to the ledger's store. After a failure the file is read again: it can have been replaced. */
    @Synchronized internal fun ledgerWritten(bytes: ByteArray, epoch: Long, landed: Boolean) {
        if (fileEpoch == epoch) file = if (landed) bytes else read()
    }

    private fun read(): ByteArray? = runCatching(storedLedger).getOrNull()?.takeIf(CfScanLedgerStore::isComplete)
}
