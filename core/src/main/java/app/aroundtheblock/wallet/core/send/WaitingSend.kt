package app.aroundtheblock.wallet.core.send

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.model.AssetQuantity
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
    /** In the [kind]'s own unit, and never another's: satoshis, DigiDollar cents, or whole units of the asset. */
    val amount: Long,
    val askedAtMs: Long,
    /** The send it was stored behind: the one the gate waited for. */
    val behindTxid: String,
    val note: String = "",
    /** For a DigiAsset request: its id. Empty otherwise. */
    val assetId: String = "",
    val signedTxid: String = "",
    val historyRebuilt: Boolean = false,
    val notFound: Boolean = false,
    /** What was approved and signed under [signedTxid] (step 2, the same commit): the payee, amount and fee the
     *  restart table writes the record from. The user may have changed the request's payee or amount at review. */
    val signedPayee: String = "",
    /** In the [kind]'s own unit, as [amount]. */
    val signedAmount: Long = 0L,
    /** The network fee, always in satoshis. */
    val signedFee: Long = 0L,
    /** For a DigiAsset request: the decimals its quantity was asked at. A review at any other scale is refused. */
    val decimals: Int = 0,
    /** For a DigiAsset request: the name the user saw. The issuer wrote it: display only. */
    val assetName: String = "",
) {
    enum class Kind { DGB, DIGIDOLLAR, ASSET }

    /** What a send screen asks to pay: one kind, and [amount] in that kind's unit (PR 9). */
    data class Ask(
        val kind: Kind,
        val payee: String,
        val amount: Long,
        val assetId: String = "",
        val decimals: Int = 0,
        val assetName: String = "",
    )

    /** Whether [ask] is of this request's kind, and for an asset of its asset: only then can it be its review. */
    fun isOf(ask: Ask): Boolean = kind == ask.kind && assetId == ask.assetId

    /** Which request this is: a screen acts only on the one it opened ([WaitingSendStore.setSigned], [WaitingSendStore.remove]).
     *  With what was stored to pay, so two requests asked in the same millisecond behind the same send still differ. */
    data class Id(
        val askedAtMs: Long, val behindTxid: String, val payee: String, val amount: Long,
        val kind: Kind = Kind.DGB, val assetId: String = "",
    )

    val id: Id get() = Id(askedAtMs, behindTxid, payee, amount, kind, assetId)

    val signed: Boolean get() = signedTxid.isNotEmpty()

    companion object {
        /**
         * The request for [ask], checked lightly (design 5.3): an address valid for its kind ([validAddress]), an amount
         * above zero, and for an asset an id and a scale. It is checked fully at its turn. Null when one fails.
         */
        fun of(ask: Ask, behindTxid: String, askedAtMs: Long, validAddress: (Kind, String) -> Boolean): WaitingSend? {
            val to = ask.payee.trim()
            if (to.isEmpty() || ask.amount <= 0L || !isTxid(behindTxid)) return null
            if (!runCatching { validAddress(ask.kind, to) }.getOrDefault(false)) return null
            if (ask.kind != Kind.ASSET) return WaitingSend(ask.kind, to, ask.amount, askedAtMs, behindTxid)
            if (!isAssetId(ask.assetId) || ask.decimals !in 0..AssetQuantity.MAX_DIVISIBILITY) return null
            return WaitingSend(
                ask.kind, to, ask.amount, askedAtMs, behindTxid,
                assetId = ask.assetId, decimals = ask.decimals, assetName = storedName(ask.assetName),
            )
        }

        /** The longest name a request stores, and its row and sheet show. */
        const val MAX_NAME = 24

        /** An issuer's name as the store holds it and a line shows it: no separator, no control or text-direction
         *  character, one line, at most [max] characters. A longer one loses its middle, marked "…": its end is kept,
         *  where the names of one collection differ. A name already cut comes back as it is. */
        fun storedName(name: String, max: Int = MAX_NAME): String {
            val clean = name.filter { it != '|' && !it.isISOControl() && it.category !in UNSAFE }.trim()
            if (clean.length <= max) return clean
            val end = (max - 1) / 2
            return clean.take(max - 1 - end).trimEnd { it.isHighSurrogate() || it.isWhitespace() } + '…' +
                clean.takeLast(end).trimStart { it.isLowSurrogate() || it.isWhitespace() }
        }

        private val UNSAFE = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

        /** Letters and digits only. A holding the wallet has not named yet (`unresolved:…`) is not one. */
        internal fun isAssetId(s: String) = s.isNotEmpty() && s.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }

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
        /** PR 10: a notification said that [request] is ready, or needs a review, and that is not known to be untrue since ([Told]). */
        val readyTold: Boolean = false,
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
        decode(held[REQUEST])?.let { return View(it, unreadableRemoved = told, readyTold = Told.stands(held[READY_TOLD])) }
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
                else -> result = if (writeLocked { it.remove(READY_TOLD).putString(REQUEST, encode(request.copy(signedTxid = "", signedPayee = "", signedAmount = 0L, signedFee = 0L))) }) Stored.STORED else Stored.NOT_WRITTEN
            }
            true
        }
        return result
    }

    /**
     * Step 2 of the order (design 5.3): the request's signed txid, before the send is registered, with what was approved
     * ([payee], [amount] in the request's own unit, [fee] in satoshis) in the same commit. Only on the request [expected] (the one the screen reviews): another
     * request stored since is never written over, and the send then does not go.
     */
    fun setSigned(expected: WaitingSend.Id, txid: String, payee: String, amount: Long, fee: Long): Boolean = update { r ->
        if (r.id != expected || !WaitingSend.isTxid(txid) || r.signed || payee.isBlank() || payee.any(Char::isWhitespace) || amount <= 0L || fee < 0L) null
        else r.copy(signedTxid = txid, signedPayee = payee, signedAmount = amount, signedFee = fee)
    }

    /** The send of [txid] is not in the wallet and never will be from this try: a plain request again. [notFound]: say
     *  once that an earlier try could not be found. */
    fun clearSigned(txid: String, notFound: Boolean = false): Boolean =
        update { r -> if (r.signedTxid != txid) null else r.copy(signedTxid = "", signedPayee = "", signedAmount = 0L, signedFee = 0L, notFound = r.notFound || notFound) }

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

    /** PR 10: a notification is about to say that the request [expected] is ready. False: not written, said already,
     *  or another request is held now, so nothing is shown. */
    fun tellReady(expected: WaitingSend.Id): Boolean = locked {
        val now = read()
        now.request?.id == expected && !now.readyTold && writeLocked { it.putInt(READY_TOLD, Told.said(held()?.get(READY_TOLD))) }
    }

    /** PR 10: the request [expected] is known not to be ready any more, so it may be said again ([Told]). True when there
     *  was nothing to write, or it landed. */
    fun untellReady(expected: WaitingSend.Id): Boolean = locked {
        val times = if (read().request?.id == expected) Told.notSo(held()?.get(READY_TOLD)) else null
        times == null || writeLocked { it.putInt(READY_TOLD, times) }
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
                is Int -> e.putInt(key, value)
            }
            e.commit()
        }
    }

    companion object {
        const val BASE = "dgb_waiting_send"
        private const val OWNER = "owner"
        private const val REQUEST = "request"
        private const val UNREADABLE = "unreadable_removed"
        /** Beside the request, not in its layout: it goes when another request is stored. */
        private const val READY_TOLD = "ready_told"
        /** A DGB request: the 13-field layout of PR 6, unchanged, so a build before PR 9 and this one read each other's. */
        private const val VERSION_DGB = "2"
        /** A DigiDollar or DigiAsset request (PR 9). A build before it does not know the version, so it reads the request
         *  as unreadable and says so once: it never shows or reviews cents or asset units as satoshis. */
        private const val VERSION_TOKEN = "3"
        private const val REBUILT = "r"
        private const val NOT_FOUND = "n"

        private fun prefsOf(context: Context, scope: WalletScope): SharedPreferences =
            context.getSharedPreferences(WalletStores.prefsName(BASE, scope), Context.MODE_PRIVATE)

        // 2: "2|DGB|sats|askedAt|flags|behind|signed|signedAmount|signedFee|assetId (empty)|payee|signedPayee|note"
        // 3: "3|kind|amount|askedAt|flags|behind|signed|signedAmount|signedFee|assetId|decimals|assetName|payee|signedPayee|note"
        // The note last, so whatever it holds cannot shift a field; the name holds no separator (storedName).
        internal fun encode(r: WaitingSend): String {
            val token = r.kind != WaitingSend.Kind.DGB
            val asset = r.kind == WaitingSend.Kind.ASSET
            return (
                listOf(
                    if (token) VERSION_TOKEN else VERSION_DGB, r.kind.name, r.amount, r.askedAtMs,
                    (if (r.historyRebuilt) REBUILT else "") + (if (r.notFound) NOT_FOUND else ""),
                    r.behindTxid, r.signedTxid, if (r.signed) r.signedAmount else "", if (r.signed) r.signedFee else "",
                    r.assetId,
                ) + (if (token) listOf(if (asset) r.decimals else "", if (asset) WaitingSend.storedName(r.assetName) else "") else emptyList()) +
                    listOf(r.payee, if (r.signed) r.signedPayee else "", r.note)
            ).joinToString("|")
        }

        /** Null for anything that is not a request this build can stand behind: its own checks (5.3, 7.1). */
        internal fun decode(value: Any?): WaitingSend? {
            val raw = value as? String ?: return null
            val token = raw.startsWith("$VERSION_TOKEN|")
            val p = when {
                token -> raw.split('|', limit = 15).takeIf { it.size == 15 }
                raw.startsWith("$VERSION_DGB|") -> raw.split('|', limit = 13).takeIf { it.size == 13 }?.let { it.take(10) + listOf("", "") + it.drop(10) }
                else -> null
            } ?: return null
            val kind = WaitingSend.Kind.entries.firstOrNull { it.name == p[1] } ?: return null
            // Each kind has its one version: an amount is never read in another kind's unit.
            if (token != (kind != WaitingSend.Kind.DGB)) return null
            val amount = p[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val asked = p[3].toLongOrNull()?.takeIf { it > 0L } ?: return null
            if (p[4].any { it.toString() != REBUILT && it.toString() != NOT_FOUND }) return null
            val behind = p[5].takeIf(WaitingSend::isTxid) ?: return null
            val signed = p[6].takeIf { it.isEmpty() || WaitingSend.isTxid(it) } ?: return null
            val decimals = if (kind == WaitingSend.Kind.ASSET) {
                if (!WaitingSend.isAssetId(p[9])) return null
                p[10].toIntOrNull()?.takeIf { it in 0..AssetQuantity.MAX_DIVISIBILITY } ?: return null
            } else {
                if (p[9].isNotEmpty() || p[10].isNotEmpty() || p[11].isNotEmpty()) return null
                0
            }
            fun address(s: String) = s.takeIf { it.isNotBlank() && it.none(Char::isWhitespace) }
            val payee = address(p[12]) ?: return null
            // A signed txid comes with what was approved under it, and none without one.
            val signedAmount: Long; val signedFee: Long; val signedPayee: String
            if (signed.isEmpty()) {
                if (p[7].isNotEmpty() || p[8].isNotEmpty() || p[13].isNotEmpty()) return null
                signedAmount = 0L; signedFee = 0L; signedPayee = ""
            } else {
                signedAmount = p[7].toLongOrNull()?.takeIf { it > 0L } ?: return null
                signedFee = p[8].toLongOrNull()?.takeIf { it >= 0L } ?: return null
                signedPayee = address(p[13]) ?: return null
            }
            return WaitingSend(
                kind = kind, payee = payee, amount = amount, askedAtMs = asked, behindTxid = behind,
                note = p[14], assetId = p[9], signedTxid = signed,
                historyRebuilt = REBUILT in p[4], notFound = NOT_FOUND in p[4],
                signedPayee = signedPayee, signedAmount = signedAmount, signedFee = signedFee,
                decimals = decimals, assetName = p[11],
            )
        }
    }
}
