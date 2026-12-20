package app.aroundtheblock.wallet.core.send

/**
 * TX-QUEUE PR 7 (design 6.2, 6.6): the user's rescan, the core's `BRPeerManagerRescan`. It moves the header tip back to
 * the checkpoint a week before the wallet was made and fetches every header again: the cure for a tip on a dead
 * branch, and a long one. Until the headers are back no send can start, and the core checks no block for a server's
 * answer. It looks again at no block whose filter was lost.
 */
object Rescan {
    enum class Start { STARTED, NOT_CONNECTED, ALREADY_RUNNING, NOT_STARTED }

    /**
     * Starts one, unless one is [running]. The native says nothing of what it did, and does nothing without a
     * connection; that it ran shows in [verifiedMark], the wallet's own mark, which it lowers before it returns.
     * [reconnect]: asked for in place of the rescan when there is no peer. [started] is told where the mark stood.
     */
    fun start(
        peers: () -> Int,
        verifiedMark: () -> Long,
        running: () -> Boolean,
        rescan: () -> Unit,
        reconnect: () -> Unit,
        started: (from: Long) -> Unit,
    ): Start {
        if (running()) return Start.ALREADY_RUNNING
        if (peers() <= 0) { reconnect(); return Start.NOT_CONNECTED }
        val before = verifiedMark()
        rescan()
        if (verifiedMark() >= before) return Start.NOT_STARTED
        started(before)
        return Start.STARTED
    }
}

/**
 * Whether the wallet is fetching headers it lacks, and how many are left. In memory: a restart starts near the saved tip,
 * so a rescan does not outlive its process. A tip that stands below the peers and does not climb is NOT catching up:
 * it is what a rescan is for.
 */
class HeaderClimb {
    private var mark = 0L
    private var peerHeight = 0L
    private var climbedMs: Long? = null
    private var rescanFrom: Long? = null

    /** [mark]: the wallet's verified mark. [peerHeight]: what the peers report, 0 for nothing. */
    @Synchronized fun look(nowMs: Long, mark: Long, peerHeight: Long, atTip: Boolean) {
        if (this.mark in 1 until mark) climbedMs = nowMs
        this.mark = mark
        this.peerHeight = peerHeight
        if (atTip || mark >= (rescanFrom ?: 0L)) rescanFrom = null
    }

    @Synchronized fun rescanStarted(from: Long) { rescanFrom = from }

    /** A rescan the user started has not brought [mark] back to where it stood. */
    @Synchronized fun rescanning(mark: Long = this.mark): Boolean = rescanFrom.let { it != null && mark < it }

    /** The headers still to fetch; null when the wallet is not fetching any. */
    @Synchronized fun left(nowMs: Long): Long? {
        val climbing = peerHeight - mark > SLACK && climbedMs.let { it != null && nowMs - it in 0..CLIMB_MS }
        if (!rescanning() && !climbing) return null
        return (maxOf(rescanFrom ?: 0L, peerHeight) - mark).coerceAtLeast(1L)
    }

    companion object {
        const val SLACK = app.aroundtheblock.wallet.core.sync.SyncTip.PEER_SLACK
        /** No new header for this long: the tip is stuck, not climbing. */
        const val CLIMB_MS = 2 * 60 * 1000L
    }
}
