package app.aroundtheblock.wallet.core.send

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * TX-QUEUE PR 6 (design 5.3): the one waiting send of a wallet. A stored request: what to pay, to whom, and when it
 * was asked. It holds no signature, no key, no transaction and no choice of coins, and it reserves nothing. It never
 * moves on its own: nothing builds, signs or publishes it but the user's review at its turn.
 *
 * [signedTxid]: set at step 2 of the order (the user approved it and it was signed), before it is registered; matched
 * to the wallet's transactions by txid only, never by payee and amount ([WaitingSends.signedState]).
 * [historyRebuilt]: the wallet's history was cleared since it was stored (a rebuild from chain, the one-time rebuild
 * after an update, the crash-loop breaker, a restore of the same wallet): its review opens with that notice (5.7).
 * [notFound]: an earlier try at it could not be found in the wallet (the restart table of 5.3), said once.
 */
data class WaitingSend(
    val kind: Kind,
    val payee: String,
    val amountSats: Long,
    val askedAtMs: Long,
    /** The send it was stored behind: the one the gate waited for. */
    val behindTxid: String,
    val note: String = "",
    /** For a DigiAsset request (PR 9): its id. Empty otherwise. */
    val assetId: String = "",
    val signedTxid: String = "",
    val historyRebuilt: Boolean = false,
    val notFound: Boolean = false,
    /** What was approved and signed under [signedTxid] (step 2, the same commit): the payee, amount and fee the
     *  restart table writes the record from. The user may have changed the request's payee or amount at review. */
    val signedPayee: String = "",
    val signedSats: Long = 0L,
    val signedFee: Long = 0L,
) {
    enum class Kind { DGB, DIGIDOLLAR, ASSET }

    /** Which request this is: a screen acts only on the one it opened ([WaitingSendStore.setSigned], [WaitingSendStore.remove]).
     *  With the stored payee and amount, so two requests asked in the same millisecond behind the same send still differ. */
    data class Id(val askedAtMs: Long, val behindTxid: String, val payee: String, val amountSats: Long)

    val id: Id get() = Id(askedAtMs, behindTxid, payee, amountSats)

    val signed: Boolean get() = signedTxid.isNotEmpty()

    companion object {
        /**
         * A plain DGB request, checked lightly (design 5.3): a valid address and an amount above zero. It is checked
         * fully at its turn. Null when either fails.
         */
        fun dgb(payee: String, amountSats: Long, behindTxid: String, askedAtMs: Long, validAddress: (String) -> Boolean): WaitingSend? {
            val to = payee.trim()
            if (to.isEmpty() || amountSats <= 0L || !isTxid(behindTxid)) return null
            if (!runCatching { validAddress(to) }.getOrDefault(false)) return null
            return WaitingSend(Kind.DGB, to, amountSats, askedAtMs, behindTxid)
        }

        internal fun isTxid(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/**
 * TX-QUEUE PR 6 (design 7.1, 7.2): `dgb_waiting_send`, the one request. Per wallet and per network, on the list every
 * erase reads ([WalletStores.WALLET_AND_NETWORK_PREFS]), and erased by name by a create, a restore of another phrase,
 * and the unlock that finds another wallet's file.
 *
 * Rules, as for [SendMarks]: every write is one `commit()` under the wallet's save lock, and answers whether it landed;
 * none once a wipe has begun. The file carries the identity of the wallet it belongs to (the seed record's v2
 * fingerprint). Another wallet's file is never shown and is deleted. When the loaded wallet's identity cannot be read
 * now, the file is neither shown, written nor deleted. **Load never throws:** a request that cannot be read, has an
 * unknown version or fails its own checks reads as "nothing waiting", is deleted, and a flag tells the user once
 * ([View.unreadableRemoved]). Reading creates no file.
 *
 * [openedFor] (design 7.2, multi-wallet): the identity the screen saw when it opened. A write is refused when the
 * wallet this process runs is not that one any more.
 */
class WaitingSendStore internal constructor(
    private val prefs: SharedPreferences,
    private val owner: () -> String?,
    private val locked: (() -> Boolean) -> Boolean = { it() },
    private val openedFor: String? = null,
) {
    constructor(context: Context, scope: WalletScope, openedFor: String? = null) : this(
        prefsOf(context, scope),
        { SendMarks.recordIdentity(context, scope) },
        { write -> app.aroundtheblock.wallet.core.WalletTxPersister.withSaveLock(scope, write) },
        openedFor,
    )

    /** The file as read. [readable] false: whose it is cannot be told now (nothing shown, nothing may start). */
    data class View(
        val request: WaitingSend? = null,
        val readable: Boolean = true,
        /** A request that could not be read was removed; the user has not been told yet. */
        val unreadableRemoved: Boolean = false,
    )

    enum class Stored { STORED, ONE_IS_WAITING, NOT_WRITTEN }

    private enum class Whose { NOBODY, MINE, ANOTHER, UNKNOWN }

    private fun held(): Map<String, *>? = runCatching { HashMap<String, Any?>(prefs.all) }.getOrNull()

    private fun me(): String? = runCatching(owner).getOrNull()?.takeIf { it.isNotEmpty() }

    private fun whose(held: Map<String, *>): Whose {
        if (held.isEmpty()) return Whose.NOBODY
        val me = me() ?: return Whose.UNKNOWN
        return if (held[OWNER] == me) Whose.MINE else Whose.ANOTHER
    }

    /** What the file holds for the loaded wallet. Another wallet's file is deleted, an unreadable request removed. */
    fun read(): View = try {
        readNow()
    } catch (e: Exception) {
        View(readable = false)
    }

    private fun readNow(): View {
        val held = held() ?: return View(readable = false)
        when (whose(held)) {
            Whose.NOBODY -> return View()
            Whose.UNKNOWN -> return View(readable = false)
            Whose.ANOTHER -> { clear(); return View() }
            Whose.MINE -> Unit
        }
        val told = held[UNREADABLE] == true
        if (!held.containsKey(REQUEST)) return View(unreadableRemoved = told)
        decode(held[REQUEST])?.let { return View(it, unreadableRemoved = told) }
        // Torn, another version, a wrong type: nothing is waiting. Removed, and said once.
        val removed = write { it.remove(REQUEST).putBoolean(UNREADABLE, true) }
        return if (removed) View(unreadableRemoved = true) else View(readable = false)
    }

    /** Stores [request] (design 5.4 (a)). Refused while one is held, whatever its state (D4). */
    fun store(request: WaitingSend): Stored {
        var result = Stored.NOT_WRITTEN
        locked {
            val now = read()
            when {
                !now.readable -> result = Stored.NOT_WRITTEN
                now.request != null -> result = Stored.ONE_IS_WAITING
                else -> result = if (writeLocked { it.putString(REQUEST, encode(request.copy(signedTxid = "", signedPayee = "", signedSats = 0L, signedFee = 0L))) }) Stored.STORED else Stored.NOT_WRITTEN
            }
            true
        }
        return result
    }

    /**
     * Step 2 of the order (design 5.3): the request's signed txid, before the send is registered, with what was approved
     * ([payee], [sats], [fee]) in the same commit. Only on the request [expected] (the one the screen reviews): another
     * request stored since is never written over, and the send then does not go.
     */
    fun setSigned(expected: WaitingSend.Id, txid: String, payee: String, sats: Long, fee: Long): Boolean = update { r ->
        if (r.id != expected || !WaitingSend.isTxid(txid) || r.signed || payee.isBlank() || payee.any(Char::isWhitespace) || sats <= 0L || fee < 0L) null
        else r.copy(signedTxid = txid, signedPayee = payee, signedSats = sats, signedFee = fee)
    }

    /** The send of [txid] is not in the wallet and never will be from this try: a plain request again. [notFound]: say
     *  once that an earlier try could not be found. */
    fun clearSigned(txid: String, notFound: Boolean = false): Boolean =
        update { r -> if (r.signedTxid != txid) null else r.copy(signedTxid = "", signedPayee = "", signedSats = 0L, signedFee = 0L, notFound = r.notFound || notFound) }

    /** Step 7 (design 5.3), and the restart row whose txid the wallet holds: the request is done. */
    fun sent(txid: String): Boolean = locked {
        val r = read().request
        r == null || r.signedTxid != txid || writeLocked { it.remove(REQUEST) }
    }

    /** The user removes it (design 5.4 (g)): only the request [expected] the screen shows. A request that carries a
     *  signed txid cannot be removed this way. */
    fun remove(expected: WaitingSend.Id): Boolean = locked {
        val now = read()
        val r = now.request
        now.readable && (r == null || (r.id == expected && !r.signed && writeLocked { it.remove(REQUEST) }))
    }

    /** The wallet's history is about to be cleared (design 6.6, 7.2): a held request opens with the notice. True when
     *  none is held, or the note landed. */
    fun noteHistoryCleared(): Boolean = locked {
        val now = read()
        // A file whose owner cannot be told now may hold a request: the note cannot be written, and that is said.
        if (!now.readable) return@locked held()?.isEmpty() == true
        val r = now.request ?: return@locked true
        r.historyRebuilt || writeLocked { it.putString(REQUEST, encode(r.copy(historyRebuilt = true))) }
    }

    /** The row's "said once" lines were read. */
    fun acknowledge(): Boolean = locked {
        val now = read()
        val r = now.request
        var ok = true
        if (now.unreadableRemoved) ok = writeLocked { it.remove(UNREADABLE) }
        if (r != null && r.notFound) ok = ok && writeLocked { it.putString(REQUEST, encode(r.copy(notFound = false))) }
        ok
    }

    /**
     * D4, asked by the send order itself (design 5.6, step 0): may a send of [txid] start? Not while a request is held,
     * unless it is that request's own review (its signed txid, written at step 2). A file whose owner cannot be told
     * now refuses (the refusing side); none at all allows.
     */
    fun allows(txid: String): Boolean {
        val held = held() ?: return false
        if (held.isEmpty()) return true
        val now = read()
        if (!now.readable) return false
        val r = now.request ?: return true
        return r.signedTxid == txid
    }

    /** The identity the file carries, whoever it belongs to; null with no file. */
    fun ownerOnDisk(): String? = runCatching { prefs.all[OWNER] as? String }.getOrNull()

    /** Clears the file, durably. An empty one is not committed: that would create its file. */
    fun clear(): Boolean {
        val held = held() ?: return false
        return held.isEmpty() || runCatching { prefs.edit().clear().commit() }.getOrDefault(false)
    }

    private fun update(change: (WaitingSend) -> WaitingSend?): Boolean = locked {
        val r = read().request ?: return@locked false
        val next = change(r) ?: return@locked false
        writeLocked { it.putString(REQUEST, encode(next)) }
    }

    private fun write(edit: (SharedPreferences.Editor) -> Unit): Boolean = locked { writeLocked(edit) }

    private fun writeLocked(edit: (SharedPreferences.Editor) -> Unit): Boolean {
        if (app.aroundtheblock.wallet.core.WipeGuard.wiping) return false
        val me = me() ?: return false
        if (openedFor != null && openedFor != me) return false
        val held = held() ?: return false
        return runCatching {
            val e = prefs.edit()
            if (whose(held) == Whose.ANOTHER) e.clear()
            e.putString(OWNER, me)
            edit(e)
            e.commit().also { landed -> if (!landed) putBack(held) }
        }.getOrDefault(false)
    }

    /** A commit that did not land is undone in this process's view, which would otherwise write it with the next. */
    private fun putBack(held: Map<String, *>) {
        runCatching {
            val e = prefs.edit().clear()
            for ((key, value) in held) when (value) {
                is String -> e.putString(key, value)
                is Boolean -> e.putBoolean(key, value)
                is Long -> e.putLong(key, value)
            }
            e.commit()
        }
    }

    companion object {
        const val BASE = "dgb_waiting_send"
        private const val OWNER = "owner"
        private const val REQUEST = "request"
        private const val UNREADABLE = "unreadable_removed"
        /** 2: the 13-field layout (what was signed beside the txid). No build wrote 1 to a user's phone. */
        private const val VERSION = "2"
        private const val REBUILT = "r"
        private const val NOT_FOUND = "n"

        private fun prefsOf(context: Context, scope: WalletScope): SharedPreferences =
            context.getSharedPreferences(WalletStores.prefsName(BASE, scope), Context.MODE_PRIVATE)

        // "1|kind|sats|askedAt|flags|behind|signed|signedSats|signedFee|assetId|payee|signedPayee|note": the note last,
        // so whatever it holds cannot shift a field.
        internal fun encode(r: WaitingSend): String = listOf(
            VERSION, r.kind.name, r.amountSats, r.askedAtMs,
            (if (r.historyRebuilt) REBUILT else "") + (if (r.notFound) NOT_FOUND else ""),
            r.behindTxid, r.signedTxid, if (r.signed) r.signedSats else "", if (r.signed) r.signedFee else "",
            r.assetId, r.payee, if (r.signed) r.signedPayee else "", r.note,
        ).joinToString("|")

        /** Null for anything that is not a request this build can stand behind: its own checks (5.3, 7.1). */
        internal fun decode(value: Any?): WaitingSend? {
            val p = (value as? String)?.split('|', limit = 13)?.takeIf { it.size == 13 && it[0] == VERSION } ?: return null
            val kind = WaitingSend.Kind.entries.firstOrNull { it.name == p[1] } ?: return null
            val sats = p[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val asked = p[3].toLongOrNull()?.takeIf { it > 0L } ?: return null
            if (p[4].any { it.toString() != REBUILT && it.toString() != NOT_FOUND }) return null
            val behind = p[5].takeIf(WaitingSend::isTxid) ?: return null
            val signed = p[6].takeIf { it.isEmpty() || WaitingSend.isTxid(it) } ?: return null
            fun address(s: String) = s.takeIf { it.isNotBlank() && it.none(Char::isWhitespace) }
            val payee = address(p[10]) ?: return null
            if (kind == WaitingSend.Kind.ASSET && p[9].isEmpty()) return null
            // A signed txid comes with what was approved under it, and none without one.
            val signedSats: Long; val signedFee: Long; val signedPayee: String
            if (signed.isEmpty()) {
                if (p[7].isNotEmpty() || p[8].isNotEmpty() || p[11].isNotEmpty()) return null
                signedSats = 0L; signedFee = 0L; signedPayee = ""
            } else {
                signedSats = p[7].toLongOrNull()?.takeIf { it > 0L } ?: return null
                signedFee = p[8].toLongOrNull()?.takeIf { it >= 0L } ?: return null
                signedPayee = address(p[11]) ?: return null
            }
            return WaitingSend(
                kind = kind, payee = payee, amountSats = sats, askedAtMs = asked, behindTxid = behind,
                note = p[12], assetId = p[9], signedTxid = signed,
                historyRebuilt = REBUILT in p[4], notFound = NOT_FOUND in p[4],
                signedPayee = signedPayee, signedSats = signedSats, signedFee = signedFee,
            )
        }
    }
}
