package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.sync.DurableFile
import app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint
import app.aroundtheblock.wallet.core.sync.SavedTransactionsStore
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import java.io.File

/**
 * TX-QUEUE D7 (design 5.6, "A wallet above the checkpoint limit", option A as corrected; 7.1, 7.2): the
 * in-flight record. The checkpoint writer refuses a wallet of more than 100,000 transaction records
 * (`REFUSED_OVER_LIMIT`): it writes nothing, and the last checkpoint, if any, stays. So for that wallet the
 * send order's "save" (step 4) is this small file instead: the signed bytes of its one send in flight, written
 * to a temporary file, synced, renamed. Only such a wallet ever has one.
 *
 * - **Saved** ([write]): the send order writes it, under the save lock, before the send is recorded and
 *   published. It replaces an earlier record only when [mayReplace] says that send no longer needs it (3
 *   confirmations, or placed and no longer held). The send gate's admission does NOT prove that: a send that
 *   spends no coin of the wallet (a legacy sweep, a recovery move into it) may start while the wallet's own
 *   send is still confirming, and overwriting that send's record would leave it on the network with no saved
 *   copy. Such a send is refused instead (the send order takes it back).
 * - **Taken back** ([delete]): when the record cannot be written the send is taken back; the "save again" is
 *   the deletion of this file, synced. It lands when the file is gone.
 * - **Loaded** ([appendLast]): at the next start, with a checkpoint that holds at least one record, the send is
 *   appended LAST to the records the wallet is built from, so it enters as a checkpoint record does (as the
 *   wallet's own, whether or not its coins and change address are known yet). Never first, and never into
 *   an empty or missing checkpoint: then it is "not placed" ([Placement.PENDING]) and is offered to the wallet
 *   by a plain registration as the scan moves forward and once more at the tip
 *   ([app.aroundtheblock.wallet.core.bridge.NativeBridge.placeInFlightSend]).
 * - **"History complete"** is not set while a record is not placed ([mayArmOverLimit]). At the tip a record
 *   the wallet still does not take as its own cannot be a send of this wallet's known coins: its file is
 *   deleted and the flag may go on.
 * - **Deleted** when its send has 3 confirmations, when the wallet no longer holds it (removed, or beaten in a
 *   block) once it was placed ([tend]), and wherever the saved transactions are cleared, with no exception:
 *   [SavedTransactionsStore.delete] and [SavedTransactionsStore.deleteAllNetworks] delete it with them, and
 *   removing a wallet erases it by the list ([WalletStores.WALLET_AND_NETWORK_FILES]).
 *
 * **A cancel's record** (PR 8, version 2) also names the sends it replaced ([Record.replaced]). At a load those are
 * left out of the checkpoint first, so the wallet is never built holding a send and its cancel ([withoutRecords]).
 * A record of an unknown version is not loaded and is deleted ([decode]): loading it can never stop a start.
 *
 * The rules are pure functions; the file and the native calls are handed in, so a JVM test sees every step.
 */
object InFlightSend {
    private const val FILE_BASE = "in_flight_send"
    private const val VERSION: Byte = 1
    private const val VERSION_CANCEL: Byte = 2

    /** The core's TX_UNCONFIRMED (INT32_MAX): the height of an unconfirmed record in a checkpoint. */
    const val TX_UNCONFIRMED: Long = Int.MAX_VALUE.toLong()

    /** BR_SEND_GATE_CONFIRMATIONS: a send with this many confirmations no longer needs its record. */
    const val CONFIRMATIONS: Long = 3L

    /** The one send in flight: its txid (display order), its signed bytes, and when it was signed (unix s).
     *  [replaced]: for a cancel, the send it cancels and the sends built on that one. */
    class Record(val txid: String, signedTx: ByteArray, val timestampSec: Long, val replaced: Set<String> = emptySet()) {
        private val bytes = signedTx.copyOf()
        fun signedTx(): ByteArray = bytes.copyOf()
    }

