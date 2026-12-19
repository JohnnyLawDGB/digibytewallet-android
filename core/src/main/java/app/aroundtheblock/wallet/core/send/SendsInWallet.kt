package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.bridge.NativeBridge

/**
 * The wallet's own unconfirmed sends, as [SendRemoval] and the rebuild's note step read them. An interface, so a
 * JVM test stands in for the bridge.
 */
interface WalletSends {
    /** The wallet's transaction list (`txHash|amount|fee|blockHeight|timestamp|sent|received` lines, the newest
     *  100; every unconfirmed one stands at the newest end), or null when the wallet cannot give it. Empty: none. */
    fun details(): String?

    /** [txid]'s inputs, `prevTxid|vout`; null when they cannot be read. */
    fun inputs(txid: String): List<String>?

    /** [HeldTx]'s answer for [txid]. */
    fun heldHeight(txid: String): Long

    fun digiDollar(txid: String): Boolean
    fun asset(txid: String): Boolean

    /** Removes [txid] and everything the wallet built on it. False when nothing was removed. */
    fun remove(txid: String): Boolean

    object Bridge : WalletSends {
        override fun details(): String? {
            if (!NativeBridge.isWalletLoaded()) return null
            val text = NativeBridge.getTransactionDetails()
            // Blank is "no transactions" only when the count says so as well.
            return if (text.isBlank() && NativeBridge.getTransactionCount() != 0) null else text
        }
        override fun inputs(txid: String): List<String>? = NativeBridge.getTransactionInputsForHash(txid)?.toList()
        override fun heldHeight(txid: String): Long = NativeBridge.heldTransactionHeight(txid)
        override fun digiDollar(txid: String): Boolean = NativeBridge.digiDollarTxType(txid) != 0
        override fun asset(txid: String): Boolean =
            NativeBridge.getSerializedTransactionForHash(txid)?.let { NativeBridge.isAssetTransaction(it) } ?: false
        override fun remove(txid: String): Boolean = NativeBridge.removeTransaction(txid)
    }

    /** One row of [details]. [confirmed]: it has a height. */
    data class Row(val txid: String, val fee: Long, val confirmed: Boolean, val sent: Long, val received: Long)

    companion object {
        /** The rows of [details]; null when the list, or a row of it, cannot be read. */
        fun rows(details: String?): List<Row>? {
            if (details == null) return null
            val rows = ArrayList<Row>()
            for (line in details.lineSequence()) {
                if (line.isBlank()) continue
                val p = line.trim().split('|')
                if (p.size < 7 || p[0].length != 64) return null
                val height = p[3].toLongOrNull() ?: return null
                rows += Row(
                    txid = p[0],
                    fee = p[2].toLongOrNull() ?: -1L,   // UINT64_MAX: the wallet does not know it
                    confirmed = height > 0L && height < InFlightSend.TX_UNCONFIRMED,
                    sent = p[5].toLongOrNull() ?: return null,
                    received = p[6].toLongOrNull() ?: return null,
                )
            }
            return rows
        }
    }
}

/**
 * TX-QUEUE PR 5 (design 6.5): removing a send from the wallet, the one way. Removal gives the coins back in this
 * wallet; it does not stop the send, which can still confirm. So what the user must be told later is written down
 * first ([SendMarks.Kind.REMOVED]), for the send and for every send of the wallet that goes with it. Not written:
 * nothing is removed. One exception: a send beaten by a transaction that is in a block can never confirm, and
 * nothing is marked.
 *
 * A send that was taken back before it was ever published is not this ([SendOrder], the "rolled back" marks).
 */
object SendRemoval {

    /** [txid] and every unconfirmed transaction of [rows] built on it, at any depth: what the wallet drops with it. */
    fun goesWith(txid: String, rows: List<WalletSends.Row>, inputs: (String) -> List<String>?): Set<String> {
        val gone = linkedSetOf(txid)
        val parents = rows.filter { !it.confirmed && it.txid != txid }.associate { r ->
            r.txid to inputs(r.txid).orEmpty().map { it.substringBefore('|') }
        }
        do {
            val more = parents.filter { (child, from) -> child !in gone && from.any { it in gone } }.keys
        } while (gone.addAll(more))
        return gone
    }

    /** Whether a transaction the wallet holds at a height spends a coin [txid] spends. Anything that cannot be read: no. */
    fun beatenInABlock(txid: String, rows: List<WalletSends.Row>, inputs: (String) -> List<String>?): Boolean {
        val mine = inputs(txid)?.toSet()?.takeIf { it.isNotEmpty() } ?: return false
        return rows.any { it.confirmed && it.txid != txid && inputs(it.txid).orEmpty().any { i -> i in mine } }
    }

    /** What is known of [txid] for its mark: the app's record first, else the wallet's own row. */
    fun describe(
        kind: SendMarks.Kind,
        txid: String,
        record: OutgoingTxStore.Record?,
        row: WalletSends.Row?,
        wallet: WalletSends,
        nowMs: Long,
    ): SendMarks.Mark {
        val asset = runCatching { wallet.asset(txid) }.getOrDefault(false)
        val dollar = record?.isDigiDollar == true || runCatching { wallet.digiDollar(txid) }.getOrDefault(false)
        val what = when {
            dollar -> SendMarks.What.DIGIDOLLAR
            asset -> SendMarks.What.ASSET
            record != null || row != null -> SendMarks.What.DGB
            else -> SendMarks.What.UNKNOWN
        }
        val amount = when {
            what != SendMarks.What.DGB -> 0L
            record != null -> record.sentSats
            row != null && row.fee >= 0L -> (row.sent - row.received - row.fee).coerceAtLeast(0L)
            else -> 0L
        }
        return SendMarks.Mark(kind, txid, what, amount, record?.toAddress.orEmpty(), nowMs)
    }

