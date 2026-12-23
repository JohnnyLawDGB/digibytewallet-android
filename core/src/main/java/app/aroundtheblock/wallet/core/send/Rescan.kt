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
 * climb, and their DESTRUCTIVE recoveries (deleting the filter headers, the heal, the re-anchor, a rebuild near the saved
 * tip) would throw the rescan away. While it runs ([from] is not null) none of those runs (`destructiveRecoveryAllowed`);
 * the light ones (a header re-request, a pinned filter peer) run exactly as they do without a rescan.
 *
 * It ends ([end], or [look] answering false): when the headers are back where they stood or at the tip; when the peer
 * manager is not the one it ran on, or cannot be named; when the headers have not climbed for [STALL_MS]; and at
 * [MAX_RESCAN_MS], whatever the rate. However it ends, [ends] counts up, and each watchdog sets its clocks back to zero
 * once, so a destructive branch must earn its own whole threshold after the rescan, never on the poll that ends it.
 * Every time is one monotonic clock that runs while the phone sleeps.
 *
 * Nothing here judges a rate or moves the download to another peer: that was tried, and dropped (the PR 7 as-built
 * notes of the TX-QUEUE design).
 *
 * **What a rebuild does to it.** A rebuild (the watchdogs' last resort once the rescan is over, or one the user starts)
 * builds the manager from the saved blocks, which are never written lower than they stood (the saved-blocks guard), so
 * it starts near the tip the wallet had before the rescan: the rescan is gone, its headers are not fetched again, and
 * the wallet is as it was before Rescan was tapped.
 */
class UserRescan {
    private var from: Long? = null
    private var manager: Long? = null
    private var mark = 0L
    private var climbedMs = 0L
    private var startedMs = 0L
    private var ends = 0

    @Synchronized fun started(from: Long, manager: Long?, nowMs: Long) {
        this.from = from; this.manager = manager; mark = 0L; climbedMs = nowMs; startedMs = nowMs
    }

    /** It is over (a rebuild). */
    @Synchronized fun end() { if (from != null) endNow() }

    /** How many times a rescan has ended in this process: a watchdog that sees it change sets its clocks back once. */
    @Synchronized fun ends(): Int = ends

    /** What the wallet says now; true while the rescan runs, false once it has ended (or there is none). */
    @Synchronized fun look(nowMs: Long, mark: Long, manager: Long?, atTip: Boolean): Boolean {
        val top = from ?: return false
        // Several callers look, each on its own thread, and each reads its time before it waits on the wallet's and
        // the manager's locks: a look can arrive with a time a little before the last climb another caller saw. That
        // look is late, not a stall: it moves nothing and judges no stall (eighth review of PR 7). A time more than
        // STALL_MS before that climb is no late look but a clock that went back, and ends the rescan.
        val late = nowMs < climbedMs
        val stopped = !late && nowMs - climbedMs > STALL_MS && mark <= this.mark
        if (!late && mark > this.mark) { this.mark = mark; climbedMs = nowMs }
        if (manager == null || manager != this.manager || atTip || mark >= top || stopped ||
            climbedMs - nowMs > STALL_MS || nowMs - startedMs > MAX_RESCAN_MS) { endNow(); return false }
        return true
    }

    private fun endNow() { from = null; ends++ }

    /** The rescan's start height, while it runs; null when there is none. */
    @Synchronized fun from(): Long? = from

    companion object {
        /**
         * Five minutes without a new header. A rescan fetches headers as fast as its peer sends them, and a peer that
         * sends none for long is dropped by the core well within this; the tip-stall watchdog's own fast tier waits
         * three. Longer than that and the rescan has stopped.
         */
        const val STALL_MS = 5 * 60 * 1000L

        /**
         * The longest a rescan holds the destructive recoveries off, whatever its rate: 24 hours, so a peer that drips
         * one header every few minutes cannot hold them off for longer. PROVISIONAL: no device rate has been measured,
         * so this is not derived from one. The one place it is set; a measurement (the Moto G is to be measured) may
         * change it.
         */
        const val MAX_RESCAN_MS = 24 * 60 * 60 * 1000L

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