    /** Where the record stands in the wallet object built at this start. In memory only. */
    enum class Placement {
        /** No record. */
        NONE,
        /** The wallet holds the record's send as one of its own. */
        PLACED,
        /** A record the wallet does not hold yet: offered again as the scan moves forward. */
        PENDING,
    }

    /**
     * Where each wallet's record stands in the wallet object now loaded for it (PR 343 final review). Kept per
     * wallet ([WalletScope]) and only for one wallet object: [walletBuilt] forgets it whenever a wallet object is
     * built, and a wallet with no entry is asked again ([placement] reads the wallet). Until then this was one
     * process-wide value set only when a sync started: a wallet rebuilt in the same process without its record
     * (the record could not be appended) was still read as PLACED, the next tending pass found the send "no
     * longer held", and deleted the record of a send that was on the network.
     */
    private val placements = HashMap<WalletScope, Placement>()

    /**
     * The builds of a wallet object, per wallet: how many run now, and how many have started or ended. A build does
     * not hold the save lock, so a pass can read a placement of the object before it and the height of a send in
     * the object after it: "placed, and not held" would then delete a live record. Every pass takes a [buildMark]
     * before it reads anything, and acts only while [unchangedSince] it.
     */
    private class Builds(var running: Int = 0, var seq: Long = 0L)
    private val builds = HashMap<WalletScope, Builds>()

    /** Guards [placements] and [builds]. A leaf: nothing is called while it is held. */
    private val placementLock = Any()

    /** A wallet object is about to be built for [scope]: no pass acts on what it reads until [walletBuilt]. */
    fun walletBuilding(scope: WalletScope) = synchronized(placementLock) {
        builds.getOrPut(scope) { Builds() }.let { it.running++; it.seq++ }
        placements.remove(scope)
        Unit
    }

    /**
     * A wallet object was built for [scope] (create, restore from a phrase, load from disk): whatever was known of
     * its record's placement was true of the object before it. Called by `WalletManager` beside each native build.
     */
    fun walletBuilt(scope: WalletScope) = synchronized(placementLock) {
        builds.getOrPut(scope) { Builds() }.let { if (it.running > 0) it.running--; it.seq++ }
        placements.remove(scope)
        Unit
    }

    /** Names the wallet object [scope] has now; null while one is being built (ask again later). */
    internal fun buildMark(scope: WalletScope): Long? = synchronized(placementLock) {
        val b = builds[scope] ?: return 0L
        if (b.running > 0) null else b.seq
    }

    /** Whether no build of [scope] has started since [mark] was taken. */
    internal fun unchangedSince(scope: WalletScope, mark: Long): Boolean = buildMark(scope) == mark

    /** [scope]'s placement, read without touching the wallet: null when it is not known for the wallet object loaded now. */
    fun knownPlacement(scope: WalletScope): Placement? = synchronized(placementLock) { placements[scope] }

    /** The record was replaced: where the new one stands is asked of the wallet at the next pass. */
    internal fun forgetPlacement(scope: WalletScope) { synchronized(placementLock) { placements.remove(scope) } }

    internal fun setPlacement(scope: WalletScope, p: Placement) = synchronized(placementLock) { placements[scope] = p }

    /** Keeps [p], unless a wallet object was built since [mark]: then it says nothing of the one loaded now. */
    private fun setPlacementSince(scope: WalletScope, mark: Long, p: Placement) = synchronized(placementLock) {
        if (unchangedSince(scope, mark)) placements[scope] = p
    }

    /**
     * [scope]'s placement in the wallet object loaded now: the kept one, or, when none is kept for this object,
     * what the wallet says of [record] ([placementAtLoad]). Call with the save lock held.
     */
    internal fun placement(scope: WalletScope, record: Record?, native: Native): Placement =
        knownPlacement(scope) ?: placementAtLoad(record, native)

    fun file(ctx: Context, scope: WalletScope = ActiveWallet.scope(ctx)): File =
        File(ctx.filesDir, WalletStores.fileName(FILE_BASE, scope))

