package app.aroundtheblock.wallet.core

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * TX-QUEUE (design 5.6, "When the save does not land"): the "rolled back" marks. A send whose save did not
 * land is taken back out of the wallet, and the user is told nothing was sent. "Did not land" does not prove
 * the file is unchanged, so its txid is marked here, with `commit()`, BEFORE it is taken back. While a mark
 * stands the send is never published: at each start the marked send is removed from the wallet before any
 * peer manager exists ([settleAtLoad]); and any checkpoint written while the wallet does not hold it deletes the
 * mark ([settle], called by [WalletTxPersister] on every checkpoint it writes).
 *
 * Kept in `dgb_sync_data` (key [KEY]): the wallet's saved transactions are cleared with that file, and with
 * them any copy of the marked send, so the marks go with them.
 */
class RolledBackSends(private val prefs: SharedPreferences) {

    constructor(context: Context, scope: WalletScope) :
        this(context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE))

    fun all(): Set<String> = prefs.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()

    /** Marks [txid], durably. False when the commit did not land: the caller must not say "nothing was sent". */
    fun add(txid: String): Boolean = !WipeGuard.wiping && prefs.edit().putStringSet(KEY, all() + txid).commit()

    /**
     * Deletes [txid]'s mark alone, durably: called under the save lock once a later send of the same txid has been
     * saved (the checkpoint or, above the limit, its in-flight record holds it) and before it is published. True
     * when, read back, no mark of [txid] stands.
     */
    fun clear(txid: String): Boolean = removeAll(setOf(txid)) && txid !in all()

    private fun removeAll(txids: Set<String>): Boolean {
        if (txids.isEmpty()) return true
        if (WipeGuard.wiping) return false
        val left = all() - txids
        return if (left.isEmpty()) prefs.edit().remove(KEY).commit() else prefs.edit().putStringSet(KEY, left).commit()
    }

    /** After a checkpoint was written: every marked send the wallet does not hold is certainly not on disk. */
    fun settle(holds: (String) -> Boolean) {
        val marks = all()
        if (marks.isEmpty()) return
        removeAll(marks.filterTo(mutableSetOf()) { !holdsSafely(holds, it) })
    }

    /**
     * At a start, after the wallet is built and before a peer manager exists: a marked send the wallet holds
     * is removed (from the wallet alone: no manager is paired yet), then a save must land before the marks go.
     * Returns true when the wallet holds no marked send afterwards; false keeps "history complete" off at
     * load (the refusing side: the wallet holds a send the user was told was not sent).
     */
    fun settleAtLoad(holds: (String) -> Boolean, remove: (String) -> Unit, save: () -> Boolean): Boolean {
        val marks = all()
        if (marks.isEmpty()) return true
        // Every marked txid, held or not by the reading: the removal is a no-op for a hash the wallet lacks.
        for (txid in marks) runCatching { remove(txid) }
        val stillHeld = marks.any { holdsSafely(holds, it) }
        if (!stillHeld && runCatching(save).getOrDefault(false)) settle(holds)
        return !stillHeld
    }

    private fun holdsSafely(holds: (String) -> Boolean, txid: String): Boolean =
        runCatching { holds(txid) }.getOrDefault(true)

    companion object {
        const val KEY = "rolled_back_sends"

        /**
         * Clears the whole `dgb_sync_data` file [syncPrefs] in one commit, for the callers that clear it with
         * the transaction checkpoint (`WalletManager.clearSyncData`, the crash-loop breaker). Those delete the
         * checkpoint FIRST and pass whether it is gone: the marks go with it only then. A checkpoint still on
         * disk may hold a marked send, so its marks are kept in the same commit. Marks that cannot be read
         * leave the file as it is (false): the refusing side.
         */
        fun clearSyncFile(syncPrefs: SharedPreferences, checkpointGone: Boolean): Boolean {
            val keep = if (checkpointGone) emptySet() else runCatching { RolledBackSends(syncPrefs).all() }.getOrNull() ?: return false
            val edit = syncPrefs.edit().clear()
            if (keep.isNotEmpty()) edit.putStringSet(KEY, keep.toMutableSet())
            return edit.commit()
        }
    }
}
