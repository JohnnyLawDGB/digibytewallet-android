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
 * A rescan the user started, for as long as it runs. One for the process ([PROCESS]): the screens read it, and so do
 * the sync watchdogs, which stand down meanwhile. A rescan leaves the scan's frontier where it was, so to them it looks
 * frozen while the headers climb, and their recoveries (a recreate near the saved tip, a header re-request, a pinned
 * peer, deleting the filter headers) would throw the rescan away, again and again.
 *
 * It ends when the headers are back where they stood or the wallet is at the tip; when the peer manager is not the one
 * it ran on (any recreate builds a new one, near the saved tip, and the rescan is gone with the old one); when the
 * manager cannot be named; and when the headers have not climbed for [STALL_MS]: then it has stopped, and the watchdogs
 * are what can get it going again. Every time is one monotonic clock that runs while the phone sleeps.
 */
class UserRescan {
    private var from: Long? = null
    private var manager: Long? = null
    private var mark = 0L
    private var climbedMs = 0L
    private var startedMs = 0L
    private var floor: Long? = null
    private var windowMs = 0L
    private var windowMark = 0L
    private var slow = false
    private var slowRun = 0
    private var slowTotal = 0

    @Synchronized fun started(from: Long, manager: Long?, nowMs: Long) {
        this.from = from; this.manager = manager; mark = 0L; climbedMs = nowMs; startedMs = nowMs; floor = null
        slow = false; slowRun = 0; slowTotal = 0
    }

    @Synchronized fun end() { from = null }

    /**
     * What the wallet says now. True while the watchdogs stand down: the rescan runs, and climbed at least
     * [HEALTHY_PER_WINDOW] headers in the last [WINDOW_MS]. In a slow window the rescan still runs (the screens show it,
     * nothing is discarded), but the watchdogs' light recoveries are back: a header re-request or a pinned filter peer is
     * what moves the download to a better peer. Their destructive recoveries, and the rebuild of the manager, stay off
     * while the rescan runs (`destructiveRecoveryAllowed`), so the time a peer can keep a rescan slow is bounded on its own,
     * whatever the number of headers: after [SLOW_RUN] slow windows in a row, or [SLOW_TOTAL] in all, the rescan has
     * ended and every recovery is back. A rescan that keeps the healthy rate ends by [capMs] at the latest.
     */
    @Synchronized fun look(nowMs: Long, mark: Long, manager: Long?, atTip: Boolean): Boolean {
        val top = from ?: return false
        val stopped = nowMs - climbedMs !in 0..STALL_MS && mark <= this.mark
        if (mark > this.mark && nowMs >= climbedMs) { this.mark = mark; climbedMs = nowMs }
        val bottom0 = floor ?: mark
        val capped = nowMs - startedMs > capMs(top - bottom0)
        if (manager == null || manager != this.manager || atTip || mark >= top || stopped || capped || nowMs < climbedMs) {
            from = null
            return false
        }
        if (floor == null) { floor = mark; windowMs = nowMs; windowMark = mark }
        if (nowMs - windowMs >= WINDOW_MS) {
            slow = mark - windowMark < minOf(HEALTHY_PER_WINDOW, (top - windowMark) / 2)   // near the end, half of what is left
            windowMs = nowMs; windowMark = mark
            if (slow) { slowRun++; slowTotal++ } else slowRun = 0
            if (slowRun >= SLOW_RUN || slowTotal >= SLOW_TOTAL) { from = null; return false }
        }
        return !slow
    }

    /** The rescan's start height, while it runs; null when there is none. */
    @Synchronized fun from(): Long? = from

    companion object {
        /**
         * Five minutes without a new header. A rescan fetches headers as fast as its peer sends them (hundreds a
         * second), and a peer that sends none for long is dropped by the core well within this; the tip-stall
         * watchdog's own fast tier waits three. Longer than that and the rescan has stopped.
         */
        const val STALL_MS = 5 * 60 * 1000L

        /** The window the climb is measured over. */
        const val WINDOW_MS = 5 * 60 * 1000L

        /** 18,000 headers in 5 minutes, 60 a second: three quarters of the slowest rescan measured (80 a second on the
         *  review's run). Below it a window is slow. */
        const val HEALTHY_PER_WINDOW = 18_000L

        /** Slow windows in a row, and in all, after which the rescan has ended: 20 and 30 minutes. Long enough for the light
         *  recoveries (every 3 minutes) to have moved the download to another peer several times; short enough that a peer
         *  that keeps a rescan slow cannot keep the manager from being rebuilt for long. */
        const val SLOW_RUN = 4
        const val SLOW_TOTAL = 6

        /** The longest a rescan of [headers] runs: at [HEALTHY_PER_WINDOW] it is done by then, and two windows more. */
        fun capMs(headers: Long): Long = WINDOW_MS * (headers.coerceAtLeast(0L) / HEALTHY_PER_WINDOW + 2L)

        val PROCESS = UserRescan()
    }
}

/**
 * Whether the wallet is fetching headers it lacks, and how many are left. A tip that stands below the peers while
 * neither its headers nor its scan move is NOT catching up: it is what a rescan is for. The paced convoy holds the
 * headers on purpose while the scan works, and that is progress.
 */
class HeaderClimb(private val rescan: UserRescan = UserRescan()) {
    private var mark = 0L
    private var verified = 0L
    private var peerHeight = 0L
    private var climbedMs: Long? = null

    /** [mark]: the wallet's verified mark. [verified]: the highest block held and scanned. [peerHeight]: what the
     *  peers report, 0 for nothing. [manager]: the peer manager now, null when it cannot be named. */
    @Synchronized fun look(nowMs: Long, mark: Long, verified: Long, peerHeight: Long, atTip: Boolean, manager: Long?) {
        if ((this.mark in 1 until mark) || (this.verified in 1 until verified)) climbedMs = nowMs
        this.mark = mark
        this.verified = verified
        this.peerHeight = peerHeight
        rescan.look(nowMs, mark, manager, atTip)
    }

    fun rescanStarted(from: Long, manager: Long?, nowMs: Long) = rescan.started(from, manager, nowMs)

    /** A rescan the user started is running. */
    fun rescanning(): Boolean = rescan.from() != null

    /** The headers still to fetch; null when the wallet is not fetching any. */
    @Synchronized fun left(nowMs: Long): Long? {
        val from = rescan.from()
        val climbing = peerHeight - mark > SLACK && climbedMs.let { it != null && nowMs - it in 0..CLIMB_MS }
        if (from == null && !climbing) return null
        return (maxOf(from ?: 0L, peerHeight) - mark).coerceAtLeast(1L)
    }

    companion object {
        const val SLACK = app.aroundtheblock.wallet.core.sync.SyncTip.PEER_SLACK
        /** Neither a new header nor a new scanned block for this long: the tip is stuck, not climbing. */
        const val CLIMB_MS = 2 * 60 * 1000L

        /** The headers a rescan fetches: from [startCheckpoint], where it goes back to, up to [peerHeight]. 0: not known. */
        fun rescanHeaders(startCheckpoint: Long, peerHeight: Long): Long =
            if (startCheckpoint <= 0L || peerHeight <= startCheckpoint) 0L else peerHeight - startCheckpoint
    }
}
