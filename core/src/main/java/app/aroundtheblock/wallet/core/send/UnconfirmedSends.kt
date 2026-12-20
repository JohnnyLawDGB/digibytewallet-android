package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.bridge.NativeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** TX-QUEUE PR 7 (design 6.2): what the wallet says of a send that needs the user's attention, and what it offers. */
enum class UnconfirmedSendState(private val offers: List<Action>) {
    /** At the tip, and [SendClocks.BLOCKS] blocks went by without it. */
    NOT_CONFIRMED(listOf(Action.TRY_AGAIN)),
    /** No new block at the tip for [SendClocks.STALL_MS] with the app open: it may have confirmed. */
    CANNOT_CHECK(listOf(Action.TRY_AGAIN, Action.RESCAN)),
    /** The endpoint gave it a height the wallet has not verified. Never "Try again", nor a cancel. */
    REPORTED_CONFIRMED(listOf(Action.RESCAN)),
    /** It has a height, and the verified tip stands below it (a rescan, or a start): it is in a block. */
    CATCHING_UP(emptyList());

    // PR 8 adds CANCEL here, to NOT_CONFIRMED and CANNOT_CHECK.
    enum class Action { TRY_AGAIN, RESCAN }

    /** [mayPublish] false: the send is marked, or the marks cannot be read, so a republish would be refused. */
    fun actions(mayPublish: Boolean): List<Action> = offers.filter { it != Action.TRY_AGAIN || mayPublish }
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
) {
    /** [atTip]: [app.aroundtheblock.wallet.core.sync.SyncTip]'s answer. [verified]: the highest block held and scanned. */
    data class Tip(val atTip: Boolean, val verified: Long) {
        companion object {
            /** [scanFrontier]: the lowest height the scan still needs; 0 is unknown. */
            fun of(atTip: Boolean, headerHeight: Long, scanFrontier: Long) =
                Tip(atTip && scanFrontier > 0L, minOf(headerHeight, scanFrontier - 1L))
        }
    }

    data class Shown(val state: UnconfirmedSendState, val actions: List<UnconfirmedSendState.Action>)

    /** The last look's answers, for [show]. */
    private data class Seen(
        val sends: Set<String> = emptySet(),
        val reported: Set<String> = emptySet(),
        val blocked: Set<String> = emptySet(),
        val catchingUp: String? = null,
    )

    @Volatile private var seen = Seen()
    private val _shown = MutableStateFlow<Map<String, Shown>>(emptyMap())

    /** The sends to say something of, by txid. A send that is confirming as usual is not in it. */
    val shown: StateFlow<Map<String, Shown>> = _shown.asStateFlow()

    /** Reads the wallet and works the states out. A list that cannot be read changes nothing. */
    fun look(nowMs: Long) {
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()) ?: return
        fun held(txid: String) = runCatching { wallet.heldHeight(txid) }.getOrDefault(HeldTx.UNKNOWN)
        val sends = rows.filter { !it.confirmed && it.sent > 0L && held(it.txid) == 0L }.mapTo(LinkedHashSet()) { it.txid }
        val view = marks.read()
        // With no send there is no block to count, so the tip is not asked for.
        val now = if (sends.isEmpty()) Tip(false, 0L) else runCatching(tip).getOrDefault(Tip(false, 0L))
        clocks.look(nowMs, now.atTip, now.verified, sends, view.reported.mapTo(HashSet(), ::reportKey))
        ReportedConfirmations.review(marks, view, ::held) { r -> now.atTip && now.verified >= r.height && clocks.overdue(reportKey(r)) }
        val after = marks.read()
        val back = runCatching(rolledBack).getOrNull()
        seen = Seen(
            sends = sends,
            reported = sends.filterTo(HashSet()) { after.reportedHeight(it) != null },
            blocked = sends.filterTo(HashSet()) { back == null || it in back || after.blocksRepublish(it) },
            // Only the send the gate names: a rescan leaves every send above its floor reading 0.
            catchingUp = (runCatching(gate).getOrNull() as? SendGate.State.Waiting)
                ?.takeIf { it.confirmations == 0 && held(it.txid) > 0L }?.txid,
        )
        show()
    }

    /** Time passes ([SendClocks.tick]). */
    fun tick(nowMs: Long, appOpen: Boolean) {
        clocks.tick(nowMs, appOpen)
        if (appOpen) show()
    }

    private fun show() {
        val s = seen
        val states = LinkedHashMap<String, Shown>()
        for (txid in s.sends) {
            val state = stateOf(txid in s.reported, clocks.stalled(), clocks.overdue(txid)) ?: continue
            states[txid] = Shown(state, state.actions(mayPublish = txid !in s.blocked))
        }
        s.catchingUp?.let { states[it] = Shown(UnconfirmedSendState.CATCHING_UP, UnconfirmedSendState.CATCHING_UP.actions(false)) }
        _shown.value = states
    }

    companion object {
        /** The state of a valid send with no height; null while it is simply confirming. The endpoint's answer stands
         *  whatever the clocks say, and a wallet that sees no blocks does not claim that the send is late. */
        fun stateOf(reported: Boolean, stalled: Boolean, overdue: Boolean): UnconfirmedSendState? = when {
            reported -> UnconfirmedSendState.REPORTED_CONFIRMED
            stalled -> UnconfirmedSendState.CANNOT_CHECK
            overdue -> UnconfirmedSendState.NOT_CONFIRMED
            else -> null
        }

        private fun reportKey(r: SendMarks.Reported) = "reported:${r.txid}:${r.height}"
    }
}

/**
 * TX-QUEUE PR 7 (design 6.2): the endpoint's "confirmed at height h" for a send the wallet holds without a height,
 * kept in the marks store whatever the core said about it. It is the answer of the confirmation check that runs
 * anyway; nothing is asked for it. It hides "Try again" (and the cancel of PR 8), and it never becomes a height.
 */
object ReportedConfirmations {
    /** How far above the peers' height an answer may lie and still be kept. */
    const val MAX_ABOVE_PEERS = 20L

    /** Keeps [height] for [txid], a send of the wallet. False when it is not one to keep, or did not land. */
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
        if (peers > 0 && height > peerHeight + MAX_ABOVE_PEERS) return false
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

    /**
     * Drops what is over: the wallet proved a height for the send, or holds it no longer. An answer the wallet's own
     * scan went past without finding the send ([refuted]) is set aside, so the same height is not kept again.
     */
    fun review(marks: SendMarks, view: SendMarks.View, held: (String) -> Long, refuted: (SendMarks.Reported) -> Boolean) {
        if (view.reported.isEmpty()) return
        val over = view.reported.filter { r -> held(r.txid).let { it > 0L || HeldTx.provenAbsent(it) } }
        if (over.isNotEmpty()) marks.dropReported(over.map { it.txid })
        view.reported.filter { it !in over && !it.refuted && refuted(it) }.forEach { marks.refuteReported(it) }
    }
}
