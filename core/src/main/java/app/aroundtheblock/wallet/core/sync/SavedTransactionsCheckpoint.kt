package app.aroundtheblock.wallet.core.sync

import android.content.SharedPreferences

/**
 * The transaction checkpoint as the app sees it: the blob BRWalletSerializeTransactions writes
 * (u32 LE record count, then the records), stored by [SavedTransactionsStore].
 *
 * TX-CKPT-CAP: the checkpoint is a cache of the wallet's history, and the CF scan resumes from a
 * frontier that assumes the cache restored. So the record count the blob DECLARES is compared with
 * what the reader loaded, at the restore, before the wallet is built from it; a load short of it
 * (the reader refused the blob, a record did not parse, the blob was cut short or unreadable) is
 * recorded under [KEY_SHORT_RESTORE], and the sync start then rebuilds from the birth floor instead
 * of resuming near the tip without the history the frontier assumes (SyncService's CF preflight,
 * which clears the record in the same commit as the rebuild).
 *
 * The record is taken at the restore and is sticky, rather than re-derived at the sync start: any
 * checkpoint written in between (a send's WalletTxPersister, for one) is written from the short
 * wallet, declares the short count, and would hide the shortfall.
 */
object SavedTransactionsCheckpoint {

    /** BR_SAVED_TRANSACTIONS_MAX_COUNT (core BRSavedTransactions.h): the one limit the native writer
     *  and readers share. A mirror, held to the header's value by SavedTransactionsCheckpointTest. */
    const val MAX_RECORDS = 100_000L

    /** In the network's `dgb_sync_data`: the count a short restore's checkpoint declared (-1 when
     *  unreadable). Present = the sync start must rebuild from the birth floor. */
    const val KEY_SHORT_RESTORE = "tx_checkpoint_short"

    /** [declaredCount] for a checkpoint whose header cannot be read (shorter than its 4-byte count). */
    const val UNREADABLE = -1L

    /** In `dgb_diag`: the writer refused the wallet's set (more records than [MAX_RECORDS]). Written
     *  when that state begins, not on every refused attempt; set false when a checkpoint lands again.
     *  The count and time of the last refusal stay as its record.
     *
     *  `dgb_diag` is one file per wallet, not per network, so each key is per network ([refusedKey]): the
     *  mainnet keys keep these names, testnet's carry [TESTNET_KEY_SUFFIX]. One shared key let a testnet
     *  checkpoint end a mainnet wallet's refusal (TX-QUEUE D7, PR 4 review 5). */
    const val KEY_DIAG_REFUSED = "tx_checkpoint_refused"
    const val KEY_DIAG_REFUSED_COUNT = "last_tx_checkpoint_refused_count"
    const val KEY_DIAG_REFUSED_AT_MS = "last_tx_checkpoint_refused_at_ms"

    /**
     * The record count the stored checkpoint [bytes] declares: null when there is no checkpoint,
     * [UNREADABLE] when it is too short to hold its count (an unreadable legacy copy loads as empty).
     */
    fun declaredCount(bytes: ByteArray?): Long? {
        if (bytes == null) return null
        if (bytes.size < 4) return UNREADABLE
        return (bytes[0].toLong() and 0xffL) or
            ((bytes[1].toLong() and 0xffL) shl 8) or
            ((bytes[2].toLong() and 0xffL) shl 16) or
            ((bytes[3].toLong() and 0xffL) shl 24)
    }

    /**
     * Whether a restore is missing records its checkpoint declared: the READER loaded fewer than
     * [declared] ([readerLoadedCount], what loadSerializedTransactions returned), and an unreadable
     * header counts as missing everything. Records the reader loaded and the wallet then declined
     * to keep (a repeated hash, an unsigned or out-of-range record) are not a shortfall: the writer
     * never emits those, so they are not history the frontier assumed. No checkpoint is not a
     * shortfall either: that case is the preflight's MISSING_TRANSACTION_CHECKPOINT.
     */
    fun isShort(declared: Long?, readerLoadedCount: Long): Boolean = when {
        declared == null -> false
        declared < 0L -> true
        else -> readerLoadedCount < declared
    }

