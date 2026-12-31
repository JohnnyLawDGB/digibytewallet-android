package app.aroundtheblock.wallet.core.reconcile

import android.content.Context
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.network.BoundedBody
import app.aroundtheblock.wallet.core.isTestnet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * JSON-RPC-over-HTTPS client for querying authoritative chain state from
 * a DigiByte full node. Used by ChainReconciliationService when the SPV
 * bloom scan misses UTXOs on known wallet addresses.
 *
 * Default endpoint: api.digiscope.me (cert-pinned). Users can override
 * via Settings to point at their own node (sovereignty path).
 *
 * The endpoint wraps two DGB RPC calls server-side:
 *  - scantxoutset / getaddressesutxos — returns UTXOs for an address list
 *  - getrawtransaction — returns raw tx hex for each UTXO's parent tx
 *
 * We request both in a single round-trip to minimize client→server latency.
 */
class DgbNodeClient internal constructor(
    private val context: Context,
    /**
     * The client every request is derived from. Required, with no default: in the app it is the
     * shared client (Hilt's provider is the one place this class is built), which carries the
     * Tor routing and the DigiScope pins. A client made here would carry neither, so a reconcile
     * started with Tor on would leave from the device's own address.
     */
    private val baseClient: OkHttpClient,
    /**
     * The one endpoint every request goes to, whatever `custom_rpc_endpoint` holds now, or null to
     * read the setting per request. Set by [digiScopeOnly] and [ownNodeOnly].
     */
    private val pinnedEndpoint: String?,
) {
    constructor(context: Context, baseClient: OkHttpClient) : this(context, baseClient, null)

    companion object {
        /**
         * A client that always asks DigiScope ([DEFAULT_BASE_URL], pinned), whatever
         * `custom_rpc_endpoint` holds: a lookup the user addressed to DigiScope never reaches their
         * own node, and the own node's address never appears in it.
         */
        fun digiScopeOnly(context: Context, client: OkHttpClient): DgbNodeClient =
            DgbNodeClient(context, client, DEFAULT_BASE_URL)

        /**
         * A client that always asks [endpoint], the own node the user picked, captured when they
         * picked it: clearing or changing `custom_rpc_endpoint` afterwards never sends a later
         * request to DigiScope. A blank [endpoint] is refused ([IllegalArgumentException]); there
         * is no fallback.
         */
        fun ownNodeOnly(context: Context, client: OkHttpClient, endpoint: String): DgbNodeClient {
            val pinned = endpoint.trim().trimEnd('/')
            require(pinned.isNotEmpty()) { "no own node endpoint" }
            return DgbNodeClient(context, client, pinned)
        }

        const val DEFAULT_BASE_URL = "https://api.digiscope.me/api"
        private const val PREFS_NAME = "dgb_reconcile"
        private const val KEY_CUSTOM_ENDPOINT = "custom_rpc_endpoint"
        private const val MAX_ADDRS_PER_REQUEST = 500 // server-side cap
        private const val JSON = "application/json; charset=utf-8"

        // The most each answer may be. One over is "could not read", the same as an unreachable
        // backend, and is never held whole. The same caps apply to a user's own endpoint.

        /** A reconcile batch: 500 addresses' unspent outputs, each with its parent transaction's hex. */
        internal const val RECONCILE_BODY_BYTES = 32L * 1024 * 1024

        /** Address history, of one address or of a batch of 500: (txid, height) pairs. */
        internal const val HISTORY_BODY_BYTES = 16L * 1024 * 1024

        /** One explorer answer (a transaction, a block, a DigiDollar address) or one raw transaction. */
        internal const val EXPLORER_BODY_BYTES = 8L * 1024 * 1024

        /** Path segments at or above this length are treated as an identifier and dropped.
         *  DGB legacy addresses are 34 chars, bech32 ~42, txids 64; the fixed route words
         *  this client uses ("address-history", "reconcile", "explorer") are all shorter. */
        private const val IDENTIFIER_MIN_LEN = 20

        /** DigiScope answers it when a wallet has more unspent outputs than it will look up. */
        private const val HTTP_TOO_LARGE = 413

        /**
         * Strip user-identifying path segments and any query string from a URL bound for a log.
         *
         * WHY. Every failure path in this client logs its URL, and one of the routes is
         * `/rpc/address-history/<address>` — so a network blip put one of the user's addresses
         * in logcat. An address is the most linkable thing this app holds, and the codebase
         * already redacts it from Digi-ID logs.
         *
         * WHAT IT KEEPS, deliberately. Scheme, host, port and the route shape all survive. A
         * log line reading only "a request failed" would make the next outage harder to
         * diagnose than the leak was worth, and own-node users — the ones most likely to be
         * debugging their own setup — need to see which host and port were dialled.
         *
         * Runs on a failure path, so it never throws: anything unparseable degrades to a
         * constant rather than falling back to the raw string, since "unparseable" is exactly
         * when the contents are least predictable.
         */
        internal fun redactUrl(url: String): String {
            val parsed = url.toHttpUrlOrNull() ?: return "<unparseable url>"
            val path = parsed.pathSegments.joinToString("/") { seg ->
                if (seg.length >= IDENTIFIER_MIN_LEN) "<redacted>" else seg
            }
            val query = if (parsed.querySize > 0) "?<redacted>" else ""
            val port = if (parsed.port != HttpUrl.defaultPort(parsed.scheme)) ":${parsed.port}" else ""
            return "${parsed.scheme}://${parsed.host}$port/$path$query"
        }
    }

    /** OkHttp client with cert pinning for the default digiscope.me endpoint. Derived from
     *  [baseClient], so the Tor routing applies; the base already pins the same host. */
    private val pinnedClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS) // scantxoutset takes 20–60s on the server
        // The shared client caps a whole call at 45 s; a scan batch needs longer.
        .callTimeout(120, TimeUnit.SECONDS)
        // Shared pin set — see app.aroundtheblock.wallet.core.network.DigiScopePins. Pinning the
        // LE intermediate (not just the leaf) survives routine ~90-day leaf renewals;
        // a stale leaf-only pin previously killed "Scan for missing funds" for everyone.
        .certificatePinner(app.aroundtheblock.wallet.core.network.DigiScopePins.certificatePinner())
        // A redirect would carry the wallet's addresses to a host the pins do not cover (row 30, R4).
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val unpinnedClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    // `custom_rpc_endpoint` is a device setting every wallet must see, so it stays in legacy's
    // `dgb_reconcile<net>` whichever wallet is active.
    private val prefs = context.getSharedPreferences(
        WalletStores.prefsName(PREFS_NAME, WalletScope.legacy(isTestnet(context))),
        Context.MODE_PRIVATE,
    )

    /** The active endpoint. Defaults to digiscope.me; can be user-overridden; fixed for [digiScopeOnly] and [ownNodeOnly]. */
    fun endpoint(): String =
        pinnedEndpoint ?: customEndpoint() ?: DEFAULT_BASE_URL

    /** Whose answer a request gets now: the network and the endpoint. Answers are never shared across it. */
    fun answerSource(): String = "${if (isTestnet(context)) "testnet" else "mainnet"}|${endpoint()}"

    /** The user's own node (`custom_rpc_endpoint`, trimmed, without a trailing slash), or null when none is set. */
    fun customEndpoint(): String? =
        prefs.getString(KEY_CUSTOM_ENDPOINT, null)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    fun setCustomEndpoint(url: String?) {
        prefs.edit().apply {
            if (url.isNullOrBlank()) remove(KEY_CUSTOM_ENDPOINT)
            else putString(KEY_CUSTOM_ENDPOINT, url.trim())
            apply()
        }
    }

    /** Select the right OkHttp client for the current endpoint. A user running their own node
     *  gets standard TLS (their choice of CA) — the pins apply only to the DigiScope host, which
     *  is pinned on whichever client reaches it. Both clients route through Tor when it is on. */
    private fun client(url: String): OkHttpClient =
        if (url.startsWith(DEFAULT_BASE_URL)) pinnedClient else unpinnedClient

    /**
     * Ask the node to enumerate UTXOs on this address list AND return raw
     * parent-tx hex for each UTXO in one round-trip.
     *
     * Returns null on any failure (network, auth, parse, empty).
     *
     * Batches addresses at 500/request to stay under server-side limits.
     */
    suspend fun reconcileAddresses(addresses: List<String>): ReconcileResult? = reconcileAnswer(addresses).orNull()

    /** [reconcileAddresses], saying apart a wallet the server will not take for its size (SCAN-413-WORDS). */
    suspend fun reconcileAnswer(addresses: List<String>): NodeAnswer<ReconcileResult> =
        withContext(Dispatchers.IO) {
            if (addresses.isEmpty()) return@withContext NodeAnswer.Read(ReconcileResult(emptyList(), emptyMap(), 0))

            val allUtxos = mutableListOf<UtxoEntry>()
            val allRawTxs = mutableMapOf<String, RawTxEntry>()
            var chainHeight = 0L

            for (batch in addresses.chunked(MAX_ADDRS_PER_REQUEST)) {
                val partial = when (val answer = requestBatch(batch)) {
                    is NodeAnswer.Read -> answer.value
                    NodeAnswer.TooLarge -> return@withContext NodeAnswer.TooLarge
                    NodeAnswer.Failed -> return@withContext NodeAnswer.Failed
                }
                allUtxos += partial.utxos
                allRawTxs.putAll(partial.rawTxs)
                if (partial.chainHeight > chainHeight) chainHeight = partial.chainHeight
            }
            NodeAnswer.Read(ReconcileResult(allUtxos, allRawTxs, chainHeight))
        }

    /**
     * Look up a transaction's confirming block height + time via the explorer
     * endpoints ({endpoint}/explorer/tx/:txid → blockhash + confirmations, then
     * /explorer/block/:hash → height). Returns null if unknown, still
     * unconfirmed, or on any network/parse error.
     *
     * Used by the txid-driven confirmation-reconcile to promote a stuck-"Pending"
     * tx the address/UTXO reconcile can't surface — e.g. a 0-value DigiDollar
     * token output a dust filter omits from scantxoutset. Driven by the wallet's
     * own pending txids, not the node's UTXO set, so it never misses such a tx.
     */
    suspend fun txConfirmation(txid: String): TxConfirmation? = withContext(Dispatchers.IO) {
        val tx = httpGetJson("${endpoint()}/explorer/tx/$txid", EXPLORER_BODY_BYTES) ?: return@withContext null
        val blockhash = tx.optString("blockhash", "")
        val confirmations = tx.optLong("confirmations", 0L)
        if (blockhash.isEmpty() || confirmations <= 0L) return@withContext null // still unconfirmed
        val blocktime = tx.optLong("blocktime", tx.optLong("time", 0L))
        val block = httpGetJson("${endpoint()}/explorer/block/$blockhash", EXPLORER_BODY_BYTES) ?: return@withContext null
        val height = block.optLong("height", 0L)
        if (height <= 0L) return@withContext null
        TxConfirmation(height, blocktime)
    }

    /**
     * What the node knows of [txid] (4.1.3, review R8): confirmed, in its mempool, or unknown to it --
     * [TxNetworkStatus.UNKNOWN] only for the explorer's own "Transaction not found" 404, so a
     * misrouted or foreign endpoint, a server error or no network reads as
     * [TxNetworkStatus.UNAVAILABLE] and proves nothing.
     */
    suspend fun txNetworkStatus(txid: String): TxNetworkStatus = withContext(Dispatchers.IO) {
        val url = "${endpoint()}/explorer/tx/$txid"
        val req = Request.Builder().url(url).get().build()
        try {
            client(url).newCall(req).execute().use { resp ->
                val body = BoundedBody.text(resp.body, EXPLORER_BODY_BYTES)
                parseTxNetworkStatus(resp.code, body)
            }
        } catch (t: Throwable) {
            android.util.Log.w("DgbNodeClient", "GET ${redactUrl(url)} threw ${t::class.java.simpleName} (request or response parse failed)")
            TxNetworkStatus.UNAVAILABLE
        }
    }

    /**
     * Whether the pinned node shows an output still unspent ([parseSpendingAnswer]): true only for its
     * explicit `{"spent": false}` -- its UTXO set, mempool included, holds the output. Null on any
     * other answer.
     */
    suspend fun outputUnspent(txid: String, vout: Int): Boolean? = withContext(Dispatchers.IO) {
        val url = "${endpoint()}/explorer/spending/$txid/$vout"
        val req = Request.Builder().url(url).get().build()
        try {
            client(url).newCall(req).execute().use { resp ->
                parseSpendingAnswer(resp.code, BoundedBody.text(resp.body, EXPLORER_BODY_BYTES))
            }
        } catch (t: Throwable) {
            android.util.Log.w("DgbNodeClient", "GET ${redactUrl(url)} threw ${t::class.java.simpleName} (request or response parse failed)")
            null
        }
    }

    /**
     * True only when the network never took [txid] (4.1.3, review R8), on the evidence of the PINNED node
     * alone. The rule is the core's (BRStaleSendNextStep in BRStaleSend.h, which iOS calls too): it says
     * which question comes next -- the txid, then each of [inputs] in order -- and when to stop; this
     * function only asks them. Today's rule: a custom endpoint (it may be blocksonly or keep no
     * transaction index) and a send with no inputs are never asked; the node's own "Transaction not
     * found" for the txid, AND every input still unspent in its UTXO set (mempool included) by its
     * explicit answer, stopping at the first that is not. A send the network did take has its inputs
     * spent there, confirmed or not, so the second half catches a node that merely failed to index it.
     * At most one question for the txid and one per input; past that, or on a step this code does not
     * know, the answer is false (the send is kept).
     */
    suspend fun sendNeverRelayed(txid: String, inputs: List<Pair<String, Int>>): Boolean {
        val pinned = endpoint() == DEFAULT_BASE_URL
        var txStatus = STALE_TX_NOT_ASKED
        var asked = 0
        var lastAnswer = STALE_INPUT_NO_ANSWER
        for (question in 0 until inputs.size + 2) {
            when (NativeBridge.staleSendNextStep(pinned, inputs.size, txStatus, asked, lastAnswer)) {
                STALE_STEP_ASK_TX -> txStatus = staleTxCode(txNetworkStatus(txid))
                STALE_STEP_ASK_INPUT -> {
                    val (t, v) = inputs.getOrNull(asked) ?: return false
                    lastAnswer = staleInputCode(outputUnspent(t, v))
                    asked++
                }
                STALE_STEP_NEVER_RELAYED -> return true
                else -> return false
            }
        }
        return false
    }

    /**
     * History of every confirmed tx touching [address], via the ElectrumX-backed
     * {endpoint}/rpc/address-history/:address endpoint. Unlike the UTXO-based
     * reconcile this returns 0-value (DigiDollar) and fully-spent (asset marker)
     * txs for all four address types — the taproot/DD case scantxoutset misses.
     * Returns null on network/parse failure.
     */
    suspend fun addressHistory(address: String): List<AddressTx>? = withContext(Dispatchers.IO) {
        val root = httpGetJson("${endpoint()}/rpc/address-history/$address", HISTORY_BODY_BYTES) ?: return@withContext null
        parseAddressHistory(root)
    }

    /**
     * BATCH address history: POST the whole address list to
     * {endpoint}/rpc/address-history and get back the deduped (txid, height)
     * union in ONE round-trip per [MAX_ADDRS_PER_REQUEST]. Replaces the
     * per-address GET loop that fired ~1 request/address and blew past the
     * server's 500/15min limiter (429 storm). Returns null on any failure.
     */
    suspend fun addressHistoryBatch(addresses: List<String>): HistoryBatch? = addressHistoryAnswer(addresses).orNull()

    /** [addressHistoryBatch], saying apart a wallet the server will not take for its size (SCAN-413-WORDS). */
    suspend fun addressHistoryAnswer(addresses: List<String>): NodeAnswer<HistoryBatch> =
        withContext(Dispatchers.IO) {
            if (addresses.isEmpty()) return@withContext NodeAnswer.Read(HistoryBatch(emptyList(), complete = true))
            val out = ArrayList<AddressTx>()
            var complete = true
            for (chunk in addresses.chunked(MAX_ADDRS_PER_REQUEST)) {
                val payload = JSONObject().apply { put("addresses", JSONArray(chunk)) }
                val root = when (val answer = httpPostJson("${endpoint()}/rpc/address-history", payload, HISTORY_BODY_BYTES)) {
                    is NodeAnswer.Read -> answer.value
                    NodeAnswer.TooLarge -> return@withContext NodeAnswer.TooLarge
                    NodeAnswer.Failed -> return@withContext NodeAnswer.Failed
                }
                if (root.optBoolean("tooLarge", false)) return@withContext NodeAnswer.TooLarge
                // The server names how many addresses it looked at. A count other than what was
                // sent is a short answer: its transactions are real and are kept (the backstop still
                // imports them), but the chunk did not cover every address, so neither does the
                // pass. A count that is not a whole number is no answer.
                when (historyBatchCount(root, chunk)) {
                    HistoryBatchCount.MATCHES -> Unit
                    HistoryBatchCount.SHORT -> complete = false
                    HistoryBatchCount.UNREADABLE -> return@withContext NodeAnswer.Failed
                }
                out += parseAddressHistory(root) ?: return@withContext NodeAnswer.Failed
            }
            NodeAnswer.Read(HistoryBatch(out, complete))
        }

    /**
     * Fetch a tx's raw hex + block time from {endpoint}/explorer/tx/:txid, packed
     * with the [height] the caller already learned from address-history (the
     * explorer/tx body exposes blockhash+confirmations but no direct height).
     * The height satisfies BRWallet's dust-pending gate on 0-value DD credits.
     * Returns null on network/parse failure.
     */
    suspend fun fetchRawTx(txid: String, height: Long): RawTxEntry? = withContext(Dispatchers.IO) {
        val root = httpGetJson("${endpoint()}/explorer/tx/$txid", EXPLORER_BODY_BYTES) ?: return@withContext null
        parseRawTxResponse(root, height)
    }

    /**
     * A transaction's raw bytes, for locating a DigiDollar token output inside it.
     *
     * The DigiDollar endpoint gives a balance and a txid; spending needs the vout and the
     * scriptPubKey, which only the transaction itself carries.
     *
     * Null on any failure. The caller must treat that as "could not read" rather than "no such
     * output" — a transaction we cannot fetch may well hold the dollars we are looking for.
     */
    suspend fun fetchRawTransaction(txid: String): ByteArray? = withContext(Dispatchers.IO) {
        val root = httpGetJson("${endpoint()}/tx/raw/$txid", EXPLORER_BODY_BYTES) ?: return@withContext null
        val hex = root.optString("hex").takeIf { it.isNotEmpty() }
            ?: root.optString("rawtx").takeIf { it.isNotEmpty() }
            ?: return@withContext null
        runCatching {
            if (hex.length % 2 != 0) return@withContext null
            ByteArray(hex.length / 2) {
                ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte()
            }
        }.getOrNull()
    }

    /**
     * What a DigiDollar address holds, and which transactions it came from.
     *
     * A separate call because the ordinary UTXO path cannot see DigiDollar at all: the token
     * output carries ZERO satoshis — the cents live in the transaction's OP_RETURN — and the
     * reconcile endpoint filters zero-value outputs out of the UTXO set. Measured on mainnet, a
     * taproot address holding $1.00 answers `balance 0, utxo_count 0` through reconcile while
     * this endpoint reports its cents against the same key.
     *
     * @param ddAddress the "DD…" form of the taproot key. The endpoint is keyed by that encoding,
     *                  not by the dgb1p form the scan derives — they are the same output key
     *                  written two ways.
     * @return null when the lookup could not be made at all. That is distinct from a confident
     *         zero, and the caller must not read it as "holds no dollars" — the same rule the
     *         reconcile path follows for an unreachable backend.
     */
    suspend fun digiDollarHolding(ddAddress: String): DigiDollarHoldingResult? =
        withContext(Dispatchers.IO) {
            val root = httpGetJson("${endpoint()}/explorer/address/$ddAddress", EXPLORER_BODY_BYTES)
                ?: return@withContext null
            if (root.optString("type") != "dd_address") return@withContext null
            val r = root.optJSONObject("result") ?: return@withContext null
            // A balance the server says it could not derive, or did not give as a number, is a
            // lookup that was not made: null, never the zero a missing field would default to. The
            // quick start shows and stores this figure, so a defaulted zero would read as "checked,
            // holds none". An answer without the flag (an older backend) is taken at its balance.
            if (r.has("balance_derivable") && r.opt("balance_derivable") != true) return@withContext null
            val cents = (r.opt("dd_balance_cents") as? Number)?.toLong() ?: return@withContext null

            val txids = mutableListOf<String>()
            r.optJSONArray("transactions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.optString("txid")?.takeIf { it.isNotEmpty() }?.let { txids += canonicalTxid(it) }
                }
            }
            DigiDollarHoldingResult(
                cents = cents,
                unspentCount = r.optInt("unspent_count", 0),
                txids = txids,
            )
        }

    /** GET a URL and parse the body as a JSON object. Null on non-2xx, no body or
     *  one over [cap] bytes, parse error, or network failure (logged). Uses the same
     *  cert-pinned client selection as the reconcile POST. */
    private fun httpGetJson(url: String, cap: Long): JSONObject? {
        val req = Request.Builder().url(url).get().build()
        return try {
            client(url).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    android.util.Log.w("DgbNodeClient", "GET ${redactUrl(url)} returned HTTP ${resp.code}")
                    return null
                }
                val body = BoundedBody.text(resp.body, cap) ?: run {
                    android.util.Log.w("DgbNodeClient", "GET ${redactUrl(url)}: no body, or over $cap bytes")
                    return null
                }
                JSONObject(body)
            }
        } catch (t: Throwable) {
            android.util.Log.w("DgbNodeClient", "GET ${redactUrl(url)} threw ${t::class.java.simpleName} (request or response parse failed)")
            null
        }
    }

    /** POST a JSON body and parse the response as a JSON object. [NodeAnswer.TooLarge]
     *  on a 413; [NodeAnswer.Failed] on any other non-2xx, no body or one over [cap] bytes, parse error,
     *  or network failure (logged). Same
     *  cert-pinned client selection as the GET/reconcile paths. */
    private fun httpPostJson(url: String, payload: JSONObject, cap: Long): NodeAnswer<JSONObject> {
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON.toMediaType()))
            .build()
        return try {
            client(url).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    android.util.Log.w("DgbNodeClient", "POST ${redactUrl(url)} returned HTTP ${resp.code}")
                    return refusedBy(resp.code)
                }
                val body = BoundedBody.text(resp.body, cap) ?: run {
                    android.util.Log.w("DgbNodeClient", "POST ${redactUrl(url)}: no body, or over $cap bytes")
                    return NodeAnswer.Failed
                }
                NodeAnswer.Read(JSONObject(body))
            }
        } catch (t: Throwable) {
            android.util.Log.w("DgbNodeClient", "POST ${redactUrl(url)} threw ${t::class.java.simpleName} (request or response parse failed)")
            NodeAnswer.Failed
        }
    }

    private fun requestBatch(addresses: List<String>): NodeAnswer<ReconcileResult> {
        val url = "${endpoint()}/wallet/reconcile"
        val payload = JSONObject().apply {
            put("addresses", JSONArray(addresses))
        }
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON.toMediaType()))
            .build()

        return try {
            client(url).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    android.util.Log.w(
                        "DgbNodeClient",
                        "reconcile ${redactUrl(url)} returned HTTP ${resp.code}"
                    )
                    return refusedBy(resp.code)
                }
                val body = BoundedBody.text(resp.body, RECONCILE_BODY_BYTES)
                if (body == null) {
                    android.util.Log.w("DgbNodeClient", "reconcile ${redactUrl(url)}: no body, or over $RECONCILE_BODY_BYTES bytes")
                    return NodeAnswer.Failed
                }
                parseReconcileResponse(body)?.let { NodeAnswer.Read(it) } ?: NodeAnswer.Failed
            }
        } catch (t: Throwable) {
            // K1-RECOVERY: the class and a fixed reason only. An org.json message quotes the offending
            // value (an address, an amount) and so would its stack trace; neither is logged.
            android.util.Log.w(
                "DgbNodeClient",
                "reconcile ${redactUrl(url)} threw ${t::class.java.simpleName} (request or response parse failed)",
            )
            NodeAnswer.Failed
        }
    }

    /** A request the server refused with [code]: 413 is its word for "too large", never a network fault. */
    private fun refusedBy(code: Int): NodeAnswer<Nothing> =
        if (code == HTTP_TOO_LARGE) NodeAnswer.TooLarge else NodeAnswer.Failed

    private fun parseReconcileResponse(body: String): ReconcileResult? {
        // An answer of the largest accepted size can fail to parse for want of memory. That is
        // not a malformed answer, so it is said apart in the log (the size only, never the text).
        val root = try {
            JSONObject(body)
        } catch (e: OutOfMemoryError) {
            android.util.Log.w("DgbNodeClient", "reconcile: out of memory parsing an answer of ${body.length} chars")
            return null
        } catch (e: Exception) {
            return null
        }
        val utxosJson = root.optJSONArray("utxos") ?: return null
        val rawTxsJson = root.optJSONObject("rawTxs") ?: JSONObject()
        val height = root.optLong("height", 0L)

        val utxos = mutableListOf<UtxoEntry>()
        for (i in 0 until utxosJson.length()) {
            val u = utxosJson.getJSONObject(i)
            utxos += UtxoEntry(
                txid = canonicalTxid(u.getString("txid")),
                vout = u.getInt("vout"),
                amountSatoshi = u.getLong("amountSatoshi"),
                address = u.getString("address"),
                blockHeight = u.getLong("height"),
                scriptPubKeyHex = u.optString("scriptPubKey", "").ifEmpty { null },
            )
        }

        val rawTxs = mutableMapOf<String, RawTxEntry>()
        val keys = rawTxsJson.keys()
        while (keys.hasNext()) {
            // Keyed by the wallet's spelling of the txid (UTXO-DEDUP-CASE), so a row finds its parent
            // by a plain lookup. A parent listed under two spellings is one entry, the first read;
            // whichever it is, its bytes are bound to the txid before they are used (RawTxBinding).
            val key = keys.next()
            val txid = canonicalTxid(key)
            if (txid in rawTxs) continue
            val entry = rawTxsJson.getJSONObject(key)
            rawTxs[txid] = RawTxEntry(
                hex = entry.getString("hex"),
                blockHeight = entry.getLong("height"),
                blockTime = entry.getLong("time"),
            )
        }
        return ReconcileResult(utxos, rawTxs, height)
    }
}

