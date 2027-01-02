package app.aroundtheblock.wallet.core

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * Records transactions that the user broadcast locally: the stranded-send sweep
 * publishes them again until they confirm, and the activity list names a send's
 * recipient from [Record.toAddress]. The list's amount, fee and date are the shared
 * core's (BRTxRows.h, core/TransactionRows), never this record's.
 *
 * Stored as a flat SharedPreferences map: each broadcast writes up to seven
 * keys per txid: `<txid>.sent`, `<txid>.fee`, `<txid>.to`, `<txid>.self`, `<txid>.dd`, `<txid>.asset`, `<txid>.testnet`.
 * Lookups return null when the txid isn't ours.
 */
class OutgoingTxStore(private val context: Context, private val scope: WalletScope = ActiveWallet.scope(context)) {

    /**
     * Whether these are known to be another wallet's: the file names an owner ([owner]) and it is not the identity
     * of the wallet stored here now. Such records are given to no reader, and the next write starts the file anew.
     * They are left when an erase did not land, or the process died between a restore's record and its clear.
     */
    private fun anothers(): Boolean {
        val named = owner() ?: return false
        val mine = identity() ?: return false
        return named != mine && !judged(named, mine)
    }

    /** This unlock decided that records named [owner] are the wallet's whose identity is [mine] ([judgedMine]). */
    private fun judged(owner: String, mine: String): Boolean = synchronized(verdicts) { verdicts[prefs] } == Verdict(owner, mine)

    /** A name that only an unlock can read (a v1, or a seed record's), and none has: whose these are is not known. */
    private fun undecided(): Boolean {
        val named = owner() ?: return false
        if (!named.startsWith(OWNER_V1) && !named.startsWith(OWNER_RECORD)) return false
        return identity()?.let { judged(named, it) } != true
    }

    /**
     * An unlock decided that these are the wallet's whose identity is [identity]. They name it from now on; when
     * that does not land, this process remembers the verdict, so they are read, and the next write names it.
     */
    fun judgedMine(identity: String) {
        if (nameOwner(identity)) return
        owner()?.let { named -> synchronized(verdicts) { verdicts[prefs] = Verdict(named, identity) } }
    }

