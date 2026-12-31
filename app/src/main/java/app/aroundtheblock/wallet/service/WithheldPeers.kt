package app.aroundtheblock.wallet.service

/**
 * Zero peers by choice is not a fault. With "Only my node" on and no address to dial
 * ([OwnNodePlan.withheld]) the wallet dials nobody, so nothing that reads 0 peers as a failure (Tor,
 * the peer manager, the filter chain) may count that time, and when the state ends its count starts
 * from zero (OWN-NODE-EXCLUSIVE-UNRESOLVED).
 */
internal object WithheldPeers {
    /** A 0-peer count, in whatever unit the caller keeps, after one more [step] of 0 peers. */
    fun counted(soFar: Long, step: Long, withheld: Boolean): Long = if (withheld) 0L else soFar + step

    /** The moment a stall clock runs from: [now] while peers are withheld. */
    fun since(since: Long, now: Long, withheld: Boolean): Long = if (withheld) now else since
}

/**
 * When to look the own node's name up again: at once for a new question (another node, Tor turned on or
 * off) or after [reset] (another network), then after 10 s, doubling up to 2 minutes.
 */
internal class OwnNodeRetry {
    private var asked: Any? = null
    private var lastMs = 0L
    private var waitMs = 0L

    /** True when it is time; the caller then looks. [nowMs] is monotonic. */
    @Synchronized
    fun due(nowMs: Long, question: Any): Boolean {
        if (asked != question) {
            asked = question
            waitMs = 0L
        } else if (nowMs - lastMs < waitMs) {
            return false
        }
        lastMs = nowMs
        waitMs = if (waitMs == 0L) FIRST_WAIT_MS else (waitMs * 2).coerceAtMost(MAX_WAIT_MS)
        return true
    }

    @Synchronized
    fun reset() {
        asked = null
    }

    companion object {
        const val FIRST_WAIT_MS = 10_000L
        const val MAX_WAIT_MS = 120_000L
    }
}
