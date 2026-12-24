package app.aroundtheblock.wallet.core

import android.content.Context
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.InFlightSend
import app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint
import app.aroundtheblock.wallet.core.sync.SavedTransactionsStore
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * The one writer of the wallet's transaction checkpoint ([SavedTransactionsStore]): every path that
 * saves the C wallet's transaction set — a broadcast, the sync service's checkpoint gate, the
 * background catch-up — goes through [persistCheckpoint], so the epoch snapshot, the atomic file
 * write and the over-limit breadcrumb are one copy.
 *
 * The post-broadcast path ([persist]) still matters on its own: without a synchronous write a user
 * who sends and force-stops at once loses the tx from persistent state, and after restart the C
 * wallet rebuilds from the stale snapshot and the tx vanishes from the UI (publishTransaction in
 * `jni_transaction.c` registers the tx synchronously, so the set read here includes it).
 */
class WalletTxPersister(
    private val context: Context,
    private val source: Source = Source.Native,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val scope: WalletScope = ActiveWallet.scope(context),
) {

    /** The native set. An interface so the host JVM tests can stand in for the JNI library. */
    interface Source {
        fun transactionCount(): Long
        /** The checkpoint blob, or null: no transactions, a failed allocation, or above the limit. */
        fun serialized(): ByteArray?

        /** Whether the wallet has [txid], or may have it ([app.aroundtheblock.wallet.core.send.HeldTx.mayHold]):
         *  false only when it certainly holds no record of it as its own. A send held as invalid, and a source
         *  that cannot tell, answer true: a "rolled back" mark is then kept, the refusing side ([RolledBackSends]). */
        fun holds(txid: String): Boolean = true

        object Native : Source {
            override fun transactionCount(): Long = NativeBridge.getTransactionCount().toLong()
            override fun serialized(): ByteArray? = NativeBridge.getSerializedTransactions()
            override fun holds(txid: String): Boolean =
                app.aroundtheblock.wallet.core.send.HeldTx.mayHold(NativeBridge.heldTransactionHeight(txid))
        }
    }

    /**
     * TX-QUEUE (design 5.6): the save lock. One per wallet; every write of the checkpoint holds it for its
     * length, and [app.aroundtheblock.wallet.core.send.SendOrder] holds it from before a send is registered
     * until it knows whether that send's save landed, so no other writer can put the wallet's set on disk in
     * between. Reentrant: the holder's own [persistCheckpoint] takes it again.
     *
     * Never waited for inside a call the native code makes into Kotlin: every writer runs on a coroutine or a
     * worker of its own (the sync service posts its checkpoint, the receive path launches its detection).
     */
    fun <T> withSaveLock(block: () -> T): T = withSaveLock(scope, block)

    enum class Result(val landed: Boolean) {
        /** The checkpoint file now holds the wallet's set. */
        WRITTEN(true),
        /** The wallet holds no transactions: nothing to write, and nothing is lost. */
        EMPTY(true),
        /** TX-CKPT-CAP: more records than the shared limit; the writer emits nothing. The previous
         *  checkpoint stays, and the caller must not advance the scan ledger or `has_synced`. */
        REFUSED_OVER_LIMIT(false),
        /** The serializer or the file write failed, or a reset ran in between. */
        FAILED(false),
        /** [persistCheckpoint]'s abort check said stop (a wipe stood the caller down). */
        ABORTED(false),
    }

    /** The record count of the checkpoint the last [persistCheckpoint] wrote (0 for EMPTY, -1 before
     *  any landed): what the sync service records beside `transactions_checkpointed`. */
    @Volatile var lastDeclaredCount: Long = -1L
        private set

    /**
     * Serialize the wallet's set and write it through to disk, synchronously. [shouldAbort] is asked
     * after the native read and before the write, so a wipe in between leaves the wiped store as it is.
     */
    fun persistCheckpoint(shouldAbort: () -> Boolean = { false }): Result = withSaveLock {
        // Nothing is written once a wipe has begun, whoever asks.
        val wipe = WipeGuard.stopSince()
        val stop = { wipe() || shouldAbort() }
        if (stop()) Result.ABORTED else writeCheckpoint(stop).also { if (it == Result.WRITTEN) settleRolledBack() }
    }

    /**
     * A checkpoint was written: a "rolled back" send the wallet no longer holds is certainly not on disk
     * (design 5.6). Not on [Result.EMPTY], which writes nothing and so proves nothing about the file.
     */
    private fun settleRolledBack() {
        runCatching { RolledBackSends(context, scope).settle { source.holds(it) } }
    }

    private fun writeCheckpoint(shouldAbort: () -> Boolean): Result {
        val epoch = SavedTransactionsStore.currentEpoch()
        val count = runCatching { source.transactionCount() }.getOrDefault(-1L)
        if (count == 0L) { lastDeclaredCount = 0L; return Result.EMPTY }
        val data = runCatching { source.serialized() }.getOrNull()
        if (data == null) {
            if (count > SavedTransactionsCheckpoint.MAX_RECORDS) {
                val first = runCatching {
                    SavedTransactionsCheckpoint.noteWriterRefused(diagPrefs(), count, nowMs(), scope.testnet)
                }.getOrDefault(false)
                if (first) runCatching {
                    android.util.Log.w(
                        "WalletTxPersister",
                        "TX-CKPT-CAP: $count transactions is above the checkpoint limit " +
                            "${SavedTransactionsCheckpoint.MAX_RECORDS}; the last checkpoint stays and each launch rescans",
                    )
                }
                return Result.REFUSED_OVER_LIMIT
            }
            return Result.FAILED
        }
        if (shouldAbort()) return Result.ABORTED
        if (!SavedTransactionsStore.write(context, data, epoch, scope)) return Result.FAILED
        lastDeclaredCount = SavedTransactionsCheckpoint.declaredCount(data) ?: 0L
        runCatching { SavedTransactionsCheckpoint.noteWriterAccepted(diagPrefs(), scope.testnet) }
        return Result.WRITTEN
    }

    /** [persistCheckpoint] for the post-broadcast callers: true when a checkpoint file was written. */
    fun persist(): Boolean = persistCheckpoint() == Result.WRITTEN

    /**
     * TX-QUEUE D7: writes the in-flight record of a wallet above the checkpoint limit ([InFlightSend]), the save of
     * its one send in flight. Called by the send order with the save lock held. True only when it landed. Where
     * the new record stands is asked of the wallet at the next pass, not assumed: a wallet built since the send
     * was registered may not hold it.
     */
    fun saveInFlight(txid: String, signedTx: ByteArray, replaced: Set<String> = emptySet()): Boolean = withSaveLock {
        val r = runCatching {
            InFlightSend.Record(txid, signedTx, nowMs() / 1000L, replaced)
        }.getOrNull() ?: return@withSaveLock false
        if (WipeGuard.wiping) return@withSaveLock false
        InFlightSend.write(context, r, scope).also { InFlightSend.forgetPlacement(scope) }
    }

    /** TX-QUEUE D7: deletes the in-flight record. True when, read back, no file is left. */
    fun clearInFlight(): Boolean = withSaveLock {
        InFlightSend.delete(context, scope).also { if (it) InFlightSend.setPlacement(scope, InFlightSend.Placement.NONE) }
    }

    /** PR 8: the txid of the in-flight record, null when there is none ([InFlightSend.UnreadableRecord] when unreadable). */
    fun inFlightTxid(): String? = withSaveLock { InFlightSend.load(context, scope)?.txid }

    /** PR 8: deletes the in-flight record only while it holds [txid] ([InFlightSend.deleteIf]). */
    fun clearInFlightOf(txid: String): Boolean = withSaveLock {
        InFlightSend.deleteIf(context, txid, scope).also { if (it) InFlightSend.setPlacement(scope, InFlightSend.Placement.NONE) }
    }

    /**
     * TX-QUEUE D7: whether the in-flight record may now hold [txid] ([InFlightSend.mayReplace]): not while it
     * holds another send of this wallet that is still confirming or not yet placed.
     */
    fun inFlightMayReplace(txid: String): Boolean = withSaveLock {
        runCatching { inFlightMayReplace(txid, InFlightSend.Native.Bridge) }.getOrDefault(false)
    }

    /** PR 8: whether the in-flight record may hold a cancel of [replaced] ([InFlightSend.mayReplaceWithCancel]). */
    fun inFlightMayHoldCancel(replaced: Set<String>, native: InFlightSend.Native = InFlightSend.Native.Bridge): Boolean = withSaveLock {
        runCatching {
            val mark = InFlightSend.buildMark(scope) ?: return@runCatching false
            val stored = InFlightSend.load(context, scope)
            InFlightSend.mayReplaceWithCancel(stored, replaced, InFlightSend.placement(scope, stored, native), native) &&
                InFlightSend.unchangedSince(scope, mark)
        }.getOrDefault(false)
    }

    /** [inFlightMayReplace] over [native] (a JVM test substitutes a fake): the stored record, and this wallet's
     *  placement in the wallet object loaded now. Called with the save lock held. */
    internal fun inFlightMayReplace(txid: String, native: InFlightSend.Native): Boolean {
        val mark = InFlightSend.buildMark(scope) ?: return false
        val stored = InFlightSend.load(context, scope)
        return InFlightSend.mayReplace(stored, txid, InFlightSend.placement(scope, stored, native), native) &&
            InFlightSend.unchangedSince(scope, mark)   // a wallet built meanwhile: the two reads may be of two wallets
    }

    /** TX-QUEUE (design 5.6): the send about to be saved and published, for the stranded-send sweep. */
    fun noteSendIntent(txid: String): Boolean = runCatching { OutgoingTxStore(context, scope).noteIntent(txid) }.getOrDefault(false)

    /** TX-QUEUE (design 5.6): a send taken back is never published by the sweep. */
    fun dropSendIntent(txid: String): Boolean = runCatching { OutgoingTxStore(context, scope).dropIntent(txid) }.getOrDefault(false)

    /** This wallet's send marks (design 7.1, PR 5). */
    fun sendMarks(): app.aroundtheblock.wallet.core.send.SendMarks =
        app.aroundtheblock.wallet.core.send.SendMarks(context, scope)

    /** This wallet's waiting send (design 5.3, PR 6). */
    fun waitingSend(): app.aroundtheblock.wallet.core.send.WaitingSendStore =
        app.aroundtheblock.wallet.core.send.WaitingSendStore(context, scope)

    /** This wallet's "rolled back" marks (design 5.6). */
    fun rolledBackSends(): RolledBackSends = RolledBackSends(context, scope)

    companion object {
        private val saveLocks = java.util.concurrent.ConcurrentHashMap<WalletScope, java.util.concurrent.locks.ReentrantLock>()

        /**
         * A wipe has begun ([WipeGuard.begin]): waits for whoever holds a save lock now, at most [boundMs] in all.
         * A later holder finds the wipe running and writes nothing. False when the bound passed first; the wipe
         * goes on either way.
         */
        fun drainForWipe(boundMs: Long): Boolean {
            val until = System.nanoTime() + boundMs * 1_000_000L
            return saveLocks.values.toList().map { lock ->
                val free = runCatching {
                    lock.tryLock((until - System.nanoTime()).coerceAtLeast(0L), java.util.concurrent.TimeUnit.NANOSECONDS)
                }.getOrDefault(false)
                if (free) lock.unlock()
                free
            }.all { it }
        }

        /** [scope]'s save lock, for a holder that is not a writer of the checkpoint (the in-flight record's tending
         *  pass, [InFlightSend.tend]). The same lock as the instance's [withSaveLock]. */
        fun <T> withSaveLock(scope: WalletScope, block: () -> T): T {
            val lock = saveLocks[scope]
                ?: java.util.concurrent.locks.ReentrantLock().let { saveLocks.putIfAbsent(scope, it) ?: it }
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun diagPrefs() = context.getSharedPreferences(WalletStores.prefsName("dgb_diag", scope), Context.MODE_PRIVATE)
}