    private fun identity(): String? =
        runCatching { app.aroundtheblock.wallet.core.send.SendMarks.recordIdentity(context, scope) }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** Every entry, or none when the file is another wallet's. */
    private fun entries(): Map<String, *> = if (anothers()) emptyMap<String, Any?>() else prefs.all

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
        /** A DigiAsset transfer: [sentSats] is the DGB marker that carries it, not what the user sent. */
        val isAsset: Boolean = false,
    )

    /**
     * One edit, under the wallet's save lock, and none once a wipe has begun: a step under way must not write a
     * wiped store back ([WipeGuard]). Nor while whose the file is has not been decided ([undecided]): it may be this
     * wallet's only evidence, or another's. A send whose intent is refused here is taken back and never published.
     * False when nothing was written or the commit did not land.
     */
    private fun write(durable: Boolean = true, edit: (android.content.SharedPreferences.Editor) -> Unit): Boolean =
        WalletTxPersister.withSaveLock(scope) {
            if (WipeGuard.wiping || undecided()) false
            else {
                val e = prefs.edit()
                if (anothers()) e.clear()
                identity()?.let { e.putString(OWNER, it) }
                edit(e)
                if (durable) e.commit() else { e.apply(); true }
            }
        }

    fun record(
        txid: String,
        sentSats: Long,
        feeSats: Long,
        toAddress: String,
        isSelfTransfer: Boolean = false,
        isDigiDollar: Boolean = false,
        isAsset: Boolean = false,
        /** Already settled ([markSettled]), in the same commit: a send that is certainly never going to be in this
         *  wallet's history (a recovery to an outside address). Written after it, a process death in between would
         *  leave a record the sweep marks a missing payment. */
        settled: Boolean = false,
    ) {
        // TX-QUEUE (design 5.6, step 5): committed, so it is durable before the send is published
        write { it
            .putLong("$txid.sent", sentSats)
            .putLong("$txid.fee", feeSats)
            .putString("$txid.to", toAddress)
            .putBoolean("$txid.self", isSelfTransfer)
            .putBoolean("$txid.dd", isDigiDollar)
            .putBoolean("$txid$ASSET", isAsset)
            .putBoolean("$txid$TESTNET", scope.testnet)
            .removeMissing(txid)
            .remove("$txid$WAS_MISSING")
            .apply { if (settled) putBoolean("$txid.settled", true).remove("$txid$INTENT") }
        }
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
    fun noteIntent(txid: String): Boolean = write { e ->
        // An earlier send of the same bytes that has no record, missing or left by another process: when this one is
        // taken back, that evidence comes back with it ([dropIntent]).
        val earlier = prefs.all["$txid$INTENT"] as? Long
        val unrecorded = !prefs.contains("$txid.sent") && earlier != null && earlier != PROCESS_SESSION
        if (unrecorded || isMissing(txid)) e.putBoolean("$txid$WAS_MISSING", true)
        e.putLong("$txid$INTENT", PROCESS_SESSION)
            .putBoolean("$txid$TESTNET", scope.testnet)
            // A send made again (the same bytes) is looked after again, whatever was decided about the earlier one.
            .remove("$txid.settled").removeMissing(txid)
    }

    /** The order took the send back: no sweep may publish it. An earlier send of the same bytes that was missing
     *  is missing again: that one may still confirm. True when the commit landed. */
    fun dropIntent(txid: String): Boolean = write { e ->
        e.remove("$txid$INTENT")
        if (prefs.getBoolean("$txid$WAS_MISSING", false)) e.putBoolean("$txid$MISSING", true).remove("$txid$WAS_MISSING")
    }

    /**
     * TX-QUEUE (design 5.6, review 3): whether the sweep must keep [txid]'s intent while the wallet does not list
     * the send, rather than settle it (which removes an intent with no record whole) or give it up. True for an
     * intent with no record noted by THIS process: its send may still come to be held. A take-back that could not
     * prove the disk free of the send keeps the intent for the next start, which finds the send held if the disk
     * has it; and the send order's own send is held before its record is written. An intent an earlier process
     * left, which the wallet built at this start does not hold, is given up as before (its save never landed).
     */
    fun intentWaits(txid: String): Boolean =
        entries().let { "$txid.sent" !in it && (it["$txid$INTENT"] as? Long) == PROCESS_SESSION }

    fun lookup(txid: String): Record? {
        if (anothers()) return null
        val sent = prefs.getLong("$txid.sent", -1L)
        if (sent < 0L) return null
        return Record(
            sentSats = sent,
            feeSats = prefs.getLong("$txid.fee", 0L),
            toAddress = prefs.getString("$txid.to", "") ?: "",
            isSelfTransfer = prefs.getBoolean("$txid.self", false),
            isDigiDollar = prefs.getBoolean("$txid.dd", false),
            // Recorded before PR 5 an asset transfer names no kind, but no DGB send can be as small as its marker.
            isAsset = prefs.getBoolean("$txid$ASSET", sent == app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS),
        )
    }

    /** All recorded send txids, settled or not. */
    fun allTxids(): Set<String> = recordedTxidsOf(entries().keys)

    /** The recorded sends the stranded-send sweep still looks after: every recorded txid
     *  not yet [markSettled]. The sweep re-fluffs any of these the wallet still sees as
     *  unconfirmed — a Dandelion stem killed mid-embargo (process death before the fluff
     *  timer fires) otherwise strands the tx forever. */
    fun pendingTxids(): Set<String> = entries().let { held ->
        pendingTxidsOf(held.keys).filterTo(HashSet()) { onThisNetwork(held, it) && "$it$missingHere" !in held }
    }

    /**
     * TX-QUEUE PR 5 (design 6.7): the sends marked missing: the wallet's history is complete and does not have
     * them. Out of the sweep's working set (nothing to publish), but not settled: each may still confirm, and the
     * user is told before the next send ([app.aroundtheblock.wallet.core.send.SendNotices]).
     */
    fun missingTxids(): Set<String> = entries().let { held ->
        held.keys.filter { it.endsWith(MISSING) || it.endsWith(missingHere) }.mapTo(HashSet()) { it.substringBefore('.') }
            .filterTo(HashSet()) { onThisNetwork(held, it) }
    }

    /** "Missing" for a send of no known network, on this network alone: the other one may hold it and publish it. */
    private val missingHere: String get() = if (scope.testnet) MISSING_TESTNET else MISSING_MAINNET
    private fun isMissing(txid: String) = entries().let { "$txid$MISSING" in it || "$txid$missingHere" in it }
    private fun android.content.SharedPreferences.Editor.removeMissing(txid: String) =
        remove("$txid$MISSING").remove("$txid$MISSING_MAINNET").remove("$txid$MISSING_TESTNET")

    /** Marks [txid] missing, durably. A settled one is no longer settled: the wallet does not have it after all. A
     *  send whose network is not known stays so: this wallet not having it does not make it this network's. */
    fun markMissing(txid: String): Boolean {
        val known = networkKnown(txid) || !prefs.contains("$txid.sent")
        return write { e ->
            e.putBoolean("$txid" + if (known) MISSING else missingHere, true).remove("$txid.settled")
            if (known) e.putBoolean("$txid$TESTNET", scope.testnet)
        }
    }

    /**
     * The network [txid] was sent on: true for testnet, null when nothing says. The legacy wallet keeps one file for
     * both networks. A send recorded before PR 5 names no network; its payee does, when that is an address only one
     * network has. Any other is not guessed at.
     */
    private fun networkOf(held: Map<String, *>, txid: String): Boolean? {
        (held["$txid$TESTNET"] as? Boolean)?.let { return it }
        val to = (held["$txid.to"] as? String).orEmpty()
        return when {
            to.startsWith("dgbt1") || to.startsWith("TD") || to.startsWith("m") || to.startsWith("n") || to.startsWith("2") -> true
            to.startsWith("dgb1") || to.startsWith("D") || to.startsWith("S") -> false
            else -> null
        }
    }

    /** Whether it is known which network [txid] was sent on. One that is not is looked for on both (the wallet that
     *  holds it publishes it), and said to be missing without its payee. */
    fun networkKnown(txid: String): Boolean = networkOf(prefs.all, txid) != null

    /** Another network's send is not this session's to look for. One of no known network is. */
    private fun onThisNetwork(held: Map<String, *>, txid: String): Boolean =
        networkOf(held, txid).let { it == null || it == scope.testnet }

    /** Settle a recorded send for the sweep: the wallet holds it at a confirmed height (or has
     *  aged it out of its recent-transaction window, which only a confirmed tx does), or the
     *  sweep has given up on it. The record itself stays — the activity list still reads it
     *  through [lookup] to name the send's recipient — but [pendingTxids] no
     *  longer lists it, so the sweep never re-publishes it again. */
    fun markSettled(txid: String) {
        // An intent with no record (design 5.6) has nothing for the activity list to keep: it goes whole.
        if (!prefs.contains("$txid.sent")) { remove(txid); return }
        write(durable = false) {
            it.putBoolean("$txid.settled", true).remove("$txid$INTENT").removeMissing(txid).remove("$txid$WAS_MISSING")
        }
    }

    fun isSettled(txid: String): Boolean = prefs.getBoolean("$txid.settled", false)

    /** How many times the sweep has re-published (or tried to) a send, and when it last did. */
    data class SweepAttempts(val count: Int, val lastMs: Long) {
        companion object { val NONE = SweepAttempts(0, 0L) }
    }

    fun sweepAttempts(txid: String): SweepAttempts =
        SweepAttempts(prefs.getInt("$txid.sweeps", 0), prefs.getLong("$txid.sweptAt", 0L))

    fun noteSweepAttempt(txid: String, nowMs: Long) {
        write(durable = false) {
            it.putInt("$txid.sweeps", prefs.getInt("$txid.sweeps", 0) + 1)
                .putLong("$txid.sweptAt", nowMs)
                .putBoolean("$txid$TESTNET", scope.testnet)   // only a send this wallet holds is tried
        }
    }

    /** Forget every recorded send. Used by the full chain rebuild, which discards the
     *  local transaction cache entirely and re-derives it from on-chain data.
     *  commit() (synchronous): the rebuild kills the process right after, so an async
     *  apply() could be dropped before it flushes.
     *  Only what is known to be this network's: the rebuild discards and notes this network's history, and any
     *  other record is the only evidence of its send. */
    fun clearAll() {
        val held = HashMap<String, Any?>(prefs.all)
        write { e -> for (key in held.keys) if ('.' in key && networkOf(held, key.substringBefore('.')) == scope.testnet) e.remove(key) }
    }

    /**
     * Whose these records are: the v2 fingerprint of their wallet, on every write. [WalletManager] names the wallet
     * that was here before it stores another's seed record, and the loaded wallet at an unlock, for records written
     * before PR 5. A wallet with no v2 fingerprint is named by its v1 ([OWNER_V1]), and one with neither by the seed
     * record it had ([OWNER_RECORD]): neither is a v2 fingerprint, so a wallet stored since reads them as another's
     * until an unlock has decided. True when the file says so, or is empty.
     */
    fun nameOwner(identity: String): Boolean = WalletTxPersister.withSaveLock(scope) {
        when {
            prefs.all.isEmpty() || owner() == identity -> true
            WipeGuard.wiping -> false
            else -> {
                val before = owner()
                val verdict = synchronized(verdicts) { verdicts[prefs] }?.takeIf { it.owner == before }
                prefs.edit().putString(OWNER, identity).commit().also { landed ->
                    if (landed && verdict != null) synchronized(verdicts) { verdicts[prefs] = verdict.copy(owner = identity) }
                    // This process must not read an owner the file does not name.
                    if (!landed) prefs.edit().apply { if (before == null) remove(OWNER) else putString(OWNER, before) }.commit()
                }
            }
        }
    }

    /** No longer named: a restore that stored nothing puts the file back as it was. */
    fun forgetOwner(): Boolean = prefs.all[OWNER] == null || prefs.edit().remove(OWNER).commit()
    fun owner(): String? = runCatching { prefs.all[OWNER] as? String }.getOrNull()
    fun isEmpty(): Boolean = prefs.all.isEmpty()

    /** Nothing is here, or it names [identity]. */
    fun ownedBy(identity: String): Boolean = isEmpty() || owner() == identity

    /** Another wallet takes this one's place: every record goes, of both networks. True when none is left. */
    fun clearEveryNetwork(): Boolean = prefs.all.isEmpty() || prefs.edit().clear().commit()

    /** Forget a recorded send (all of its keys). Used after a phantom double-spend
     *  is dropped so it isn't re-checked on the next launch. */
    fun remove(txid: String) {
        write(durable = false) { e -> KEYS.forEach { e.remove("$txid$it") } }
    }

    companion object {
        private const val PREFS_NAME = "dgb_outgoing_tx"
        private const val INTENT = ".intent"
        private const val MISSING = ".missing"
        private const val MISSING_MAINNET = ".missing_mainnet"
        private const val MISSING_TESTNET = ".missing_testnet"
        private const val TESTNET = ".testnet"
        private const val ASSET = ".asset"
        private const val WAS_MISSING = ".was"
        private const val OWNER = "owner"

        /** What an unlock of this process decided, for the file as it is named now. */
        private data class Verdict(val owner: String, val identity: String)
        private val verdicts = java.util.WeakHashMap<SharedPreferences, Verdict>()
        const val OWNER_V1 = "v1:"
        const val OWNER_RECORD = "?"
        private val KEYS = listOf(
            ".sent", ".fee", ".to", ".self", ".dd", ".settled", ".sweeps", ".sweptAt", INTENT, MISSING, MISSING_MAINNET, MISSING_TESTNET,
            TESTNET, ASSET, WAS_MISSING,
        )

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
