package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.bridge.NativeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** TX-QUEUE PR 7 (design 6.2): what the wallet says of a send that needs the user's attention. */
enum class UnconfirmedSendState {
    /** At the tip, and [SendClocks.BLOCKS] blocks went by without it. */
    NOT_CONFIRMED,
    /** No new block at the tip for [SendClocks.STALL_MS] with the app open: it may have confirmed. */
    CANNOT_CHECK,
    /** A server gave it a height the wallet has not verified. */
    REPORTED_CONFIRMED,
    /** It has a height, and the verified tip stands below it (a rescan, or a start): it is in a block. */
    CATCHING_UP;

    // PR 8 adds CANCEL, wherever TRY_AGAIN is offered.
    enum class Action { TRY_AGAIN, RESCAN, CHECK_AGAIN }

    /**
     * What is offered. [mayPublish] false: a republish would be refused (marked, or the marks cannot be read).
     * [reported]: a server's answer stands, so nothing is offered that acts on the send as if it were not in a block.
     * [fetching]: headers are being fetched; a rescan would throw them away and start over.
     */
    fun actions(mayPublish: Boolean, reported: Boolean, fetching: Boolean): List<Action> = when (this) {
        NOT_CONFIRMED -> listOf(Action.TRY_AGAIN)
        CANNOT_CHECK -> listOf(Action.TRY_AGAIN, Action.RESCAN)
        REPORTED_CONFIRMED -> listOf(Action.CHECK_AGAIN)
        CATCHING_UP -> emptyList()
    }.filterNot { (it == Action.TRY_AGAIN && (!mayPublish || reported)) || (it == Action.RESCAN && fetching) }
}

/**
 * TX-QUEUE PR 7 (design 6.2): the state of each send of the wallet that has no confirmation, from the wallet's own
 * transactions and never from the app's records: a send made on another device, or before a restore, gets the same
 * states and the same actions. Shows only; nothing here publishes, removes, or is read by the send gate.
 */
