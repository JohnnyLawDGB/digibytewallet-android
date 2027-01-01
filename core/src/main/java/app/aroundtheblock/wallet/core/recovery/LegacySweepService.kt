package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.LogTag
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendFailure
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendOrder
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Builds and broadcasts sweep transactions that move funds from non-native
 * derivation paths (discovered during Universal Restore scan) into the
 * user's current BIP84 wallet.
 *
 * Different profiles need different HMAC keys, so each profile is swept on its
 * own: in one transaction, or in several when it holds more coins than one
 * takes ([SweepPlan]).
 */
class LegacySweepService internal constructor(
    private val outgoingTxStore: OutgoingTxStore,
    private val walletTxPersister: WalletTxPersister,
    /**
     * Decides which of a foreign seed's UTXOs may be spent as plain DGB.
     *
     * REQUIRED, deliberately. A nullable classifier would have to default either to sweeping
     * everything — which destroys any DigiAsset on the seed — or to sweeping nothing, which
     * silently breaks recovery. Making the compiler demand it means the decision is made once,
     * at the call site, by someone who can see it.
     */
    private val assetClassifier: ForeignUtxoAssetClassifier,
    /** Reads each input's parent transaction. Native in production. */
    private val parents: RawTxBinding,
    /** Signs one profile's sweep with the foreign seed. Signed hex, or null on refusal. */
    private val signSweep: (
        seed: ByteArray, profile: DerivationProfile, inputs: SweepInputs, destAddress: String, feePerKb: Long,
    ) -> String?,
    /** Sends signed bytes through the order of every send ([app.aroundtheblock.wallet.core.send.SendOrder.sendSaved]). */
    private val broadcast: (ByteArray) -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome,
    /** Progress lines. Injected because android.util.Log is an unmocked stub on the JVM. */
    private val log: (String) -> Unit,
    /** Which coin goes in which transaction. The core's in production. Null: none was given, and everything is
     *  handed to the signer at once, which refuses what it does not take. */
    private val plan: (amounts: LongArray, feePerKb: Long) -> SweepPlan?,
    /** The wallet's send gate, read only to say why a signature was refused. */
    private val gate: () -> SendGate.State,
    /** The wallet's answer for a txid ([HeldTx]). */
    private val held: (String) -> Long = HeldTx::read,
    /** Trial builds only: whether transaction `part` of `parts` is to fail as if no peer took it. Null otherwise. */
    private val failBroadcast: ((part: Int, parts: Int) -> Boolean)? = null,
    private val unsure: UnsureSends = UnsureSends.session,
) {

    constructor(
        outgoingTxStore: OutgoingTxStore,
        walletTxPersister: WalletTxPersister,
        assetClassifier: ForeignUtxoAssetClassifier,
        failBroadcast: ((part: Int, parts: Int) -> Boolean)? = null,
    ) : this(
        outgoingTxStore = outgoingTxStore,
        walletTxPersister = walletTxPersister,
        assetClassifier = assetClassifier,
        parents = RawTxBinding.native(),
        signSweep = ::nativeSignSweep,
        // TX-QUEUE (design 5.6): registered and saved before it is published.
        broadcast = { SendOrder.sendSaved(it, walletTxPersister) },
        log = { android.util.Log.i("LegacySweep", it) },
        plan = SweepPlan.Core,
        gate = { SendGate.read() },
        failBroadcast = failBroadcast,
    )

    /** Acceptance state of a sweep broadcast. A returned txid means the tx
     *  reached local relay / mempool-pending only — NOT that the network
     *  accepted or confirmed it (bug #6). RELAYED is reserved for a future
     *  relay-count confirmation; today a submitted sweep terminates at PENDING
     *  and confirmation is observed later via normal BIP158/SPV sync. */
    enum class BroadcastState { PENDING, RELAYED, FAILED }

    data class SweepOutcome(
        val profile: DerivationProfile,
        val txHex: String?,      // signed hex, or null if we couldn't build
        val txid: String?,       // relay txid (PENDING), or null on broadcast failure
        val sweptSat: Long,
        val inputCount: Int,
        val failureReason: String?,
        val broadcastState: BroadcastState,
        /** Addresses whose backend row had no scriptPubKey and were skipped
         *  rather than aborting the profile (bug #4). Empty on a clean sweep. */
        val skippedNoScript: List<String> = emptyList(),
        /** Outpoints ("txid:vout") left behind because they carry a DigiAsset. Spending these as
         *  plain DGB would destroy the asset, so the sweep proceeds without them and says so. */
        val heldBackAssets: List<String> = emptyList(),
        /** Outpoints left behind because the transaction they came from could not be read: either
         *  the asset question could not be answered (a raw tx that would not fetch or parse), or
         *  the lookup supplied no parent transaction for them, or one that does not parse, so the
         *  amount and script to sign could not be taken from it. Distinct from [heldBackAssets]:
         *  these MIGHT be plain DGB. Held anyway: an input is signed only once the transaction it
         *  came from has been read. Retrying later may free them. */
        val heldBackUnknown: List<String> = emptyList(),
        /** Outpoints the DigiAsset moves already claimed — spent by a move that broadcast, or
         *  held for one that failed and will be retried. Not a reserve: these are the exact
         *  inputs concrete plans named, which is why AssetFeeReserve's estimate is gone. */
        val heldBackFeeReserve: List<String> = emptyList(),
        /**
         * The fee the signed transaction pays, read back from it: what the outpoints it spends
         * hold, at the amounts their parent transactions state, less what it pays out. Null when
         * nothing was signed.
         */
        val feeSat: Long? = null,
        /** KOMODO-PHRASE: this is transaction [part] of the [parts] the profile's coins are split into. */
        val part: Int = 1,
        val parts: Int = 1,
        /** Coins left because moving them costs too much of what they hold ([SweepPlan.LEFT]), and their total.
         *  On the profile's first outcome only, as the other lists of what was left. */
        val leftSmallCount: Int = 0,
        val leftSmallSat: Long = 0L,
    )

    data class Result(
        val outcomes: List<SweepOutcome>,
    ) {
        val totalSweptSat: Long = outcomes.sumOf { it.sweptSat }
        /** True when every profile at least reached local relay (PENDING/RELAYED).
         *  Deliberately NOT "succeeded": a PENDING tx is submitted, not confirmed
         *  — never claim confirmed success on local relay alone (#6). */
        val allSubmitted: Boolean =
            outcomes.isNotEmpty() && outcomes.all { it.broadcastState != BroadcastState.FAILED }
        /** Any tx still awaiting network relay/confirmation. */
        val anyPending: Boolean = outcomes.any { it.broadcastState == BroadcastState.PENDING }
    }

    /** Sweep every non-native profile result into [destAddress].
     *
     * The mnemonic is re-derived to seed internally; caller is responsible
     * for zeroing the mnemonic from its own state after this call returns. */
    suspend fun sweep(
        mnemonic: String,
        /** NFKD UTF-8 bytes, or null. Caller owns and zeroes them. */
        passphrase: ByteArray?,
        nonNativeResults: List<RecoveryScanService.ProfileResult>,
        destAddress: String,
        feePerKb: Long = FEE_PER_KB,
        destIsSelf: Boolean = false,
    ): Result = withContext(Dispatchers.IO) {
        val phraseBytes = normalizedPhrase(mnemonic).toByteArray(Charsets.UTF_8)
        var seedBytes: ByteArray? = null
        try {
            seedBytes = NativeBridge.recoverySecretFromPhrase(phraseBytes, passphrase)
                ?: return@withContext Result(nonNativeResults.map {
                    SweepOutcome(it.profile, null, null, 0L, 0, "seed derivation failed", BroadcastState.FAILED)
                })
            sweepFromSeed(
                seedBytes = seedBytes,
                nonNativeResults = nonNativeResults,
                destAddress = destAddress,
                feePerKb = feePerKb,
                destIsSelf = destIsSelf,
            )
        } finally {
            seedBytes?.fill(0)
            phraseBytes.fill(0)
        }
    }

    /** Seed-bytes entry point for the already-restored (Settings) path. The caller
     *  owns seedBytes and must zero it; we never derive a mnemonic String here. */
    suspend fun sweepFromSeed(
        seedBytes: ByteArray,
        nonNativeResults: List<RecoveryScanService.ProfileResult>,
        destAddress: String,
        feePerKb: Long = FEE_PER_KB,
        /** Outpoints the DigiAsset moves already spent, or are holding for a retry. The sweep is
         *  the complement of these — see [RecoverySequence.sweepExclusions]. Empty when the
         *  wallet holds no assets. */
        excludeOutpoints: Set<String> = emptySet(),
        /** Reuses the move phase's classification rather than fetching every parent transaction
         *  a second time for the same answer. */
        precomputedVerdicts: Map<app.aroundtheblock.wallet.core.reconcile.UtxoEntry, ForeignUtxoAssetClassifier.Verdict>? = null,
        /** True when [destAddress] is an address THIS wallet owns (the default
         *  "recover into my own wallet" path). Recorded on the OutgoingTxStore
         *  entry (Record.isSelfTransfer). External-address sweeps pass false. */
        destIsSelf: Boolean = false,
    ): Result {
        // Classified ONCE for the whole sweep rather than per profile: profiles share addresses
        // and therefore parent transactions, and the classifier caches by txid within a call.
        val verdicts = precomputedVerdicts
            ?: assetClassifier.classify(nonNativeResults.flatMap { it.utxos }, suppliedParents(nonNativeResults))

        // BIP49 is no longer special-cased. BRTransactionSign grew a P2SH-P2WPKH branch, so a
        // wrapped-segwit profile signs and sweeps like any other. Its inputs are in fact SAFER
        // than the legacy ones the provenance gate below defends: BIP143 commits to the input
        // amount, so a stale or under-reported value produces an invalid signature rather than
        // a valid one that silently burns the difference to fee.
        val outcomes = nonNativeResults.flatMap { result -> keepingWhatWasSent(result.profile) {
            when (val admission = admit(result)) {
                is Admission.Refused ->
                    listOf(SweepOutcome(result.profile, null, null, 0L, 0, admission.reason,
                        broadcastState = BroadcastState.FAILED))
                is Admission.Admitted ->
                    sweepProfile(seedBytes, result, admission.parents, destAddress, feePerKb,
                        destIsSelf, verdicts, excludeOutpoints)
            }
        } }
        return Result(outcomes)
    }

    /** One path's failure is that path's outcome: it never takes with it what other paths have already sent. */
    private inline fun keepingWhatWasSent(profile: DerivationProfile, sweep: () -> List<SweepOutcome>): List<SweepOutcome> =
        try {
            sweep()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log("profile=${profile.label}: stopped before anything was sent (${t.javaClass.simpleName})")
            listOf(SweepOutcome(profile, null, null, 0L, 0, NOT_BUILT_REASON, BroadcastState.FAILED))
        }

    internal sealed class Admission {
        data class Refused(val reason: String) : Admission()
        /** [parents] says which inputs are proven, with the values their parents state. */
        class Admitted(val parents: RawTxBinding.Verdict.Checked) : Admission()
    }

    /**
     * Pre-sign gate: whether anything on this profile may be signed.
     *
     * A legacy P2PKH signature does not commit to the amount it spends, so the amount handed to
     * the signer has to be the one the chain holds. The whole profile is refused when:
     *   - the reconcile backend was unreachable (nothing it reported was answered);
     *   - any UTXO reports a non-positive amount;
     *   - any parent transaction the lookup supplied disagrees with what the lookup reported for
     *     an outpoint (see [RawTxBinding]). One disagreement means no amount reported for the
     *     profile is used, not just that row's.
     * An input whose parent was not supplied, or does not parse, is not a refusal: it is held
     * back and reported, and the rest of the profile proceeds with proven values only.
     */
    internal fun admit(result: RecoveryScanService.ProfileResult): Admission {
        if (!result.reachableBackend) {
            return Admission.Refused("backend unreachable — refusing to sign against unverified input amounts")
        }
        val bad = result.utxos.firstOrNull { it.amountSatoshi <= 0L }
        if (bad != null) {
            return Admission.Refused(
                "non-positive amount ${bad.amountSatoshi} on ${bad.txid}:${bad.vout} — refusing sweep",
            )
        }
        return when (val checked = parents.check(result)) {
            is RawTxBinding.Verdict.Contradicted -> Admission.Refused(
                "${checked.outpoint}: ${checked.detail} — refusing to sign amounts its parent " +
                    "transaction does not state",
            )
            is RawTxBinding.Verdict.Checked -> Admission.Admitted(checked)
        }
    }

    /** The refusal reason [admit] gives, or null when the profile may proceed. */
    internal fun amountProvenanceGate(result: RecoveryScanService.ProfileResult): String? =
        (admit(result) as? Admission.Refused)?.reason

    /** One profile's sweep: one outcome per transaction its coins were split into, in the order they are sent. */
    private fun sweepProfile(
        seed: ByteArray,
        result: RecoveryScanService.ProfileResult,
        checked: RawTxBinding.Verdict.Checked,
        destAddress: String,
        feePerKb: Long,
        destIsSelf: Boolean,
        verdicts: Map<app.aroundtheblock.wallet.core.reconcile.UtxoEntry, ForeignUtxoAssetClassifier.Verdict>,
        excludeOutpoints: Set<String>,
    ): List<SweepOutcome> {
        val profile = result.profile

        // Hold back anything carrying a DigiAsset, and anything we could not ask about. Spending
        // an asset UTXO as plain DGB destroys the asset — it is not moved, it is gone — so the
        // sweep proceeds WITHOUT them and reports what it left, rather than refusing outright:
        // the held-back coins are still safe in the old wallet and can be moved deliberately.
        val partition = SweepPartition.split(
            utxos = result.utxos,
            carriesAsset = { verdicts[it]?.carriesAsset ?: false },
            // Absent from the map means never classified — same fail-closed answer as a failed
            // lookup. A UTXO the classifier never saw must not be swept by default.
            classified = { verdicts[it]?.classified ?: false },
        )
        val heldAssets = partition.assetBearing.map { "${it.txid}:${it.vout}" }
        val heldUnknown = partition.unclassified.map { "${it.txid}:${it.vout}" }
        if (heldAssets.isNotEmpty() || heldUnknown.isNotEmpty()) {
            log(
                "profile=${profile.label}: holding back ${heldAssets.size} asset-bearing and " +
                    "${heldUnknown.size} unclassified outpoint(s); sweeping ${partition.sweepable.size}",
            )
        }
        // What an earlier step or an earlier run of this session may be spending is left alone as well ([UnsureSends]).
        val leaveAlone = unsure.outpoints()
        fun claimed(u: app.aroundtheblock.wallet.core.reconcile.UtxoEntry) =
            "${u.txid}:${u.vout}" in excludeOutpoints || UnsureSends.outpointOf(u.txid, u.vout) in leaveAlone
        // The DigiAsset moves have already run. What they spent — and, for a move that failed,
        // what its plan named — is excluded here. This used to be AssetFeeReserve holding back a
        // per-asset CONSTANT chosen before anything knew what a transfer costs; it shipped at
        // 40,000 sats against a real 54,900-70,100. Reordered, there is nothing to estimate:
        // these are the outpoints concrete plans actually claimed. See RecoverySequence.
        val stillSweepable = partition.sweepable.filterNot(::claimed)
        val heldForAssets = partition.sweepable
            .filter(::claimed)
            .map { "${it.txid}:${it.vout}" }
        if (heldForAssets.isNotEmpty()) {
            log(
                "profile=${profile.label}: ${heldForAssets.size} outpoint(s) already claimed by " +
                    "the DigiAsset move(s); sweeping ${stillSweepable.size}",
            )
        }
        // Only inputs whose parent transaction states their amount and script are signed, and
        // they are signed with the values the parent states. An input without a readable parent
        // stays where it is and is reported beside the ones the asset check could not answer:
        // for both, the transaction it came from could not be read.
        val proven = stillSweepable.mapNotNull { checked.proven(it) }
        val unproven = stillSweepable.filter { checked.proven(it) == null }.map { "${it.txid}:${it.vout}" }
        if (unproven.isNotEmpty()) {
            log("profile=${profile.label}: holding back ${unproven.size} outpoint(s) whose parent " +
                "transaction was not supplied or did not parse")
        }
        val heldUnread = (heldUnknown + unproven).distinct()
        // #3: each UTXO's (chain,index) is carried straight from its
        // DerivedAddress — no positional reconstruction vs gapExternal, so a
        // dropped empty slot can't sign the wrong child key. #4: a proven copy
        // carries its parent's scriptPubKey, so a lookup row that gave none is
        // no longer skipped; skippedNoScript stays for rows that reach here without one.
        val inputs = assembleSweepInputs(result.copy(utxos = proven))

        if (inputs.txids.isEmpty()) {
            // "Everything was kept on purpose" and "nothing could be used" both arrive here with
            // no inputs, and they mean opposite things. Reporting the first as FAILED with "no
            // mappable UTXOs" tells someone looking at a wallet they can see has coins in it that
            // it malfunctioned and their funds are at risk — when in fact the wallet deliberately
            // kept them so their DigiAsset would still be movable.
            val reservedEverything = heldForAssets.isNotEmpty() && unproven.isEmpty()
            val reason = when {
                reservedEverything ->
                    "Nothing was swept — all of it was kept back so your " +
                        "${partition.assetBearing.size} DigiAsset(s) can still be moved. " +
                        "Your coins are safe where they are."
                unproven.isNotEmpty() ->
                    "no input's parent transaction could be read — ${unproven.size} left in place"
                inputs.skippedNoScript.isNotEmpty() ->
                    "all ${inputs.skippedNoScript.size} UTXO(s) missing scriptPubKey (old backend?)"
                else -> "no mappable UTXOs"
            }
            return listOf(SweepOutcome(
                profile, null, null, 0L, 0, reason,
                // Not a failure when it was deliberate. PENDING would imply a broadcast, so the
                // sweep reports FAILED only for the cases that actually went wrong.
                broadcastState = if (reservedEverything) BroadcastState.PENDING
                                 else BroadcastState.FAILED,
                skippedNoScript = inputs.skippedNoScript,
                heldBackAssets = heldAssets,
                heldBackUnknown = heldUnread,
                // Previously omitted here, so the one branch where the reserve explains
                // EVERYTHING was the one branch that did not mention it.
                heldBackFeeReserve = heldForAssets,
            ))
        }

        // One address can hold more coins than one transaction takes. The core's plan keeps a sweep that fits
        // as it is and splits a larger one, the largest coins first.
        val split = plan(inputs.amounts.toLongArray(), feePerKb)
            ?: SweepPlan(listOf(0L), inputs.amounts.map { 0 })
        val leftSmall = split.left
        val leftSmallSat = leftSmall.sumOf { inputs.amounts[it] }
        if (leftSmall.isNotEmpty() || split.transactions > 1) {
            log("profile=${profile.label}: ${inputs.txids.size} coin(s) in ${split.transactions} transaction(s), " +
                "${leftSmall.size} too small to move")
        }
        if (split.transactions == 0) {
            return listOf(SweepOutcome(
                profile, null, null, 0L, 0, TOO_SMALL_REASON,
                broadcastState = BroadcastState.FAILED,
                skippedNoScript = inputs.skippedNoScript,
                heldBackAssets = heldAssets,
                heldBackUnknown = heldUnread,
                heldBackFeeReserve = heldForAssets,
                leftSmallCount = leftSmall.size,
                leftSmallSat = leftSmallSat,
            ))
        }

        // Sent one after the other. They share no coin, so one that does not go out harms none of the others; but
        // what stopped it (no peer, another send in its way) stops the next one too, so the rest are not tried and
        // each says so. What was sent before it stays sent, and a later run finds the rest.
        val outcomes = mutableListOf<SweepOutcome>()
        for (tx in 0 until split.transactions) {
            val positions = split.coinsOf(tx)
            val outcome = if (outcomes.any { it.broadcastState == BroadcastState.FAILED }) {
                SweepOutcome(profile, null, null, 0L, positions.size, NOT_TRIED_REASON, BroadcastState.FAILED)
            } else {
                try {
                    sweepOne(seed, profile, inputs.only(positions), destAddress, feePerKb, destIsSelf, heldAssets, heldUnread, heldForAssets,
                        fail = failBroadcast?.let { split.transactions > 1 && it(tx + 1, split.transactions) } ?: false)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    // Thrown before it was handed over ([sweepOne] answers for everything after that).
                    log("profile=${profile.label}: transaction ${tx + 1} could not be made (${t.javaClass.simpleName})")
                    SweepOutcome(profile, null, null, 0L, positions.size, NOT_BUILT_REASON, BroadcastState.FAILED,
                        skippedNoScript = inputs.skippedNoScript, heldBackAssets = heldAssets, heldBackUnknown = heldUnread,
                        heldBackFeeReserve = heldForAssets)
                }
            }
            outcomes += if (tx == 0) {
                outcome.copy(part = 1, parts = split.transactions, leftSmallCount = leftSmall.size, leftSmallSat = leftSmallSat)
            } else {
                // What was left behind belongs to the profile, and is listed once.
                outcome.copy(part = tx + 1, parts = split.transactions, skippedNoScript = emptyList(),
                    heldBackAssets = emptyList(), heldBackUnknown = emptyList(), heldBackFeeReserve = emptyList())
            }
        }
        return outcomes
    }

    /** Signs and sends one transaction of a profile's sweep, and reports it. Throws only before the transaction is
     *  handed over: from there on, what is not known is reported as not known. */
    private fun sweepOne(
        seed: ByteArray,
        profile: DerivationProfile,
        inputs: SweepInputs,
        destAddress: String,
        feePerKb: Long,
        destIsSelf: Boolean,
        heldAssets: List<String>,
        heldUnread: List<String>,
        heldForAssets: List<String>,
        fail: Boolean,
    ): SweepOutcome {
        val signedHex = signSweep(seed, profile, inputs, destAddress, feePerKb) ?: return SweepOutcome(
            profile, null, null, 0L, inputs.txids.size,
            // While the wallet's history is not complete the gate lets no signature out, whatever it spends.
            if (gate() == SendGate.State.HistoryIncomplete) SendFailure.SYNC_FIRST_REASON
            else "buildAndSignLegacySweep failed (sign mismatch or dust)",
            broadcastState = BroadcastState.FAILED,
            skippedNoScript = inputs.skippedNoScript,
            heldBackAssets = heldAssets,
            heldBackUnknown = heldUnread,
            heldBackFeeReserve = heldForAssets,
        )

        // Broadcast via the existing publishTransaction JNI — it takes raw
        // bytes, not hex, so decode here.
        val txBytes = runCatching { hexToBytes(signedHex) }.getOrNull()
            ?: return SweepOutcome(
                profile, signedHex, null, inputs.totalIn, inputs.txids.size,
                "signed hex malformed (self-check failed)",
                broadcastState = BroadcastState.FAILED,
                skippedNoScript = inputs.skippedNoScript,
                heldBackAssets = heldAssets,
                heldBackUnknown = heldUnread,
            )

        // Read back from the signed transaction, not estimated: what the inputs it spends hold,
        // at the amounts their parents state, less what it pays out. A transaction that does not
        // read back as spending exactly the proven inputs is not sent.
        val spent = inputs.txids.indices.associate { "${inputs.txids[it]}:${inputs.vouts[it]}" to inputs.amounts[it] }
        val feeSat = parents.feePaid(txBytes, spent)
            ?: return SweepOutcome(
                profile, signedHex, null, 0L, inputs.txids.size,
                "signed transaction did not read back as spending exactly its inputs — not sent",
                broadcastState = BroadcastState.FAILED,
                skippedNoScript = inputs.skippedNoScript,
                heldBackAssets = heldAssets,
                heldBackUnknown = heldUnread,
                heldBackFeeReserve = heldForAssets,
            )

        // Null: the order threw, and how far it got is not known.
        val sent: SendOrder.Outcome? = if (fail) SendOrder.Outcome.NotSent else try {
            unsure.sending(spent.keys, walletHolds = destIsSelf) { broadcast(txBytes) }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log("profile=${profile.label}: the send ended in ${t.javaClass.simpleName}; whether it went out is not known")
            null
        }
        val txid = (sent as? SendOrder.Outcome.Sent)?.txid
        // K1-RECOVERY: no input total, no fee, and the keyed tag in place of the txid.
        // Sent is sent, whatever becomes of this line and of the record: each fails on its own.
        runCatching {
            log("profile=${profile.label}: ${inputs.txids.size} input(s) swept; " +
                if (txid != null) "relayed as ${LogTag.tx(txid)}" else "not relayed")
        }
        if (txid != null) runCatching {
            // Durability: route the sweep through the same OutgoingTxStore +
            // WalletTxPersister the normal send uses so
            // SyncService.rebroadcastStrandedSends() re-publishes it if a
            // force-stop within ~1s of broadcast strands the stem before the
            // network relays it back. Best-effort — never affects on-chain state.
            //
            // Durability caveat (external-address sweeps only): when destIsSelf
            // is false, the sweep has NO wallet-relevant output, so
            // BRWalletRegisterTransaction orphans it (it isn't in the wallet's
            // tx set) and rebroadcastStrandedSends() — which re-publishes from
            // the wallet's serialized txs — can't re-broadcast it. The
            // OutgoingTxStore record then lingers with no matching wallet tx.
            // Self-transfer sweeps (destIsSelf=true) are registered normally
            // because their output pays a wallet address, so they persist and
            // re-broadcast like an ordinary send.
            //
            // isSelfTransfer tags a "recover into my own wallet" sweep (Finding 1).
            // The activity list's figures are the core's rows, never this record's.
            outgoingTxStore.record(
                txid = txid,
                sentSats = inputs.totalIn,
                feeSats = feeSat,
                toAddress = destAddress,
                isSelfTransfer = destIsSelf,
            )
            // PR 5: a sweep to an address of another wallet that this wallet does not hold is never going to be in
            // its history: settled now, or the sweep would mark it a missing payment and warn about it.
            if (!destIsSelf && HeldTx.provenAbsent(held(txid))) outgoingTxStore.markSettled(txid)
            walletTxPersister.persist()
        }
        return SweepOutcome(
            profile = profile,
            txHex = signedHex,
            txid = txid,
            sweptSat = inputs.totalIn,
            inputCount = inputs.txids.size,
            failureReason = if (sent == null) SendFailure.UNSURE_REASON else SendOrder.recoveryFailure(
                sent, "broadcast failed — no peer accepted the sweep",
            ),
            // A non-null txid is local relay only — PENDING, never confirmed (#6).
            broadcastState = if (txid == null) BroadcastState.FAILED else BroadcastState.PENDING,
            skippedNoScript = inputs.skippedNoScript,
            heldBackAssets = heldAssets,
            heldBackUnknown = heldUnread,
            heldBackFeeReserve = heldForAssets,
            feeSat = feeSat,
        )
    }

    companion object {
        /**
         * The outcome of a sweep that is left out on purpose: a step before it ended before it had sent or chosen
         * anything, and sweeping the DGB could take the coins that step's fee needs, so nothing of it is touched.
         * [reason]: [HELD_FOR_DIGIDOLLAR_REASON] or [HELD_FOR_ASSETS_REASON].
         */
        fun held(results: List<RecoveryScanService.ProfileResult>, reason: String): Result = Result(results.map {
            SweepOutcome(it.profile, null, null, 0L, 0, reason, BroadcastState.FAILED)
        })

        /** The rate every sweep pays: DigiByte's minimum relay rate, 100 sat/byte. */
        const val FEE_PER_KB = 100_000L

        /** [SweepOutcome.failureReason]s the screen has its own words for. */
        const val TOO_SMALL_REASON = "every coin is too small to move at a reasonable fee"
        const val NOT_BUILT_REASON = "the transaction could not be made; nothing of it was sent"
        const val HELD_FOR_DIGIDOLLAR_REASON = "not swept: the DigiDollar of this phrase was not moved and needs DGB for its fee"
        const val HELD_FOR_ASSETS_REASON = "not swept: the DigiAssets of this phrase were not moved and need DGB for their fees"
        const val NOT_TRIED_REASON = "not sent: an earlier transaction of this sweep did not go out"

        internal fun nativeSignSweep(
            seed: ByteArray,
            profile: DerivationProfile,
            inputs: SweepInputs,
            destAddress: String,
            feePerKb: Long,
        ): String? = NativeBridge.buildAndSignLegacySweep(
            seedBytes = seed,
            hmacKey = profile.hmacKey,
            prefixPath = profile.prefixPath,
            txidsHex = inputs.txids.toTypedArray(),
            vouts = inputs.vouts.toIntArray(),
            amounts = inputs.amounts.toLongArray(),
            chainIndices = inputs.chains.toIntArray(),
            addressIndices = inputs.indices.toIntArray(),
            scriptPubKeysHex = inputs.scripts.toTypedArray(),
            destAddress = destAddress,
            feePerKb = feePerKb,
        )
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex must be even length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/** Input arrays for one sweep tx, assembled from a profile's UTXOs. Each UTXO's
 *  (chain,index) comes straight from its [DerivedAddress] — no positional
 *  reconstruction (bug #3 fix). UTXOs whose backend row lacks a scriptPubKey are
 *  collected in [skippedNoScript] and skipped, not fatal to the profile (bug #4).
 *  Pure + JNI-free so it is unit-testable. */
internal data class SweepInputs(
    val txids: List<String>,
    val vouts: List<Int>,
    val amounts: List<Long>,
    val chains: List<Int>,
    val indices: List<Int>,
    val scripts: List<String>,
    val totalIn: Long,
    val skippedNoScript: List<String>,
) {
    /** The inputs at [positions], in that order; all of them, unchanged, when it names them all in order. */
    fun only(positions: List<Int>): SweepInputs =
        if (positions == txids.indices.toList()) this
        else SweepInputs(
            txids = positions.map { txids[it] }, vouts = positions.map { vouts[it] },
            amounts = positions.map { amounts[it] }, chains = positions.map { chains[it] },
            indices = positions.map { indices[it] }, scripts = positions.map { scripts[it] },
            totalIn = positions.sumOf { amounts[it] }, skippedNoScript = skippedNoScript,
        )
}

/** Every parent transaction the scan's answers carried, by txid. */
fun suppliedParents(
    results: List<RecoveryScanService.ProfileResult>,
): Map<String, app.aroundtheblock.wallet.core.reconcile.RawTxEntry> =
    HashMap<String, app.aroundtheblock.wallet.core.reconcile.RawTxEntry>().apply { results.forEach { putAll(it.rawTxs) } }

internal fun assembleSweepInputs(
    result: RecoveryScanService.ProfileResult,
): SweepInputs {
    val byAddress: Map<String, DerivedAddress> =
        result.derivedAddresses.associateBy { it.address }

    val txids = mutableListOf<String>()
    val vouts = mutableListOf<Int>()
    val amounts = mutableListOf<Long>()
    val chains = mutableListOf<Int>()
    val indices = mutableListOf<Int>()
    val scripts = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    var totalIn = 0L

    for (utxo in result.utxos) {
        val derived = byAddress[utxo.address] ?: continue
        val script = utxo.scriptPubKeyHex
        if (script == null) {
            // #4: one missing-scriptPubKey row must not abort the whole profile.
            skipped += utxo.address
            continue
        }
        txids += utxo.txid
        vouts += utxo.vout
        amounts += utxo.amountSatoshi
        chains += derived.chain      // #3: carried from derivation, not reconstructed
        indices += derived.index
        scripts += script
        totalIn += utxo.amountSatoshi
    }
    return SweepInputs(txids, vouts, amounts, chains, indices, scripts, totalIn, skipped)
}
