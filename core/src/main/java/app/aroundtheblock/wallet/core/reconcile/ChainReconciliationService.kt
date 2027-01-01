package app.aroundtheblock.wallet.core.reconcile

import app.aroundtheblock.wallet.core.LogTag

import app.aroundtheblock.wallet.core.bridge.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Orchestrates node-verified balance reconciliation for the wallet.
 *
 * This is Path B of the "missing funds" fix: when the SPV bloom scan fails
 * to deliver merkleblocks for UTXOs on addresses the wallet already knows
 * about (stale peers, peer-side merkleblock drops, rescan no-op), the user
 * triggers reconciliation from Settings and we:
 *
 *   1. Dump the wallet's complete address set via JNI.
 *   2. Ask a DigiByte full node (default: digiscope.me) which UTXOs actually
 *      exist on those addresses.
 *   3. For each UTXO the wallet doesn't already have, fetch the parent tx's
 *      raw hex + block metadata and register it into BRWallet via JNI.
 *
 * Merkle-proof verification is deferred to v1.1 — for v1 the node is trusted
 * (it's cert-pinned to api.digiscope.me, or user-configured to their own
 * node). Once SPV headers are reliably on-device we'll upgrade to merkle
 * path verification so the reconcile is trust-minimized.
 */
class ChainReconciliationService(
    private val nodeClient: DgbNodeClient,
    /** Optional — when wired, reconcile also refreshes the local utxos
     *  table's asset rows via AssetManager.refreshAssetUtxosFromNetwork
     *  after the tx-import loop finishes. Closes the gap where reconcile
     *  imports the raw tx but the Assets tab stayed empty because the
     *  utxos table never got is_asset=1 rows (processAssetUtxo had no
     *  callers pre-v3.5.27). */
    private val assetManager: app.aroundtheblock.wallet.core.asset.AssetManager? = null,
    /** Optional — when wired, a reconcile whose address-history pass actually
     *  COVERED the owned set sets the `abandonedBandRecovered` signal
     *  ([CfAbandonmentStore.markRecovered]), clearing the abandoned-band banner and
     *  letting the wallet reach "Synced" again. Nullable + defaulted so existing
     *  pure-JVM constructions keep compiling; without it the reconcile still works,
     *  it just can't clear the surfacing. */
    private val appContext: android.content.Context? = null,
    /** TX-QUEUE PR 7 (design 6.2): keeps the height the node gave an unconfirmed send of the wallet, whatever the core
     *  then says of it ([app.aroundtheblock.wallet.core.send.ReportedConfirmations]). */
    private val keepReported: (txid: String, height: Long) -> Unit = { txid, height ->
        appContext?.let { ctx ->
            val marks = app.aroundtheblock.wallet.core.send.SendMarks(ctx, app.aroundtheblock.wallet.core.wallets.ActiveWallet.scope(ctx))
            app.aroundtheblock.wallet.core.send.ReportedConfirmations.keep(marks, txid, height)
        }
    },
) {

    /**
     * What the scan is doing. A name, never text: this module has no string resources, so the
     * screen words each stage in the user's language. RECOVERING_TX, QUERYING_NODE and
     * IMPORTING_TX carry counts in [State.Scanning].
     */
    enum class Stage { CHECKING_PENDING, SCANNING_HISTORY, READING_HISTORY, RECOVERING_TX, LISTING_ADDRESSES, TIDYING_ASSETS, QUERYING_NODE, IMPORTING_TX, COMPARING }

    /**
     * What came of the address-history half of a scan, the only half that finds a missing DigiDollar or
     * asset transaction. READ: the server answered for every address and all it named is in the wallet.
     * PARTIAL: an answer, but not that ([historyPassCovered]). NOT_READ: no answer. TOO_LARGE: the server
     * will not take a wallet of this size.
     */
    enum class HistoryHalf { READ, PARTIAL, NOT_READ, TOO_LARGE }

    /** Why a scan failed. TOO_LARGE: the server will not take a wallet of this size. ERROR is
     *  anything not named here: its [State.Failed.detail] is the
     *  exception's own text, which no language file can word. */
    enum class Failure { NO_ADDRESSES, NODE_REQUEST, TOO_LARGE, ERROR }

    sealed class State {
        object Idle : State()
        /**
         * @param current the item being worked on, 1-based (RECOVERING_TX, IMPORTING_TX), else 0
         * @param total   how many items there are (those two, and the address count of QUERYING_NODE), else 0
         */
        data class Scanning(
            val stage: Stage,
            val progress: Float = 0f,
            val current: Int = 0,
            val total: Int = 0,
        ) : State()
        data class Done(
            /** Distinct addresses sent to the node. */
            val scannedAddresses: Int,
            /** Distinct outputs the node reported. */
            val utxosSeenOnChain: Int,
            val txsImported: Int,
            /** Transactions the node returned that the wallet already held before this scan. */
            val alreadyKnown: Int,
            /** Sum of the distinct outputs the node reported, every class together. */
            val totalChainBalanceSat: Long,
            val historyTxsImported: Int = 0,
            /** Transactions the node returned that were neither held nor added (they do not
             *  touch the wallet, or did not parse). */
            val txsNotAdded: Int = 0,
            /** The node's outputs by the wallet's own classes; null when the wallet could not
             *  be asked (not loaded). */
            val partition: ScanPartition? = null,
            /** The lowest height the node reported that nothing the wallet holds can check
             *  (below its headers, or below where its scan starts), 0 = none. Transactions first
             *  seen there were not added: a rescan from this height proves them (4.1.3 row 1). */
            val unprovableFromHeight: Long = 0L,
            /** Without a default: a result must say what came of the history half (SCAN-HISTORY-UNSAID). */
            val history: HistoryHalf,
        ) : State() {
            /** What the result ends with. "No missing funds found" only when both halves were read. */
            val closing: Closing get() = when (history) {
                HistoryHalf.NOT_READ -> Closing.HISTORY_NOT_READ
                HistoryHalf.TOO_LARGE -> Closing.HISTORY_TOO_LARGE
                // Transactions the wallet cannot check: the same scan finds them again, only the rescan offered below helps.
                HistoryHalf.PARTIAL -> if (unprovableFromHeight > 0L) Closing.HISTORY_PARTIAL_RESCAN else Closing.HISTORY_PARTIAL
                HistoryHalf.READ ->
                    if (partition != null && partition.total(ScanClass.NOT_IN_WALLET).count == 0) Closing.NO_MISSING_FUNDS
                    else Closing.NOTHING
            }
        }
        data class Failed(val failure: Failure, val detail: String = "") : State()
    }

    enum class Closing { NO_MISSING_FUNDS, HISTORY_NOT_READ, HISTORY_PARTIAL, HISTORY_PARTIAL_RESCAN, HISTORY_TOO_LARGE, NOTHING }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Run the full reconcile cycle. Called from Settings UI. */
    suspend fun reconcile(): State = withContext(Dispatchers.IO) {
        try {
            // Txid-driven confirmation-reconcile FIRST, independent of the
            // address/UTXO reconcile below (and its early-returns): promote any
            // wallet tx still stuck at TX_UNCONFIRMED to its real confirming
            // height. Recovers a stuck-"Pending" tx the UTXO reconcile can't
            // surface — e.g. a 0-value DigiDollar token output a dust filter
            // omits from scantxoutset. Non-fatal.
            // Forget heights an earlier scan (or the automatic confirmation pass) left behind: the
            // answer below is this scan's own.
            runCatching { NativeBridge.takeUnprovableServerHeight() }
            _state.value = State.Scanning(Stage.CHECKING_PENDING)
            val promotedPending = runCatching { confirmPendingTransactions() }.getOrDefault(0)
            if (promotedPending > 0) {
                android.util.Log.i("ChainReconciliation",
                    "confirmation-reconcile promoted $promotedPending stuck-pending tx(s)")
            }

            // Address-history backstop: import every tx touching the owned set
            // that the CF scan skipped (0-value DD, spent asset markers, taproot
            // — all four address types), each WITH its confirming height. Unlike
            // confirmPendingTransactions this recovers a tx that fell out of the
            // wallet's set entirely, not just one stuck at Pending. Non-fatal.
            _state.value = State.Scanning(Stage.SCANNING_HISTORY)
            val historyImported = runCatching { reconcileAddressHistory() }.getOrDefault(0)
            if (historyImported > 0) {
                android.util.Log.i("ChainReconciliation",
                    "address-history reconcile imported $historyImported tx(s)")
            }
            // GATE 3 (paced-convoy fetch, spec Part E): the address-history pass is
            // the CF-INDEPENDENT one — it enumerates the whole owned address set and
            // imports every tx the node reports touching it, at ANY height, with its
            // confirming block. That, and only that, is what covers a compact-filter
            // band the B2 valve abandoned. The UTXO half below cannot: it only
            // surfaces outputs that are still unspent. So the recovered signal is
            // gated on [lastHistoryPassCovered] — a pass that reached the node AND
            // fetched every tx it planned to import — not on the reconcile returning
            // Done. Marking recovered on a partial pass would clear the banner and
            // flip the wallet to "Synced" over history that is still missing, which
            // is precisely the silent loss the valve is only tolerable without.
            if (lastHistoryPassCovered) markAbandonedBandRecovered()

            _state.value = State.Scanning(Stage.LISTING_ADDRESSES)
            // Each address once: the node answers per address occurrence, so a repeated
            // address would come back as repeated rows.
            val addrs = distinctAddresses(NativeBridge.dumpAllAddresses().trim().lines())
            if (addrs.isEmpty()) {
                val failed = State.Failed(Failure.NO_ADDRESSES)
                _state.value = failed
                return@withContext failed
            }

            // Tidy the asset rows FIRST, independently of the main reconcile: re-derive
            // spent-state from the native wallet. Rows at addresses we don't own are dropped
            // only by the sync service's gated maintenance tick (synced this session): here
            // the wallet may still be re-deriving its addresses. Local only — the listunspent-backed variant this replaced
            // POSTed the whole address set to an indexer (and had been 404ing besides).
            // Non-fatal if it fails.
            if (assetManager != null) {
                _state.value = State.Scanning(Stage.TIDYING_ASSETS, progress = 0.05f)
                runCatching { assetManager.reconcileAssetRowsLocally(pruneUnowned = false) }
                    .onFailure { /* non-fatal */ }
            }

            _state.value = State.Scanning(Stage.QUERYING_NODE, total = addrs.size)
            val result = when (val answer = nodeClient.reconcileAnswer(addrs)) {
                is NodeAnswer.Read -> answer.value
                NodeAnswer.TooLarge, NodeAnswer.Failed -> {
                    val failed = State.Failed(if (answer == NodeAnswer.TooLarge) Failure.TOO_LARGE else Failure.NODE_REQUEST)
                    _state.value = failed
                    return@withContext failed
                }
            }

            // Each outpoint once, before anything is counted or summed.
            val utxos = distinctOutpoints(result.utxos)
            if (utxos.size != result.utxos.size) {
                android.util.Log.i("ChainReconciliation",
                    "node reported ${result.utxos.size - utxos.size} repeated output row(s); counted once")
            }

            if (utxos.isEmpty()) {
                val done = State.Done(
                    scannedAddresses = addrs.size,
                    utxosSeenOnChain = 0,
                    txsImported = 0,
                    alreadyKnown = 0,
                    totalChainBalanceSat = 0L,
                    historyTxsImported = historyImported,
                    partition = classify(utxos),
                    unprovableFromHeight = takeUnprovableHeight(),
                    history = lastHistoryHalf,
                )
                _state.value = done
                return@withContext done
            }

            // Register every tx the backend returned, not just the parents
            // of current UTXOs. The backend's ElectrumX history includes
            // *spending* txs too — without registering those, BRWallet never
            // learns that a UTXO it thinks is unspent was already consumed
            // in a block the bloom scan missed, and displays a balance
            // higher than the real on-chain state forever. Reproduced
            // 2026-04-19: wallet showed 1.999887 DGB after the user spent
            // most of it; real balance was 0.045 because the spending tx's
            // merkleblock was never delivered to this SPV client.
            val uniqueTxids = result.rawTxs.keys.toList()
            var imported = 0
            var alreadyKnown = 0
            var notAdded = 0
            val totalBalance = utxos.sumOf { it.amountSatoshi }

            for ((idx, txid) in uniqueTxids.withIndex()) {
                _state.value = State.Scanning(
                    stage = Stage.IMPORTING_TX,
                    progress = (idx + 1).toFloat() / uniqueTxids.size,
                    current = idx + 1,
                    total = uniqueTxids.size,
                )
                val rawTx = result.rawTxs[txid] ?: continue
                // Held before this scan? Asked first, so "already in wallet" counts exactly that;
                // a `false` from the registration alone also means "does not touch the wallet".
                // A held transaction is still registered: that is what promotes one stuck at
                // pending to the confirming height the node reports.
                val heldBefore = runCatching { NativeBridge.getSerializedTransactionForHash(txid) != null }
                    .getOrDefault(false)
                // Registered only when the bytes ARE the transaction asked for: their id must be
                // the txid requested (BB-2026-10-09-susanto-f9). Anything else did not land.
                val rawBytes = runCatching { hexToBytes(rawTx.hex) }.getOrNull()
                    ?.takeIf { NativeBridge.rawTransactionId(it)?.equals(txid, ignoreCase = true) == true }
                val ok = rawBytes != null && NativeBridge.registerRawTransaction(
                    rawBytes, rawTx.blockHeight, rawTx.blockTime
                )
                when {
                    heldBefore -> alreadyKnown++
                    ok -> imported++
                    else -> notAdded++
                }
            }

            // Classify AFTER the import, so what this scan added is classified as the wallet now
            // holds it. Then try to prove the held remainders zero.
            _state.value = State.Scanning(Stage.COMPARING, progress = 1f)
            var partition = classify(utxos)
            if (partition != null && assetManager != null) {
                partition = proveHeldRemainders(
                    partition = partition,
                    prove = { u -> remainderWalk.proveLastOutputCarriesNoUnits(u.txid, u.vout) },
                    record = { txid -> assetManager.recordRemainderProof(txid) },
                    onVerdict = { u, verdict ->
                        android.util.Log.i("ChainReconciliation",
                            "remainder of ${LogTag.tx(u.txid)}:${u.vout}: $verdict")
                    },
                )
            }

            val done = State.Done(
                scannedAddresses = addrs.size,
                utxosSeenOnChain = utxos.size,
                txsImported = imported,
                alreadyKnown = alreadyKnown,
                totalChainBalanceSat = totalBalance,
                historyTxsImported = historyImported,
                txsNotAdded = notAdded,
                partition = partition,
                unprovableFromHeight = takeUnprovableHeight(),
                history = lastHistoryHalf,
            )
            _state.value = done
            done
        } catch (t: Throwable) {
            val failed = State.Failed(Failure.ERROR, t.message ?: t.javaClass.simpleName)
            _state.value = failed
            failed
        }
    }

    private fun takeUnprovableHeight(): Long =
        runCatching { NativeBridge.takeUnprovableServerHeight() }.getOrDefault(0L).coerceAtLeast(0L)

    /**
     * The node's outputs by the wallet's own partition; null when the wallet cannot answer.
     * Spendable / DigiDollar / immature / pending / held / not credited come from the native
     * balance rule ([NativeBridge.classifyOutpoints]); for a held output, the asset layer says
     * whether it is held for its units or because its remainder is unknown.
     */
    private suspend fun classify(utxos: List<UtxoEntry>): ScanPartition? {
        val lines = utxos.map { "${it.txid.lowercase()}|${it.vout}" }.toTypedArray()
        val codes = runCatching { NativeBridge.classifyOutpoints(lines) }.getOrNull()
        val walletOnly = runCatching { walletOnlyOf(NativeBridge.balanceCoinsNotListed(lines)) }.getOrNull()
        val balance = runCatching { NativeBridge.getBalance() }.getOrDefault(0L)
        return partitionScan(
            utxos = utxos,
            codes = codes,
            heldKind = { u -> heldKindOf(assetManager?.heldOutputFacts(u.txid.lowercase(), u.vout), u.vout) },
            walletOnly = walletOnly,
            walletBalanceSat = balance,
        )
    }

    /** One walk per service: outputs of one scan that share ancestry are read once. Reads the
     *  wallet's own copy first, then the node this scan already talks to; every transaction is
     *  accepted only when its bytes hash to the id asked for. */
    private val remainderWalk: app.aroundtheblock.wallet.core.asset.RemainderProofWalk by lazy {
        app.aroundtheblock.wallet.core.asset.RemainderProofWalk(
            fetch = { id -> fetchTransactionBytes(id) },
            txidOf = { NativeBridge.rawTransactionId(it) },
            parse = ::parseWalkTx,
        )
    }

    /** The first source whose bytes hash to [txid]; when none does, the last bytes any source
     *  gave (the walk then rejects them), or null. */
    private suspend fun fetchTransactionBytes(txid: String): ByteArray? {
        val sources: List<suspend () -> ByteArray?> = listOf(
            { runCatching { NativeBridge.getSerializedTransactionForHash(txid) }.getOrNull() },
            { nodeClient.fetchRawTransaction(txid) },
            { nodeClient.fetchRawTx(txid, 0L)?.hex?.let { runCatching { hexToBytes(it) }.getOrNull() } },
        )
        var lastSeen: ByteArray? = null
        for (source in sources) {
            val bytes = runCatching { source() }.getOrNull() ?: continue
            if (runCatching { NativeBridge.rawTransactionId(bytes) }.getOrNull()?.lowercase() == txid.lowercase()) {
                return bytes
            }
            lastSeen = bytes
        }
        return lastSeen
    }

    private fun parseWalkTx(bytes: ByteArray): app.aroundtheblock.wallet.core.asset.WalkTx? {
        val ins = NativeBridge.getRawTransactionInputs(bytes) ?: return null
        val outs = NativeBridge.getRawTransactionOutputs(bytes) ?: return null
        val inputs = ins.map { line ->
            val p = line.split("|", limit = 2)
            val vout = p.getOrNull(1)?.toLongOrNull() ?: return null
            if (p[0].length != 64) return null
            p[0].lowercase() to (if (vout > Int.MAX_VALUE) -1 else vout.toInt())
        }
        val scripts = outs.map { line ->
            val p = line.split("|", limit = 3)
            val hex = p.getOrNull(2) ?: return null
            if (hex.isEmpty()) ByteArray(0) else runCatching { hexToBytes(hex) }.getOrNull() ?: return null
        }
        return app.aroundtheblock.wallet.core.asset.WalkTx(inputs, scripts)
    }

    /** Run the local asset-row tidy-up if an AssetManager is wired in. Local only —
     *  spent-state from the native wallet; the ownership prune is left to the sync
     *  service's gated maintenance tick. */
    suspend fun reconcileAssetRowsLocallyIfPresent() {
        assetManager?.let { runCatching { it.reconcileAssetRowsLocally(pruneUnowned = false) } }
    }

    /**
     * Txid-driven confirmation-reconcile: for each wallet tx still at
     * TX_UNCONFIRMED, ask the node for its real confirming height ([DgbNodeClient.txConfirmation])
     * and promote it via [NativeBridge.confirmTransaction] (which re-runs the
     * balance update, releasing any withheld DigiDollar/asset credit). Driven by
     * the wallet's OWN pending list — not the node's UTXO set — so it recovers a
     * stuck-"Pending" tx the address/UTXO reconcile can't surface (e.g. a 0-value
     * DigiDollar token output). Returns the number of txs promoted.
     */
    suspend fun confirmPendingTransactions(): Int = confirmEach(
        pending = pendingOf(NativeBridge.getTransactionDetails()),
        ask = { nodeClient.txConfirmation(it) },
        keepReported = keepReported,
        confirm = { txid, conf -> NativeBridge.confirmTransaction(txid, conf.height, conf.time) },
    )

    /**
     * Address-HISTORY reconcile (the backstop): enumerate the full owned
     * address set, ask the node for every tx touching each address, and
     * register the ones the wallet is missing — WITH their confirming height,
     * so BRWallet's dust-pending gate releases 0-value DigiDollar and spent
     * asset markers the UTXO reconcile cannot surface. History-based, not
     * UTXO-based. Recovers a tx that fell out of the CF scan set entirely
     * (which confirmPendingTransactions — driven by the wallet's own pending
     * list — cannot). Returns the count imported.
     */
    suspend fun reconcileAddressHistory(): Int {
        lastHistoryPassCovered = false
        lastHistoryHalf = HistoryHalf.NOT_READ // until an answer says otherwise, a throw included
        // Each address once (the plan below already folds repeated txids; this keeps the request
        // itself to one mention per address).
        val addrs = distinctAddresses(NativeBridge.dumpAllAddresses().trim().lines())
        if (addrs.isEmpty()) return 0
        // UNCAPPED known set — load-bearing for the GATE-3 coverage proof, see
        // [knownTxidsForHistoryPlan]. getTransactionDetails() alone caps at the 100
        // most-recent txs, which would let a >100-tx wallet's older confirmed txids
        // ride into the import plan as duplicates and permanently sink `covered`.
        val allHashes = runCatching { NativeBridge.getAllTransactionHashes() }
            .onFailure { android.util.Log.w("ChainReconciliation", "getAllTransactionHashes threw", it) }
            .getOrNull()
        val details = NativeBridge.getTransactionDetails()
        if (isCappedKnownSetFallback(allHashes, details)) {
            // NEVER let this degrade silently — see [isCappedKnownSetFallback].
            android.util.Log.w("ChainReconciliation",
                "getAllTransactionHashes unavailable — falling back to the 100-CAPPED " +
                    "known set. On a wallet with >100 transactions the older confirmed " +
                    "txids will ride into the import plan as duplicates and sink the " +
                    "coverage proof, so an abandoned CF band can never be marked " +
                    "recovered (banner nags, Synced withheld) until this recovers.")
        }
        val known = knownTxidsForHistoryPlan(allHashes, details)
        _state.value = State.Scanning(Stage.READING_HISTORY, progress = 0.2f)
        // ONE batched POST per 500 addresses (not one GET per address) — stays
        // well under the server's request limiter that the per-address loop tripped.
        val history = when (val answer = nodeClient.addressHistoryAnswer(addrs)) {
            is NodeAnswer.Read -> answer.value
            NodeAnswer.TooLarge -> { lastHistoryHalf = HistoryHalf.TOO_LARGE; return 0 }
            NodeAnswer.Failed -> return 0
        }
        if (!history.complete) {
            android.util.Log.w("ChainReconciliation",
                "address-history answer named fewer addresses than were sent: importing what came back, pass not covered")
        }
        val toImport = planHistoryImport(listOf(history.transactions), known)
        val outcome = importPlannedHistory(
            toImport = toImport,
            fetch = { tx -> nodeClient.fetchRawTx(tx.txid, tx.height) },
            decodeHex = { hex -> runCatching { hexToBytes(hex) }.getOrNull() },
            register = { bytes, h, t -> NativeBridge.registerRawTransaction(bytes, h, t) },
            isTransaction = { bytes, txid ->
                NativeBridge.rawTransactionId(bytes)?.equals(txid, ignoreCase = true) == true
            },
            onProgress = { i, total ->
                _state.value = State.Scanning(
                    Stage.RECOVERING_TX,
                    progress = 0.5f + (i + 1).toFloat() / total * 0.5f,
                    current = i + 1,
                    total = total,
                )
            },
            onImported = { tx ->
                android.util.Log.i("ChainReconciliation", "history-recovered ${LogTag.tx(tx.txid)} @${tx.height}")
            },
        )
        // Coverage means: the node answered for the whole owned address set AND every
        // tx we planned to import actually landed in the wallet. Anything less and we
        // cannot claim an abandoned band was re-covered.
        // A short server answer (HistoryBatch.complete false) imports what it returned and covers nothing.
        lastHistoryPassCovered = historyPassCovered(outcome.covered, history, confirmedTxids(details))
        lastHistoryHalf = if (lastHistoryPassCovered) HistoryHalf.READ else HistoryHalf.PARTIAL
        if (!lastHistoryPassCovered) {
            android.util.Log.w("ChainReconciliation",
                "address-history pass did NOT cover the owned set " +
                    "(${outcome.unrecovered}/${toImport.size} tx unrecovered, ${history.transactions.size} named) — " +
                    "an abandoned CF band must stay surfaced")
        }
        return outcome.imported
    }

    /** Set by [reconcileAddressHistory]: did that pass actually reach the node for
     *  the whole owned address set and retrieve everything it planned to import? */
    @Volatile private var lastHistoryPassCovered = false

    /** Set by [reconcileAddressHistory], for the scan's result to say. */
    @Volatile private var lastHistoryHalf = HistoryHalf.NOT_READ

    /** Record the `abandonedBandRecovered` signal — see [CfAbandonmentStore]. */
    private fun markAbandonedBandRecovered() {
        val ctx = appContext ?: return
        val cleared = runCatching {
            app.aroundtheblock.wallet.core.sync.CfAbandonmentStore.markRecovered(ctx)
        }.getOrDefault(false)
        if (cleared) {
            android.util.Log.i("ChainReconciliation",
                "abandoned CF band recovered by node reconcile — banner cleared, Synced unblocked")
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().removePrefix("0x")
        require(clean.length % 2 == 0) { "hex string must have even length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex char at $i" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/**
 * Put each output held for an unknown remainder to [prove]; a [RemainderProofWalk.Verdict.Proven]
 * output is recorded ([record]) and moves to [ScanClass.PROVEN_PLAIN]. Every other verdict leaves
 * it held. Each transaction is asked once.
 */
internal suspend fun proveHeldRemainders(
    partition: ScanPartition,
    prove: suspend (UtxoEntry) -> app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Verdict,
    record: (String) -> Unit,
    onVerdict: (UtxoEntry, app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Verdict) -> Unit = { _, _ -> },
): ScanPartition {
    val proven = ArrayList<UtxoEntry>()
    val asked = HashMap<Pair<String, Int>, app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Verdict>()
    for (u in partition.members[ScanClass.HELD_UNKNOWN].orEmpty()) {
        val key = outpointKey(u)
        val verdict = asked[key] ?: try {
            prove(u)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Verdict.Held(app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Reason.UNAVAILABLE)
        }.also { asked[key] = it }
        onVerdict(u, verdict)
        if (verdict == app.aroundtheblock.wallet.core.asset.RemainderProofWalk.Verdict.Proven) {
            if (runCatching { record(u.txid.lowercase()) }.isSuccess) proven += u
        }
    }
    return partition.move(proven, ScanClass.HELD_UNKNOWN, ScanClass.PROVEN_PLAIN)
}

/**
 * Outcome of the address-history import loop.
 *
 * [covered] is the GATE-3 predicate: did this pass actually put every tx the node
 * reported for the owned address set into the wallet? Only a covered pass may set
 * the `abandonedBandRecovered` signal — clearing the abandoned-band banner while a
 * planned tx is still missing is exactly the silent loss the B2 valve is only
 * tolerable without.
 */
internal data class HistoryImportOutcome(val imported: Int, val unrecovered: Int) {
    val covered: Boolean get() = unrecovered == 0
}

/**
 * Fetch → decode → register each planned tx, classifying every per-tx outcome as
 * recovered or NOT recovered.
 *
 * Extracted from [ChainReconciliationService.reconcileAddressHistory] purely so the
 * classification is testable on the host JVM — the real loop's collaborators are
 * `NativeBridge` (JNI, unmockable off-device) and an HTTP client.
 */
internal suspend fun importPlannedHistory(
    toImport: List<AddressTx>,
    fetch: suspend (AddressTx) -> RawTxEntry?,
    decodeHex: (String) -> ByteArray?,
    register: (ByteArray, Long, Long) -> Boolean,
    isTransaction: (bytes: ByteArray, txid: String) -> Boolean,
    onProgress: (index: Int, total: Int) -> Unit = { _, _ -> },
    onImported: (AddressTx) -> Unit = { },
): HistoryImportOutcome {
    var imported = 0
    var unrecovered = 0
    for ((i, tx) in toImport.withIndex()) {
        onProgress(i, toImport.size)
        val raw = fetch(tx)
        if (raw == null) { unrecovered++; continue }
        val bytes = decodeHex(raw.hex)
        if (bytes == null) { unrecovered++; continue }
        // Bytes that are not the transaction asked for did not recover it (BB-2026-10-09-susanto-f9).
        if (!isTransaction(bytes, tx.txid)) { unrecovered++; continue }
        if (register(bytes, raw.blockHeight, raw.blockTime)) {
            imported++
            onImported(tx)
        } else {
            // A `false` here is a FAILURE, not "already known" — but that is true
            // only BECAUSE of a coupling that is easy to break, so read this before
            // changing either side.
            //
            // registerRawTransaction returns JNI_FALSE for six reasons
            // (jni_transaction.c): null wallet, BRTransactionParse failure,
            // unsigned tx, BRWalletRegisterTransaction rejecting it as not
            // associated with the wallet, a height nothing the wallet holds can
            // check (not kept on the server's word, 4.1.3 row 1) — and a DUPLICATE
            // that has nothing to promote. The first five mean the tx did not land,
            // so the pass has not covered the band and must not clear the surfacing.
            //
            // The duplicate branch is unreachable HERE, and only here, because the
            // caller planned this list against the UNCAPPED known set built by
            // [knownTxidsForHistoryPlan] — so every wallet-known txid was already
            // dropped by planHistoryImport and BRWalletTransactionForHash cannot
            // hit. ⚠️ If that known set is ever narrowed back to the 100-capped
            // getTransactionDetails(), a >100-tx wallet's older confirmed txids
            // start arriving here as legitimate duplicates, each counted as a
            // failure, and `covered` becomes unreachable — the abandoned-band banner
            // would then nag forever on exactly the deep wallets that need the
            // reconcile most.
            unrecovered++
        }
    }
    return HistoryImportOutcome(imported, unrecovered)
}

/**
 * The set of wallet-known txids used to plan an address-history import.
 *
 * **This MUST come from the UNCAPPED accessor**, and the GATE-3 coverage predicate
 * depends on it (see [importPlannedHistory]'s `register == false` branch).
 * [NativeBridge.getAllTransactionHashes] walks the whole `BRWalletTransactions`
 * array with no truncation (`jni_wallet.c:733`), whereas
 * [NativeBridge.getTransactionDetails] keeps only the 100 MOST RECENT
 * (`jni_wallet.c:781`, `startIdx = txCount - 100`) while
 * [DgbNodeClient.addressHistoryBatch] returns the FULL unbounded per-address
 * history. Planning against the capped source therefore lets every already-confirmed
 * txid older than the cap survive into `toImport` on any wallet with >100 txs; each
 * then returns `JNI_FALSE` from `registerRawTransaction`'s duplicate branch
 * (`jni_transaction.c:418`) and sinks the coverage proof — so a reconcile that
 * genuinely closed an abandoned band could never say so, and the banner would nag
 * forever. Old, deep wallets are exactly the ones with both >100 txs and deep bands.
 *
 * [details] is unioned in purely defensively (it is a strict subset of [allHashes]
 * when the array is present, and the fallback when it is null because no wallet is
 * loaded). The union direction is always safe: both sources are derived from the
 * wallet's own transaction list, so anything in either genuinely IS wallet-known,
 * and over-dropping from `toImport` can only skip a re-import that would have been
 * a no-op duplicate.
 */
internal fun knownTxidsForHistoryPlan(allHashes: Array<out String?>?, details: String): Set<String> {
    // Elements are nullable despite the JNI declaration's `Array<String>`:
    // jni_wallet.c:729 returns a NON-null array of txCount NULL slots when the
    // BRTransaction** malloc fails, and a failed NewStringUTF leaves an individual
    // slot NULL. A bare `it.trim()` throws NPE straight out of
    // reconcileAddressHistory() — OOM-only, but this sits on the GATE-3 path.
    val fromNative = allHashes
        ?.mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
        ?: emptyList()
    return fromNative.toSet() + extractKnownTxids(details)
}

/**
 * Did the uncapped known set fail to materialise, leaving the plan to fall back to
 * the 100-capped [extractKnownTxids]?
 *
 * That fallback SILENTLY reinstates the exact regression the uncapped accessor
 * exists to prevent: on a wallet with >100 txs the older confirmed txids ride into
 * `toImport` as duplicates, every one counts against coverage, `covered` becomes
 * unreachable, and the abandoned-band banner nags forever with Synced withheld —
 * with nothing in logcat to explain it. Callers MUST warn on this, naming the
 * consequence, so a field logcat is diagnosable.
 *
 * Only meaningful when the wallet actually has transactions: a null array with a
 * blank `details` just means no wallet is loaded, which is not a degradation.
 */
internal fun isCappedKnownSetFallback(allHashes: Array<out String?>?, details: String): Boolean =
    allHashes == null && details.isNotBlank()

/** Known wallet txids = field 0 of each getTransactionDetails line
 *  (`txHash|amount|fee|blockHeight|timestamp|sent|received`).
 *  **Capped at the 100 most-recent txs by the native side** — never use this alone
 *  to plan a history import; see [knownTxidsForHistoryPlan]. */
internal fun extractKnownTxids(details: String): Set<String> =
    details.trim().lines().mapNotNull { line ->
        line.split("|").getOrNull(0)?.trim()?.takeIf { it.isNotBlank() }
    }.toSet()

/** The wallet's newest transactions that have a height (field 3; unconfirmed is Int.MAX_VALUE), from the same lines as
 *  [extractKnownTxids] and with its cap. */
internal fun confirmedTxids(details: String): Set<String> =
    details.trim().lines().mapNotNull { line ->
        val f = line.split("|")
        val height = f.getOrNull(3)?.trim()?.toLongOrNull() ?: 0L
        if (height in 1L until Int.MAX_VALUE.toLong()) f[0].trim().lowercase().takeIf { it.isNotBlank() } else null
    }.toSet()

/** Flatten per-address histories, drop txids already in the wallet, dedup by
 *  txid keeping the highest confirming height. Order = first-seen among kept
 *  (deterministic for progress display + tests). */
internal fun planHistoryImport(
    histories: List<List<AddressTx>>,
    knownTxids: Set<String>,
): List<AddressTx> {
    val byTxid = LinkedHashMap<String, AddressTx>()
    for (history in histories) for (tx in history) {
        if (tx.txid in knownTxids) continue
        val existing = byTxid[tx.txid]
        if (existing == null || tx.height > existing.height) byTxid[tx.txid] = tx
    }
    return byTxid.values.toList()
}

/** An unconfirmed transaction of the wallet. [isSend]: it spends a coin of the wallet. */
internal data class PendingTx(val txid: String, val isSend: Boolean)

/** The wallet's transactions still unconfirmed: blockHeight is the TX_UNCONFIRMED sentinel (Int.MAX_VALUE), field 3
 *  of a `txHash|amount|fee|blockHeight|timestamp|sent|received` line. */
internal fun pendingOf(details: String): List<PendingTx> = details.trim().lines().mapNotNull { line ->
    val parts = line.split("|")
    if (parts.getOrNull(3)?.toLongOrNull() != Int.MAX_VALUE.toLong()) return@mapNotNull null
    parts[0].takeIf { it.isNotBlank() }?.let { PendingTx(it, isSend = (parts.getOrNull(5)?.toLongOrNull() ?: 0L) > 0L) }
}

/**
 * Asks the node for each of [pending] and hands a height to the core ([confirm]). A send's height is kept first
 * ([keepReported], TX-QUEUE design 6.2): the core refuses it for exactly the wallet whose tip has stopped, the one that
 * most needs to know. Returns how many the core confirmed.
 */
internal suspend fun confirmEach(
    pending: List<PendingTx>,
    ask: suspend (String) -> TxConfirmation?,
    keepReported: (String, Long) -> Unit,
    confirm: (String, TxConfirmation) -> Boolean,
): Int {
    var promoted = 0
    for (tx in pending) {
        val conf = ask(tx.txid) ?: continue
        if (tx.isSend) runCatching { keepReported(tx.txid, conf.height) }
        if (confirm(tx.txid, conf)) promoted++
    }
    return promoted
}