/** What the node made of a batch request. [TooLarge] is the server's refusal of the wallet's size, which
 *  trying again or another network does not change; [Failed] is everything else that is not an answer. */
sealed interface NodeAnswer<out T> {
    data class Read<T>(val value: T) : NodeAnswer<T>
    data object TooLarge : NodeAnswer<Nothing>
    data object Failed : NodeAnswer<Nothing>

    fun orNull(): T? = when (this) {
        is Read -> value
        TooLarge, Failed -> null
    }
}

/** One UTXO from the node's view. [txid] is in the wallet's spelling ([canonicalTxid]) when the row
 *  came from [DgbNodeClient]. */
data class UtxoEntry(
    val txid: String,
    val vout: Int,
    val amountSatoshi: Long,
    val address: String,
    val blockHeight: Long,
    /** Hex-encoded scriptPubKey, needed by the legacy-path sweeper to
     *  tell BRTransaction how each input is locked. Null for older
     *  backend responses; falls back to null-safe paths. */
    val scriptPubKeyHex: String? = null,
)

/**
 * A DigiDollar address's holdings, from the backend's DD-aware endpoint.
 *
 * [cents] is enough to TELL someone what they hold; moving it needs an outpoint, which means
 * fetching each transaction and locating the zero-value P2TR output that pays the derived key —
 * see [app.aroundtheblock.wallet.core.recovery.DigiDollarHolding].
 */
