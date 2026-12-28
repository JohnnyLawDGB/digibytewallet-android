package app.aroundtheblock.wallet.core.send

/**
 * TX-QUEUE PR 7 (design 6.2): the two clocks behind what is said of a send with no confirmation. In memory only, on
 * purpose: a restart starts both again, which only makes the wallet wait longer. Neither can open the send gate.
 *
 *  - **Blocks** ([overdue]): [BLOCKS] blocks verified at the tip since the send was first seen here, or since the
 *    wallet last reached the tip, whichever is later. Verified means scanned, not only its header held. Blocks that
 *    arrive in a burst (more than [MAX_STEP] between two looks), after a pause ([MAX_GAP_MS] without a look: a
 *    frozen process) or below the tip are catching up, and the count starts again at the tip.
 *  - **Time with the app open** ([stalled]): [STALL_MS] while the wallet holds such a send and verifies no new block
 *    at the tip. Time in the background is not counted, nor a pause between two ticks longer than [MAX_GAP_MS].
 *
 * Every time is the caller's monotonic clock that runs while the phone sleeps (`elapsedRealtime`).
 */
class SendClocks {

    private var credited = 0L          // blocks verified at the tip, in all
    private var reachedTipAt = 0L      // [credited] when the wallet last reached the tip
    private var highest: Long? = null  // the highest block verified at the tip
    private var atTip = false
    private var lastLookMs: Long? = null
    private val firstSeen = HashMap<String, Long>()   // [credited] when a send was first seen
    private var sends: Set<String> = emptySet()
    private var openSinceMs: Long? = null             // the last tick with the app open
    private var stalledMs = 0L
    private var openStalledMs = 0L    // time with the app open since the wallet was [stalled], not yet taken

    /**
     * What the wallet says now. [verified]: the highest block both held and scanned. [sends]: its valid sends with no
     * height. Returns how many blocks, verified at the tip, this look added to the count.
     */
    @Synchronized fun look(nowMs: Long, atTip: Boolean, verified: Long, sends: Set<String>): Long {
        val before = credited
        val paused = lastLookMs.let { it == null || nowMs - it !in 0..MAX_GAP_MS }
        lastLookMs = nowMs
        if (atTip) {
            val top = highest
            val step = if (top == null) 0L else verified - top
            if (!this.atTip || paused || step > MAX_STEP) reachedTipAt = credited else if (step > 0L) credited += step
            if (step > 0L) stalledMs = 0L
            if (top == null || step > 0L) highest = verified
        }
        this.atTip = atTip
        this.sends = sends
        firstSeen.keys.retainAll(sends)
        sends.forEach { firstSeen.putIfAbsent(it, credited) }
        if (sends.isEmpty()) stalledMs = 0L
        return credited - before
    }

    /** Time passes. Apart from [look], so that a wallet that cannot even be asked still runs this clock. */
    @Synchronized fun tick(nowMs: Long, appOpen: Boolean) {
        val since = openSinceMs
        openSinceMs = if (appOpen) nowMs else null
        if (!appOpen || since == null || sends.isEmpty()) return
        val passed = nowMs - since
        if (passed !in 0..MAX_GAP_MS) return
        if (stalledMs >= STALL_MS) openStalledMs += passed
        stalledMs += passed
    }

    /** Time with the app open in a [stalled] wallet since the last call, as the blocks it would have brought. */
    @Synchronized fun takeStalledBlocks(): Long = (openStalledMs / BLOCK_MS).also { openStalledMs %= BLOCK_MS }

    /** False while the wallet is not at the tip. */
    @Synchronized fun overdue(txid: String): Boolean {
        val seen = firstSeen[txid] ?: return false
        return atTip && credited - maxOf(seen, reachedTipAt) >= BLOCKS
    }

    @Synchronized fun stalled(): Boolean = sends.isNotEmpty() && stalledMs >= STALL_MS

    companion object {
        /** About 5 minutes of blocks (item D of section 9.2). */
        const val BLOCKS = 20L
        /** Item G of section 9.2. The longest gap between blocks measured on mainnet was 608 s. */
        const val STALL_MS = 20 * 60 * 1000L
        /** DigiByte's block spacing. */
        const val BLOCK_MS = 15_000L
        const val MAX_GAP_MS = 60_000L
        const val MAX_STEP = 10L
    }
}