    /**
     * Records a restore whose reader loaded [readerLoadedCount] records from the checkpoint [bytes]
     * (0 when the load threw). [checkpointedCount] is the record count the sync service last recorded
     * beside `transactions_checkpointed` ([SavedTransactionsStore.KEY_COUNT], 0 when the flag is not
     * set): with no checkpoint file at all, a count above 0 means the file was lost, and that restore
     * is short too. A short load is committed under [KEY_SHORT_RESTORE] and true returned; a complete
     * one changes nothing (an earlier record stays until the rebuild clears it).
     */
    fun recordRestore(
        syncPrefs: SharedPreferences,
        bytes: ByteArray?,
        readerLoadedCount: Long,
        checkpointedCount: Long = 0L,
    ): Boolean {
        val declared = if (bytes == null && checkpointedCount > 0L) checkpointedCount else declaredCount(bytes)
        if (!isShort(declared, readerLoadedCount)) return false
        syncPrefs.edit().putLong(KEY_SHORT_RESTORE, declared ?: UNREADABLE).commit()
        return true
    }

    /** The suffix of the testnet copies of the refusal keys in `dgb_diag`. */
    const val TESTNET_KEY_SUFFIX = "_testnet"

    /** [KEY_DIAG_REFUSED] for one network. */
    fun refusedKey(testnet: Boolean): String = KEY_DIAG_REFUSED + if (testnet) TESTNET_KEY_SUFFIX else ""
    private fun countKey(testnet: Boolean) = KEY_DIAG_REFUSED_COUNT + if (testnet) TESTNET_KEY_SUFFIX else ""
    private fun atKey(testnet: Boolean) = KEY_DIAG_REFUSED_AT_MS + if (testnet) TESTNET_KEY_SUFFIX else ""

    /**
     * Whether the writer's refusal is the current state on this network. Testnet with no key of its own
     * reads the unsuffixed key: a refusal an earlier build recorded there may have been testnet's (the
     * refusing side).
     */
    fun isRefused(diagPrefs: SharedPreferences, testnet: Boolean): Boolean {
        val key = refusedKey(testnet)
        if (testnet && !diagPrefs.contains(key)) return diagPrefs.getBoolean(KEY_DIAG_REFUSED, false)
        return diagPrefs.getBoolean(key, false)
    }

    /**
     * The writer refused a wallet of [count] records on this network. The breadcrumb is written once, when
     * the refusal begins (the flag was not set), not on every attempt. Returns whether it was written now.
     */
    fun noteWriterRefused(diagPrefs: SharedPreferences, count: Long, nowMs: Long, testnet: Boolean = false): Boolean {
        if (isRefused(diagPrefs, testnet)) {
            // A testnet refusal read from the unsuffixed key: give testnet its own, so the mainnet writer
            // landing cannot end it.
            if (testnet && !diagPrefs.contains(refusedKey(true))) diagPrefs.edit().putBoolean(refusedKey(true), true).commit()
            return false
        }
        return diagPrefs.edit()
            .putBoolean(refusedKey(testnet), true)
            .putLong(countKey(testnet), count)
            .putLong(atKey(testnet), nowMs)
            .commit()
    }

    /**
     * A checkpoint landed on this network: its refusal state, if any, is over (its count and time are kept).
     * The other network's is untouched. When mainnet's ends while testnet has no key of its own, the
     * unsuffixed state testnet was reading is copied to it first.
     */
    fun noteWriterAccepted(diagPrefs: SharedPreferences, testnet: Boolean = false) {
        if (!isRefused(diagPrefs, testnet)) return
        val e = diagPrefs.edit().putBoolean(refusedKey(testnet), false)
        if (!testnet && !diagPrefs.contains(refusedKey(true))) e.putBoolean(refusedKey(true), true)
        e.commit()
    }
}