    /**
     * Marks, then removes [txid]. The txids that went, or null when nothing was removed: the marks did not land, or
     * the wallet kept the send (the marks are then taken back). Runs under the wallet's save lock ([saver]), and
     * ends with the in-flight record of a removed send deleted ([dropInFlight]), or the next start would put the
     * send back. The records of what went are the caller's to drop.
     */
    fun remove(
        txid: String,
        wallet: WalletSends,
        marks: SendMarks,
        recordOf: (String) -> OutgoingTxStore.Record?,
        saver: SendOrder.Saver,
        dropInFlight: (String) -> Unit,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String>? = saver.withSaveLock {
        val inputs: (String) -> List<String>? = { runCatching { wallet.inputs(it) }.getOrNull() }
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()).orEmpty()
        val going = goesWith(txid, rows, inputs)
        val byTxid = rows.associateBy { it.txid }
        val written = if (beatenInABlock(txid, rows, inputs)) emptyList() else
            going.filter { it == txid || (byTxid[it]?.sent ?: 0L) > 0L }
                .map { describe(SendMarks.Kind.REMOVED, it, recordOf(it), byTxid[it], wallet, nowMs) }
        if (!marks.add(written)) return@withSaveLock null
        if (!runCatching { wallet.remove(txid) }.getOrDefault(false)) {
            marks.drop(SendMarks.Kind.REMOVED, written.map { it.txid })
            return@withSaveLock null
        }
        going.forEach { runCatching { dropInFlight(it) } }
        // Saved at once, so the mark and the wallet's saved set do not disagree for longer than this lock is held.
        runCatching { saver.save() }
        going
    }

    /** [remove], wired for [scope]. */
    fun remove(
        context: android.content.Context,
        scope: app.aroundtheblock.wallet.core.wallets.WalletScope,
        txid: String,
        wallet: WalletSends = WalletSends.Bridge,
    ): Set<String>? {
        val store = OutgoingTxStore(context, scope)
        return remove(
            txid = txid,
            wallet = wallet,
            marks = SendMarks(context, scope),
            recordOf = store::lookup,
            saver = SendOrder.Saver.Of(WalletTxPersister(context, scope = scope)),
            dropInFlight = { InFlightSend.deleteIf(context, it, scope) },
        )
    }
}

/**
 * TX-QUEUE PR 5 (design 6.6): the rebuild from chain drops every unconfirmed send of the wallet and the app's
 * records of them, which is the only evidence of a payment that may still confirm. So, before anything is cleared,
 * each is noted ([SendMarks.Kind.NOTE]).
 */
object SendsInFlightNote {

    /**
     * The sends to note: every send of the wallet with no height that is not beaten in a block, and every record
     * the sweep still looks after or marked missing ([unsettled]). Not one the user was told was never sent
     * ([rolledBack]), nor one already marked removed. Null when the wallet's list cannot be read: the rebuild
     * must not go on.
     */
    fun of(
        wallet: WalletSends,
        unsettled: Collection<String>,
        recordOf: (String) -> OutgoingTxStore.Record?,
        rolledBack: Set<String>,
        removed: Set<String>,
        nowMs: Long,
    ): List<SendMarks.Mark>? {
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()) ?: return null
        val inputs: (String) -> List<String>? = { runCatching { wallet.inputs(it) }.getOrNull() }
        val byTxid = rows.associateBy { it.txid }
        val inFlight = rows.filter { !it.confirmed && it.sent > 0L && !beaten(it.txid, rows, inputs) }.map { it.txid }
        return (inFlight + unsettled.sorted().filterNot { beaten(it, rows, inputs) }).distinct()
            .filterNot { it in rolledBack || it in removed }
            .map { SendRemoval.describe(SendMarks.Kind.NOTE, it, recordOf(it), byTxid[it], wallet, nowMs) }
    }

    private fun beaten(txid: String, rows: List<WalletSends.Row>, inputs: (String) -> List<String>?) =
        SendRemoval.beatenInABlock(txid, rows, inputs)

    /** [of] written to [scope]'s marks in one commit. False (read or write): the rebuild stops, nothing is cleared. */
    fun write(
        context: android.content.Context,
        scope: app.aroundtheblock.wallet.core.wallets.WalletScope,
        wallet: WalletSends,
        nowMs: Long,
    ): Boolean = try {
        val store = OutgoingTxStore(context, scope)
        val marks = SendMarks(context, scope)
        val view = marks.read()
        val notes = of(
            wallet = wallet,
            unsettled = store.pendingTxids() + store.missingTxids(),
            recordOf = store::lookup,
            rolledBack = app.aroundtheblock.wallet.core.RolledBackSends(context, scope).all(),
            removed = view.of(SendMarks.Kind.REMOVED).mapTo(HashSet()) { it.txid },
            nowMs = nowMs,
        )
        notes != null && marks.add(notes)
    } catch (e: Exception) {
        false
    } catch (e: LinkageError) {
        false
    }
}
