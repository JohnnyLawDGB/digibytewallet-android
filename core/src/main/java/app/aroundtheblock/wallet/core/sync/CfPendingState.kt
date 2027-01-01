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
 * over. The lowest height opened since the file was written is the [Capture.bottom]: from there up the file's claims
 * are void.
 *
 * So a save takes both states in one step ([capture]: they then belong to one chain) and [CfStateFlush] writes them
 * in an order that is true after every single write. Two questions decide it.
 *  - Does the file claim anything from the bottom up? Then the new ledger must replace it before any headers land, or,
 *    when that cannot be stored, a BARE ledger: it claims what is below the lowest height the bottom or the file still
 *    needs, and nothing else. It claims nothing the file did not, so it needs no transaction checkpoint.
 *  - Do the new headers carry on the stored ones ([FilterHeaderStore.carriesOn])? Then the ledger goes first: what it
 *    claims above the stored headers, if the save ends there, the core drops when it restores it. If not, the chain on
 *    disk is another one, and the headers go first: the new ledger only once they landed.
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

    /** Both states at one moment, the lowest height opened since the file was written, and whether the headers are of
     *  another chain than the stored ones. */
    internal class Capture(val ledger: Snapshot?, val headers: Snapshot?, val bottom: Long?, val otherChain: Boolean)

    /** Held for one whole save, its checkpoint included. */
    internal val saving = Any()

    private var ledger: Snapshot? = null
    private var headers: Snapshot? = null
    private var storedTips: List<FilterHeaderStore.Tip> = emptyList()  // of what may be on disk; empty: nobody said
    private var file: ByteArray? = null      // the ledger on disk, as of [fileEpoch]
    private var fileEpoch: Long? = null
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
    @Synchronized fun noteHeaders(bytes: ByteArray, epoch: Long) { headers = Snapshot(bytes, epoch) }

    /** The core starts from [bytes], the headers on disk. Until this is said, any new ones count as another chain's. */
    @Synchronized fun headersRestored(bytes: ByteArray) { storedTips = listOfNotNull(FilterHeaderStore.tip(bytes)) }

    /** The stored ledger was deleted, or its wallet is gone: what was handed over is not to be written. */
    @Synchronized fun dropLedger() { ledger = null }

    @Synchronized fun dropHeaders() { headers = null; storedTips = emptyList() }

    @Synchronized internal fun capture(): Capture {
        val c = Capture(ledger, headers, bottom, otherChain = headers != null &&
            (storedTips.isEmpty() || storedTips.any { !FilterHeaderStore.carriesOn(headers!!.bytes, it) }))
        bottom = null   // a move from here on is for the next save; this one's is put back if the file stays as it is
        return c
    }

    /** The save of [c] is over, and the file still claims what [c]'s bottom voids. */
    @Synchronized internal fun unsettled(c: Capture) { bottom = listOfNotNull(bottom, c.bottom).minOrNull() }

    /** The headers of [c] were given to their store. A failed save can have replaced the file, so both may be there;
     *  a chain that carries on the new one carries on whatever that one does, which need not be kept. */
    @Synchronized internal fun headersWritten(c: Capture, landed: Boolean) {
        val bytes = c.headers?.bytes ?: return
        val now = FilterHeaderStore.tip(bytes) ?: return
        storedTips = when {
            landed -> listOf(now)
            storedTips.isEmpty() -> storedTips
            else -> storedTips.filterNot { FilterHeaderStore.carriesOn(bytes, it) } + now
        }
    }

    /** The bare ledger that settles [c], or null when the file claims nothing from its bottom up. */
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