class UnconfirmedSends(
    private val wallet: WalletSends,
    private val marks: SendMarks,
    private val rolledBack: () -> Set<String>,
    private val gate: () -> SendGate.State,
    private val tip: () -> Tip,
    private val clocks: SendClocks = SendClocks(),
    private val climb: HeaderClimb = HeaderClimb(),
) {
    /**
     * [atTip]: [app.aroundtheblock.wallet.core.sync.SyncTip]'s answer. [verified]: the highest block held and scanned.
     * [mark]: the wallet's verified mark, its header tip. [peerHeight]: what the handshaken peers report, 0 with none.
     */
    data class Tip(val atTip: Boolean, val verified: Long, val mark: Long = 0L, val peerHeight: Long = 0L, val manager: Long? = null) {
        companion object {
            /** [scanFrontier]: the lowest height the scan still needs; 0 is unknown. [manager]: the peer manager. */
            fun of(atTip: Boolean, headerHeight: Long, scanFrontier: Long, mark: Long, peers: Int, peerHeight: Long, manager: Long?) =
                Tip(atTip && scanFrontier > 0L, minOf(headerHeight, scanFrontier - 1L), mark, if (peers > 0) peerHeight else 0L, manager)
        }
    }

    /** [reported]: a server says it is confirmed. [headersLeft]: the headers the wallet still fetches, null for none. */
    data class Shown(
        val state: UnconfirmedSendState,
        val actions: List<UnconfirmedSendState.Action>,
        val reported: Boolean = false,
        val headersLeft: Long? = null,
    )

    /** The last look's answers, for [show]. */
    private data class Seen(
        val sends: Set<String> = emptySet(),
        val reported: Set<String> = emptySet(),
        val blocked: Set<String> = emptySet(),
        val catchingUp: String? = null,
    )

    private val looking = AtomicBoolean(false)
    @Volatile private var seen = Seen()
    private val _shown = MutableStateFlow<Map<String, Shown>>(emptyMap())

    /** Blocks an answer hid a send's "Try again" for that are not in the marks yet. */
    private val unsaved = HashMap<String, Long>()

    /** The sends to say something of, by txid. A send that is confirming as usual is not in it. */
    val shown: StateFlow<Map<String, Shown>> = _shown.asStateFlow()

    /** Reads the wallet and works the states out. Nothing while another look is under way; a list that cannot be read
     *  changes nothing. */
    fun look(nowMs: Long) {
        if (!looking.compareAndSet(false, true)) return
        try { lookNow(nowMs) } finally { looking.set(false) }
    }

    private fun lookNow(nowMs: Long) {
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()) ?: return
        fun held(txid: String) = runCatching { wallet.heldHeight(txid) }.getOrDefault(HeldTx.UNKNOWN)
        val sends = rows.filter { !it.confirmed && it.sent > 0L && held(it.txid) == 0L }.mapTo(LinkedHashSet()) { it.txid }
        // With no send there is no block to count, so the tip is not asked for.
        val now = if (sends.isEmpty()) null else runCatching(tip).getOrNull()
        // A wallet that sees no blocks is charged the time instead, or an answer would hide the button there for good.
        val blocks = clocks.look(nowMs, now?.atTip == true, now?.verified ?: 0L, sends) + clocks.takeStalledBlocks()
        if (now != null) climb.look(nowMs, now.mark, now.verified, now.peerHeight, now.atTip, now.manager)
        review(::held, now?.peerHeight ?: 0L, blocks)
        val view = marks.read()
        val back = runCatching(rolledBack).getOrNull()
        seen = Seen(
            sends = sends,
            reported = view.reported.filter { it.txid in sends && it.copy(hidden = it.hidden + (unsaved[it.txid] ?: 0L)).counts }.mapTo(HashSet()) { it.txid },
            blocked = sends.filterTo(HashSet()) { back == null || it in back || view.blocksRepublish(it) },
            // Only the send the gate names: a rescan leaves every send above its floor reading 0.
            catchingUp = (runCatching(gate).getOrNull() as? SendGate.State.Waiting)
                ?.takeIf { it.confirmations == 0 && held(it.txid) > 0L }?.txid,
        )
        show(nowMs)
    }

    /**
     * The kept answers: gone once the wallet has the height itself or certainly holds the send no longer; set aside
     * when it lies above what the peers report; and charged the [blocks] it hid "Try again" for. The charge is
     * written every [SAVE_EVERY] blocks, and when the time is up.
     */
    private fun review(held: (String) -> Long, peerHeight: Long, blocks: Long) {
        val all = marks.read().reported
        unsaved.keys.retainAll(all.mapTo(HashSet()) { it.txid })
        val over = all.filter { r -> held(r.txid).let { it > 0L || HeldTx.provenAbsent(it) } }
        if (over.isNotEmpty()) marks.dropReported(over.map { it.txid })
        for (r in all) {
            if (r in over || !r.counts) continue
            val more = (unsaved[r.txid] ?: 0L) + blocks
            val charged = r.copy(hidden = r.hidden + more, height = if (ReportedConfirmations.tooHigh(r.height, peerHeight)) 0L else r.height)
            val write = charged.height != r.height || more >= SAVE_EVERY || (more > 0L && !charged.counts)
            if (write && marks.putReported(charged)) unsaved.remove(r.txid) else unsaved[r.txid] = more
        }
    }

    /** Time passes ([SendClocks.tick]). */
    fun tick(nowMs: Long, appOpen: Boolean) {
        clocks.tick(nowMs, appOpen)
        if (appOpen) show(nowMs)
    }

    /** The user's rescan moved the mark back from [from], on the peer manager [manager]. */
    fun rescanStarted(from: Long, manager: Long?, nowMs: Long) {
        climb.rescanStarted(from, manager, nowMs)
        show(nowMs)
    }

    /** Headers are being fetched: no rescan may start. */
    fun fetchingHeaders(nowMs: Long): Boolean = climb.rescanning() || climb.left(nowMs) != null

    private fun show(nowMs: Long) {
        val s = seen
        val left = climb.left(nowMs)
        val states = LinkedHashMap<String, Shown>()
        for (txid in s.sends) {
            val reported = txid in s.reported
            val state = stateOf(reported, clocks.stalled(), clocks.overdue(txid)) ?: continue
            states[txid] = Shown(state, state.actions(txid !in s.blocked, reported, fetching = left != null), reported, left)
        }
        s.catchingUp?.let { states[it] = Shown(UnconfirmedSendState.CATCHING_UP, emptyList(), headersLeft = left) }
        _shown.value = states
    }

    companion object {
        private const val SAVE_EVERY = 5L

        /** The state of a valid send with no height; null while it is simply confirming. A wallet that sees no blocks
         *  says so first: it can check neither the send nor a server's answer about it. */
        fun stateOf(reported: Boolean, stalled: Boolean, overdue: Boolean): UnconfirmedSendState? = when {
            stalled -> UnconfirmedSendState.CANNOT_CHECK
            reported -> UnconfirmedSendState.REPORTED_CONFIRMED
            overdue -> UnconfirmedSendState.NOT_CONFIRMED
            else -> null
        }
    }
}