    private fun tmpFile(ctx: Context, scope: WalletScope): File =
        File(ctx.filesDir, WalletStores.fileName(FILE_BASE, scope) + ".tmp")

    private val ioLock = Any()

    // ── the format: [version 1][txid, 64 ASCII hex][u32 LE timestamp][u32 LE length][signed bytes] ──
    // ── a cancel's:  [version 2][the same][replaced txids, 64 ASCII hex each, at least one] ──

    fun encode(r: Record): ByteArray {
        val tx = r.signedTx()
        val txid = r.txid.toByteArray(Charsets.US_ASCII)
        require(txid.size == 64) { "a txid is 64 hex characters" }
        val out = ByteArray(1 + 64 + 4 + 4 + tx.size + 64 * r.replaced.size)
        out[0] = if (r.replaced.isEmpty()) VERSION else VERSION_CANCEL
        r.replaced.forEachIndexed { i, id ->
            require(isTxid(id)) { "a txid is 64 hex characters" }
            id.toByteArray(Charsets.US_ASCII).copyInto(out, 73 + tx.size + 64 * i)
        }
        txid.copyInto(out, 1)
        putU32(out, 65, r.timestampSec)
        putU32(out, 69, tx.size.toLong())
        tx.copyInto(out, 73)
        return out
    }

    /** The record [b] holds, or null when it is not one whole record of a known version. */
    fun decode(b: ByteArray): Record? {
        if (b.size < 73 || (b[0] != VERSION && b[0] != VERSION_CANCEL)) return null
        val txid = String(b, 1, 64, Charsets.US_ASCII)
        if (!isTxid(txid)) return null
        val len = u32(b, 69)
        val rest = (b.size - 73).toLong() - len
        if (len <= 0L || (if (b[0] == VERSION) rest != 0L else rest < 64L || rest % 64L != 0L)) return null
        val end = 73 + len.toInt()
        val replaced = (end until b.size step 64).map { String(b, it, 64, Charsets.US_ASCII) }
        if (!replaced.all(::isTxid)) return null
        return Record(txid, b.copyOfRange(73, end), u32(b, 65), replaced.toSet())
    }

