package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.LogTag

import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Why an asset was deliberately left on the old seed. Typed so the screen can say it in the
 *  user's language; [ForeignAssetTransferService.Move.failureReason] stays for genuine failures. */
enum class MoveRefusal {
    RULE_BOUND,
    RULES_UNKNOWN,
    /** What the output holds could not be checked right now. */
    HOLDING_UNVERIFIED,
    /** The output holds something other than exactly one asset, so moving it is not safe. */
    HOLDING_MISMATCH,
}

/**
 * Moves the DigiAssets a sweep deliberately left behind into the user's current wallet.
 *
 * ## Where this sits
 *
 * [LegacySweepService] takes the plain DGB and holds back two things: outpoints carrying assets
 * (spending one as ordinary DGB destroys the asset) and enough DGB to move them later
 * ([AssetFeeReserve]). This is the later. It is a SEPARATE, user-initiated step rather than a
 * tail of the sweep — an irreversible asset move deserves its own confirmation, and it must
 * remain possible to run it after a sweep that has already broadcast.
 *
 * ## Ordering
 *
 * Safe to run before or after the sweep. The fee pool is whatever [AssetFeeReserve] reserved,
 * which is exactly the set the sweep left unspent, so the same call is correct either way.
 *
 * ## The native touchpoints are injected
 *
 * Parsing, signing and broadcasting are lambdas so the orchestration — which asset got which
 * money, what happens when one of several fails — is testable on a JVM. The defaults are the
 * real thing.
 */