data class DigiDollarHoldingResult(
    val cents: Long,
    val unspentCount: Int,
    val txids: List<String>,
)

/** Raw parent-tx entry — hex + block metadata needed for registration. */
data class RawTxEntry(
    val hex: String,
    val blockHeight: Long,
    val blockTime: Long,
)

data class ReconcileResult(
    val utxos: List<UtxoEntry>,
    val rawTxs: Map<String, RawTxEntry>,
    val chainHeight: Long,
)

/** A transaction's confirming block height + block time, from
 *  [DgbNodeClient.txConfirmation]. */
data class TxConfirmation(val height: Long, val time: Long)

/** What a node knows of one txid ([DgbNodeClient.txNetworkStatus]). */
enum class TxNetworkStatus { CONFIRMED, IN_MEMPOOL, UNKNOWN, UNAVAILABLE }

// BRStaleSend.h's codes (BRStaleSendTxStatus, BRStaleSendInputAnswer, BRStaleSendStep), passed to and
// from NativeBridge.staleSendNextStep. StaleSendCoreRuleGateTest reads each against the header.
internal const val STALE_TX_NOT_ASKED = 0
internal const val STALE_TX_CONFIRMED = 1
internal const val STALE_TX_IN_MEMPOOL = 2
internal const val STALE_TX_UNKNOWN = 3
internal const val STALE_TX_UNAVAILABLE = 4
internal const val STALE_INPUT_NO_ANSWER = 0
internal const val STALE_INPUT_UNSPENT = 1
internal const val STALE_INPUT_SPENT = 2
internal const val STALE_STEP_NOT_SHOWN = 0
internal const val STALE_STEP_NEVER_RELAYED = 1
internal const val STALE_STEP_ASK_TX = 2
internal const val STALE_STEP_ASK_INPUT = 3

