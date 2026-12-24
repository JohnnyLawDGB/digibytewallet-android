package app.aroundtheblock.wallet.core.send

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * TX-QUEUE PR 5 (design 7.1, 7.2): `dgb_send_marks`, the marks beside a send. Per wallet and per network, on
 * the list every erase reads ([WalletStores.WALLET_AND_NETWORK_PREFS]).
 *
 *  - [Kind.REMOVED]: the wallet let go of a send that could still confirm (6.5). Written BEFORE the removal.
 *  - [Kind.NOTE]: a send that was in flight when the user rebuilt the wallet from the chain (6.6). Written
 *    before the rebuild clears anything.
 *  - [Cancel] (PR 8, 6.4): the user asked to cancel a send. Written BEFORE the cancel is made. It says which cancel
 *    replaced the send, and whether that is saved: nothing publishes the send again, nor the cancel before it is saved.
 *  - [Kind.LATER]: a send that left the wallet with a cancelled one it was built on, while that is not decided.
 *  - [Kind.CANCELLED]: a cancel won, with 3 confirmations: this send can never go through.
 *  - **reported** (PR 7, 6.2): the endpoint's "confirmed at height h" for a send held without a height
 *    ([ReportedConfirmations]).
 *  - **restored**: this wallet was made by a restore that did not keep its stores (7.2).
 *  - **acknowledged**: the user cleared the card of one mark, or of a record the wallet does not hold. "I
 *    understand" before a send lets that send go on and stores nothing, except for the restore's notice.
 *  - **told** (PR 10): a notification about this send was shown ("has not confirmed yet", "was paid after all"), and how
 *    many times ([Told]), so it is not shown again while it is so, after a restart either.
 *
 * The "rolled back" marks are NOT here: PR 4 keeps them in `dgb_sync_data`, where they go with the checkpoint
 * that may hold the marked send ([app.aroundtheblock.wallet.core.RolledBackSends]).
 *
 * Rules: every write is one `commit()`, and answers whether it landed. The file carries the identity of the
 * wallet it belongs to (the seed record's v2 fingerprint). A file of another wallet is never shown and is
 * deleted; when the loaded wallet's own identity cannot be read, the file is neither shown, written nor
 * deleted. A read never throws. A mark that cannot be read stays on disk and is counted ([View.unreadable]).
 * Holds no key, no signature and no transaction. Reading creates no file.
 */
class SendMarks internal constructor(
    private val prefs: SharedPreferences,
    /** The loaded wallet's v2 fingerprint, or null when it cannot be read now. */
    private val owner: () -> String?,
    /** The wallet's save lock: a wipe waits for its holder, and then finds no writer. */
    private val locked: (() -> Boolean) -> Boolean = { it() },
) {
    constructor(context: Context, scope: WalletScope) : this(
        prefsOf(context, scope),
        { recordIdentity(context, scope) },
        { write -> app.aroundtheblock.wallet.core.WalletTxPersister.withSaveLock(scope, write) },
    )

    enum class Kind(internal val key: String) { REMOVED("removed"), NOTE("note"), LATER("later"), CANCELLED("cancelled") }

    /** What a send moved, as far as its record says. */
    enum class What { DGB, DIGIDOLLAR, ASSET, UNKNOWN }

    /** One mark. [payee] blank and [amountSats] 0: not known. [toSelf]: it paid this wallet. [inputs]: the
     *  coins it spends, `txid|vout`, empty when not known: once another send of one of them is deep enough in the
     *  chain, this one can never confirm ([SendNotices.prune]). [overLimit] (a removal): it was finished while the
     *  wallet was above the checkpoint limit, where no checkpoint is written without it ([SendRemoval.resolveAtLoad]). */
    data class Mark(
        val kind: Kind,
        val txid: String,
        val what: What = What.UNKNOWN,
        val amountSats: Long = 0L,
        val payee: String = "",
        val timeMs: Long = 0L,
        val toSelf: Boolean = false,
        val inputs: Set<String> = emptySet(),
        val overLimit: Boolean = false,
    )

    /**
     * The user asked to cancel [send]. [cancelTxid]: the cancel that replaced it, empty until it is known. [saved]: the
     * wallet with that cancel in it is on disk; only then may the cancel be published. [later]: the sends built on [send],
     * which leave the wallet with it. [earlier]: an earlier cancel of the same send that was saved and may be on the
     * network, kept while a new one is being made.
     */
    data class Cancel(
        val send: Mark,
        val cancelTxid: String = "",
        val saved: Boolean = false,
        val later: Set<String> = emptySet(),
        val earlier: String = "",
        /** The cancel did not complete (the process died before its save landed): the send is held back, nothing new
         *  went out, and the user chooses Try again or Cancel again (PR 8 review, M1). */
        val interrupted: Boolean = false,
    ) {
        val txid: String get() = send.txid

        /** What is left when this cancel was not made, or never reached the disk: the earlier cancel, or (when the user
         *  was not told so) a note that the cancel did not complete; [toldUser]: the user was told nothing changed. */
        fun notMade(toldUser: Boolean): Cancel? = when {
            earlier.isNotEmpty() -> copy(cancelTxid = earlier, saved = true, earlier = "", interrupted = false)
            toldUser -> null
            else -> copy(cancelTxid = "", saved = false, interrupted = true)
        }
    }

    /** The endpoint gave [txid] the block [height]; 0: an answer was set aside. [hidden]: how many blocks, verified at
     *  the tip, the endpoint's answers have hidden "Try again" of this send for, over every answer and restart. */
    data class Reported(val txid: String, val height: Long, val timeMs: Long, val hidden: Long = 0L) {
        val counts: Boolean get() = height > 0L && hidden < ReportedConfirmations.MAX_HIDDEN_BLOCKS
    }

    /** The file as read. [readable] false: whose it is, or what it holds, cannot be told now. */
    data class View(
        val marks: List<Mark> = emptyList(),
        val restored: Boolean = false,
        private val acks: Set<String> = emptySet(),
        /** The keys whose mark could not be read; they stay on disk. */
        val unreadable: Set<String> = emptySet(),
        val readable: Boolean = true,
        val reported: List<Reported> = emptyList(),
        val cancels: List<Cancel> = emptyList(),
        private val told: Map<String, Int> = emptyMap(),
    ) {
        /** The cancel asked for the send [txid]. */
        fun cancelOf(txid: String): Cancel? = cancels.firstOrNull { it.txid == txid }

        /** The entry whose cancel is [txid]: it is itself a cancel, not a payment. */
        fun cancelMadeBy(txid: String): Cancel? = cancels.firstOrNull { it.cancelTxid == txid || it.earlier == txid }

        /** A cancel decides what is said of [txid] and whether it goes out: the send, the cancel, or a later send. */
        fun inACancel(txid: String): Boolean =
            cancelOf(txid) != null || cancelMadeBy(txid) != null || has(Kind.LATER, txid) || has(Kind.CANCELLED, txid)

        /** The user cleared the card of a cancel that lost. */
        fun lostAcknowledged(txid: String): Boolean = "$ACK_LOST$txid" in acks

        /** The user cleared the card of a send a cancel stopped. Its mark stays while it may still keep the send out. */
        fun cancelledAcknowledged(txid: String): Boolean = "$ACK_CANCELLED$txid" in acks

        /** The height the endpoint gave [txid] and the wallet has not verified; null for none that still counts. */
        fun reportedHeight(txid: String): Long? = reported.firstOrNull { it.txid == txid && it.counts }?.height

        /** [SendMarks.blocksRepublish] of this reading. */
        fun blocksRepublish(txid: String): Boolean =
            !readable || has(Kind.REMOVED, txid) || has(Kind.LATER, txid) || has(Kind.CANCELLED, txid) ||
                cancelOf(txid) != null || cancels.any { it.cancelTxid == txid && !it.saved } || unreadable.any { it.endsWith(txid) }

        fun of(kind: Kind): List<Mark> = marks.filter { it.kind == kind }
        fun has(kind: Kind, txid: String): Boolean = marks.any { it.kind == kind && it.txid == txid }
        /** The user cleared the card of a removed send. */
        fun removedAcknowledged(txid: String): Boolean = "$ACK_REMOVED$txid" in acks
        /** The user cleared the card of [txid], a record or a note of a send not in the history. */
        fun missingAcknowledged(txid: String): Boolean = "$ACK_MISSING$txid" in acks

        /** PR 10: the sends a notification said "has not confirmed yet" of, and that is not known to be untrue since. */
        val lateTold: Set<String> get() = toldOf(TOLD_LATE) { Told.stands(it) }
        /** PR 10: every send it was ever said of. */
        val lateNoted: Set<String> get() = toldOf(TOLD_LATE) { true }
        /** PR 10: the cancelled sends a notification said "was paid after all" of; as [lateTold]. */
        val lostTold: Set<String> get() = toldOf(TOLD_LOST) { Told.stands(it) }

        private fun toldOf(prefix: String, which: (Int) -> Boolean) =
            told.filter { (key, times) -> key.startsWith(prefix) && which(times) }.keys.mapTo(HashSet()) { it.removePrefix(prefix) }
    }

    private enum class Whose { NOBODY, MINE, ANOTHER, UNKNOWN }

    private fun whose(held: Map<String, *>): Whose {
        if (held.isEmpty()) return Whose.NOBODY
        val me = runCatching(owner).getOrNull()?.takeIf { it.isNotEmpty() } ?: return Whose.UNKNOWN
        return if (held[OWNER] == me) Whose.MINE else Whose.ANOTHER
    }

    private fun held(): Map<String, *>? = runCatching { HashMap<String, Any?>(prefs.all) }.getOrNull()

    /** What the file holds for the loaded wallet. Another wallet's file is deleted here. Never throws. */
    fun read(): View {
        val held = held() ?: return View(readable = false)
        when (whose(held)) {
            Whose.NOBODY -> return View()
            Whose.UNKNOWN -> return View(readable = false)
            Whose.ANOTHER -> { clear(); return View() }
            Whose.MINE -> Unit
        }
        val marks = ArrayList<Mark>()
        val acks = HashSet<String>()
        val unreadable = HashSet<String>()
        val reported = ArrayList<Reported>()
        val cancels = ArrayList<Cancel>()
        val told = HashMap<String, Int>()
        for ((key, value) in held) {
            when {
                key == OWNER || key == RESTORED -> Unit
                key.startsWith(ACK_REMOVED) || key.startsWith(ACK_MISSING) || key.startsWith(ACK_LOST) || key.startsWith(ACK_CANCELLED) -> acks += key
                key.startsWith(TOLD_LATE) || key.startsWith(TOLD_LOST) -> told[key] = value as? Int ?: 0
                key.startsWith(CANCEL) -> decodeCancel(key, value)?.let { cancels += it } ?: run { unreadable += key }
                key.startsWith(REPORTED) -> decodeReported(key, value)?.let { reported += it } ?: run { unreadable += key }
                else -> decode(key, value)?.let { marks += it } ?: run { unreadable += key }
            }
        }
        return View(marks.sortedWith(compareBy({ it.timeMs }, { it.txid })), held.containsKey(RESTORED), acks, unreadable,
            reported = reported, cancels = cancels.sortedWith(compareBy({ it.send.timeMs }, { it.txid })), told = told)
    }

    /** Writes [marks] in one commit. One already there for the same send lends the new one what it says of the send
     *  (what, how much, to whom) when the new one does not know; the state and the time are always the new one's. True when every one of them reads back from a commit that landed. Nothing to write: true. */
    fun add(marks: Collection<Mark>): Boolean {
        if (marks.isEmpty()) return true
        val before = read()
        return write { e ->
            for (m in marks) {
                val old = before.marks.firstOrNull { it.kind == m.kind && it.txid == m.txid }
                val described = if (old == null || old.payee.isEmpty() || m.payee.isNotEmpty()) m
                else m.copy(what = old.what, amountSats = old.amountSats, payee = old.payee, toSelf = old.toSelf)
                val inputs = m.inputs.ifEmpty { old?.inputs.orEmpty() }
                e.putString(keyOf(m.kind, m.txid), encode(described.copy(inputs = inputs)))
                // A mark written again is a new fact: its notice is owed again.
                if (m.kind == Kind.REMOVED) e.remove("$ACK_REMOVED${m.txid}")
            }
        }
    }

    /** The removals of [txids] were finished above the checkpoint limit. */
    fun finishOverLimit(txids: Collection<String>): Boolean {
        val mine = read().of(Kind.REMOVED).filter { it.txid in txids && !it.overLimit }
        return mine.isEmpty() || write { e -> mine.forEach { e.putString(keyOf(it.kind, it.txid), encode(it.copy(overLimit = true))) } }
    }

    /**
     * The wallet holds these removed sends after all: each mark becomes a note, in one commit. The sweep may
     * publish the send again, and if it is ever lost from the history the user is still told.
     */
    fun removedToNotes(txids: Collection<String>): Boolean {
        val mine = read().of(Kind.REMOVED).filter { it.txid in txids }
        return mine.isEmpty() || write { e ->
            for (m in mine) {
                e.remove(keyOf(Kind.REMOVED, m.txid)).remove("$ACK_REMOVED${m.txid}").remove("$ACK_MISSING${m.txid}")
                e.putString(keyOf(Kind.NOTE, m.txid), encode(m.copy(kind = Kind.NOTE, overLimit = false)))
            }
        }
    }

    /**
     * PR 8: one commit for one step of a cancel. [now]: the entry of the send [txid], null for none. [dropLater]: the
     * later sends whose [Kind.LATER] mark goes. [add]: marks written with it. [drop]: marks of [txid] that go.
     */
    fun putCancel(
        txid: String,
        now: Cancel?,
        dropLater: Collection<String> = emptyList(),
        add: Collection<Mark> = emptyList(),
        drop: Collection<Kind> = emptyList(),
    ): Boolean = write { e ->
        dropLater.forEach { e.remove(keyOf(Kind.LATER, it)) }
        drop.forEach { e.remove(keyOf(it, txid)) }
        add.forEach { e.putString(keyOf(it.kind, it.txid), encode(it)) }
        // The card of a cancel that lost is owed again with each new cancel, and goes with the entry.
        if (now == null || now.cancelTxid.isEmpty()) e.remove("$ACK_LOST$txid").remove("$TOLD_LOST$txid")
        // The cancel won: the send is over, and so is what was said of it.
        if (add.any { it.kind == Kind.CANCELLED && it.txid == txid }) e.remove("$TOLD_LATE$txid")
        if (now == null) e.remove("$CANCEL$txid") else e.putString("$CANCEL$txid", encode(now))
    }

    /** The user cleared the card of the cancel of [txid] that lost. */
    fun acknowledgeLost(txid: String): Boolean = write { it.putBoolean("$ACK_LOST$txid", true) }

    /** The user cleared the card of [txid], a send a cancel stopped (L4: the mark itself stays). */
    fun acknowledgeCancelled(txid: String): Boolean = write { it.putBoolean("$ACK_CANCELLED$txid", true) }

    /**
     * PR 10: a notification is about to say that [txids] have not confirmed. Asked again here, under the save lock a
     * cancel holds from its mark to its save: [unconfirmed], that it is no cancel, and that it was not said meanwhile.
     * False: none is left, or it was not written, so nothing is shown.
     */
    fun tellLate(txids: Collection<String>, unconfirmed: (String) -> Boolean): Boolean = locked {
        val view = read()
        val still = txids.filter { view.cancelMadeBy(it) == null && runCatching { unconfirmed(it) }.getOrDefault(false) }
        view.readable && still.isNotEmpty() && tell(TOLD_LATE, still)
    }

    /** PR 10: a notification is about to say that the cancelled sends [txids] were paid. False: all said already, or not written. */
    fun tellLost(txids: Collection<String>): Boolean = locked { tell(TOLD_LOST, txids) }

    private fun tell(prefix: String, txids: Collection<String>): Boolean {
        val held = held() ?: return false
        // Another look may have said it since this one read the file: one saying, counted once and shown once.
        val unsaid = txids.filterNot { Told.stands(held["$prefix$it"]) }
        return unsaid.isNotEmpty() && writeLocked { e -> unsaid.forEach { e.putInt("$prefix$it", Told.said(held["$prefix$it"])) } }
    }

    /** PR 10: what was said of [notSo] is known to be so no more, and may be said again ([Told]); [gone]: sends the
     *  wallet certainly does not hold, of which nothing is kept. True when there was nothing to write, or it landed. */
    fun untellLate(notSo: Collection<String>, gone: Collection<String>): Boolean = untell(TOLD_LATE, notSo, gone)

    /** As [untellLate], for cancels that lost. What is kept goes with the cancel's entry. */
    fun untellLost(notSo: Collection<String>): Boolean = untell(TOLD_LOST, notSo, emptyList())

    private fun untell(prefix: String, notSo: Collection<String>, gone: Collection<String>): Boolean = locked {
        val held = held() ?: return@locked false
        val back = notSo.mapNotNull { t -> Told.notSo(held["$prefix$t"])?.let { "$prefix$t" to it } }
        val drop = gone.map { "$prefix$it" }.filter { it in held }
        (back.isEmpty() && drop.isEmpty()) || writeLocked { e -> back.forEach { (key, times) -> e.putInt(key, times) }; drop.forEach { e.remove(it) } }
    }

    /** The marks of sends a cancel stopped go, with their acknowledgements. */
    fun dropCancelled(txids: Collection<String>): Boolean =
        txids.isEmpty() || write { e -> txids.forEach { e.remove(keyOf(Kind.CANCELLED, it)).remove("$ACK_CANCELLED$it").remove("$TOLD_LATE$it") } }

    /** "Try again" on a send whose cancel did not complete: the user chose to send it after all. True when no such note is left. */
    fun releaseInterrupted(txid: String): Boolean {
        val c = read().cancelOf(txid) ?: return true
        if (!c.interrupted) return true
        return putCancel(txid, null, dropLater = c.later)
    }

    /** Takes back marks of [kind] for [txids] (a removal that did not happen). */
    fun drop(kind: Kind, txids: Collection<String>): Boolean {
        if (held()?.isEmpty() == true || txids.isEmpty()) return true
        return write { e -> txids.forEach { e.remove(keyOf(kind, it)) } }
    }

    /**
     * A send of [txid] was made and saved anew: what was marked about an earlier send of the same bytes is over.
     * True when nothing of it is left. An empty file is left alone, whoever the wallet is. False, and nothing is
     * changed, while a cancel of that send is not decided: its bytes must not go out again (PR 8).
     */
    fun forget(txid: String): Boolean {
        val held = held() ?: return false
        val keys = keysOf(txid).filter { it in held }
        when (whose(held)) {
            Whose.NOBODY, Whose.ANOTHER -> return true
            Whose.UNKNOWN -> return false
            Whose.MINE -> Unit
        }
        if ("$CANCEL$txid" in held || keyOf(Kind.LATER, txid) in held) return false
        return keys.isEmpty() || write { e -> keys.forEach { e.remove(it) } }
    }

    /** Keeps the endpoint's answer. What its answers have used up of this send's time stays used, whatever height they
     *  name. Nothing is written for the height that is there, nor once the time is up: true for both. */
    fun noteReported(txid: String, height: Long, nowMs: Long): Boolean {
        val old = read().reported.firstOrNull { it.txid == txid }
        if (old != null && (old.height == height || old.hidden >= ReportedConfirmations.MAX_HIDDEN_BLOCKS)) return true
        return putReported(Reported(txid, height, nowMs, old?.hidden ?: 0L))
    }

    fun putReported(r: Reported): Boolean = write { it.putString("$REPORTED${r.txid}", encode(r)) }

    fun dropReported(txids: Collection<String>): Boolean = write { e -> txids.forEach { e.remove("$REPORTED$it") } }

    /** This wallet was restored from its phrase and its stores were not kept. */
    fun markRestored(nowMs: Long = System.currentTimeMillis()): Boolean = write { it.putLong(RESTORED, nowMs) }

    /** The user cleared the cards of removed sends and of sends not in the history, or read the restore's notice. */
    fun acknowledge(removed: Collection<String>, missing: Collection<String>, restored: Boolean): Boolean {
        if (removed.isEmpty() && missing.isEmpty() && !restored) return true
        return write { e ->
            removed.forEach { e.putBoolean("$ACK_REMOVED$it", true) }
            missing.forEach { e.putBoolean("$ACK_MISSING$it", true) }
            if (restored) e.remove(RESTORED)
        }
    }

    /**
     * Drops what is marked or acknowledged about a send that is [over]: confirmed, or never to confirm. A question
     * that throws keeps the mark. Not what belongs to a cancel: [CancelSend.tend] decides that.
     */
    fun prune(over: (String) -> Boolean): Boolean {
        val held = held() ?: return false
        if (whose(held) != Whose.MINE) return true
        val done = held.keys.filterNot(::ofACancel).filter { key -> txidOf(key)?.let { runCatching { over(it) }.getOrDefault(false) } ?: false }
        return done.isEmpty() || write { e -> done.forEach { e.remove(it) } }
    }

    /**
     * Whether the sweep must leave [txid] alone: the wallet let it go and the user was told so. A file that
     * cannot be read, or a mark in it that cannot, answers true (the refusing side).
     */
    fun blocksRepublish(txid: String): Boolean = read().blocksRepublish(txid)

    /** Whether a mark or an acknowledgement names a send: what [prune] has work for. */
    fun namesSends(): Boolean = runCatching { prefs.all.keys.any { txidOf(it) != null } }.getOrDefault(false)

    /** The identity the file carries, whoever it belongs to; null with no file. */
    fun ownerOnDisk(): String? = runCatching { prefs.all[OWNER] as? String }.getOrNull()

    /** Clears the file, durably. An empty one is not committed: that would create its file. */
    fun clear(): Boolean {
        val held = held() ?: return false
        return held.isEmpty() || runCatching { prefs.edit().clear().commit() }.getOrDefault(false)
    }

    /** One commit. Never once a wipe has begun. One that does not land is undone in this process's view, which
     *  otherwise keeps the edit and would write it with the next commit to the file. */
    private fun write(edit: (SharedPreferences.Editor) -> Unit): Boolean = locked { writeLocked(edit) }

    private fun writeLocked(edit: (SharedPreferences.Editor) -> Unit): Boolean {
        if (app.aroundtheblock.wallet.core.WipeGuard.wiping) return false
        val me = runCatching(owner).getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val held = held() ?: return false
        return runCatching {
            val e = prefs.edit()
            if (whose(held) == Whose.ANOTHER) e.clear()
            e.putString(OWNER, me)
            edit(e)
            e.commit().also { landed -> if (!landed) putBack(held) }
        }.getOrDefault(false)
    }

    private fun putBack(held: Map<String, *>) {
        runCatching {
            val e = prefs.edit().clear()
            for ((key, value) in held) when (value) {
                is String -> e.putString(key, value)
                is Boolean -> e.putBoolean(key, value)
                is Long -> e.putLong(key, value)
                is Int -> e.putInt(key, value)
                is Float -> e.putFloat(key, value)
                is Set<*> -> e.putStringSet(key, value.filterIsInstanceTo(HashSet()))
            }
            e.commit()
        }
    }

    companion object {
        const val BASE = "dgb_send_marks"
        private const val OWNER = "owner"
        private const val RESTORED = "restored"
        private const val ACK_REMOVED = "ack.removed."
        private const val ACK_MISSING = "ack.missing."
        private const val REPORTED = "reported."
        private const val CANCEL = "cancel."
        private const val ACK_LOST = "ack.lost."
        private const val ACK_CANCELLED = "ack.cancelled."
        private const val TOLD_LATE = "told.late."
        private const val TOLD_LOST = "told.lost."
        private const val INTERRUPTED = "i"
        private const val SAVED = "s"
        private const val VERSION = "1"
        private const val SELF = "s"
        private const val OVER_LIMIT = "o"

        private fun prefsOf(context: Context, scope: WalletScope): SharedPreferences =
            context.getSharedPreferences(WalletStores.prefsName(BASE, scope), Context.MODE_PRIVATE)

        /** The seed record's v2 fingerprint: the identity of the wallet this scope holds. */
        fun recordIdentity(context: Context, scope: WalletScope): String? =
            context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)
                .getString("seed_fingerprint_v2", null)

        private fun keyOf(kind: Kind, txid: String) = "${kind.key}.$txid"
        private fun keysOf(txid: String) = Kind.entries.map { keyOf(it, txid) } + "$ACK_REMOVED$txid" + "$ACK_MISSING$txid" + "$TOLD_LATE$txid"
        private fun ofACancel(key: String) =
            listOf(CANCEL, ACK_LOST, ACK_CANCELLED, TOLD_LOST, "${Kind.LATER.key}.", "${Kind.CANCELLED.key}.").any(key::startsWith)
        private fun isTxid(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
        private fun txidOf(key: String): String? = key.substringAfterLast('.', "").takeIf(::isTxid)

        // "1|what|sats|time|flags|txid:vout,...|payee"; the payee last, so whatever it holds cannot shift a field.
        private fun encode(m: Mark) = listOf(
            VERSION, m.what.name, m.amountSats, m.timeMs, (if (m.toSelf) SELF else "") + (if (m.overLimit) OVER_LIMIT else ""),
            m.inputs.joinToString(",") { it.replace('|', ':') }, m.payee,
        ).joinToString("|")

        // "1|height|time|hidden"
        private fun encode(r: Reported) = listOf(VERSION, r.height, r.timeMs, r.hidden).joinToString("|")

        private fun decodeReported(key: String, value: Any?): Reported? {
            val p = (value as? String)?.split('|')?.takeIf { it.size == 4 && it[0] == VERSION } ?: return null
            return Reported(
                txid = txidOf(key) ?: return null,
                height = p[1].toLongOrNull()?.takeIf { it >= 0L } ?: return null,
                timeMs = p[2].toLongOrNull() ?: return null,
                hidden = p[3].toLongOrNull()?.takeIf { it >= 0L } ?: return null,
            )
        }

        // "1|cancel's txid|saved|later,...|earlier|the send, as a note"
        private fun encode(c: Cancel) = listOf(
            VERSION, c.cancelTxid, (if (c.saved) SAVED else "") + (if (c.interrupted) INTERRUPTED else ""), c.later.joinToString(","), c.earlier, encode(c.send.copy(kind = Kind.NOTE)),
        ).joinToString("|")

        private fun decodeCancel(key: String, value: Any?): Cancel? {
            val txid = txidOf(key) ?: return null
            val p = (value as? String)?.split('|', limit = 6)?.takeIf { it.size == 6 && it[0] == VERSION } ?: return null
            val later = p[3].split(',').filter { it.isNotEmpty() }
            if (listOf(p[1], p[4]).any { it.isNotEmpty() && !isTxid(it) } || !later.all(::isTxid) || p[2] !in setOf("", SAVED, INTERRUPTED, SAVED + INTERRUPTED)) return null
            val send = decode(keyOf(Kind.NOTE, txid), p[5]) ?: return null
            return Cancel(send, p[1], SAVED in p[2], later.toSet(), p[4], INTERRUPTED in p[2])
        }

        private fun decode(key: String, value: Any?): Mark? {
            val kind = Kind.entries.firstOrNull { key.startsWith("${it.key}.") } ?: return null
            val txid = txidOf(key) ?: return null
            val p = (value as? String)?.split('|', limit = 7)?.takeIf { it.size == 7 && it[0] == VERSION } ?: return null
            return Mark(
                kind = kind,
                txid = txid,
                what = What.entries.firstOrNull { it.name == p[1] } ?: return null,
                amountSats = p[2].toLongOrNull()?.takeIf { it >= 0L } ?: return null,
                timeMs = p[3].toLongOrNull() ?: return null,
                toSelf = SELF in p[4],
                overLimit = OVER_LIMIT in p[4],
                inputs = p[5].split(',').filter { it.isNotEmpty() }.mapTo(LinkedHashSet()) { it.replace(':', '|') },
                payee = p[6],
            )
        }
    }
}