class ForeignAssetTransferService(
    private val assetClassifier: ForeignUtxoAssetClassifier,
    private val outgoingTxStore: OutgoingTxStore? = null,
    private val walletTxPersister: WalletTxPersister? = null,
    /** Reads each input's parent transaction. Native in production. */
    private val parents: RawTxBinding = RawTxBinding.native(),
    /** Raw transaction bytes to its outputs. Native, because these bytes are remote-supplied. */
    private val parseOutputs: (ByteArray) -> List<ForeignAssetQuantity.Output>? = ::nativeParseOutputs,
    /** Sign a planned transfer with the foreign seed. Returns signed hex, or null on refusal. */
    private val sign: (ForeignAssetTransferPlan.Plan, ByteArray, DerivationProfile, Long) -> String? =
        ::nativeSign,
    /** Send signed bytes. TX-QUEUE (design 5.6): registered and saved before it is published. */
    private val broadcast: (ByteArray) -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome = {
        app.aroundtheblock.wallet.core.send.SendOrder.sendSaved(it, walletTxPersister)
    },
    /**
     * Where progress and refusals go.
     *
     * Injected rather than calling android.util.Log directly so the orchestration stays testable
     * on a JVM, where android.util.Log is an unmocked stub that throws. Flipping
     * returnDefaultValues for the whole module would fix the symptom by making every other
     * Android stub silently return null across 800-odd tests.
     */
    private val log: (level: Char, message: String) -> Unit = { level, message ->
        if (level == 'w') android.util.Log.w(TAG, message) else android.util.Log.i(TAG, message)
    },
    /**
     * What the DigiAsset indexer says an output holds. Every input of a move is checked before it
     * is built: each asset input holds exactly one asset, and that asset passes the rule gate; each
     * fee input holds none. Null means no source, and then no asset is moved.
     */
    private val stackOf: (suspend (txid: String, vout: Int) -> app.aroundtheblock.wallet.core.asset.send.StackLookup)? = null,
    /** The wallet's send gate, read only to say why a signature was refused. */
    private val unsure: UnsureSends = UnsureSends.session,
    private val gate: () -> app.aroundtheblock.wallet.core.send.SendGate.State = { app.aroundtheblock.wallet.core.send.SendGate.read() },
    /** The rule gate's verdict for an asset id: applied to the asset the indexer says is there. */
    private val ruleStateOf: (suspend (assetId: String) -> app.aroundtheblock.wallet.core.asset.rules.TransferRuleState)? = null,
    /** The wallet's answer for a txid ([app.aroundtheblock.wallet.core.send.HeldTx]). */
    private val held: (String) -> Long = app.aroundtheblock.wallet.core.send.HeldTx::read,
    /**
     * Record the outgoing transaction for durability and activity-list rendering. `isSelfTransfer` is whether the
     * move pays an address THIS wallet owns: the core's row reads that as a receive.
     */
    private val recordOutgoing: (
        txid: String, sentSats: Long, feeSats: Long, toAddress: String, isSelfTransfer: Boolean,
    ) -> Unit = { txid, sent, fee, to, self ->
        outgoingTxStore?.record(
            txid = txid, sentSats = sent, feeSats = fee, toAddress = to, isSelfTransfer = self, isAsset = true,
            // As the sweep does: a move to an address of another wallet that this wallet does not hold is never going
            // to be in its history. Settled with the record, or it would be marked a missing payment and warned about.
            settled = !self && app.aroundtheblock.wallet.core.send.HeldTx.provenAbsent(held(txid)),
        )
        walletTxPersister?.persist()
    },
) {

    /** What became of one asset. [txid] is non-null only once the transfer reached relay. */
    data class Move(
        val outpoint: String,
        val units: Long,
        val txid: String?,
        val failureReason: String?,
        /** Every outpoint this move's plan spends. Empty when no plan was built. The sweep is
         *  the complement of these — see [RecoverySequence.sweepExclusions]. */
        val spentInputs: List<String> = emptyList(),
        /** Set when the asset was refused by policy (transfer rules), never attempted. */
        val refusal: MoveRefusal? = null,
    ) {
        val moved: Boolean get() = txid != null
    }

    /**
     * Whether the wallet's DGB had to be split before any asset could move.
     *
     * An asset moves in its own transaction and two transactions cannot spend the same UTXO, so a
     * wallet with more assets than spendable outputs can only move one of them — and the transfer's
     * change goes to the DESTINATION, so it never comes back to fund the next. See
     * [ForeignAssetFanOut].
     */
    sealed class FanOut {
        /** Already at least one spendable output per asset. */
        data object NotNeeded : FanOut()
        /** The split is on the wire. Nothing moved this round: its outputs must confirm before
         *  they can be spent. The caller waits, re-scans, and calls again. */
        data class Broadcast(val txid: String, val feeOutputCount: Int) : FanOut()
        /**
         * Not enough plain DGB to split. Reported before anything is signed.
         *
         * [unreadInputs] are the plain outpoints ("txid:vout") that were not counted because the
         * transaction each came from could not be read. When it is not empty the wallet may well
         * hold enough DGB; what it lacks is coins it can prove, and [reason] says so.
         */
        data class Refused(
            val shortfallSat: Long,
            val detail: String,
            val unreadInputs: List<String> = emptyList(),
            /** What the old wallet must hold, in one coin, for a later run to move the assets:
             *  see ForeignAssetFanOut.Result.Refused.requiredInOneCoinSat. This, not
             *  [shortfallSat], is what the user is told — the same run sweeps the plain DGB. */
            val requiredInOneCoinSat: Long = 0L,
        ) : FanOut() {
            enum class Reason {
                /** Every plain coin's parent was read, and together they are too little. */
                NOT_ENOUGH_DGB,
                /** Some plain coins were left out because their parent could not be read. */
                PARENTS_UNREAD,
            }

            val reason: Reason
                get() = if (unreadInputs.isEmpty()) Reason.NOT_ENOUGH_DGB else Reason.PARENTS_UNREAD
        }
        /** The split could not be built, signed or broadcast. */
        data class Failed(
            val reason: String,
            /** It certainly did not go out: it could not be made, or the order of every send did nothing with it or took
             *  it back. Every coin is still there, and the caller leaves the plain DGB alone: swept, the assets would
             *  have nothing left to pay their fees with. False when it may have gone out, and for a refusal by the
             *  send gate, which meets the sweep as well and has its own words. */
            val notSent: Boolean = false,
        ) : FanOut()
    }

    data class Result(
        val moves: List<Move>,
        val fanOut: FanOut = FanOut.NotNeeded,
    ) {
        val movedCount: Int get() = moves.count { it.moved }
        /** True only when every asset found actually reached relay. Deliberately not "no
         *  failures": an empty batch has no failures and moved nothing. */
        val allMoved: Boolean get() = moves.isNotEmpty() && moves.all { it.moved }
    }

    /**
     * @param seedBytes   the FOREIGN seed. Caller owns it and must zero it.
     * @param results     the scanned profiles, as handed to [LegacySweepService].
     * @param destAddress where every output goes: the current wallet's receive address, or one outside it.
     * @param destIsSelf  whether [destAddress] is this wallet's own. No default: when it is not, this wallet does not
     *                    hold the move, and only the session remembers the coins it spent ([UnsureSends]).
     */
    suspend fun moveAssets(
        seedBytes: ByteArray,
        results: List<RecoveryScanService.ProfileResult>,
        destAddress: String,
        destIsSelf: Boolean,
        feePerKb: Long = 100_000L,
        /** Reuses the sweep's classification. Each pass fetches every parent transaction, so
         *  classifying twice for one recovery doubles the network work for the same answer. */
        precomputedVerdicts: Map<app.aroundtheblock.wallet.core.reconcile.UtxoEntry, ForeignUtxoAssetClassifier.Verdict>? = null,
    ): Result = withContext(Dispatchers.IO) {
        val verdicts = precomputedVerdicts
            ?: assetClassifier.classify(results.flatMap { it.utxos }, suppliedParents(results))
        val moves = mutableListOf<Move>()
        // What an earlier run of this session may be spending is no part of any plan ([UnsureSends]).
        val leaveAlone = unsure.outpoints()

        for (scanned in results) {
            val result = if (leaveAlone.isEmpty()) scanned
                else scanned.copy(utxos = scanned.utxos.filterNot { UnsureSends.outpointOf(it.txid, it.vout) in leaveAlone })
            // Same partition the sweep used, so the two agree on what was held back and why.
            val partition = SweepPartition.split(
                utxos = result.utxos,
                carriesAsset = { verdicts[it]?.carriesAsset ?: false },
                classified = { verdicts[it]?.classified ?: false },
            )
            if (partition.assetBearing.isEmpty()) continue

            log('i', "profile=${result.profile.label}: ${partition.assetBearing.size} asset-bearing " +
                    "outpoint(s) to move, ${partition.sweepable.size} plain",
            )

            // Every input below is signed with the amount and script its parent transaction
            // states, never with the lookup's figures alone: a legacy signature does not commit to
            // the amount it spends. A parent that disagrees with the lookup means nothing on this
            // profile is signed; an input without a readable parent is simply not used.
            val checked = when (val v = parents.check(result)) {
                is RawTxBinding.Verdict.Contradicted -> {
                    // K1-RECOVERY: the outpoint and the detail (amounts, txids) stay on the Move row.
                    log('w', "profile=${result.profile.label}: ${LogTag.outpoint(v.outpoint)}: parent " +
                        "contradicts the lookup — nothing is signed for this profile")
                    for (utxo in partition.assetBearing) {
                        moves += Move("${utxo.txid}:${utxo.vout}", 0L, null,
                            "not moved — ${v.outpoint}: ${v.detail}")
                    }
                    continue
                }
                is RawTxBinding.Verdict.Checked -> v
            }
            val provenPlain = partition.sweepable.mapNotNull { checked.proven(it) }
            val unreadPlain = partition.sweepable
                .filter { checked.proven(it) == null }
                .map { RawTxBinding.outpoint(it) }

            val byAddress = result.derivedAddresses.associateBy { it.address }

            // The split pays the wallet being recovered — only its seed can sign these, and the
            // asset transfers are what spend them. The address is read from what this wallet
            // DERIVED, never from a lookup row: a row's address field is the lookup's word, and
            // the order of its rows is the lookup's choice. Preferred: the address of a plain
            // coin the split actually spends (already in the derived set, or toSpend would have
            // dropped it), so the rescan finds the outputs exactly where the coin was.
            val splitTo: String? = provenPlain.firstNotNullOfOrNull { byAddress[it.address] }?.address
                ?: result.derivedAddresses.firstOrNull { it.chain == 0 }?.address
                ?: result.derivedAddresses.firstOrNull()?.address

            // More assets than spendable outputs: split the DGB before moving anything. Without
            // this, exactly one asset moves and the rest are stranded with no DGB behind them,
            // because a transfer's change goes to the destination and never returns.
            // No derived address at all means no plain coin can be signed either, so there is
            // nothing to split; each asset is then reported by the loop below.
            val fan = if (splitTo == null) ForeignAssetFanOut.Result.NotNeeded else ForeignAssetFanOut.plan(
                // Only the assets that are actually going to MOVE need an output of their own.
                // Counting every asset-bearing outpoint counted ones the rule gate has already
                // refused, and a wallet whose assets are all rule-bound was then told "not
                // enough DGB to split" — a refusal that returns before the loop below, so the
                // user got a shortfall figure and ZERO rows instead of being told which asset
                // stayed behind and why.
                assetCount = partition.assetBearing.count {
                    verdicts[it]?.ruleState == app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE
                },
                plainInputs = provenPlain.mapNotNull { toSpend(it, byAddress) },
                sourceAddress = splitTo,
                feePerKb = feePerKb,
                unreadInputs = unreadPlain,
            )
            when (fan) {
                is ForeignAssetFanOut.Result.NotNeeded -> Unit

                is ForeignAssetFanOut.Result.Refused -> {
                    // K1-RECOVERY: the detail names exact sats and outpoints, so the log line carries
                    // only a count; the refusal itself (shortfall, unread inputs) is returned and the
                    // Recover-funds screen tells the user (RecoverFundsScreen.assetFanOutNotice).
                    log('w', "fan-out refused: not enough plain DGB to split " +
                        "(${fan.unreadInputs.size} input(s) unread)")
                    return@withContext Result(
                        moves, FanOut.Refused(fan.shortfallSat, fan.detail, fan.unreadInputs, fan.requiredInOneCoinSat),
                    )
                }

                is ForeignAssetFanOut.Result.Ok -> {
                    log('i', "fan-out: splitting ${fan.plan.inputs.size} input(s) into " +
                        "${fan.plan.outputs.count { it.isFeeOutput }} fee output(s)")
                    val outcome = broadcastFanOut(fan.plan, seedBytes, result.profile, feePerKb, byAddress.keys)
                    // Its outputs are unconfirmed, so nothing can move this round. The caller
                    // waits for confirmation, re-scans, and calls again — at which point there
                    // is an output per asset and this branch is NotNeeded.
                    return@withContext Result(moves, outcome)
                }
            }

            // The coarse classifier holds back EVERY output of an asset transaction, including
            // ordinary DGB change. Those read as zero units — but a zero here is "asset present,
            // count unknown", not "not an asset", so it is MOVED via the remainder rule
            // (ForeignAssetTransferPlan encodes a minimal 1-unit instruction and the whole layout
            // pays the destination) rather than refused, or the real assets that sit on a
            // transfer's remainder output — old V1/V2 holdings especially — get stranded
            // (DGB-1007). A zero-read outpoint must still never be promoted into the plain sweep,
            // because an under-read THERE destroys an asset. See ForeignAssetQuantity.
            val assets = mutableListOf<ForeignAssetTransferBatch.AssetItem>()
            for (utxo in partition.assetBearing) {
                // Rule-bound or unverified assets stay where they are. A plain transfer of a
                // rule-bearing asset is cleared by every DigiAsset Core indexer — the whole input
                // holding gone — and this path builds no rule outputs. Nothing is lost by leaving
                // it on the old seed; the user is told which outpoint and why.
                val ruleState = verdicts[utxo]?.ruleState
                    ?: app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN
                if (ruleState != app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE) {
                    val refusal = if (ruleState == app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.RULE_BOUND)
                        MoveRefusal.RULE_BOUND else MoveRefusal.RULES_UNKNOWN
                    log('w', "${LogTag.outpoint(RawTxBinding.outpoint(utxo))}: not moved — transfer rules $ruleState")
                    moves += Move("${utxo.txid}:${utxo.vout}", 0L, null, null, refusal = refusal)
                    continue
                }

                val holding = holdingRefusal(utxo.txid, utxo.vout)
                if (holding != null) {
                    log('w', "${LogTag.outpoint(RawTxBinding.outpoint(utxo))}: not moved — holding check $holding")
                    moves += Move("${utxo.txid}:${utxo.vout}", 0L, null, null, refusal = holding)
                    continue
                }

                val provenAsset = checked.proven(utxo)
                if (provenAsset == null) {
                    log('w', "${LogTag.outpoint(RawTxBinding.outpoint(utxo))}: not moved — its parent transaction was " +
                        "not supplied or did not parse")
                    moves += Move(
                        outpoint = "${utxo.txid}:${utxo.vout}",
                        units = 0L,
                        txid = null,
                        failureReason = "not moved — the transaction it came from could not be read",
                    )
                    continue
                }
                val spend = toSpend(provenAsset, byAddress)
                if (spend == null) {
                    // No derivation position, or no scriptPubKey — we cannot sign for it. Report
                    // it rather than drop it: an asset missing from this list reads to the user
                    // as one that moved.
                    moves += Move(
                        outpoint = "${utxo.txid}:${utxo.vout}",
                        units = 0L,
                        txid = null,
                        failureReason = "no signing key for ${utxo.address} — " +
                            "its derivation position or scriptPubKey is missing",
                    )
                    continue
                }
                assets += ForeignAssetTransferBatch.AssetItem(spend, unitsOn(result, utxo))
            }
            // A fee UTXO we cannot sign for is simply not usable as fee money; it is reported by
            // the sweep, not here, and dropping it only narrows the pool.
            // Every plain-DGB outpoint, not a reserved subset. The sweep has not run yet, so
            // all of it is still available — and what these plans spend is what the sweep will
            // exclude. Nothing is estimated.
            // A fee coin must hold no asset: its units would join the remainder and reach the
            // destination from another address. Coins the indexer reports otherwise are left out;
            // if it cannot answer, nothing on this profile moves.
            val feeCandidates = provenPlain.mapNotNull { toSpend(it, byAddress) }
            val feePool = mutableListOf<ForeignAssetTransferPlan.Spend>()
            var feeUnverified = false
            // Each of these is a request of its own. A wallet can hold thousands of coins and a move takes
            // one or two, so past FEE_COINS_CHECKED only the largest are asked about.
            val asked = maxOf(FEE_COINS_CHECKED, 2 * assets.size)
            val feeAsked = if (feeCandidates.size <= asked) feeCandidates
                else feeCandidates.sortedByDescending { it.amountSat }.take(asked)
            for (coin in feeAsked) {
                when (val l = stackOf?.invoke(coin.txid, coin.vout) ?: app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable) {
                    is app.aroundtheblock.wallet.core.asset.send.StackLookup.Found -> if (l.entries.isEmpty()) feePool += coin
                    is app.aroundtheblock.wallet.core.asset.send.StackLookup.NotUnspent -> Unit
                    is app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable,
                    is app.aroundtheblock.wallet.core.asset.send.StackLookup.NotYet,
                    is app.aroundtheblock.wallet.core.asset.send.StackLookup.Refused -> { feeUnverified = true; break }
                }
            }
            if (feeUnverified) {
                for (item in assets) {
                    val op = "${item.spend.txid}:${item.spend.vout}"
                    log('w', "${LogTag.outpoint(op)}: not moved — fee coins could not be checked")
                    moves += Move(op, 0L, null, null, refusal = MoveRefusal.HOLDING_UNVERIFIED)
                }
                continue
            }

            // K1-RECOVERY: counts only — no pool total, no per-asset units.
            log('i', "profile=${result.profile.label}: fee pool ${feePool.size} outpoint(s); " +
                    "${assets.size} asset outpoint(s) to move",
            )

            val planned = ForeignAssetTransferBatch.plan(assets, feePool, destAddress, feePerKb)

            for (item in planned) {
                when (val r = item.result) {
                    is ForeignAssetTransferPlan.Result.Refused -> {
                        log('w', "${LogTag.outpoint(item.outpoint)}: refused — ${r.reason}")
                        // No plan, so no inputs to protect beyond the asset outpoint itself.
                        moves += Move(item.outpoint, 0L, null, "${r.reason}: ${r.detail}")
                    }

                    is ForeignAssetTransferPlan.Result.Ok -> { var handedOver = false; var sentAs: String? = null; try {
                        // K1-RECOVERY: no units, fee, change or destination address.
                        log('i', "${LogTag.outpoint(item.outpoint)}: planned, ${r.plan.inputs.size} input(s)")
                        val signed = sign(r.plan, seedBytes, result.profile, feePerKb)
                        if (signed == null) {
                            log('w', "${LogTag.outpoint(item.outpoint)}: native refused to sign")
                            moves += Move(item.outpoint, r.plan.assetUnits, null,
                                if (gate() == app.aroundtheblock.wallet.core.send.SendGate.State.HistoryIncomplete)
                                    app.aroundtheblock.wallet.core.send.SendFailure.SYNC_FIRST_REASON
                                else "native refused to sign — see log for the reason",
                                spentInputs = r.plan.outpoints())
                            continue
                        }
                        val bytes = runCatching { hexToBytes(signed) }.getOrNull()
                        if (bytes == null) {
                            moves += Move(item.outpoint, r.plan.assetUnits, null,
                                "signed hex malformed", spentInputs = r.plan.outpoints())
                            continue
                        }
                        handedOver = true
                        val sent = unsure.sending(r.plan.outpoints(), walletHolds = destIsSelf) { broadcast(bytes) }
                        val txid = (sent as? app.aroundtheblock.wallet.core.send.SendOrder.Outcome.Sent)?.txid
                        sentAs = txid
                        if (txid == null) {
                            log('w', "${LogTag.outpoint(item.outpoint)}: not sent")
                            moves += Move(item.outpoint, r.plan.assetUnits, null,
                                app.aroundtheblock.wallet.core.send.SendOrder.recoveryFailure(
                                    sent, "broadcast failed — check peer connection",
                                ),
                                spentInputs = r.plan.outpoints())
                            continue
                        }
                        // Same durability path the sweep and the wallet's own asset send use, so
                        // a force-stop within a second of broadcast does not strand the transfer.
                        // Best-effort: never affects on-chain state.
                        runCatching {
                            recordOutgoing(
                                txid,
                                DA_MARKER_SATS,
                                r.plan.feeSat,
                                destAddress,
                                // True for OUR receive address. Without it the activity list
                                // renders a balance-increasing asset move as "Sent" —
                                // observed on mainnet, 2026-08-28.
                                destIsSelf,
                            )
                        }
                        log('i', "${LogTag.outpoint(item.outpoint)}: MOVED in ${LogTag.tx(txid)}")
                        moves += Move(item.outpoint, r.plan.assetUnits, txid, null,
                            spentInputs = r.plan.outpoints())
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        // This asset's own outcome: what was moved before it stays reported as moved.
                        log('w', "${LogTag.outpoint(item.outpoint)}: ended in ${t.javaClass.simpleName}")
                        moves += Move(item.outpoint, r.plan.assetUnits, sentAs, when {
                            sentAs != null -> null
                            handedOver -> app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON
                            else -> LegacySweepService.NOT_BUILT_REASON
                        }, spentInputs = r.plan.outpoints())
                    } }
                }
            }
        }

        Result(moves)
    }

    /** Null when the output may be moved; otherwise why it stays on the old seed. The unit count
     *  is not compared: a move sends every unit of a one-asset output to the destination whether
     *  its instruction under- or over-states them (the remainder goes to the last output, which
     *  pays the destination). */
    private suspend fun holdingRefusal(txid: String, vout: Int): MoveRefusal? {
        val lookup = stackOf?.invoke(txid, vout) ?: return MoveRefusal.HOLDING_UNVERIFIED
        val entry = when (lookup) {
            is app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable,
            is app.aroundtheblock.wallet.core.asset.send.StackLookup.NotYet,
            is app.aroundtheblock.wallet.core.asset.send.StackLookup.Refused -> return MoveRefusal.HOLDING_UNVERIFIED
            is app.aroundtheblock.wallet.core.asset.send.StackLookup.NotUnspent -> return MoveRefusal.HOLDING_MISMATCH
            is app.aroundtheblock.wallet.core.asset.send.StackLookup.Found ->
                lookup.entries.singleOrNull() ?: return MoveRefusal.HOLDING_MISMATCH
        }
        return when (ruleStateOf?.invoke(entry.assetId) ?: app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN) {
            app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE -> null
            app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.RULE_BOUND -> MoveRefusal.RULE_BOUND
            app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN -> MoveRefusal.RULES_UNKNOWN
        }
    }

    private fun ForeignAssetTransferPlan.Plan.outpoints(): List<String> =
        inputs.map { "${it.txid}:${it.vout}" }

    /** Sign and broadcast the split. Reuses the foreign signer — a fan-out is an ordinary
     *  DigiByte send that happens to have many outputs and no OP_RETURN.
     *
     *  Every output must pay an address in [ownAddresses] (this seed's derived set). Checked
     *  here, at the last step before signing, as well as where the destination is chosen: a
     *  split is a send from the recovered wallet to itself, and nothing else may be signed. */
    private fun broadcastFanOut(
        plan: ForeignAssetFanOut.Plan,
        seedBytes: ByteArray,
        profile: DerivationProfile,
        feePerKb: Long,
        ownAddresses: Set<String>,
    ): FanOut {
        if (plan.outputs.isEmpty() || plan.outputs.any { it.address !in ownAddresses }) {
            log('w', "fan-out not signed: an output pays an address this seed did not derive")
            return FanOut.Failed("the split would pay an address this wallet did not derive — not signed", notSent = true)
        }
        val asTransfer = ForeignAssetTransferPlan.Plan(
            inputs = plan.inputs,
            outputs = plan.outputs.map {
                ForeignAssetTransferPlan.Out(it.address, it.amountSat, scriptHex = "")
            },
            feeSat = plan.feeSat,
            assetUnits = 0L,
        )
        val signed = try {
            sign(asTransfer, seedBytes, profile, feePerKb)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log('w', "fan-out: the split could not be made (${t.javaClass.simpleName})")
            return FanOut.Failed(LegacySweepService.NOT_BUILT_REASON, notSent = true)
        }
        if (signed == null) {
            log('w', "fan-out: native refused to sign the split")
            return FanOut.Failed(
                if (gate() == app.aroundtheblock.wallet.core.send.SendGate.State.HistoryIncomplete)
                    app.aroundtheblock.wallet.core.send.SendFailure.SYNC_FIRST_REASON
                else LegacySweepService.NOT_BUILT_REASON,
                notSent = true,
            )
        }
        val bytes = runCatching { hexToBytes(signed) }.getOrNull()
            ?: return FanOut.Failed(LegacySweepService.NOT_BUILT_REASON, notSent = true)
        // It pays the recovered wallet's own addresses, so this wallet does not hold it, sent or not.
        val sent = try {
            unsure.sending(plan.inputs.map { "${it.txid}:${it.vout}" }, walletHolds = false) { broadcast(bytes) }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log('w', "fan-out: the send ended in ${t.javaClass.simpleName}; whether it went out is not known")
            return FanOut.Failed(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON)
        }
        val txid = (sent as? app.aroundtheblock.wallet.core.send.SendOrder.Outcome.Sent)?.txid
            ?: return FanOut.Failed(
                notSent = sent is app.aroundtheblock.wallet.core.send.SendOrder.Outcome.NotSent ||
                    (sent is app.aroundtheblock.wallet.core.send.SendOrder.Outcome.TakenBack && !sent.unsure),
                reason = app.aroundtheblock.wallet.core.send.SendOrder.recoveryFailure(
                    sent, "could not broadcast the split — check peer connection",
                ) ?: "could not broadcast the split — check peer connection",
            )
        log('i', "fan-out broadcast in ${LogTag.tx(txid)}")
        return FanOut.Broadcast(txid, plan.outputs.count { it.isFeeOutput })
    }

    /** Units on this outpoint, read from the parent transaction the scan already fetched. */
    private fun unitsOn(
        result: RecoveryScanService.ProfileResult,
        utxo: app.aroundtheblock.wallet.core.reconcile.UtxoEntry,
    ): Long {
        val raw = result.rawTxs[utxo.txid]?.hex ?: return 0L
        val bytes = runCatching { hexToBytes(raw) }.getOrNull() ?: return 0L
        val outputs = runCatching { parseOutputs(bytes) }.getOrNull() ?: return 0L
        return ForeignAssetQuantity.unitsOn(outputs, utxo.vout)
    }

    /**
     * A UTXO paired with the derivation position its key lives at. Read from [DerivedAddress],
     * never reconstructed from a list position — a dropped empty slot once made that reconstruction
     * sign with the wrong child key.
     */
    private fun toSpend(
        utxo: app.aroundtheblock.wallet.core.reconcile.UtxoEntry,
        byAddress: Map<String, DerivedAddress>,
    ): ForeignAssetTransferPlan.Spend? {
        val derived = byAddress[utxo.address] ?: return null
        val script = utxo.scriptPubKeyHex ?: return null
        return ForeignAssetTransferPlan.Spend(
            txid = utxo.txid,
            vout = utxo.vout,
            amountSat = utxo.amountSatoshi,
            scriptPubKeyHex = script,
            chain = derived.chain,
            index = derived.index,
        )
    }

    companion object {
        /** Matches LegacySweepService's tag convention so a whole recovery reads as one story. */
        private const val TAG = "ForeignAssetMove"

        /** The most fee coins looked up in the asset indexer per path, unless its assets need more. */
        internal const val FEE_COINS_CHECKED = 40

        private fun nativeParseOutputs(rawTx: ByteArray): List<ForeignAssetQuantity.Output>? =
            NativeBridge.getRawTransactionOutputs(rawTx)?.mapNotNull { line ->
                val parts = line.split("|", limit = 3)
                if (parts.size < 3) return@mapNotNull null
                val vout = parts[0].toIntOrNull() ?: return@mapNotNull null
                val sats = parts[1].toLongOrNull() ?: return@mapNotNull null
                val script = runCatching { hexToBytes(parts[2]) }.getOrNull() ?: return@mapNotNull null
                ForeignAssetQuantity.Output(vout, sats, script)
            }

        private fun nativeSign(
            plan: ForeignAssetTransferPlan.Plan,
            seedBytes: ByteArray,
            profile: DerivationProfile,
            feePerKb: Long,
        ): String? = NativeBridge.buildAndSignForeignAssetTransfer(
            seedBytes = seedBytes,
            hmacKey = profile.hmacKey,
            prefixPath = profile.prefixPath,
            txidsHex = plan.inputs.map { it.txid }.toTypedArray(),
            vouts = plan.inputs.map { it.vout }.toIntArray(),
            amounts = plan.inputs.map { it.amountSat }.toLongArray(),
            chainIndices = plan.inputs.map { it.chain }.toIntArray(),
            addressIndices = plan.inputs.map { it.index }.toIntArray(),
            scriptPubKeysHex = plan.inputs.map { it.scriptPubKeyHex }.toTypedArray(),
            outputAddresses = plan.outputs.map { it.address }.toTypedArray(),
            outputAmounts = plan.outputs.map { it.amountSat }.toLongArray(),
            outputScriptsHex = plan.outputs.map { it.scriptHex }.toTypedArray(),
            feePerKb = feePerKb,
        )

        private fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "odd-length hex" }
            return ByteArray(hex.length / 2) {
                ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte()
            }
        }
    }
}
