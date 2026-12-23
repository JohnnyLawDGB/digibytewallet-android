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
 *  - [State.SLOW]: the last window climbed too little (below), or sat in the low band. The rescan runs on and the
 *    screens show it; the watchdogs' light recoveries run (a header re-request, a pinned filter peer), their destructive
 *    ones do not (`destructiveRecoveryAllowed`). When one download peer has been slow, or in the low band, for
 *    [PEER_SLOW_LIMIT] windows, the download is moved off it ([takeRotation]: the core's `BRPeerManagerSwapDownloadPeer`,
 *    which leaves the tip where it is);
 *  - ended ([State.NONE], and [ends] counts up): each watchdog sets its clocks back to zero once ([ends]), so a
 *    destructive branch must earn its own whole threshold after the rescan, never on the poll that ends it.
 *
 * It ends when the headers are back where they stood or at the tip; when the peer manager is not the one it ran on, or
 * cannot be named; when the headers have not climbed for [STALL_MS]; for slowness: slow windows on [SLOW_PEERS]
 * different download peers (the peers are not what is slow, so it is this device, or the network), or [SLOW_TOTAL] in
 * all; and at [MAX_RESCAN_MS], whatever the rate. Every time is one monotonic clock that runs while the phone sleeps.
 *
 * **Slow is relative.** No device rate has been measured yet: 80 headers a second, used in earlier tests, was a
 * simulation input. So a window is slow when it climbs less than a quarter of this rescan's own best window, and never
 * below [FLOOR_PER_WINDOW]. An honest phone that is slow throughout is never slow by its own measure; a peer that drops
 * to a trickle after a better one is.
 *
 * **The low band.** A steady peer can still feed headers slowly on purpose. A window under [LOW_BAND_PER_WINDOW] is in
 * the low band: the light recoveries run, and after [PEER_SLOW_LIMIT] such windows on one download peer the download is
 * moved off it, again after [PEER_SLOW_LIMIT] more if the peer stays or comes back, and on the next window when a move
 * did not happen ([rotationFailed]). The band alone never ends the rescan. The rate is taken as this device's own (no more
 * moves, and the band no longer stops the stand-down) only when no window of this rescan reached the band and
 * [PEER_SLOW_LIMIT] low windows each came from peers in [LOW_PEERS] network groups ([netGroup]), so one operator's peers
 * cannot buy it; a later window above the band takes it back.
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
    private var low = false
    private var peer: String? = null
    private val slowByPeer = HashMap<String, Int>()
    private var slowTotal = 0
    private val lowByPeer = HashMap<String, Int>()
    private var lowAccepted = false
    /** Slow or low windows on each download peer since it was last moved off: [PEER_SLOW_LIMIT] of them ask for a move. */
    private val sinceMove = HashMap<String, Int>()
    private var rotation = false
    private var rotationPeer: String? = null
    private var ends = 0

    @Synchronized fun started(from: Long, manager: Long?, nowMs: Long) {
        this.from = from; this.manager = manager; mark = 0L; climbedMs = nowMs; startedMs = nowMs; floor = null
        best = 0L; slow = false; low = false; peer = null; slowByPeer.clear(); slowTotal = 0; rotation = false
        lowByPeer.clear(); lowAccepted = false; sinceMove.clear(); rotationPeer = null
    }

    /** It is over (a rebuild). */
    @Synchronized fun end() { if (from != null) endNow() }

    /** How many times a rescan has ended in this process: a watchdog that sees it change sets its clocks back once. */
    @Synchronized fun ends(): Int = ends

    /**
     * A move off the download peer was asked for since the last call. Taking it starts that peer's count again, so a
     * peer that comes back under the same name, still slow, is moved off again after [PEER_SLOW_LIMIT] windows.
     */
    @Synchronized fun takeRotation(): Boolean {
        if (!rotation) return false
        rotation = false
        rotationPeer?.let { sinceMove[it] = 0 }
        return true
    }

    /** The move [takeRotation] asked for did not happen (the swap answered false): the next slow or low window asks again. */
    @Synchronized fun rotationFailed() {
        if (from == null) return
        rotationPeer?.let { sinceMove[it] = PEER_SLOW_LIMIT - 1 }
    }

    private fun countTowardsMove(key: String) {
        val n = (sinceMove[key] ?: 0) + 1
        sinceMove[key] = n
        if (n >= PEER_SLOW_LIMIT) { rotation = true; rotationPeer = key }
    }

    /** What the wallet says now. [downloadPeer]: the peer the headers come from, null when not known. */
    @Synchronized fun look(nowMs: Long, mark: Long, manager: Long?, atTip: Boolean, downloadPeer: String? = null): State {
        val top = from ?: return State.NONE
        if (downloadPeer != null) peer = downloadPeer
        val stopped = nowMs - climbedMs !in 0..STALL_MS && mark <= this.mark
        if (mark > this.mark && nowMs >= climbedMs) { this.mark = mark; climbedMs = nowMs }
        if (manager == null || manager != this.manager || atTip || mark >= top || stopped || nowMs < climbedMs ||
            nowMs - startedMs > MAX_RESCAN_MS) return endNow()
        if (floor == null) { floor = mark; windowMs = nowMs; windowMark = mark }
        if (nowMs - windowMs >= WINDOW_MS) {
            val climbed = mark - windowMark
            best = maxOf(best, climbed)
            // Near the end fewer are left than a window takes: half of what is left is enough.
            val enough = (top - windowMark) / 2
            slow = climbed < minOf(maxOf(FLOOR_PER_WINDOW, best / 4), enough)
            // A window above the band: the rate is not the device's, whatever was accepted before.
            if (climbed >= LOW_BAND_PER_WINDOW) lowAccepted = false
            low = !slow && !lowAccepted && climbed < minOf(LOW_BAND_PER_WINDOW, enough)
            windowMs = nowMs; windowMark = mark
            if (low) {
                val key = peer ?: UNKNOWN_PEER
                lowByPeer[key] = (lowByPeer[key] ?: 0) + 1
                countTowardsMove(key)
                // The device's own rate: never faster on this rescan, and [PEER_SLOW_LIMIT] low windows each on peers in
                // [LOW_PEERS] network groups, so peers of one operator (one /16, one host's ports) count once.
                val groups = lowByPeer.filterValues { it >= PEER_SLOW_LIMIT }.keys.map { netGroup(it) }.toSet()
                if (best < LOW_BAND_PER_WINDOW && groups.size >= LOW_PEERS) {
                    lowAccepted = true; low = false; rotation = false
                }
            }
            if (slow) {
                slowTotal++
                val key = peer ?: UNKNOWN_PEER
                slowByPeer[key] = (slowByPeer[key] ?: 0) + 1
                countTowardsMove(key)
                if (slowByPeer.size >= SLOW_PEERS || slowTotal >= SLOW_TOTAL) return endNow()
            }
        }
        return if (slow || low) State.SLOW else State.RUNNING
    }

    private fun endNow(): State { from = null; ends++; rotation = false; rotationPeer = null; return State.NONE }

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

        /**
         * The network group of a download peer named "host:port" (`BRPeerManagerDownloadPeerName`): an IPv4 address's /16,
         * any other address's first 32 bits, the core's rule (`_BRAddressNetGroup`), so that addresses one operator holds
         * count once. A name that cannot be read is its own group.
         */
        fun netGroup(name: String): String {
            val host = name.substringBeforeLast(':', name)
            val v4 = host.split('.')
            if (v4.size == 4 && v4.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) return "4:${v4[0].toInt()}.${v4[1].toInt()}"
            if (host.contains(':')) {
                val head = host.substringBefore("::").split(':').filter { it.isNotEmpty() }
                val first = if (host.startsWith("::")) emptyList() else head
                val words = (first + listOf("0", "0")).take(2).map { it.toIntOrNull(16) ?: return "?:$host" }
                return "6:${words[0]}:${words[1]}"
            }
            return "?:$host"
        }

        /** 6,000 headers in 5 minutes, 20 a second: under it a window is in the low band. Not measured (no device rate is
         *  yet); set where a steady slow peer is still worth moving off. */
        const val LOW_BAND_PER_WINDOW = 6_000L

        /** Network groups of download peers at the same low rate after which it is taken as the device's own. */
        const val LOW_PEERS = 3

        /**
         * The longest a rescan runs, whatever its rate: 24 hours. PROVISIONAL: no device rate has been measured, so this is
         * not derived from one (2,000,000 headers at the low band's 20 a second would take 28 hours). The one place it is
         * set; a measurement (the Moto G is to be measured) may change it.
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
