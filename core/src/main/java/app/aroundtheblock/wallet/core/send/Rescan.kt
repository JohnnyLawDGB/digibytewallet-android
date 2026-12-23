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
 * the sync watchdogs. A rescan leaves the scan's frontier where it was, so to them it looks frozen while the headers
 * climb, and their recoveries (a rebuild near the saved tip, deleting the filter headers) would throw the rescan away.
 *
 * Three states for the watchdogs ([look]):
 *  - [State.RUNNING]: they stand down and keep their clocks at zero;
 *  - [State.SLOW]: the last window climbed too little (below). The rescan runs on and the screens show it; the watchdogs'
 *    light recoveries run (a header re-request, a pinned filter peer), their destructive ones do not
 *    (`destructiveRecoveryAllowed`). When one download peer has been slow for [PEER_SLOW_LIMIT] windows, a move to
 *    another peer is asked for ([takeRotation]);
 *  - ended ([State.NONE], and [ends] counts up): each watchdog sets its clocks back to zero once ([ends]), so a
 *    destructive branch must earn its own whole threshold after the rescan, never on the poll that ends it.
 *
 * It ends when the headers are back where they stood or at the tip; when the peer manager is not the one it ran on, or
 * cannot be named; when the headers have not climbed for [STALL_MS]; and for slowness: slow windows on [SLOW_PEERS]
 * different download peers (the peers are not what is slow, so it is this device, or the network), or [SLOW_TOTAL] in
 * all. Every time is one monotonic clock that runs while the phone sleeps.
 *
 * **Slow is relative.** No device rate has been measured yet: 80 headers a second, used in earlier tests, was a
 * simulation input. So a window is slow when it climbs less than a quarter of this rescan's own best window, and never
 * below [FLOOR_PER_WINDOW]. An honest phone that is slow throughout is never slow by its own measure; a peer that drops
 * to a trickle after a better one is.
 *
 * **What a rebuild does to it.** A rebuild (the watchdogs' last resort, or one the user starts) builds the manager from
 * the saved blocks, which are never written lower than they stood (the saved-blocks guard), so it starts near the tip
 * the wallet had before the rescan: the rescan is gone, its headers are not fetched again, and the wallet is as it was
 * before Rescan was tapped.
 */
class UserRescan {
    enum class State { NONE, RUNNING, SLOW }

    private var from: Long? = null
    private var manager: Long? = null
    private var mark = 0L
    private var climbedMs = 0L
    private var startedMs = 0L
    private var floor: Long? = null
    private var windowMs = 0L
    private var windowMark = 0L
    private var best = 0L
    private var slow = false
    private var peer: String? = null
    private val slowByPeer = HashMap<String, Int>()
    private var slowTotal = 0
    private var rotation = false
    private var ends = 0

    @Synchronized fun started(from: Long, manager: Long?, nowMs: Long) {
        this.from = from; this.manager = manager; mark = 0L; climbedMs = nowMs; startedMs = nowMs; floor = null
        best = 0L; slow = false; peer = null; slowByPeer.clear(); slowTotal = 0; rotation = false
    }

    /** It is over (a rebuild). */
    @Synchronized fun end() { if (from != null) { from = null; ends++ } }

    /** How many times a rescan has ended in this process: a watchdog that sees it change sets its clocks back once. */
    @Synchronized fun ends(): Int = ends

    /** A move off the download peer was asked for since the last call. */
    @Synchronized fun takeRotation(): Boolean = rotation.also { rotation = false }

    /** What the wallet says now. [downloadPeer]: the peer the headers come from, null when not known. */
    @Synchronized fun look(nowMs: Long, mark: Long, manager: Long?, atTip: Boolean, downloadPeer: String? = null): State {
        val top = from ?: return State.NONE
        if (downloadPeer != null) peer = downloadPeer
        val stopped = nowMs - climbedMs !in 0..STALL_MS && mark <= this.mark
        if (mark > this.mark && nowMs >= climbedMs) { this.mark = mark; climbedMs = nowMs }
        if (manager == null || manager != this.manager || atTip || mark >= top || stopped || nowMs < climbedMs ||
            nowMs - startedMs > capMs(top - (floor ?: mark))) return endNow()
        if (floor == null) { floor = mark; windowMs = nowMs; windowMark = mark }
        if (nowMs - windowMs >= WINDOW_MS) {
            val climbed = mark - windowMark
            best = maxOf(best, climbed)
            // Near the end fewer are left than a window takes: half of what is left is enough.
            slow = climbed < minOf(maxOf(FLOOR_PER_WINDOW, best / 4), (top - windowMark) / 2)
            windowMs = nowMs; windowMark = mark
            if (slow) {
                slowTotal++
                val key = peer ?: UNKNOWN_PEER
                val n = (slowByPeer[key] ?: 0) + 1
                slowByPeer[key] = n
                if (n == PEER_SLOW_LIMIT) rotation = true
                if (slowByPeer.size >= SLOW_PEERS || slowTotal >= SLOW_TOTAL) return endNow()
            }
        }
        return if (slow) State.SLOW else State.RUNNING
    }

    private fun endNow(): State { from = null; ends++; return State.NONE }

    /** The rescan's start height, while it runs; null when there is none. */
    @Synchronized fun from(): Long? = from

    companion object {
        /**
         * Five minutes without a new header. A rescan fetches headers as fast as its peer sends them, and a peer that
         * sends none for long is dropped by the core well within this; the tip-stall watchdog's own fast tier waits
         * three. Longer than that and the rescan has stopped.
         */
        const val STALL_MS = 5 * 60 * 1000L

        /** The window the climb is measured over. */
        const val WINDOW_MS = 5 * 60 * 1000L

        /** 1,500 headers in 5 minutes, 5 a second: a peer that sends fewer is trickling, whatever the phone. Not a
         *  measured rate (none is yet): low enough that no working phone should fall under it. */
        const val FLOOR_PER_WINDOW = 1_500L

        /** Slow windows from one download peer before a move off it is asked for. */
        const val PEER_SLOW_LIMIT = 2

        /** Slow on this many download peers, or this many slow windows in all (40 minutes), and the rescan has ended. */
        const val SLOW_PEERS = 3
        const val SLOW_TOTAL = 8

        private const val UNKNOWN_PEER = "?"

        /** The longest a rescan of [headers] runs: at [FLOOR_PER_WINDOW] it is done by then, and two windows more. */
        fun capMs(headers: Long): Long = WINDOW_MS * (headers.coerceAtLeast(0L) / FLOOR_PER_WINDOW + 2L)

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
        rescan.look(nowMs, mark, manager, atTip, downloadPeer = null)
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