/** A [TxNetworkStatus] as the core's BRStaleSendTxStatus. A name for each value; no decision. */
internal fun staleTxCode(status: TxNetworkStatus): Int = when (status) {
    TxNetworkStatus.CONFIRMED -> STALE_TX_CONFIRMED
    TxNetworkStatus.IN_MEMPOOL -> STALE_TX_IN_MEMPOOL
    TxNetworkStatus.UNKNOWN -> STALE_TX_UNKNOWN
    TxNetworkStatus.UNAVAILABLE -> STALE_TX_UNAVAILABLE
}

/** An [DgbNodeClient.outputUnspent] answer as the core's BRStaleSendInputAnswer. A name for each value; no decision. */
internal fun staleInputCode(unspent: Boolean?): Int = when (unspent) {
    true -> STALE_INPUT_UNSPENT
    false -> STALE_INPUT_SPENT
    null -> STALE_INPUT_NO_ANSWER
}

/** Pure: an `/explorer/spending/:txid/:vout` answer -- true for `{"spent": false}`, false for `{"spent": true}`, else null. */
internal fun parseSpendingAnswer(code: Int, body: String?): Boolean? {
    if (code !in 200..299) return null
    val json = body?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
    val spent = json.opt("spent") as? Boolean ?: return null
    return !spent
}

