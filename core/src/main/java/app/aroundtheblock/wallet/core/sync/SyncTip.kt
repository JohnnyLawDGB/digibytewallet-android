package app.aroundtheblock.wallet.core.sync

/**
 * TX-QUEUE (design 5.2): the one definition of "at the tip", for "history complete" and everything the
 * send gate's screens read. All five hold:
 *
 *  1. the header height is above 0 and at or above the newest built-in checkpoint;
 *  2. the height the peers report is above 0, and the header height is within [PEER_SLACK] blocks of it;
 *  3. the compact-filter scan has reached it too: `getLowestNeededHeight() - 1` is within [SCAN_SLACK]
 *     blocks of the height the peers report. A frontier of 0 is "unknown", never caught up;
 *  4. the bridge is not in its own rescan;
 *  5. no band of blocks the scan gave up on is still unrecovered ([CfAbandonmentStore.unrecoveredBand]).
 *
 * The header tip alone is never enough: the core says "sync succeeded" when the headers arrive, and the
 * scan can be far behind (60,817 blocks measured on a Note 8, 2026-08-02).
 */
object SyncTip {
    const val PEER_SLACK = 5L
    const val SCAN_SLACK = 10L

    fun atTip(
        headerHeight: Long,
        newestCheckpoint: Long,
        peerHeight: Long,
        scanFrontier: Long,
        bridgeRescanning: Boolean,
        unrecoveredBand: Boolean,
    ): Boolean =
        headerHeight > 0L && headerHeight >= newestCheckpoint &&
            peerHeight > 0L && headerHeight >= peerHeight - PEER_SLACK &&
            scanFrontier > 0L && (scanFrontier - 1L) >= peerHeight - SCAN_SLACK &&
            !bridgeRescanning &&
            !unrecoveredBand

    /**
     * [atTip] over live reads (the sync service's natives and stores), for "history complete" and the in-flight
     * record's "at the tip" pass. A read that throws answers "not at the tip": the gate then stays closed and a
     * pending record is kept, the refusing side. Never true on a failure (PR 343 final review).
     */
    fun atTipNow(
        headerHeight: () -> Long,
        newestCheckpoint: Long,
        peerHeight: () -> Long,
        scanFrontier: () -> Long,
        bridgeRescanning: () -> Boolean,
        unrecoveredBand: () -> Boolean,
    ): Boolean = try {
        atTip(headerHeight(), newestCheckpoint, peerHeight(), scanFrontier(), bridgeRescanning(), unrecoveredBand())
    } catch (e: Throwable) {
        false
    }
}
