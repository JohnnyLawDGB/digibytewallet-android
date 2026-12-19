package app.aroundtheblock.wallet.core

import android.content.Context
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * Records transactions that the user broadcast locally: the stranded-send sweep
 * publishes them again until they confirm, and the activity list names a send's
 * recipient from [Record.toAddress]. The list's amount, fee and date are the shared
 * core's (BRTxRows.h, core/TransactionRows), never this record's.
 *
 * Stored as a flat SharedPreferences map: each broadcast writes up to six
 * keys per txid: `<txid>.sent`, `<txid>.fee`, `<txid>.to`, `<txid>.self`, `<txid>.dd`, `<txid>.testnet`.
 * Lookups return null when the txid isn't ours.
 */
class OutgoingTxStore(context: Context, private val scope: WalletScope = ActiveWallet.scope(context)) {

    private val prefs = context.getSharedPreferences(WalletStores.prefsName(PREFS_NAME, scope), Context.MODE_PRIVATE)

    /** @param isSelfTransfer true when [toAddress] is an address THIS wallet
     *  owns (e.g. a legacy-funds sweep into our own receive address). Such a tx
     *  increases the balance, and the core's row reads it as a receive. Genuine
     *  external sends store false. */
    data class Record(
        val sentSats: Long,
        val feeSats: Long,
        val toAddress: String,
        val isSelfTransfer: Boolean = false,
        /** A DigiDollar send: recorded so the stranded-send sweep publishes it again until it confirms.
         *  Its row says what it did from the transaction itself, never from this record. */
        val isDigiDollar: Boolean = false,
    )

    fun record(
        txid: String,
        sentSats: Long,
        feeSats: Long,
        toAddress: String,
        isSelfTransfer: Boolean = false,
        isDigiDollar: Boolean = false,
    ) {
        prefs.edit()
            .putLong("$txid.sent", sentSats)
            .putLong("$txid.fee", feeSats)
            .putString("$txid.to", toAddress)
            .putBoolean("$txid.self", isSelfTransfer)
            .putBoolean("$txid.dd", isDigiDollar)
            .putBoolean("$txid$TESTNET", scope.testnet)
            .remove("$txid$MISSING")
            .commit()   // TX-QUEUE (design 5.6, step 5): durable before the send is published
    }

    /**
     * TX-QUEUE (design 5.6, the death table): a send the order is about to save and publish. Written with
     * `commit()` under the save lock, after the send is registered and BEFORE its save, so a process death
     * anywhere between the save and the publish (or the caller's own [record]) leaves a send the stranded-send
     * sweep still looks after: the sweep republishes it from the wallet's own copy (it never publishes a send
     * the wallet does not hold). An intent of this process waits for the wallet ([intentWaits]); one an earlier
     * process left, whose send the restarted wallet does not hold (its save never landed), is given up. Not a record:
     * the activity list never sees it. False when the commit did not land.
     */
    fun noteIntent(txid: String): Boolean = prefs.edit()
        .putLong("$txid$INTENT", PROCESS_SESSION)
        .putBoolean("$txid$TESTNET", scope.testnet)
        // A send made again (the same bytes) is looked after again, whatever was decided about the earlier one.
        .remove("$txid.settled").remove("$txid$MISSING")
        .commit()

    /** The order took the send back: no sweep may publish it. True when the commit landed. */
    fun dropIntent(txid: String): Boolean = prefs.edit().remove("$txid$INTENT").commit()

    /**
     * TX-QUEUE (design 5.6, review 3): whether the sweep must keep [txid]'s intent while the wallet does not list
     * the send, rather than settle it (which removes an intent with no record whole) or give it up. True for an
     * intent with no record noted by THIS process: its send may still come to be held. A take-back that could not
     * prove the disk free of the send keeps the intent for the next start, which finds the send held if the disk
     * has it; and the send order's own send is held before its record is written. An intent an earlier process
     * left, which the wallet built at this start does not hold, is given up as before (its save never landed).
     */
    fun intentWaits(txid: String): Boolean =
        !prefs.contains("$txid.sent") && (prefs.all["$txid$INTENT"] as? Long) == PROCESS_SESSION

    fun lookup(txid: String): Record? {
        val sent = prefs.getLong("$txid.sent", -1L)
        if (sent < 0L) return null
        return Record(
            sentSats = sent,
            feeSats = prefs.getLong("$txid.fee", 0L),
            toAddress = prefs.getString("$txid.to", "") ?: "",
            isSelfTransfer = prefs.getBoolean("$txid.self", false),
            isDigiDollar = prefs.getBoolean("$txid.dd", false),
        )
    }

    /** All recorded send txids, settled or not. */
    fun allTxids(): Set<String> = recordedTxidsOf(prefs.all.keys)

    /** The recorded sends the stranded-send sweep still looks after: every recorded txid
     *  not yet [markSettled]. The sweep re-fluffs any of these the wallet still sees as
     *  unconfirmed — a Dandelion stem killed mid-embargo (process death before the fluff
     *  timer fires) otherwise strands the tx forever. */
    fun pendingTxids(): Set<String> = prefs.all.let { held -> pendingTxidsOf(held.keys).filterTo(HashSet()) { onThisNetwork(held, it) } }

    /**
     * TX-QUEUE PR 5 (design 6.7): the sends marked missing: the wallet's history is complete and does not have
     * them. Out of the sweep's working set (nothing to publish), but not settled: each may still confirm, and the
     * user is told before the next send ([app.aroundtheblock.wallet.core.send.SendNotices]).
     */
    fun missingTxids(): Set<String> = prefs.all.let { held ->
        held.keys.filter { it.endsWith(MISSING) }.mapTo(HashSet()) { it.removeSuffix(MISSING) }
            .filterTo(HashSet()) { onThisNetwork(held, it) }
    }