/** Pure: an `/explorer/tx/:txid` answer as a [TxNetworkStatus]. Unknown only for the explorer's own 404. */
internal fun parseTxNetworkStatus(code: Int, body: String?): TxNetworkStatus {
    val json = body?.let { runCatching { JSONObject(it) }.getOrNull() }
    return when {
        code == 404 && json?.optString("error", "") == "Transaction not found" -> TxNetworkStatus.UNKNOWN
        code in 200..299 && json != null ->
            if (json.optString("blockhash", "").isNotEmpty() && json.optLong("confirmations", 0L) > 0L)
                TxNetworkStatus.CONFIRMED else TxNetworkStatus.IN_MEMPOOL
        else -> TxNetworkStatus.UNAVAILABLE
    }
}

/** One confirmed tx touching an address, from the node's address-history. */
data class AddressTx(val txid: String, val height: Long)

/**
 * Pure: extract (txid, height) from a `/rpc/address-history` body (one address or a batch).
 *
 * Null when the body is not a history (DS-FAIL-NOT-EMPTY): no `transactions` array, an `error`
 * beside it, or the single-address route's `tooLarge` answer, whose empty array lists nothing it
 * read. The server sends the array on every answer it means, `[]` for an unused address, so
 * reading a missing one as "no transactions" turned an error page into a history that covers the
 * owned set, and the pass then cleared an abandoned compact-filter band over unread history.
 */