/**
 * TX-QUEUE PR 7 (design 6.2): the endpoint's "confirmed at height h" for a send the wallet holds without a height,
 * kept in the marks store whatever the core said about it. It is the answer of the confirmation check that runs
 * anyway; nothing is asked for it. It hides "Try again" (and the cancel of PR 8) for a limited time, and it never
 * becomes a height.
 */
object ReportedConfirmations {
    /** How far above the peers' height an answer may lie. */
    const val MAX_ABOVE_PEERS = 20L

    /**
     * How many blocks, verified at the tip, the endpoint's answers may hide "Try again" of ONE send for, over every
     * height they name and every restart: about 15 minutes. A stalled wallet verifies none; there, time with the app open counts instead. An answer that is true needs that long at most: the core
     * asks peers for the block again at each confirmation check, 5 to 10 minutes apart, so it is asked for at least
     * twice and has time to arrive. An answer that is false costs the user those 15 minutes once, and then counts no more.
     */
    const val MAX_HIDDEN_BLOCKS = 60L

    /** An answer that the peers' height does not bear out. With no height from a peer nothing is too high. */
    fun tooHigh(height: Long, peerHeight: Long): Boolean = peerHeight > 0L && height > peerHeight + MAX_ABOVE_PEERS

    /** Keeps [height] for [txid], a send of the wallet. False when it is not one to keep (with no peer to hold it
     *  against, none is), or did not land. */
    fun keep(
        marks: SendMarks,
        txid: String,
        height: Long,
        held: Long,
        peers: Int,
        peerHeight: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val unconfirmed = held == 0L || HeldTx.stateOf(held) == HeldTx.State.INVALID
        if (!unconfirmed || height <= 0L || height >= InFlightSend.TX_UNCONFIRMED) return false
        if (peers <= 0 || peerHeight <= 0L || tooHigh(height, peerHeight)) return false
        return marks.noteReported(txid, height, nowMs)
    }

    /** [keep] over the live wallet. */
    fun keep(marks: SendMarks, txid: String, height: Long): Boolean = try {
        keep(marks, txid, height, HeldTx.read(txid), NativeBridge.getHandshakedPeerCount(), NativeBridge.getEstimatedBlockHeight())
    } catch (e: Exception) {
        false
    } catch (e: LinkageError) {
        false
    }

    /** [CONFIRMED]: the wallet has the send in a block now, and nothing is to be said of the server. */
    enum class Check { ASKED, NOT_REACHED, NOT_ON_CHAIN, UNPROVABLE, NO_PEER, NO_ANSWER, CONFIRMED }

    /** [app.aroundtheblock.wallet.core.bridge.NativeBridge.recheckServerHeight]'s answers (bridge `send_answers.h`). */
    const val NOT_ASKED = -1
    const val REFUSED = 0
    const val RECHECKING = 1
    const val TAKEN = 2
    const val UNPROVABLE = 3

    /**
     * The user's "Check again": hands the kept height to the core once more ([recheck]), which asks the peers for that
     * block and proves the send in it, or does not, and says which it did. The same rule the confirmation check uses; no
     * server is asked. A block above the wallet's own tip ([verifiedMark]) is not asked for: the scan looks at it when
     * it gets there.
     */
    fun checkAgain(
        txid: String,
        reportedHeight: (String) -> Long?,
        peers: () -> Int,
        verifiedMark: () -> Long,
        recheck: (String, Long) -> Int,
        held: (String) -> Long = { HeldTx.UNKNOWN },
    ): Check {
        val height = reportedHeight(txid) ?: return Check.NO_ANSWER
        if (peers() <= 0) return Check.NO_PEER
        if (height > verifiedMark()) return Check.NOT_REACHED
        return when (recheck(txid, height)) {
            RECHECKING, TAKEN -> Check.ASKED
            // The core refuses a send that is no longer pending as well: one that confirmed since the tap, or left.
            REFUSED -> when (val now = runCatching { held(txid) }.getOrDefault(HeldTx.UNKNOWN)) {
                0L -> Check.NOT_ON_CHAIN
                else -> if (now > 0L) Check.CONFIRMED else Check.NO_ANSWER
            }
            UNPROVABLE -> Check.UNPROVABLE
            else -> Check.NO_ANSWER
        }
    }
}