    /** Marks [txid] missing, durably. A settled one is no longer settled: the wallet does not have it after all. */
    fun markMissing(txid: String): Boolean =
        prefs.edit().putBoolean("$txid$MISSING", true).putBoolean("$txid$TESTNET", scope.testnet).remove("$txid.settled").commit()

    /** The legacy wallet keeps one file for both networks: a send of the other network is not this session's to
     *  look for. One recorded before PR 5 names no network: its payee says it when that is a testnet address. */
    private fun onThisNetwork(held: Map<String, *>, txid: String): Boolean {
        val testnet = held["$txid$TESTNET"] as? Boolean
            ?: (held["$txid.to"] as? String).orEmpty().let { it.startsWith("dgbt1") || it.startsWith("TD") }
        return testnet == scope.testnet
    }

    /** Settle a recorded send for the sweep: the wallet holds it at a confirmed height (or has
     *  aged it out of its recent-transaction window, which only a confirmed tx does), or the
     *  sweep has given up on it. The record itself stays — the activity list still reads it
     *  through [lookup] to name the send's recipient — but [pendingTxids] no
     *  longer lists it, so the sweep never re-publishes it again. */
    fun markSettled(txid: String) {
        // An intent with no record (design 5.6) has nothing for the activity list to keep: it goes whole.
        if (!prefs.contains("$txid.sent")) { remove(txid); return }
        prefs.edit().putBoolean("$txid.settled", true).remove("$txid$INTENT").remove("$txid$MISSING").apply()
    }

    fun isSettled(txid: String): Boolean = prefs.getBoolean("$txid.settled", false)

    /** How many times the sweep has re-published (or tried to) a send, and when it last did. */
    data class SweepAttempts(val count: Int, val lastMs: Long) {
        companion object { val NONE = SweepAttempts(0, 0L) }
    }

    fun sweepAttempts(txid: String): SweepAttempts =
        SweepAttempts(prefs.getInt("$txid.sweeps", 0), prefs.getLong("$txid.sweptAt", 0L))

    fun noteSweepAttempt(txid: String, nowMs: Long) {
        prefs.edit()
            .putInt("$txid.sweeps", prefs.getInt("$txid.sweeps", 0) + 1)
            .putLong("$txid.sweptAt", nowMs)
            .apply()
    }

    /** Forget every recorded send. Used by the full chain rebuild, which discards the
     *  local transaction cache entirely and re-derives it from on-chain data.
     *  commit() (synchronous): the rebuild kills the process right after, so an async
     *  apply() could be dropped before it flushes.
     *  Only this network's: the rebuild discards and notes this network's history, and the other network's
     *  records are the only evidence of its sends. */
    fun clearAll() {
        val held = HashMap<String, Any?>(prefs.all)
        val edit = prefs.edit()
        for (key in held.keys) if (onThisNetwork(held, key.substringBefore('.'))) edit.remove(key)
        edit.commit()
    }

    /** Another wallet takes this one's place: every record goes, of both networks. True when none is left. */
    fun clearEveryNetwork(): Boolean = prefs.all.isEmpty() || prefs.edit().clear().commit()

    /** Forget a recorded send (all of its keys). Used after a phantom double-spend
     *  is dropped so it isn't re-checked on the next launch. */
    fun remove(txid: String) {
        prefs.edit()
            .remove("$txid.sent")
            .remove("$txid.fee")
            .remove("$txid.to")
            .remove("$txid.self")
            .remove("$txid.dd")
            .remove("$txid.settled")
            .remove("$txid.sweeps")
            .remove("$txid.sweptAt")
            .remove("$txid$INTENT")
            .remove("$txid$MISSING")
            .remove("$txid$TESTNET")
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "dgb_outgoing_tx"
        private const val INTENT = ".intent"
        private const val MISSING = ".missing"
        private const val TESTNET = ".testnet"

        /** This process: an intent is written with it ([noteIntent]), so [intentWaits] can tell an intent of this
         *  process from one an earlier process left. A wallet switch restarts the process. */
        val PROCESS_SESSION: Long = System.currentTimeMillis() xor System.nanoTime()

        /** The txids recorded among the store's keys: one `<txid>.sent` key per record. Pure. */
        fun recordedTxidsOf(keys: Collection<String>): Set<String> =
            keys.mapNotNullTo(HashSet()) { key ->
                if (key.endsWith(".sent")) key.removeSuffix(".sent") else null
            }

        /** The txids the sweep still has to look after: recorded or about to be published ([noteIntent]), and
         *  neither settled nor marked missing. Pure. */
        fun pendingTxidsOf(keys: Collection<String>): Set<String> {
            val settled = keys.mapNotNullTo(HashSet()) { key ->
                if (key.endsWith(".settled")) key.removeSuffix(".settled") else null
            }
            val intents = keys.mapNotNullTo(HashSet()) { key ->
                if (key.endsWith(INTENT)) key.removeSuffix(INTENT) else null
            }
            val missing = keys.mapNotNullTo(HashSet()) { key ->
                if (key.endsWith(MISSING)) key.removeSuffix(MISSING) else null
            }
            return (recordedTxidsOf(keys) + intents).filterNotTo(HashSet()) { it in settled || it in missing }
        }
    }
}