internal fun parseAddressHistory(root: JSONObject): List<AddressTx>? {
    if (!root.isNull("error") || root.optBoolean("tooLarge", false)) return null
    val txs = root.optJSONArray("transactions") ?: return null
    val out = ArrayList<AddressTx>(txs.length())
    for (i in 0 until txs.length()) {
        val t = txs.optJSONObject(i) ?: continue
        val txid = canonicalTxid(t.optString("txid", ""))
        if (txid.isBlank()) continue
        out += AddressTx(txid, t.optLong("height", 0L))
    }
    return out
}

/**
 * Pure: whether a batch `/rpc/address-history` answer looked at every address of [chunk]. The
 * server's `addressCount` is the number of distinct addresses it asked Electrum about (it drops the
 * ones its validator refuses), so a count other than what was sent is SHORT: its transactions are
 * kept, but it does not cover the chunk. An answer without the field (an older server, an own node)
 * MATCHES; one with a value that is not a whole number is UNREADABLE, no answer.
 *
 * What this cannot see: a server that counts an address it could not look up. DigiScope's did until 2026-12-23
 * (it now answers 503); another endpoint may still. [historyPassCovered] asks the answer for a transaction the
 * wallet already has.
 */
internal enum class HistoryBatchCount { MATCHES, SHORT, UNREADABLE }