    private fun isTxid(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

    // ── the file ──

    /** Writes [r] durably (tmp, fsync, rename, directory fsync). True only when the file now holds it. */
    fun write(ctx: Context, r: Record, scope: WalletScope = ActiveWallet.scope(ctx)): Boolean = synchronized(ioLock) {
        runCatching { DurableFile.write(file(ctx, scope), tmpFile(ctx, scope), encode(r)) }.getOrDefault(false)
    }

    /** [load] could not read the file (an I/O error, not a bad record): whether a record is there is unknown. */
    class UnreadableRecord(cause: Throwable?) : java.io.IOException("the in-flight record could not be read", cause)

    /**
     * The stored record, or null when there is none. A file that was read whole and is not one whole record is
     * deleted (it can only be a write that never landed, or a newer build's record), so loading it can never stop
     * a start. A file that cannot be read is NOT such a file: it may hold the record of a send in flight, so it is
     * kept and [UnreadableRecord] is thrown. Every caller reads that as "unknown", the refusing side: no
     * replacement ([mayReplace] is never asked), nothing placed or deleted, "history complete" stays off.
     */
    fun load(ctx: Context, scope: WalletScope = ActiveWallet.scope(ctx)): Record? = synchronized(ioLock) {
        val f = file(ctx, scope)
        val present = try { f.exists() } catch (e: Exception) { throw UnreadableRecord(e) }
        if (!present) return null
        val bytes = try { f.readBytes() } catch (e: Exception) { throw UnreadableRecord(e) }
        val r = runCatching { decode(bytes) }.getOrNull()
        if (r == null) runCatching { DurableFile.delete(f, tmpFile(ctx, scope)) }
        r
    }

    /**
     * Deletes the record only while it still holds [txid]'s send. True when no record of [txid] is left: deleted
     * here, or already gone. False when the file now holds another send (written after the caller read it), or
     * cannot be read: that record stays.
     */
    fun deleteIf(ctx: Context, txid: String, scope: WalletScope = ActiveWallet.scope(ctx)): Boolean = synchronized(ioLock) {
        val stored = try { load(ctx, scope) } catch (e: UnreadableRecord) { return false }
        if (stored == null) return delete(ctx, scope)
        if (stored.txid != txid) return false
        delete(ctx, scope)
    }

    /** Deletes the record, tmp first. True when, read back, neither file is left. */
    fun delete(ctx: Context, scope: WalletScope = ActiveWallet.scope(ctx)): Boolean = synchronized(ioLock) {
        runCatching { DurableFile.delete(file(ctx, scope), tmpFile(ctx, scope)) }
        !runCatching { file(ctx, scope).exists() || tmpFile(ctx, scope).exists() }.getOrDefault(true)
    }

    // ── the load: appended last, never first ──

    /**
     * [checkpoint] with [r] appended as its LAST record (unconfirmed, at its own timestamp), or null when the
     * record must not be appended: the checkpoint is missing, declares no record, is not whole, or is already
     * at the record limit (one more and the reader would refuse the whole blob). Null means "not placed": the
     * wallet is built from the checkpoint alone.
     */
    fun appendLast(checkpoint: ByteArray?, r: Record): ByteArray? {
        if (checkpoint == null) return null
        val count = SavedTransactionsCheckpoint.declaredCount(checkpoint) ?: return null
        if (count < 1L || count >= SavedTransactionsCheckpoint.MAX_RECORDS) return null
        if (!SavedTransactionsStore.isComplete(checkpoint)) return null
        val tx = r.signedTx()
        val out = ByteArray(checkpoint.size + 12 + tx.size)
        checkpoint.copyInto(out)
        putU32(out, 0, count + 1L)
        var pos = checkpoint.size
        putU32(out, pos, tx.size.toLong()); pos += 4
        putU32(out, pos, TX_UNCONFIRMED); pos += 4
        putU32(out, pos, r.timestampSec); pos += 4
        tx.copyInto(out, pos)
        return out
    }

    /** [checkpoint] without the records of [txids]; null when it is not whole or a record's txid cannot be worked out. */
    fun withoutRecords(checkpoint: ByteArray, txids: Set<String>, txidOf: (ByteArray) -> String?): ByteArray? {
        if (!SavedTransactionsStore.isComplete(checkpoint)) return null
        val count = SavedTransactionsCheckpoint.declaredCount(checkpoint) ?: return null
        val out = java.io.ByteArrayOutputStream(checkpoint.size)
        out.write(checkpoint, 0, 4)
        var kept = 0L
        var pos = 4
        for (i in 0 until count) {
            if (pos + 12 > checkpoint.size) return null
            val end = pos + 12L + u32(checkpoint, pos)
            if (end > checkpoint.size) return null
            val id = runCatching { txidOf(checkpoint.copyOfRange(pos + 12, end.toInt())) }.getOrNull() ?: return null
            if (id !in txids) { out.write(checkpoint, pos, end.toInt() - pos); kept++ }
            pos = end.toInt()
        }
        return out.toByteArray().also { putU32(it, 0, kept) }
    }

    /** What [loadWith] did at a start. */
    enum class Loaded { NO_RECORD, ROLLED_BACK_DELETED, APPENDED, NOT_PLACED, UNDONE, IN_CHECKPOINT, CANCEL_LOST }

    /** The height of each record of [checkpoint], by txid; null when it is not whole or a record cannot be named. */
    internal fun recordHeights(checkpoint: ByteArray, txidOf: (ByteArray) -> String?): Map<String, Long>? {
        if (!SavedTransactionsStore.isComplete(checkpoint)) return null
        val count = SavedTransactionsCheckpoint.declaredCount(checkpoint) ?: return null
        val out = HashMap<String, Long>()
        var pos = 4
        for (i in 0 until count) {
            if (pos + 12 > checkpoint.size) return null
            val end = pos + 12L + u32(checkpoint, pos)
            if (end > checkpoint.size) return null
            val id = runCatching { txidOf(checkpoint.copyOfRange(pos + 12, end.toInt())) }.getOrNull() ?: return null
            out[id] = u32(checkpoint, pos + 4)
            pos = end.toInt()
        }
        return out
    }

    /**
     * At a start, after the checkpoint [checkpoint] loaded [loaded] records ([load] is the native load, which
     * replaces the pending one), and before the wallet is built from them:
     *  - a record whose send was taken back ([rolledBack], design 5.6) is deleted ([deleteRecord]), never loaded;
     *  - with a checkpoint that loaded whole and [appendLast] allows it, the checkpoint with the record appended
     *    last is loaded instead; a load that does not take exactly one record more is undone (the checkpoint
     *    alone is loaded again) and the record stays, not placed;
     *  - otherwise the record is not placed yet: the wallet is built without it.
     * A cancel's record: the sends it replaced are left out first ([txidOf] names each record of the checkpoint). When
     * that cannot be done the record is not placed; the cancel's mark still keeps the send from being published. A
     * cancel's record whose cancel the checkpoint already holds is not added again ([Loaded.IN_CHECKPOINT]): the save
     * that wrote that checkpoint deletes the record next, and a death between the two leaves both. A replaced send the
     * checkpoint holds with a height (not [TX_UNCONFIRMED]) means the cancel lost (#358 review P1): the payment, or a
     * send built on it (which confirms only after it), is in a block. Nothing is left out and nothing is added: the
     * checkpoint as loaded is the wallet, and the record is deleted ([Loaded.CANCEL_LOST]).
     */
    fun loadWith(
        checkpoint: ByteArray,
        loaded: Int,
        record: Record?,
        rolledBack: Set<String>,
        load: (ByteArray) -> Int,
        deleteRecord: () -> Unit,
        txidOf: (ByteArray) -> String? = { null },
    ): Loaded {
        if (record == null) return Loaded.NO_RECORD
        if (record.txid in rolledBack) { runCatching(deleteRecord); return Loaded.ROLLED_BACK_DELETED }
        if (SavedTransactionsCheckpoint.declaredCount(checkpoint) != loaded.toLong()) return Loaded.NOT_PLACED
        if (record.replaced.isNotEmpty()) {
            val heights = recordHeights(checkpoint, txidOf) ?: return Loaded.NOT_PLACED
            // The cancel lost: a replaced send is in a block. The checkpoint stands as loaded; never drop a confirmed send.
            if (record.replaced.any { id -> heights[id].let { it != null && it != TX_UNCONFIRMED } }) {
                runCatching(deleteRecord)
                return Loaded.CANCEL_LOST
            }
        }
        // Every replaced send the checkpoint holds is unconfirmed here: those are left out.
        val base = if (record.replaced.isEmpty()) checkpoint else withoutRecords(checkpoint, record.replaced, txidOf) ?: return Loaded.NOT_PLACED
        // A cancel's record whose cancel the checkpoint already holds (a death between the save that wrote it and the
        // record's deletion, #358 Codex P2): the checkpoint, without what the cancel replaced, is the wallet.
        if (record.replaced.isNotEmpty() && recordHeights(base, txidOf)?.containsKey(record.txid) == true) {
            if (base.contentEquals(checkpoint)) return Loaded.IN_CHECKPOINT
            if (load(base).toLong() == SavedTransactionsCheckpoint.declaredCount(base)) return Loaded.IN_CHECKPOINT
            load(checkpoint)
            return Loaded.UNDONE
        }
        val withSend = appendLast(base, record) ?: return Loaded.NOT_PLACED
        if (load(withSend).toLong() == SavedTransactionsCheckpoint.declaredCount(withSend)) return Loaded.APPENDED
        load(checkpoint)
        return Loaded.UNDONE
    }

    // ── while the wallet runs ──

    /** The native calls [tend] makes; a JVM test substitutes a fake. */
    interface Native {
        /** [app.aroundtheblock.wallet.core.bridge.NativeBridge.heldTransactionHeight]: the height of a send held as
         *  the wallet's own and valid (0: none), or one of [HeldTx]'s three answers below zero. */
        fun heldHeight(txid: String): Long
        /** [app.aroundtheblock.wallet.core.bridge.NativeBridge.placeInFlightSend]: 0 placed, 1 not yet, -1 nothing done. */
        fun place(signedTx: ByteArray, timestampSec: Long): Int
        /** The send gate's verified mark ([app.aroundtheblock.wallet.core.bridge.NativeBridge.getSendGateVerifiedMark]):
         *  the height the gate counts its [CONFIRMATIONS] against. 0: none. */
        fun verifiedMark(): Long

        object Bridge : Native {
            override fun verifiedMark(): Long =
                app.aroundtheblock.wallet.core.bridge.NativeBridge.getSendGateVerifiedMark()
            override fun heldHeight(txid: String): Long =
                app.aroundtheblock.wallet.core.bridge.NativeBridge.heldTransactionHeight(txid)
            override fun place(signedTx: ByteArray, timestampSec: Long): Int =
                app.aroundtheblock.wallet.core.bridge.NativeBridge.placeInFlightSend(signedTx, timestampSec)
        }
    }

    /**
     * After the wallet is built at a start (before any peer manager): where the stored record stands. A record
     * the wallet holds as one of its own, valid or not ([HeldTx.heldAsOwn]), is [Placement.PLACED]; one it does
     * not, or a wallet that cannot be asked, [Placement.PENDING] (offered again, never deleted before the tip).
     */
    fun placementAtLoad(record: Record?, native: Native): Placement = when {
        record == null -> Placement.NONE
        HeldTx.heldAsOwn(runCatching { native.heldHeight(record.txid) }.getOrDefault(HeldTx.UNKNOWN)) -> Placement.PLACED
        else -> Placement.PENDING
    }

    /** What [tend] did. */
    enum class Tended { NOTHING, PLACED, STILL_PENDING, DELETED_CONFIRMED, DELETED_GONE, DELETED_UNPLACED_AT_TIP, DELETED_ROLLED_BACK }

    /**
     * Each poll of the sync loop (and once more at the tip, [atTip] true):
     *  - a record not placed is offered again; at the tip, one the wallet still does not take as its own is
     *    deleted (design 5.6 rule 4: it cannot be a send of this wallet's known coins). Only when the wallet
     *    answers that it does not hold it ([HeldTx.NOT_HELD]): an offer nothing could be done with, because no
     *    wallet is loaded or the call threw, is not the wallet's refusal;
     *  - a placed record is deleted once its send has [CONFIRMATIONS] by the gate's verified mark (not the
     *    header tip), or once the wallet certainly no longer holds it ([HeldTx.NOT_HELD]: removed, or beaten in a
     *    block and dropped). A send held as INVALID now is still the wallet's and can still confirm (the sweep
     *    waits for that verdict to hold before it removes one), and a height that cannot be read says nothing:
     *    on either the record stays (PR 343 final review).
     *  - a record whose send was taken back ([rolledBack], design 5.6: the user was told nothing was sent) is
     *    never placed: it is deleted, as [loadWith] does at a start.
     * [noteMissing] (PR 5, design 5.6 rule 4): the record of a send the wallet does not take at the tip is marked
     * "missing" first, so the user is told before the next send; when that does not land the file stays.
     * [delete] is the file's deletion; it answers whether the file is gone. A record whose deletion did not land
     * keeps its placement (asked again at the next poll).
     */
    fun tend(
        record: Record?,
        current: Placement,
        atTip: Boolean,
        native: Native,
        rolledBack: Set<String> = emptySet(),
        noteMissing: (txid: String) -> Boolean = { true },
        delete: () -> Boolean,
    ): Pair<Placement, Tended> {
        if (record == null) return Placement.NONE to Tended.NOTHING
        if (record.txid in rolledBack) {
            if (runCatching(delete).getOrDefault(false)) return Placement.NONE to Tended.DELETED_ROLLED_BACK
            return (if (current == Placement.PLACED) Placement.PLACED else Placement.PENDING) to Tended.NOTHING
        }
        when (current) {
            Placement.NONE, Placement.PENDING -> {
                val placed = runCatching { native.place(record.signedTx(), record.timestampSec) }.getOrDefault(-1) == 0
                if (placed) return Placement.PLACED to Tended.PLACED
                val refused = atTip &&
                    HeldTx.provenAbsent(runCatching { native.heldHeight(record.txid) }.getOrDefault(HeldTx.UNKNOWN))
                if (refused && runCatching { noteMissing(record.txid) }.getOrDefault(false) && runCatching(delete).getOrDefault(false)) return Placement.NONE to Tended.DELETED_UNPLACED_AT_TIP
                return Placement.PENDING to Tended.STILL_PENDING
            }
            Placement.PLACED -> {
                val h = runCatching { native.heldHeight(record.txid) }.getOrDefault(HeldTx.UNKNOWN)
                val mark = runCatching { native.verifiedMark() }.getOrDefault(0L)
                val gone = HeldTx.provenAbsent(h)
                val confirmed = confirmedAtMark(h, mark)
                if (!gone && !confirmed) return Placement.PLACED to Tended.NOTHING
                if (!runCatching(delete).getOrDefault(false)) return Placement.PLACED to Tended.NOTHING
                return Placement.NONE to (if (gone) Tended.DELETED_GONE else Tended.DELETED_CONFIRMED)
            }
        }
    }

    /**
     * Whether the in-flight record may now hold [txid] in place of [stored]: no record, the same send, or a
     * record [tend] would delete (placed, and its send has [CONFIRMATIONS] or is no longer held). Anything
     * else (a send still confirming, one held as invalid now, a record not yet placed, a height that cannot be
     * read) is refused.
     */
    fun mayReplace(stored: Record?, txid: String, current: Placement, native: Native): Boolean {
        if (stored == null || stored.txid == txid) return true
        if (current != Placement.PLACED) return false
        val h = runCatching { native.heldHeight(stored.txid) }.getOrNull() ?: return false
        if (HeldTx.provenAbsent(h)) return true
        // Held as invalid, or unknown: the stored send may still need its record (confirmedAtMark refuses h <= 0).
        return confirmedAtMark(h, runCatching { native.verifiedMark() }.getOrDefault(0L))
    }

    /**
     * PR 8: whether the record may hold a cancel that replaces [replaced]: asked before the cancel is made, because a
     * cancel that cannot be saved cannot be taken back. Yes for a record of one of them, which leaves the wallet.
     */
    fun mayReplaceWithCancel(stored: Record?, replaced: Set<String>, current: Placement, native: Native): Boolean =
        stored == null || stored.txid in replaced || mayReplace(stored, "", current, native)

    /**
     * Whether a send at height [h] has [CONFIRMATIONS] by the send gate's verified [mark] (PR 343 final review):
     * the height the gate counts against, not the header tip. Headers past the mark are not verified, so a record
     * deleted on them would leave a send the gate still waits on with no saved copy. No mark (0): not confirmed.
     */
    internal fun confirmedAtMark(h: Long, mark: Long): Boolean = h > 0L && mark > 0L && mark - h + 1L >= CONFIRMATIONS

    /** "History complete" may go on for a wallet above the limit only when no record is waiting to be placed. */
    fun mayArmOverLimit(current: Placement): Boolean = current != Placement.PENDING

    /**
     * [tend], wired: reads the file, keeps the wallet's placement ([placements]). Never throws.
     *
     * The whole pass (the read, the decision, the deletion and the placement) runs under the wallet's save lock,
     * the lock the send order holds while it asks [mayReplace] and writes a new record. Without it the pass could
     * read send A, the order could replace A by B, and the pass would then delete B's record and set [placement]
     * over B's: B on the network with nothing on disk. The deletion is also by txid ([deleteIf]): a record that is
     * no longer the one read is never deleted. An unreadable record ([UnreadableRecord]) does nothing this poll.
     * Nor does a pass during a wallet build, and one a build overtakes deletes and keeps nothing ([Builds]).
     */
    fun tend(ctx: Context, atTip: Boolean, scope: WalletScope = ActiveWallet.scope(ctx), native: Native = Native.Bridge): Tended =
        runCatching {
            app.aroundtheblock.wallet.core.WalletTxPersister.withSaveLock(scope) {
                val mark = buildMark(scope) ?: return@withSaveLock Tended.NOTHING
                val record = load(ctx, scope)
                // The marks are read every time; unreadable, nothing is placed this poll (the refusing side).
                val rolledBack = if (record == null) emptySet() else
                    runCatching { app.aroundtheblock.wallet.core.RolledBackSends(ctx, scope).all() }.getOrNull()
                        ?: return@withSaveLock Tended.NOTHING
                val noteMissing: (String) -> Boolean = { txid ->
                    unchangedSince(scope, mark) && app.aroundtheblock.wallet.core.OutgoingTxStore(ctx, scope).markMissing(txid)
                }
                val (next, did) = tend(record, placement(scope, record, native), atTip, native, rolledBack, noteMissing) {
                    record != null && unchangedSince(scope, mark) && deleteIf(ctx, record.txid, scope)
                }
                setPlacementSince(scope, mark, next)
                if (did != Tended.NOTHING && did != Tended.STILL_PENDING) log("in-flight record: $did")
                did
            }
        }.getOrDefault(Tended.NOTHING)

    /** At a start, after the wallet is built: [placementAtLoad], kept for this wallet. Under the save lock, as [tend]. */
    fun noteLoaded(ctx: Context, scope: WalletScope = ActiveWallet.scope(ctx), native: Native = Native.Bridge): Placement =
        app.aroundtheblock.wallet.core.WalletTxPersister.withSaveLock(scope) {
            val mark = buildMark(scope)
            runCatching { placementAtLoad(load(ctx, scope), native) }.getOrDefault(Placement.PENDING).also {
                if (mark != null) setPlacementSince(scope, mark, it)
                if (it != Placement.NONE) log("in-flight record at load: $it")
            }
        }

    /**
     * PR 5: the sends the sweep looks at: the store's ([recorded]), and the in-flight record's own, settled or not.
     * A record keeps "history complete" off, so its send must not fall out of the sweep: one settled as confirmed,
     * then put back by a reorg and beaten, was looked at by nobody and the gate stayed closed.
     */
    fun sweepLooksAt(recorded: Collection<String>, inFlight: Result<Record?>): Set<String> =
        recorded.toSet() + listOfNotNull(inFlight.getOrNull()?.txid)

    /**
     * The stranded-send sweep's question (design 5.6, review 3 of PR 4): must [txid] wait although the wallet does
     * not hold it? Yes while it is the send of the in-flight record (the tending pass places it; the sweep then
     * publishes it), while its intent of this process waits ([intentWaits]), and for EVERY send while the record
     * cannot be read ([inFlight] failed): an unreadable record may name any of them, and a send settled or given up
     * on absence could be the one in flight. A check that throws waits as well.
     */
    fun sweepWaits(inFlight: Result<Record?>, txid: String, intentWaits: (String) -> Boolean): Boolean =
        inFlight.isFailure || inFlight.getOrNull()?.txid == txid || runCatching { intentWaits(txid) }.getOrDefault(true)

    private fun log(msg: String) { runCatching { android.util.Log.i("InFlightSend", msg) } }

    private fun putU32(b: ByteArray, at: Int, v: Long) {
        b[at] = (v and 0xff).toByte(); b[at + 1] = ((v shr 8) and 0xff).toByte()
        b[at + 2] = ((v shr 16) and 0xff).toByte(); b[at + 3] = ((v shr 24) and 0xff).toByte()
    }

    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xff) or ((b[at + 1].toLong() and 0xff) shl 8) or
            ((b[at + 2].toLong() and 0xff) shl 16) or ((b[at + 3].toLong() and 0xff) shl 24)
}