internal fun historyBatchCount(root: JSONObject, chunk: List<String>): HistoryBatchCount {
    if (root.isNull("addressCount")) return HistoryBatchCount.MATCHES
    val counted = when (val raw = root.opt("addressCount")) {
        is Int -> raw.toLong()
        is Long -> raw
        else -> return HistoryBatchCount.UNREADABLE
    }
    return if (counted == chunk.toSet().size.toLong()) HistoryBatchCount.MATCHES else HistoryBatchCount.SHORT
}

/**
 * A batch address-history answer: the (txid, height) pairs that came back, and whether every
 * chunk's answer covered every address sent ([historyBatchCount]). An incomplete batch is still
 * imported; it only cannot mark the pass as covering the owned set.
 */
data class HistoryBatch(val transactions: List<AddressTx>, val complete: Boolean)

/**
 * Whether a history pass covered the owned set: every planned import landed ([importCovered])
 * AND the server's answer covered every address sent ([HistoryBatch.complete]) AND the server
 * looked at one address at least: when the wallet has confirmed transactions ([confirmedTxids]), the answer names one
 * of them. One, not all: the wallet may hold a transaction at an address the server does not index. So a server that
 * counts addresses it could not look up can still hide a part of its answer, or all of it from a wallet with no
 * confirmed transaction; DigiScope's answers 503 instead. The one predicate
 * `ChainReconciliationService` assigns `lastHistoryPassCovered` from.
 */
internal fun historyPassCovered(importCovered: Boolean, batch: HistoryBatch, confirmedTxids: Set<String>): Boolean =
    importCovered && batch.complete &&
        (confirmedTxids.isEmpty() || batch.transactions.any { it.txid in confirmedTxids })

/** Pure: pack a `/explorer/tx/:txid` body (hex + block time) with the height
 *  the caller learned from address-history. Null if hex absent. */
internal fun parseRawTxResponse(root: JSONObject, height: Long): RawTxEntry? {
    val hex = root.optString("hex", "")
    if (hex.isBlank()) return null
    val time = root.optLong("blocktime", root.optLong("time", 0L))
    return RawTxEntry(hex = hex, blockHeight = height, blockTime = time)
}
