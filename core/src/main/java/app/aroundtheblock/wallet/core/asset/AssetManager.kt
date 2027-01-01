package app.aroundtheblock.wallet.core.asset

import app.aroundtheblock.wallet.core.LogTag
import app.aroundtheblock.wallet.core.SendRefusal
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.settle
import app.aroundtheblock.wallet.core.write
import app.aroundtheblock.wallet.core.asTxResult
import app.aroundtheblock.wallet.core.withDelivery
import app.aroundtheblock.wallet.core.asset.rules.AssetTransferRuleGate
import app.aroundtheblock.wallet.core.asset.rules.TransferRuleState
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.db.dao.AssetBalance
import app.aroundtheblock.wallet.core.db.dao.AssetMetadataDao
import app.aroundtheblock.wallet.core.db.dao.TransactionDao
import app.aroundtheblock.wallet.core.db.dao.UtxoDao
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService.Companion.displaySafe
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService.Companion.toDisplayModel
import app.aroundtheblock.wallet.core.model.AssetData
import app.aroundtheblock.wallet.core.model.AssetMetadata
import app.aroundtheblock.wallet.core.model.OwnedAsset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * TX-QUEUE (design 5.6): what the asset send tells its screen for each [SendOrder] outcome. Null only for a
 * send that was saved and handed to the publisher: the caller then records and persists it. A send taken back
 * was never published, so it is never reported as sent (nor recorded); a gate refusal keeps the gate's wording.
 */
internal fun assetSendStop(o: app.aroundtheblock.wallet.core.send.SendOrder.Outcome): TxResult? = when (o) {
    is app.aroundtheblock.wallet.core.send.SendOrder.Outcome.Sent -> null
    app.aroundtheblock.wallet.core.send.SendOrder.Outcome.GateRefused ->
        TxResult.Refused(app.aroundtheblock.wallet.core.SendRefusal.SEND_GATE)
    is app.aroundtheblock.wallet.core.send.SendOrder.Outcome.TakenBack -> o.asTxResult()
    // Held before this order and left as it was: never "sent" by this order, and never "nothing was sent".
    is app.aroundtheblock.wallet.core.send.SendOrder.Outcome.KeptHeld -> o.asTxResult()
    app.aroundtheblock.wallet.core.send.SendOrder.Outcome.NotSent ->
        TxResult.Error("Broadcast failed — check peer connection")
}

/**
 * Pure per-row parse of a [app.aroundtheblock.wallet.core.bridge.NativeBridge.getTransactionDetails]
 * line's `sent` / `blockHeight` fields (source-fix / C2): decides whether a
 * wallet-known tx is an unconfirmed OUTGOING send — one where we spent from
 * our own inputs (`sent > 0`) but it hasn't confirmed yet (`blockHeight >=
 * TX_UNCONFIRMED`, i.e. `Int.MAX_VALUE`). An incoming (`sent == 0`) unconfirmed
 * receive returns false — only the outgoing-and-unconfirmed combination is
 * gated. Top-level and dependency-free so it's directly unit-testable without
 * any NativeBridge/DAO mocking.
 */
internal fun isOutgoingUnconfirmedRow(sent: Long, blockHeight: Long): Boolean =
    sent > 0L && blockHeight >= Int.MAX_VALUE.toLong()

/**
 * Format a raw (smallest-unit) token count into human units for display, inserting
 * a decimal point [decimals] places from the right (zero-padded). Mirrors
 * digiasset-core `getStrCount` (DigiAsset.cpp:595-601). decimals<=0 → the integer
 * as-is. E.g. (5000, 2) -> "50.00"; (5, 2) -> "0.05"; (20, 0) -> "20".
 */
internal fun formatAssetCount(count: Long, decimals: Int): String {
    if (decimals <= 0) return count.toString()
    val digits = count.toString().padStart(decimals + 1, '0')
    val cut = digits.length - decimals
    return digits.substring(0, cut) + "." + digits.substring(cut)
}

/**
 * What an asset transaction moved, for display: [units] in the asset's smallest unit, its
 * [decimals], and its symbol or name when the metadata cache has them. No words are chosen
 * here — the noun for an asset with neither is the UI's, in the user's language and agreeing
 * with the quantity.
 */
data class AssetTxAmount(
    val units: Long,
    val decimals: Int,
    /** The asset's symbol, else its name; null when neither is known. */
    val label: String?,
    /** The asset's name, when known. */
    val name: String?,
    /** The asset's id, when it is resolved. */
    val assetId: String? = null,
) {
    /** [units] in human units at [decimals]: (5000, 2) -> "50.00". */
    val quantityText: String get() = formatAssetCount(units, decimals)
}

/**
 * Parse [app.aroundtheblock.wallet.core.bridge.NativeBridge.getSpendableDigiByteUtxos] output
 * ("txidHex|vout|amountSats|scriptPubKeyHex" lines) into [UtxoEntity] rows for the
 * asset-send DGB-fee selector. Sovereign DGB UTXO source (native wallet->utxos),
 * replacing the unreliable Room is_asset=0 read that read empty on synced wallets.
 * Skips malformed lines and non-positive amounts.
 */
internal fun parseNativeDgbUtxos(raw: String): List<UtxoEntity> =
    raw.trim().lines().mapNotNull { line ->
        val p = line.split("|")
        if (p.size < 4) return@mapNotNull null
        val txid = p[0].takeIf { it.length == 64 } ?: return@mapNotNull null
        val vout = p[1].toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        val sats = p[2].toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val script = decodeHexOrNull(p[3])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        UtxoEntity(
            txid = txid, vout = vout, scriptPubKey = script, satoshis = sats,
            blockHeight = 0L, isAsset = false, spent = false,
        )
    }

private fun decodeHexOrNull(hex: String): ByteArray? {
    if (hex.isEmpty() || hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/**
 * Pure builder for the sweep's txid -> isOutgoingUnconfirmed overlay
 * (source-fix / C2). Parses each
 * [app.aroundtheblock.wallet.core.bridge.NativeBridge.getTransactionDetails] row
 * (`txHash|amount|fee|blockHeight|timestamp|sent|received`) and records
 * [isOutgoingUnconfirmedRow] against its txid. Malformed rows (fewer than 6
 * `|`-fields, blank txid) are skipped. Top-level and dependency-free so the
 * sweep's overlay logic is unit-testable without any NativeBridge mocking.
 *
 * A txid ABSENT from the returned map is, by construction, an OLD tx that
 * fell outside `getTransactionDetails`' recent-100 window — and since
 * `BRWalletTransactions` is oldest-first while unconfirmed txs sort NEWEST,
 * every unconfirmed-outgoing send is guaranteed to be inside that window.
 * So callers treat an absent txid as `false` (`map[txid] ?: false`), which
 * is always correct: an out-of-window tx is necessarily confirmed.
 */
internal fun buildOutgoingUnconfirmedMap(detailRows: List<String>): Map<String, Boolean> {
    val map = HashMap<String, Boolean>()
    for (line in detailRows) {
        if (line.isBlank()) continue
        val p = line.split("|")
        if (p.size < 6) continue
        val txHash = p[0]
        if (txHash.isBlank()) continue
        val blockHeight = p[3].toLongOrNull() ?: 0L
        val sent = p[5].toLongOrNull() ?: 0L
        map[txHash] = isOutgoingUnconfirmedRow(sent, blockHeight)
    }
    return map
}

/**
 * How many DigiAsset units a transaction's inputs carried, or null for "unknown".
 *
 * The implicit-change rule ([AssetTxQuantity.implicitChange]) can only be applied once we
 * know the input total, and that answer has to be exact or explicitly absent: a guessed
 * total propagates into [AssetManager.sendAsset]'s OP_RETURN, where over-stating it makes
 * digiasset-core throw `exceptionInvalidTransfer` and clear every asset output — burning
 * the whole input.
 *
 * Per input outpoint:
 *  - we hold a row for it with a positive quantity → that quantity;
 *  - we hold a row for it with a stored zero → 0 units only if nothing in the transaction that
 *    created it directs units to that output ([rowIsTargeted] answers `false`: ordinary DGB
 *    change). Every owned output of an asset transaction gets a row and a row's quantity starts
 *    at zero, so on a targeted output a zero is "not totalled here" (a percent target, a
 *    remainder left unknown), never a count → UNKNOWN, as is a row with no targeting answer;
 *  - no row, and the funding tx carries no DigiAsset payload → 0 units (a plain DGB input);
 *  - no row, but the funding tx IS an asset tx → UNKNOWN (it could hold any amount);
 *  - funding tx unretrievable → UNKNOWN.
 *
 * [unresolved], when given, is filled if stored-zero rows are the whole reason for UNKNOWN, so a
 * caller can say which rows keep an output held out.
 *
 * Top-level and dependency-free (every probe is a lambda) so it is unit-testable without a
 * NativeBridge — whose static initializer does `System.loadLibrary` and cannot run on the
 * host JVM, the same constraint the other seams in this file are shaped around.
 */
internal suspend fun resolveInputAssetUnits(
    inputs: List<Pair<String, Int>>,
    rowQuantity: suspend (String, Int) -> Long?,
    isAssetTx: suspend (String) -> Boolean?,
    rowIsTargeted: suspend (String, Int) -> Boolean?,
    unresolved: ZeroRowInputs? = null,
): Long? {
    var total = 0L
    var zeroRows: MutableList<Pair<String, Int>>? = null
    for ((txid, vout) in inputs) {
        val stored = rowQuantity(txid, vout)
        if (stored != null && stored > 0L) {
            // A total that does not fit a count is not a total.
            total = try { Math.addExact(total, stored) } catch (e: ArithmeticException) { return null }
            continue
        }
        if (stored != null) {
            if (rowIsTargeted(txid, vout) == false) continue    // ordinary DGB change: no units
            if (unresolved == null) return null                 // nobody asked why
            (zeroRows ?: ArrayList<Pair<String, Int>>().also { zeroRows = it }).add(txid to vout)
            continue
        }
        // No row. Only a funding tx we can prove carries no DigiAsset payload is safely 0.
        if (isAssetTx(txid) != false) return null
    }
    val unknown = zeroRows ?: return total
    unresolved?.rows?.addAll(unknown)
    unresolved?.otherUnits = total
    return null
}

/**
 * ASSET-PROOF-GUARD-KT. The input total every hold path reads: [resolved] (the answer of
 * [resolveInputAssetUnits]) when it is known; otherwise what a stored remainder proof says
 * ([proofUnits]: the instructions' assigned total, null without a proof) — but a proof is never
 * trusted against the wallet's own rows. It is read only when every input was read ([inputs] is
 * null when any could not be) and their known positive rows sum to 0 or exactly to that total.
 * An unread input, any other sum, or one that does not fit a count leaves the total unknown, and
 * the hold rule holds the last output.
 *
 * The one copy: the pass in front of a spend, the targeting walk, detection and the startup
 * replay all read a proof through this, so they agree. Mirrors the C core's ASSET-HOLD-ONE-RULE.
 */
internal suspend fun inputUnitsOrRemainderProof(
    resolved: Long?,
    inputs: List<Pair<String, Int>>?,
    rowQuantity: suspend (String, Int) -> Long?,
    proofUnits: () -> Long?,
): Long? {
    if (resolved != null) return resolved
    val proven = proofUnits() ?: return null
    if (inputs == null) return null
    var known = 0L
    for ((txid, vout) in inputs) {
        val stored = rowQuantity(txid, vout) ?: continue
        if (stored <= 0L) continue
        known = try { Math.addExact(known, stored) } catch (e: ArithmeticException) { return null }
    }
    return if (known == 0L || known == proven) proven else null
}

/**
 * What one input of a transfer carried, as far as the wallet can vouch for it, or null when it
 * cannot ([AssetCredit]):
 *  - the wallet's own row, BACKED or VERIFIED → that row's asset and quantity (nothing for zero);
 *  - an UNCHECKED row storing zero on an output its transaction does not target → nothing (plain
 *    DGB change: Core delivers only to named outputs and the last one);
 *  - no row, and the transaction that created it has no data output → nothing (such a transaction
 *    can put no asset on any output);
 *  - anything else → unknown.
 */
internal suspend fun backedInputStack(
    txid: String,
    vout: Int,
    row: suspend (String, Int) -> UtxoEntity?,
    parentHasDataOutput: suspend (String) -> Boolean?,
    rowIsTargeted: suspend (String, Int) -> Boolean?,
): List<AssetUnits>? {
    val r = row(txid, vout)
    if (r != null) {
        if (AssetCredit.counts(r.assetCredit)) {
            if (r.assetQuantity <= 0L) return emptyList()
            val id = r.assetId?.takeIf { it.isNotEmpty() } ?: return null
            return listOf(AssetUnits(id, r.assetQuantity))
        }
        if (r.assetCredit == AssetCredit.UNCHECKED && r.assetQuantity == 0L && rowIsTargeted(txid, vout) == false) {
            return emptyList()
        }
        return null
    }
    return if (parentHasDataOutput(txid) == false) emptyList() else null
}

/**
 * What each of [vouts] holds after a TRANSFER or BURN: DigiAsset Core's allocation
 * ([AssetTransferAllocator]) over the input stacks [backedInputStack] can vouch for. [inputs] is
 * every input in order, or null when they could not all be read. An output the allocation cannot
 * decide is [OutputCredit.Unknown] — never the sum of the instructions that name it.
 *
 * Top-level with every probe a lambda, so it runs on the JVM; same constraint as
 * [resolveInputAssetUnits].
 */
internal suspend fun transferOutputCredits(
    header: DecodedAssetHeader,
    inputs: List<Pair<String, Int>>?,
    outputCount: Int,
    vouts: List<Int>,
    row: suspend (String, Int) -> UtxoEntity?,
    parentHasDataOutput: suspend (String) -> Boolean?,
    rowIsTargeted: suspend (String, Int) -> Boolean?,
    ruleFree: suspend (String) -> Boolean,
    payloadExact: Boolean = true,
): OutputCredits {
    val allocation = if (!payloadExact) {
        AssetTransferAllocator.Result.Indeterminate("payload not read exactly")
    } else {
        val stacks: List<List<AssetUnits>?> = inputs?.map { (txid, vout) ->
            backedInputStack(txid, vout, row, parentHasDataOutput, rowIsTargeted)
        } ?: listOf(null)
        val free = HashSet<String>()
        for (id in stacks.filterNotNull().flatten().map { it.assetId }.distinct()) if (ruleFree(id)) free.add(id)
        AssetTransferAllocator.allocate(header, stacks, outputCount) { it in free }
    }
    return OutputCredits(allocation, header, outputCount, vouts)
}

/**
 * What an ISSUANCE's [vouts] hold: DigiAsset Core's distribution of the issued units
 * ([AssetTransferAllocator.allocateIssuance]) under the id the wallet names the new asset by.
 * Without an exact reading of the payload, an output an instruction names (or the last one) is
 * [OutputCredit.Unknown], never the issuer's claimed total.
 */
internal fun issuanceOutputCredits(
    header: DecodedAssetHeader,
    assetId: String,
    outputCount: Int,
    vouts: List<Int>,
    payloadExact: Boolean,
): OutputCredits = OutputCredits(
    AssetTransferAllocator.allocateIssuance(header, assetId, outputCount, payloadExact),
    header, outputCount, vouts,
)

/**
 * Is [carrier] the transaction's first OP_RETURN output? [carrier] is the script
 * [AssetManager]'s carrier choice took from [scripts]; it is compared by position (the same
 * array), not by contents (BRAssetDetect.h: carrierIsFirstOpReturn).
 */
internal fun carrierIsFirstOpReturn(scripts: List<ByteArray>, carrier: ByteArray): Boolean =
    scripts.firstOrNull { it.isNotEmpty() && it[0] == 0x6A.toByte() } === carrier

/**
 * The issuance walk's rename (BRAssetDetectRename): only an "unresolved:" placeholder is renamed,
 * never a derived id, and only when the carrier is the transaction's first OP_RETURN output.
 */
internal fun issuanceRenameAllowed(
    placeholderAssetId: String,
    placeholderDerived: Boolean,
    carrierIsFirstOpReturn: Boolean,
): Boolean = placeholderAssetId.startsWith("unresolved:") && !placeholderDerived && carrierIsFirstOpReturn

/**
 * When the issuance walk is due (BRAssetDetect.h: issuanceWalkDue): for an issuance the walk has
 * not answered for in this process, which brings the issuance's facts; after that, only while a
 * write left a row unresolved that the rename can rename.
 */
internal fun issuanceWalkDue(
    isIssuance: Boolean,
    walkedInSession: Boolean,
    anyUnresolved: Boolean,
    renameAllowed: Boolean,
): Boolean = isIssuance && (!walkedInSession || (anyUnresolved && renameAllowed))

/** An allocation and what it means for each of the wallet's outputs. */
internal class OutputCredits(
    val allocation: AssetTransferAllocator.Result,
    header: DecodedAssetHeader,
    outputCount: Int,
    vouts: List<Int>,
) {
    val credits: Map<Int, OutputCredit> =
        vouts.associateWith { vout -> AssetCreditRules.forOutput(allocation, header, vout, outputCount) }

    /** The one asset the transaction provably moved, when it moved exactly one; null otherwise. */
    val movedAsset: String?
        get() = (allocation as? AssetTransferAllocator.Result.Allocated)?.assetsMoved?.singleOrNull()
}

/**
 * On-chain facts for [assetId], found by walking back from [startTxid] and, when that walk names
 * another asset, from each of [otherParents]. A walk's answer is accepted only when it is
 * [assetId] itself: the id is derived from its issuance, so reaching that issuance from any
 * starting point yields the asset's own facts, while the asset some other lineage reaches says
 * nothing about this one. [known] short-circuits with facts already proven. Null when no walk
 * reaches [assetId].
 */
internal suspend fun factsForNamedAsset(
    assetId: String,
    startTxid: String,
    otherParents: suspend () -> List<String>,
    known: suspend (String) -> ResolvedAssetFacts?,
    resolve: suspend (String) -> ResolvedAssetFacts?,
): ResolvedAssetFacts? {
    known(assetId)?.let { if (it.assetId == assetId) return it }
    resolve(startTxid)?.let { if (it.assetId == assetId) return it }
    for (parent in otherParents().distinct()) {
        if (parent == startTxid) continue
        resolve(parent)?.let { if (it.assetId == assetId) return it }
    }
    return null
}

/** Filled by [resolveInputAssetUnits] when stored-zero rows are the whole reason its answer is
 *  "unknown": which rows, and what every other input carried. Left empty otherwise. */
internal class ZeroRowInputs {
    val rows: MutableList<Pair<String, Int>> = ArrayList()
    var otherUnits: Long = 0L
}

/** What the hold rule reads about one output of an asset transaction the wallet holds; see
 *  [AssetManager.heldOutputFacts]. [heldByRuleNow] is the startup replay's answer for the output
 *  today: true held, false not held (its remainder is known, or proven, to be zero), null no answer. */
class HeldOutputFacts(
    val header: DecodedAssetHeader,
    val firstNonOpReturnVout: Int?,
    val outputCount: Int,
    val heldByRuleNow: Boolean?,
    val rowQuantity: Long?,
)

/**
 * May the transaction that created a fee coin's output [vout] have put DigiAsset units on it? The
 * fact [app.aroundtheblock.wallet.core.asset.send.AssetTransferPlanner.feeCoinEligible] reads. The
 * core answers the same question (BRAssetFeeCoinParentFact), and both answer the shared vectors
 * (native/src/test/host/asset_send_dgb_change_kat/fee_parent_vectors.txt, FeeCoinParentVectorsTest).
 *
 * [scripts] are all of the transaction's output scripts, in order; [version] its nVersion when known.
 *  - true when it carries a DigiDollar marking (the nVersion marker or a DigiDollar OP_RETURN);
 *  - false when it has no data output;
 *  - false when its carrier, by the one carrier rule, is a TRANSFER (never an issuance or a burn) with
 *    no rules that reads exactly to its end ([AssetPayloadCheck]), and neither reader directs a unit
 *    to [vout]: [AssetTxQuantity.targetsOutput] with the units that came in unknown (named by no
 *    instruction or range, and not the last output) and the instruction-naming test the core's
 *    classifier makes ([instructionNamesOutput]). An earlier asset send's DGB change (output 2 of 4)
 *    is such an output;
 *  - true for any other data-carrying transaction; null when [scripts] is null or has no [vout].
 */
internal fun feeCoinParentMayCredit(
    scripts: List<ByteArray>?,
    version: Int?,
    vout: Int,
    shape: DigiAssetCarrierRule.TxShape = DigiAssetCarrierRule.TxShape.UNKNOWN,
    decoder: DigiAssetDecoder = DigiAssetDecoder(),
): Boolean? {
    if (scripts == null || vout < 0 || vout >= scripts.size) return null
    if ((version != null && OneFamily.versionMarksDigiDollar(version)) || OneFamily.scriptsMarkDigiDollar(scripts)) return true
    if (scripts.none { it.isNotEmpty() && (it[0].toInt() and 0xFF) == 0x6a }) return false
    val carrier = DigiAssetCarrierRule.verdict(scripts, decoder, shape) as? DigiAssetCarrierRule.Verdict.Carrier ?: return true
    val h = carrier.header
    if (h.operation != app.aroundtheblock.wallet.core.model.AssetOperation.TRANSFER || h.hasRules ||
        !AssetPayloadCheck.readsExactly(carrier.script, h)) return true
    if (AssetTxQuantity.targetsOutput(h, vout, null, null, scripts.size)) return true
    return instructionNamesOutput(h, vout)
}

/** The core classifier's question (BRTxOutputIsAsset over _BRCarrierNames): does an instruction name
 *  [vout]? A range names every output from 0 to its endpoint. Only asked of a transfer, where output
 *  31 is a real output and nothing destroys. */
internal fun instructionNamesOutput(header: DecodedAssetHeader, vout: Int): Boolean =
    header.transferInstructions.any { if (it.range) vout <= it.outputIndex else it.outputIndex == vout }

/** What [outputIsTargeted] reads of the transaction that created an output. */
internal class AssetTxShape(
    val header: DecodedAssetHeader,
    val firstNonOpReturnVout: Int?,
    val outputCount: Int,
    /** The outpoints it spends, read only when a remainder has to be resolved; null when they
     *  could not all be read. */
    val inputs: () -> List<Pair<String, Int>>?,
)

/**
 * Does transaction [txid] direct asset units to its output [vout]? The question
 * [resolveInputAssetUnits] puts about an input whose row stores a zero, answered with the rule
 * detection applies to outputs ([AssetTxQuantity.targetsOutput]) — so an input is read the way it
 * was, or would have been, held when it was an output. Null is "no answer": the transaction
 * cannot be read.
 *
 * The payload alone decides every output but one. An instruction target, a percent target and
 * an issuer's marker are targeted whatever came in; an output nothing names that is not the last
 * is not. Only for the last output of a transaction that may leave a remainder do the units its
 * own inputs carried matter, and those are resolved the same way, one transaction further back.
 * In the ordinary case that is the run of sends which each paid their fee with the change of the
 * one before — the shape a wallet with one dominant DGB coin makes on every send.
 *
 * **The run is followed to its start, however long it is**, so the answer for an output does not
 * depend on how many sends came before it: ordinary change of a transaction whose inputs carried
 * known quantities is answered `false` at any depth, and stays in the plain-coin set. The walk
 * keeps its own state on the heap rather than on the call stack, reads each transaction once, and
 * steps back only through transactions the wallet itself holds — so its work is one pass over
 * that part of the wallet's own history and no further.
 *
 * [settled] is a caller's record, for one pass, of input totals already resolved (null = resolved
 * as unknown). It is read before resolving and written after — and only totals the walk resolved
 * all the way down are written, so a later reader never takes a provisional "unknown" as settled.
 */
internal suspend fun outputIsTargeted(
    txid: String,
    vout: Int,
    shapeOf: suspend (String) -> AssetTxShape?,
    rowQuantity: suspend (String, Int) -> Long?,
    isAssetTx: suspend (String) -> Boolean?,
    settled: MutableMap<String, Long?>? = null,
    provenInputUnits: (String, DecodedAssetHeader) -> Long? = { _, _ -> null },
): Boolean? = TargetingWalk(shapeOf, rowQuantity, isAssetTx, settled, provenInputUnits).answer(txid, vout)

/**
 * One question put to [outputIsTargeted], and everything it read on the way: the shapes, rows and
 * input totals it has already resolved, plus an explicit stack so that following a long run of
 * transactions costs heap and not call frames.
 */
private class TargetingWalk(
    private val shapeOf: suspend (String) -> AssetTxShape?,
    private val rowQuantity: suspend (String, Int) -> Long?,
    private val isAssetTx: suspend (String) -> Boolean?,
    private val settled: MutableMap<String, Long?>?,
    private val provenInputUnits: (String, DecodedAssetHeader) -> Long?,
) {
    private val shapes = HashMap<String, AssetTxShape?>()
    private val inputLists = HashMap<String, List<Pair<String, Int>>?>()
    private val rows = HashMap<Pair<String, Int>, Long?>()
    private val totals = HashMap<String, Long?>()

    /** False once a total here had to be taken before everything under it was resolved. Nothing
     *  this walk resolved is then written into the caller's record. */
    private var everyTotalResolvedBelow = true

    /** One transaction on the stack, and how far through the transactions under it we are. */
    private class Step(val txid: String, val below: List<String>) { var next = 0 }

    suspend fun answer(txid: String, vout: Int): Boolean? {
        val tx = shape(txid) ?: return null
        fromPayload(tx, vout)?.let { return it }
        resolveTotals(txid)
        val answer = answerFromTotals(txid, vout)
        if (everyTotalResolvedBelow) settled?.putAll(totals)
        return answer
    }

    /**
     * Resolve the input total of [root] and of every transaction under it, deepest first. Each is
     * visited once, so a run of n transactions costs one pass over it however deep [root] sits.
     */
    private suspend fun resolveTotals(root: String) {
        if (totalResolved(root)) return
        val stack = ArrayList<Step>()
        val onTheWay = HashSet<String>()
        stack.add(Step(root, restsOn(root)))
        onTheWay.add(root)
        while (stack.isNotEmpty()) {
            val step = stack[stack.lastIndex]
            if (step.next < step.below.size) {
                val below = step.below[step.next++]
                if (totalResolved(below)) continue
                if (!onTheWay.add(below)) {
                    // Already on the way here: nothing under it is left to resolve first. Its
                    // total stays unresolved, and this walk records nothing for the caller.
                    everyTotalResolvedBelow = false
                    continue
                }
                stack.add(Step(below, restsOn(below)))
                continue
            }
            stack.removeAt(stack.lastIndex)
            onTheWay.remove(step.txid)
            totals[step.txid] = inputTotalOf(step.txid)
        }
    }

    /** The transactions whose own input total has to be resolved before [txid]'s can be: the ones
     *  that created a stored-zero input of [txid] which the payload alone does not answer for. */
    private suspend fun restsOn(txid: String): List<String> {
        val tx = shape(txid) ?: return emptyList()
        val inputs = inputsOf(txid, tx) ?: return emptyList()
        var below: MutableList<String>? = null
        for ((funding, vout) in inputs) {
            val stored = row(funding, vout) ?: continue
            if (stored > 0L) continue
            val fundingTx = shape(funding) ?: continue
            if (fromPayload(fundingTx, vout) != null) continue
            val list = below ?: ArrayList<String>().also { below = it }
            if (funding !in list) list.add(funding)
        }
        return below ?: emptyList()
    }

    /** [txid]'s input total, with every stored-zero input answered from what is already resolved
     *  — so this never steps back a further transaction and the walk's depth stays one. */
    private suspend fun inputTotalOf(txid: String): Long? {
        val tx = shape(txid) ?: return null
        val inputs = inputsOf(txid, tx) ?: return null
        val rowOf: suspend (String, Int) -> Long? = { funding, vout -> row(funding, vout) }
        return inputUnitsOrRemainderProof(
            resolved = resolveInputAssetUnits(
                inputs = inputs,
                rowQuantity = rowOf,
                isAssetTx = isAssetTx,
                rowIsTargeted = { funding, vout -> answerFromTotals(funding, vout) },
            ),
            inputs = inputs,
            rowQuantity = rowOf,
            proofUnits = { provenInputUnits(txid, tx.header) },
        )
    }

    /** The targeting answer for one output, from the payload and the totals already resolved. */
    private suspend fun answerFromTotals(txid: String, vout: Int): Boolean? {
        val tx = shape(txid) ?: return null
        fromPayload(tx, vout)?.let { return it }
        if (!totalResolved(txid)) {
            everyTotalResolvedBelow = false
            return null
        }
        return AssetTxQuantity.targetsOutput(
            tx.header, vout, tx.firstNonOpReturnVout, totalOf(txid), tx.outputCount,
        )
    }

    /** What the payload alone says, or null when only a remainder decides. */
    private fun fromPayload(tx: AssetTxShape, vout: Int): Boolean? = when {
        // Not even an unknown remainder would land here.
        !AssetTxQuantity.targetsOutput(tx.header, vout, tx.firstNonOpReturnVout, null, tx.outputCount) -> false
        // Named whatever the inputs carried.
        AssetTxQuantity.targetsOutput(tx.header, vout, tx.firstNonOpReturnVout, 0L, tx.outputCount) -> true
        else -> null
    }

    private fun totalResolved(txid: String) = totals.containsKey(txid) || settled?.containsKey(txid) == true

    private fun totalOf(txid: String): Long? = if (totals.containsKey(txid)) totals[txid] else settled?.get(txid)

    private suspend fun shape(txid: String): AssetTxShape? =
        if (shapes.containsKey(txid)) shapes[txid] else shapeOf(txid).also { shapes[txid] = it }

    private fun inputsOf(txid: String, tx: AssetTxShape): List<Pair<String, Int>>? =
        if (inputLists.containsKey(txid)) inputLists[txid] else tx.inputs().also { inputLists[txid] = it }

    private suspend fun row(txid: String, vout: Int): Long? {
        val key = txid to vout
        return if (rows.containsKey(key)) rows[key] else rowQuantity(txid, vout).also { rows[key] = it }
    }
}

/** Native's asset signer ([NativeBridge.buildAndSignAssetTransferTx]), as a seam: its parameters, one for one. */
internal fun interface AssetTransferSigner {
    fun sign(
        inputTxidsHex: Array<String>,
        inputVouts: IntArray,
        inputAmounts: LongArray,
        inputScriptPubKeysHex: Array<String>,
        outputAddresses: Array<String>,
        outputAmounts: LongArray,
        outputScriptsHex: Array<String>,
        approvedToAddress: String,
        approvedRecipientSats: Long,
        planFeeSats: Long,
        approvedMaxFeeSats: Long,
    ): String?
}

/**
 * Orchestration layer for DigiAsset operations.
 *
 * Responsibilities:
 *  - Exposes a Flow of [OwnedAsset]s combining UTXO balances with cached metadata.
 *  - Provides per-asset transaction history.
 *  - Parses raw transactions for embedded asset data via the JNI bridge and
 *    [DigiAssetDecoder].
 *  - Stores new asset UTXOs and queues IPFS metadata fetches.
 *  - Stubs out asset-transfer transaction building (full implementation in Task 8).
 */
class AssetManager(
    private val utxoDao: UtxoDao,
    private val transactionDao: TransactionDao,
    private val metadataDao: AssetMetadataDao,
    private val metadataService: AssetMetadataService,
    private val decoder: DigiAssetDecoder = DigiAssetDecoder(),
    private val assetNetworkClient: app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient? = null,
    private val outgoingTxStore: app.aroundtheblock.wallet.core.OutgoingTxStore? = null,
    private val walletTxPersister: app.aroundtheblock.wallet.core.WalletTxPersister? = null,
    /** Where the parent-walk keeps what it proves. Defaults to process-lifetime memory so
     *  callers without a database behave identically, just without persistence. */
    private val provenanceStore: ProvenanceStore = InMemoryProvenanceStore(),
    /** Seam for "hold this outpoint out of the plain-DGB spendable set". Defaults to the native
     *  bridge in production; a test supplies a recording fake so the protection decision can be
     *  asserted without loading the native library. The default lambda does not touch
     *  [NativeBridge] until it is invoked, so merely constructing an AssetManager never does. */
    private val registerAssetOutpoint: (String, Int) -> Boolean =
        { txid, vout -> NativeBridge.registerAssetOutpoint(txid, vout) },
    /** Seam the startup replay uses to decide whether a stored row with a zero quantity is a
     *  targeted asset carrier (as opposed to ordinary DGB change). Null in production, where the
     *  replay re-reads the transaction through the bridge ([defaultResolveRowTargets]); a test
     *  injects a fake so the replay can be exercised without the native library. */
    private val resolveRowTargets: (suspend (String, Int) -> Boolean?)? = null,
    /** Seam for the pass [sendAsset] runs before it reads a coin. Null in production, where it is
     *  [holdAssetOutputsBeforeSpend]; a test injects a recording fake. */
    private val beforeSpend: (suspend () -> Unit)? = null,
    /** Transactions whose last output is proven to carry no units ([RemainderProofWalk]). Every
     *  hold path reads it where the wallet's own rows leave a remainder unknown. Defaults to
     *  process-lifetime memory; production passes a persistent store so a proof survives a
     *  restart and the startup replay does not hold the output out again. */
    private val remainderProofs: RemainderProofStore = InMemoryRemainderProofStore(),
    /** Where an asset send confirms what each of its asset inputs holds. Null means no source,
     *  and then no asset send or move is built (see [app.aroundtheblock.wallet.core.asset.send.AssetSendSelection]). */
    private val assetStackSource: app.aroundtheblock.wallet.core.asset.send.AssetStackSource? = null,
    /** Seam for "does the transaction that created this txid have a data output". Null in
     *  production, where it reads the transaction's outputs through the bridge. */
    private val parentHasDataOutput: ((String) -> Boolean?)? = null,
    /** Seam for ONE-FAMILY: whether [txid]:[vout] may be spent by no asset send (true), may be
     *  (false), or cannot be judged (null). Null in production, where native answers. */
    private val outpointOtherFamily: ((String, Int) -> Boolean?)? = null,
    /** Whether a peer took a published transfer: the same wait as a DGB and a DigiDollar send
     *  ([app.aroundtheblock.wallet.core.Delivery.await]). A test supplies the answer. */
    private val awaitDelivery: suspend (String) -> app.aroundtheblock.wallet.core.Delivery = { txid ->
        app.aroundtheblock.wallet.core.Delivery.await {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { NativeBridge.getPublishResult(txid) }
        }
    },
) {

    // Seams for [sendAsset]'s native calls, as [registerAssetOutpoint] is: a test replaces them to see what is handed to
    // the signer. Nothing in production does (AssetSignGateApprovalWiringTest).
    internal var signAssetTransfer: AssetTransferSigner = AssetTransferSigner {
            inputTxidsHex, inputVouts, inputAmounts, inputScriptPubKeysHex, outputAddresses, outputAmounts, outputScriptsHex, approvedToAddress, approvedRecipientSats, planFeeSats, approvedMaxFeeSats ->
        NativeBridge.buildAndSignAssetTransferTx(
            inputTxidsHex, inputVouts, inputAmounts, inputScriptPubKeysHex, outputAddresses, outputAmounts, outputScriptsHex, approvedToAddress, approvedRecipientSats, planFeeSats, approvedMaxFeeSats,
        )
    }
    internal var isPayable: (String) -> Boolean = { NativeBridge.isValidAddress(it) }
    internal var plainCoins: () -> String = { NativeBridge.getSpendableDigiByteUtxos() }
    internal var dgbChangeAddress: () -> String? = { NativeBridge.getChangeAddress(0, 0) }

    init {
        // Whatever builds a spend from the plain-coin set runs this first; see [SpendPreflight].
        // Only stored here, and it touches the bridge only when run, so constructing an
        // AssetManager still loads nothing.
        SpendPreflight.install { holdAssetOutputsBeforeSpend() }
    }

    /** Chooses and confirms an asset send's inputs. One per manager, so what it confirms or sets
     *  aside is remembered for the life of the process. */
    internal val sendSelection: app.aroundtheblock.wallet.core.asset.send.AssetSendSelection by lazy {
        app.aroundtheblock.wallet.core.asset.send.AssetSendSelection(
            stackSource = observedStackSource,
            parentMayCredit = { txid, vout ->
                parentHasDataOutput?.let { seam -> seam(txid) } ?: nativeFeeCoinParentMayCredit(txid, vout)
            },
            outpointOtherFamily = outpointOtherFamily ?: ::nativeOutpointOtherFamily,
        )
    }

    /**
     * ONE-FAMILY for one outpoint, from native: true when native files it as DigiDollar or holds its
     * dual-family transaction (OTHER_FAMILY), or when the wallet's copy of the transaction shows the same
     * from its scripts; false when it shows neither; null -- cannot be judged, never offered -- when the
     * probe fails, native does not hold the funding transaction, or its outputs cannot be read.
     */
    private fun nativeOutpointOtherFamily(txid: String, vout: Int): Boolean? {
        val state = runCatching { NativeBridge.outpointSpentState(txid, vout) }.getOrNull() ?: return null
        return OneFamily.judgeFromNative(state, vout, decoder) { nativeOutputLines(txid) }
    }

    /** What the DigiAsset indexer says [txid]:[vout] holds; "no answer" when there is no source. */
    suspend fun assetStackOf(txid: String, vout: Int): app.aroundtheblock.wallet.core.asset.send.StackLookup =
        observedStackSource?.stackOf(txid, vout) ?: app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable

    private val _assetIndexStatus = kotlinx.coroutines.flow.MutableStateFlow<AssetIndexStatus>(AssetIndexStatus.Current)

    /**
     * Whether the DigiAsset index's latest answer was that it is still catching up
     * ([AssetIndexStatusRule]). While it is, holdings are shown as last known: nothing is removed
     * or zeroed, and an output it has not reached simply waits. Process lifetime.
     */
    val assetIndexStatus: kotlinx.coroutines.flow.StateFlow<AssetIndexStatus> get() = _assetIndexStatus

    /** [assetStackSource], with every answer folded into [assetIndexStatus]. Every stack lookup
     *  the manager makes (a receipt, a send's inputs, a recovery move) goes through this one. */
    private val observedStackSource: app.aroundtheblock.wallet.core.asset.send.AssetStackSource? =
        assetStackSource?.let { source ->
            app.aroundtheblock.wallet.core.asset.send.AssetStackSource { txid, vout ->
                source.stackOf(txid, vout).also { answer ->
                    _assetIndexStatus.update { AssetIndexStatusRule.next(it, answer) }
                }
            }
        }

    /** Outputs seen waiting on the indexer since the current [indexerWaitPass] began. */
    private val waitingOnIndexer = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Runs [pass], one whole pass over the wallet's transactions, counting the outputs it finds
     * waiting for the indexer. When it finishes having found none, a "catching up" answer is no
     * longer the reason anything is missing, and nothing will ask again to clear it (a syncing
     * answer met by a send or a recovery lookup has no receipt behind it), so it is cleared here.
     * A pass that does not finish clears nothing: it did not look at everything.
     */
    internal suspend fun <T> indexerWaitPass(pass: suspend () -> T): T {
        waitingOnIndexer.set(0)
        receiptLedger.startPass()
        val result = pass()
        if (waitingOnIndexer.get() == 0) {
            _assetIndexStatus.value = AssetIndexStatus.Current
            receiptLedger.clear()
        } else if (receiptLedger.endPassHasOutstanding() && _assetIndexStatus.value !is AssetIndexStatus.CatchingUp) {
            // The status is the pass's, not its last lookup's (#355, Codex P2): a later output's
            // answer set it Current while an earlier one is still waiting on a lookup that got no
            // answer ([IndexerReceiptLedger]). Catching up, the index's own answer, stands.
            _assetIndexStatus.value = AssetIndexStatus.Unreachable
        }
        return result
    }

    /** Which waiting receipts' latest lookup got no answer, per [indexerWaitPass]. */
    private val receiptLedger = IndexerReceiptLedger()

    /** Whether the wallet's copy of [txid] has an OP_RETURN output; null when it cannot be read. */
    /** [feeCoinParentMayCredit] for [txid]:[vout] as the wallet holds the transaction. */
    /** [feeCoinParentMayCredit] for [txid]:[vout] as the wallet holds the transaction. Its nVersion is not
     *  read here: a coin of a transaction carrying the DigiDollar nVersion marker is never offered to an
     *  asset send in the first place (ONE-FAMILY, [nativeOutpointOtherFamily]). */
    private fun nativeFeeCoinParentMayCredit(txid: String, vout: Int): Boolean? {
        val outputs = runCatching { NativeBridge.getTransactionOutputsForHash(txid) }.getOrNull()
        val shape = DigiAssetCarrierRule.shapeOf(outputs) {
            runCatching { NativeBridge.getTransactionInputsForHash(txid) }.getOrNull()?.size
        }
        return feeCoinParentMayCredit(DigiAssetCarrierRule.scriptsOfLines(outputs), null, vout, shape, decoder)
    }

    private fun nativeParentHasDataOutput(txid: String): Boolean? {
        val outs = runCatching { NativeBridge.getTransactionOutputsForHash(txid) }.getOrNull() ?: return null
        if (outs.isEmpty()) return null
        return outs.any { line -> line.split("|").getOrNull(2)?.lowercase()?.startsWith("6a") == true }
    }

    /** Walks a transfer back to its issuance, resuming rather than restarting. The hop
     *  function below is the only part that touches the network or JNI. */
    private val provenanceWalker: AssetProvenanceWalker by lazy {
        AssetProvenanceWalker(hop = ::classifyProvenanceHop, store = provenanceStore)
    }

    // ── Transfer-rule gate (spec 2026-09-06-ruled-asset-transfer-gate-design §5) ─────────────

    /**
     * What the wallet already knows, without touching the network: the issuance opcode the
     * provenance walk recorded and the rules object the proxy last reported. UNKNOWN until both
     * a walk has reached this asset's issuance since the column existed and, for unlocked
     * assets, forever — a reissuance can still add rules to those.
     */
    suspend fun transferRuleState(assetId: String): TransferRuleState {
        val facts = provenanceStore.issuanceFactsFor(assetId)
        val apiRulesPresent = metadataDao.rulesJsonFor(assetId)?.let { json ->
            runCatching { org.json.JSONObject(json).length() > 0 }.getOrNull()
        }
        return AssetTransferRuleGate.stateOf(facts?.issuanceOpcode, facts?.issuanceLocked, apiRulesPresent)
    }

    /**
     * The decimals [assetId]'s issuance fixes, from the walk that reached it; null when none has. The metadata row's
     * `decimals` is no proof: it reads 0 until the chain facts are merged into it, and a missing row reads 0 too. An asset
     * whose rules are [TransferRuleState.NONE] always has them: that answer comes from the same facts.
     */
    suspend fun provenDecimals(assetId: String): Int? = provenanceStore.issuanceFactsFor(assetId)?.divisibility

    /**
     * Bring [assetId]'s metadata row to the facts of the issuance a walk reached, when its decimals or supply differ from
     * them or there is no row: balances and the send form are read from that row, and a rules lookup can create it with 0
     * decimals. Asks nothing of the network. Does nothing while no issuance has been reached.
     */
    suspend fun applyProvenFacts(assetId: String) {
        val facts = provenanceStore.issuanceFactsFor(assetId) ?: return
        val row = metadataDao.getMetadata(assetId)?.displaySafe()
        if (row != null && row.decimals == facts.divisibility && row.totalSupply == facts.totalSupply) return
        storeChainFacts(ResolvedAsset(facts.assetId, facts.totalSupply, facts.divisibility, facts.metadataCid))
    }

    /**
     * Establish the state for the asset created by the transaction [txid] belongs to: walk to
     * the issuance ignoring the cache (so pre-upgrade rows learn the opcode), then ask the proxy.
     * Used by the screens when [transferRuleState] is UNKNOWN and by the recovery classifier,
     * whose outpoints are unnamed until walked. UNKNOWN when the walk cannot reach an issuance.
     */
    suspend fun verifyTransferRulesForTx(txid: String): TransferRuleState =
        verifyFactsForTx(txid).second

    /**
     * The walk's verdict together with WHAT it was a verdict about.
     *
     * The identity half is not incidental: the walk resolves the derived asset id, which need not
     * be the id the caller named. Returns `null to UNKNOWN` when the walk cannot reach an issuance.
     *
     * The catches log rather than swallow (a silent catch here reads on-device as "rules unknown"
     * with no reason recorded) and re-throw cancellation, which is control flow, not a failure.
     * The Log calls are themselves wrapped: android.util.Log is an unmocked stub that throws on
     * the JVM, and this catch IS reached from a JVM test — the walk's first act is a NativeBridge
     * call with no library behind it.
     */
    private suspend fun verifyFactsForTx(
        txid: String,
        expectedAssetId: String? = null,
    ): Pair<ResolvedAssetFacts?, TransferRuleState> {
        val facts = try {
            if (expectedAssetId != null) {
                // The row names its asset from its credit; find that asset's issuance from
                // whichever input leads to it, not only the first.
                walkFactsFor(txid, expectedAssetId, forceToIssuance = true)
            } else {
                provenanceWalker.resolve(txid, forceToIssuance = true)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            runCatching { android.util.Log.w("AssetManager", "rule walk failed for ${LogTag.tx(txid)}", t) }
            null
        } ?: return null to TransferRuleState.UNKNOWN

        val apiRulesPresent = try {
            metadataService.refreshRules(facts.assetId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            runCatching {
                android.util.Log.w("AssetManager", "rules lookup failed for ${facts.assetId}", t)
            }
            null
        }
        return facts to AssetTransferRuleGate.stateOf(
            facts.issuanceOpcode, facts.issuanceLocked, apiRulesPresent,
        )
    }

    /**
     * [verifyTransferRulesForTx] from one of the asset's held outputs.
     *
     * The verdict must be about the asset that was ASKED about. A UTXO the walk has not yet named
     * carries an `unresolved:<txid>` placeholder asset_id that [getOwnedAssets] groups by, so the
     * screen can ask under the placeholder while the walk resolves the DERIVED id. Handing back
     * that walk's verdict let the screen read NONE and offer Send, while [sendAsset]'s own
     * `transferRuleState("unresolved:...")` read UNKNOWN and refused — the user paid a PIN prompt
     * to be told "Blocked". A verdict for another asset is no verdict for this one.
     */
    suspend fun verifyTransferRules(assetId: String): TransferRuleState =
        verifyTransferRulesImpl(assetId, ownedScriptHexesCached(), ::nativeSpentState, ::nativeOutputLines, ::nativeInputCount)

    /** [verifyTransferRules] with its native reads passed in. It walks from the first row the
     *  count rule keeps ([firstCountedRow]): a row the balance excludes (one an earlier carrier
     *  rule credited) must not stand in for the asset and turn a genuine holding's answer UNKNOWN. */
    internal suspend fun verifyTransferRulesImpl(
        assetId: String,
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
        fundingOutputLines: suspend (String) -> Array<out String?>?,
        fundingInputCount: (String) -> Int?,
    ): TransferRuleState {
        val utxo = firstCountedRow(assetId, ownedScriptHexes, spentState, fundingOutputLines, fundingInputCount)
            ?: return TransferRuleState.UNKNOWN
        val (facts, state) = verifyFactsForTx(utxo.txid, expectedAssetId = assetId)
        return if (facts?.assetId == assetId) state else TransferRuleState.UNKNOWN
    }

    /**
     * Flow of owned assets grouped by asset_id, with quantities and metadata.
     *
     * Emits a new list whenever either the UTXO set or the metadata cache changes.
     * Assets without cached metadata have [OwnedAsset.metadata] == null until
     * [processAssetUtxo] triggers a background fetch.
     */
    @OptIn(FlowPreview::class)
    fun getOwnedAssets(): Flow<List<OwnedAsset>> {
        return utxoDao.getAssetBalances()
            .combine(metadataDao.getAllMetadata()) { naiveBalances, metadata -> naiveBalances to metadata }
            // Collapse rapid utxos-table churn during sync into ONE recompute per window —
            // the native-authoritative recompute below is not free (per-row native probes),
            // and firing it on every insert adds back-pressure to the sync loop.
            .debounce(250L)
            .map { (_, metadata) ->
            // displaySafe: rows cached before the category filter still carry what the old filter let through.
            val metadataMap = metadata.associateBy { it.assetId }.mapValues { (_, row) -> row.displaySafe() }
            // NATIVE-AUTHORITATIVE display balance: the naive DB SUM over spent=0 rows
            // over-counts, because the Room UTXO cache accumulates phantoms (recipient
            // markers from sends, dead-send change, dropped txs, and rows an earlier carrier
            // rule credited). Recompute what the wallet ACTUALLY holds from the sovereign native
            // view (the count rule: [isHeldForDisplay] plus the carrier verdict, DA-014-REF).
            // Null when the owned-script set is unavailable (wallet not loaded): the last good
            // answer is shown, never the naive SUM, which would bring every excluded row back.
            // This is DISPLAY ONLY — nothing is deleted.
            val held = displayHeldBalances(runCatching { computeHeldAssetBalances() }.getOrNull())
            val rows: List<Triple<String, Long, Int>> =
                held.entries.filter { it.value.quantity > 0 }
                    .map { Triple(it.key, it.value.quantity, it.value.utxoCount) }
            rows.map { (assetId, quantity, utxoCount) ->
                val meta = metadataMap[assetId]
                OwnedAsset(
                    assetId = assetId,
                    quantity = quantity,
                    // The one row-to-screen mapping (documentRead included); idempotent displaySafe.
                    metadata = meta?.toDisplayModel(),
                    utxoCount = utxoCount,
                    transferRules = transferRuleState(assetId),
                )
            }
        }.flowOn(kotlinx.coroutines.Dispatchers.IO)
    }

    /** A native-authoritative held balance for one asset: the summed quantity and
     *  UTXO count over the rows [isHeldForDisplay] accepts. */
    data class HeldBalance(val quantity: Long, val utxoCount: Int)

    @Volatile private var lastHeldBalances: Map<String, HeldBalance>? = null

    /**
     * What the Assets screen shows for a recompute that answered [computed]. A recompute that
     * could not run (null: the owned-script set was unavailable) shows the LAST GOOD answer, as
     * [ownedScriptHexesCached] keeps its last good set, and nothing before there has been one. It
     * never falls back to the naive DB sum: that sum counts every row the count rule excludes.
     */
    internal fun displayHeldBalances(computed: Map<String, HeldBalance>?): Map<String, HeldBalance> {
        if (computed != null) {
            lastHeldBalances = computed
            return computed
        }
        return lastHeldBalances ?: emptyMap()
    }

    /**
     * Compute per-assetId held balances from the SOVEREIGN native view instead of a
     * naive SUM over the Room cache. Returns null (→ caller falls back to the DB SUM)
     * if the owned-script set is unavailable, so a native hiccup never blanks assets.
     * DISPLAY ONLY — never deletes; wraps the real NativeBridge probes as lambdas over
     * the testable core, same host-JVM constraint as the prune/heal impls.
     */
    suspend fun computeHeldAssetBalances(): Map<String, HeldBalance>? =
        computeHeldAssetBalancesImpl(
            ownedScriptHexesCached(),
            spentState = ::nativeSpentState,
            fundingOutputLines = ::nativeOutputLines,
            fundingInputCount = ::nativeInputCount,
        )

    private fun nativeSpentState(txid: String, vout: Int): Int =
        runCatching { NativeBridge.outpointSpentState(txid, vout) }.getOrDefault(-99)

    private fun nativeOutputLines(txid: String): Array<out String?>? =
        runCatching { NativeBridge.getTransactionOutputsForHash(txid) }.getOrNull()

    private fun nativeInputCount(txid: String): Int? =
        runCatching { NativeBridge.getTransactionInputsForHash(txid)?.size }.getOrNull()

    /**
     * DA-014-REF, the count side: why output [vout] of the transaction listed by [lines] can NOT
     * hold credited units under the one carrier rule, or null when it can. A row counts only if its
     * funding transaction's verdict is [DigiAssetCarrierRule.Verdict.Carrier] and the carrier's
     * instructions can deliver to [vout] (an instruction names it, or it is the last output, where
     * the remainder goes). Computed on every recompute, so a row written under an earlier rule
     * stops counting as soon as the rule no longer credits it; the row itself is kept.
     */
    internal fun carrierCreditRefusal(lines: Array<out String?>?, vout: Int, inputCount: () -> Int?): String? {
        val scripts = DigiAssetCarrierRule.scriptsOfLines(lines) ?: return "carrier:unreadable"
        val carrier = when (val v = DigiAssetCarrierRule.verdict(scripts, decoder, DigiAssetCarrierRule.shapeOf(lines, inputCount))) {
            DigiAssetCarrierRule.Verdict.None -> return "carrier:none"
            DigiAssetCarrierRule.Verdict.Undecided -> return "carrier:undecided"
            is DigiAssetCarrierRule.Verdict.Carrier -> v
        }
        // ONE-FAMILY: a transaction that also carries a DigiDollar marking is credited to neither family.
        if (OneFamily.scriptsMarkDigiDollar(scripts)) return "carrier:onefamily-digidollar"
        if (vout < 0 || vout >= scripts.size) return "carrier:no-such-output"
        val isOpReturn: (ByteArray) -> Boolean = { it.isNotEmpty() && it[0] == 0x6A.toByte() }
        if (isOpReturn(scripts[vout])) return "carrier:data-output"
        val firstNonOpReturn = scripts.indexOfFirst { !isOpReturn(it) }.takeIf { it >= 0 }
        return if (AssetTxQuantity.targetsOutput(carrier.header, vout, firstNonOpReturn, null, scripts.size)) null
        else "carrier:not-targeted"
    }

    @Volatile private var ownedScriptsCache: Set<String> = emptySet()
    @Volatile private var ownedScriptsCacheAtMs: Long = 0L

    /**
     * Cached [buildOwnedScriptHexes]. That call enumerates the wallet's ENTIRE address
     * set natively (dumpAllAddresses → O(all addresses), holding the BRWallet lock), so
     * rebuilding it on every held-balance recompute contends with the sync loop during
     * UTXO churn. Cache it and refresh at most every [OWNED_SCRIPTS_TTL_MS]; a
     * newly-derived address is missed for at most that window, which is display-only and
     * self-corrects on the next refresh. An empty result is never cached (treated as
     * "unknown" so the caller falls back to the naive SUM instead of blanking assets).
     */
    private fun ownedScriptHexesCached(): Set<String> {
        val now = System.currentTimeMillis()
        val cached = ownedScriptsCache
        if (cached.isNotEmpty() && now - ownedScriptsCacheAtMs < OWNED_SCRIPTS_TTL_MS) return cached
        val fresh = buildOwnedScriptHexes()
        if (fresh.isNotEmpty()) {
            ownedScriptsCache = fresh
            ownedScriptsCacheAtMs = now
            return fresh
        }
        // Fresh build came back EMPTY (transient native hiccup — startSync recreate, wallet
        // lock, JNI throw). Prefer the retained non-empty stale owned-set over reverting to
        // the phantom-inflated naive SUM; only fall through to empty (→ naive fallback) if we
        // never had a good set. Don't overwrite the cache with the empty result.
        return cached
    }

    /** Force the next [ownedScriptHexesCached] to rebuild — call when the wallet may have
     *  derived a NEW address (e.g. a fresh asset deposit) so it surfaces without waiting out
     *  the TTL. Cheap: just expires the timestamp; the actual rebuild is lazy. */
    private fun invalidateOwnedScriptsCache() {
        ownedScriptsCacheAtMs = 0L
    }

    /**
     * Testable core of [computeHeldAssetBalances]. Sums [UtxoEntity.assetQuantity]
     * per assetId over reconciled-unspent rows that [isHeldForDisplay] accepts.
     * Returns null when [ownedScriptHexes] is empty (ownership unknowable → the caller
     * must fall back to the naive SUM rather than show every asset as 0).
     */
    internal suspend fun computeHeldAssetBalancesImpl(
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
        fundingOutputLines: suspend (String) -> Array<out String?>?,
        fundingInputCount: (String) -> Int? = { null },
    ): Map<String, HeldBalance>? = computeHeldAssetBalancesCore(
        ownedScriptHexes, spentState, carrierRefusalFrom(fundingOutputLines, fundingInputCount),
    )

    /** The count rule's carrier half over native reads, each funding transaction read once. */
    private fun carrierRefusalFrom(
        fundingOutputLines: suspend (String) -> Array<out String?>?,
        fundingInputCount: (String) -> Int?,
    ): suspend (String, Int) -> String? {
        val linesOf = HashMap<String, Array<out String?>?>()
        val inputsOf = HashMap<String, Int?>()
        return { txid, vout ->
            val lines = if (txid in linesOf) linesOf[txid] else fundingOutputLines(txid).also { linesOf[txid] = it }
            carrierCreditRefusal(lines, vout) {
                if (txid in inputsOf) inputsOf[txid] else fundingInputCount(txid).also { inputsOf[txid] = it }
            }
        }
    }

    /**
     * THE count rule for one row, shared by the balance and by everything that must act only on a
     * row the balance counts: null when [row] counts, otherwise why not ("not-held" covers
     * spent, unowned, unbacked and every native answer but HELD; the carrier reasons are
     * [carrierCreditRefusal]'s).
     */
    private suspend fun rowCountRefusal(
        row: app.aroundtheblock.wallet.core.db.entity.UtxoEntity,
        owned: Set<String>,
        state: Int,
        carrierRefusal: suspend (String, Int) -> String?,
    ): String? {
        if (row.spent) return "spent"
        val held = AssetCredit.counts(row.assetCredit) &&
            isHeldForDisplay(row.scriptPubKey.toHex().lowercase(), owned, row.assetSource, state,
                             everConfirmed = row.blockHeight > 0L)
        if (!held) return "not-held"
        return carrierRefusal(row.txid, row.vout)
    }

    /** The first of [assetId]'s rows the count rule keeps, or null. */
    internal suspend fun firstCountedRow(
        assetId: String,
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
        fundingOutputLines: suspend (String) -> Array<out String?>?,
        fundingInputCount: (String) -> Int?,
    ): app.aroundtheblock.wallet.core.db.entity.UtxoEntity? {
        val owned = ownedScriptHexes.map { it.lowercase() }.toSet()
        if (owned.isEmpty()) return null
        val refusal = carrierRefusalFrom(fundingOutputLines, fundingInputCount)
        for (row in utxoDao.getAssetUtxosByIdNow(assetId)) {
            val why = rowCountRefusal(row, owned, spentState(row.txid, row.vout), refusal)
            if (why == null) return row
            runCatching {
                android.util.Log.i("AssetManager",
                    "rule check skips ${LogTag.tx(row.txid)}:${row.vout} for $assetId: not counted ($why)")
            }
        }
        return null
    }

    /** For JVM tests that are NOT about the carrier rule: every funding transaction is taken as
     *  crediting the row's output. Production always goes through the overload above. */
    internal suspend fun computeHeldAssetBalancesImpl(
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
    ): Map<String, HeldBalance>? = computeHeldAssetBalancesCore(ownedScriptHexes, spentState) { _, _ -> null }

    private suspend fun computeHeldAssetBalancesCore(
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
        carrierRefusal: suspend (String, Int) -> String?,
    ): Map<String, HeldBalance>? {
        val owned = ownedScriptHexes.map { it.lowercase() }.toSet()
        if (owned.isEmpty()) return null
        val qty = HashMap<String, Long>()
        val cnt = HashMap<String, Int>()
        for (row in utxoDao.getAllAssetUtxosNow()) {
            if (row.spent) continue   // reconciled-spent — matches getAssetBalances WHERE spent=0
            val assetId = row.assetId ?: continue   // unattributed row — can't group by asset
            val scriptHex = row.scriptPubKey.toHex().lowercase()
            val state = spentState(row.txid, row.vout)
            // Units count only when they are backed (see AssetCredit), native holds the output,
            // and (DA-014-REF) the funding transaction's carrier verdict credits this output.
            val why = rowCountRefusal(row, owned, state, carrierRefusal)
            val keep = why == null
            val refusal = why?.takeIf { it.startsWith("carrier:") }
            // PER-ROW DIAGNOSTIC. Every asset-balance investigation so far has had totals
            // and no rows, which is how two different wrong diagnoses both looked plausible.
            // This is the row-level fact: which outpoint, how many units, what height, whose
            // provenance, what native says, and the resulting decision.
            android.util.Log.i("AssetManager",
                "row ${LogTag.tx(row.txid)}:${row.vout} qty=${row.assetQuantity} " +
                "h=${row.blockHeight} src=${row.assetSource} credit=${row.assetCredit} state=$state " +
                "owned=${scriptHex in owned} -> ${if (keep) "COUNT" else "drop"}" +
                (refusal?.let { " ($it)" } ?: ""))
            if (!keep) continue
            // Quantities come from the chain: a total past Long.MAX_VALUE stops there, never wraps.
            qty[assetId] = saturatingAdd(qty[assetId] ?: 0L, row.assetQuantity)
            // "UTXOs Held" counts outputs that hold units. A send's plain change is stored as
            // an asset row with quantity 0 and is held like any other; it holds none of the asset.
            if (row.assetQuantity > 0L) cnt[assetId] = (cnt[assetId] ?: 0) + 1
        }
        val result = qty.mapValues { (id, q) -> HeldBalance(q, cnt[id] ?: 0) }
        android.util.Log.i("AssetManager",
            "heldBalances: ${result.entries.joinToString { "${it.key.take(8)}=${it.value.quantity}(${it.value.utxoCount}u)" }}")
        return result
    }

    private fun saturatingAdd(a: Long, b: Long): Long = AssetSums.add(a, b)

    /**
     * Does this asset row count toward the DISPLAYED balance? Native is the authority:
     *  - not one of our scripts → NO (a recipient marker from a send WE made).
     *  - native says SPENT (0)  → NO.
     *  - native says HELD (1)   → YES (we own it and it's unspent — the real holding).
     *  - native has no record (−1, or −99 probe error) → ambiguous: a NATIVE-sourced
     *    row means native detected then LOST the tx (a dead/dropped send) → NO; a
     *    BACKEND-sourced row is a below-scan-floor holding native can't see (restored
     *    via reconcile) → YES. Provenance is the only safe tell between the two, and
     *    this is display-only so an error self-corrects (never destroys funds).
     */
    internal fun isHeldForDisplay(
        scriptHexLower: String,
        ownedLower: Set<String>,
        assetSource: String,
        nativeSpentState: Int,
        everConfirmed: Boolean = true,
    ): Boolean {
        if (scriptHexLower.isEmpty() || scriptHexLower !in ownedLower) return false
        return when (nativeSpentState) {
            AssetSpentState.SPENT -> false
            AssetSpentState.HELD -> true
            // The funding tx is known but conflicted — a stuck send that was re-sent, whose
            // outputs will never exist on-chain. Provenance must NOT rescue it the way it
            // rescues an outpoint native has merely never seen: here native has looked and
            // answered. Counting it is how one send's change gets counted twice.
            AssetSpentState.CONFLICTED -> false
            // ONE-FAMILY: native files this output as DigiDollar, or holds its dual-family
            // transaction from every send. It is never counted as an asset.
            AssetSpentState.OTHER_FAMILY -> false
            // Native has NO record of this outpoint's funding transaction. That is the
            // ONLY answer left, and it does not distinguish a phantom from a holding
            // confirmed below the scan floor — the two are identical from here.
            //
            // The old rule rescued the row when its provenance was BACKEND, on the grounds
            // that an indexer once vouched for it. That is what let phantoms in: measured
            // live, `79b27063eab3:2` (8 units, no record, BACKEND) held a supply-10 asset
            // at 17 when the wallet's real holding was 9. Two attempts to separate the two
            // cases by inference — conflicted status, then confirming height — were both
            // wrong, because the distinguishing information simply is not present.
            //
            // So the balance is now exactly what the wallet can SEE it holds: an outpoint
            // counts iff native holds it. No provenance heuristic, nothing to get wrong.
            //
            // The cost, stated plainly: a genuine below-floor holding stops displaying.
            // Nothing can create or refresh a BACKEND row any more (the indexer call was
            // removed in 4.0.36), and such a row is indistinguishable from a corpse, so for
            // ACCOUNTING the defensible default is to trust only what the wallet can
            // currently verify. The funds are unaffected either way — this is display.
            else -> false
        }
    }

    /**
     * Flow of asset transactions.
     *
     * Currently returns all transactions flagged as asset transactions in order of
     * descending timestamp for the given [assetId]. Filters by the assetId
     * column added in MIGRATION_4_5; rows predating that migration are
     * attributed by AssetHistoryBackfill via a UTXO-join + rawBytes decode.
     */
    fun getAssetHistory(assetId: String): Flow<List<TransactionEntity>> =
        transactionDao.getAssetTransactions(assetId)

    /**
     * Attempt to parse [rawTx] for embedded DigiAsset data.
     *
     * Reads the outputs through the JNI bridge and picks the carrier by the one carrier rule
     * ([DigiAssetCarrierRule], DA-014-REF). Returns null for non-asset transactions, for one the
     * rule cannot decide, or if parsing fails.
     */
    fun parseTransaction(rawTx: ByteArray): AssetData? {
        val lines = NativeBridge.getRawTransactionOutputs(rawTx)
        val scripts = DigiAssetCarrierRule.scriptsOfLines(lines) ?: return null
        val shape = DigiAssetCarrierRule.shapeOf(lines) { DigiAssetCarrierRule.inputCountOfRawTx(rawTx) }
        return (DigiAssetCarrierRule.verdict(scripts, decoder, shape) as? DigiAssetCarrierRule.Verdict.Carrier)?.header?.toAssetData()
    }

    /**
     * Native asset detection path — called on every SPV [onTransactionReceived]
     * callback. Runs the Kotlin decoder against the OP_RETURN in the
     * wallet-known tx, and if a DigiAsset header is found, inserts
     * `is_asset=true` UTXO rows for every non-OP_RETURN output and kicks off
     * an IPFS metadata fetch using the CID from the header.
     *
     * This is the backend-independent path: no listunspent call, no RPC,
     * no digiasset_core. If [digiscope.me] is down (or we're in a pure
     * sovereign configuration), assets still surface in the UI as long as
     * SPV delivered the transaction.
     *
     * Current asset-ID handling is a placeholder (`"unresolved:<txid>"`):
     *   - For ISSUANCE opcodes we can compute the real asset ID deterministically
     *     from (first_input_outpoint, locked_flag, aggregation) — wiring that
     *     derivation is M1.2 follow-on work.
     *   - For TRANSFER opcodes we need a parent-walk to the issuance tx; that
     *     is M3 follow-on work.
     *
     * Returns an [IncomingAssetInfo] carrying the decoded header and the
     * placeholder asset-id we stamped onto the UTXO rows (caller uses it
     * to label the [TransactionEntity] the same way), or null for non-asset
     * transactions — and for an unclassifiable carrier, after its owned
     * outputs have been held.
     */
    /**
     * The set of hex-encoded scriptPubKeys the wallet owns, derived from the
     * SOVEREIGN native address list (BRWalletAllAddrs — external + internal +
     * legacy chains). This is the wallet's own view, never a third party, so
     * using it to identify phantom outputs (asset outputs at addresses we don't
     * own) keeps the DigiAsset accounting sovereign. Empty if the lookup fails;
     * callers treat empty as "unknown" and fall back to non-destructive
     * behavior (never prune, never gate) so a lookup failure can't lose data.
     */
    fun buildOwnedScriptHexes(): Set<String> = runCatching {
        NativeBridge.dumpAllAddresses()
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .mapNotNull { NativeBridge.addressToScriptPubKey(it)?.toHex() }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * The DigiAsset header a transaction's outputs carry, by the one carrier rule
     * ([DigiAssetCarrierRule], DA-014-REF): DigiAsset Core's, which reads the LAST nulldata output
     * and nothing else, and which native code (BRDigiAsset.c) applies too. Null for a transaction
     * with no output tagged "DA". A transaction the rule cannot decide -- tagged, but the reference
     * reads it as plain, or a tagged carrier cannot be classified -- answers an
     * [app.aroundtheblock.wallet.core.model.AssetOperation.UNCLASSIFIABLE] header: nothing is
     * credited from it and the hold rule takes every owned output.
     */
    private fun assetCarrier(
        scripts: List<ByteArray>,
        shape: DigiAssetCarrierRule.TxShape,
    ): Pair<ByteArray, DecodedAssetHeader>? =
        when (val v = DigiAssetCarrierRule.verdict(scripts, decoder, shape)) {
            DigiAssetCarrierRule.Verdict.None -> null
            is DigiAssetCarrierRule.Verdict.Carrier -> v.script to v.header
            DigiAssetCarrierRule.Verdict.Undecided -> ByteArray(0) to DecodedAssetHeader.unclassifiable()
        }

    private fun assetCarrierHeader(scripts: List<ByteArray>, shape: DigiAssetCarrierRule.TxShape): DecodedAssetHeader? =
        assetCarrier(scripts, shape)?.second

    /** [assetCarrier] over bridge lines of which [parsedCount] parsed into [scripts]. A line that did
     *  not parse could be the carrier: the transaction is then undecided, as [DigiAssetCarrierRule]
     *  answers for it ([DigiAssetCarrierRule.scriptsOfLines] null), never plain. */
    private fun assetCarrierOfLines(
        lines: Array<out String?>,
        parsedCount: Int,
        scripts: List<ByteArray>,
        inputCount: () -> Int?,
    ): Pair<ByteArray, DecodedAssetHeader>? =
        if (parsedCount != lines.size || DigiAssetCarrierRule.scriptsOfLines(lines) == null) {
            ByteArray(0) to DecodedAssetHeader.unclassifiable()
        } else {
            assetCarrier(scripts, DigiAssetCarrierRule.shapeOf(lines, inputCount))
        }

    suspend fun processIncomingAssetTx(
        txHashHex: String,
        blockHeight: Long,
        ownedScriptHexes: Set<String>? = null,
        isOutgoingUnconfirmed: Boolean = false,
        persistAfterDetect: Boolean = false,
    ): IncomingAssetInfo? {
        val outputLines = NativeBridge.getTransactionOutputsForHash(txHashHex) ?: return null
        if (outputLines.isEmpty()) return null

        data class ParsedOutput(val vout: Int, val sats: Long, val script: ByteArray)
        val outputs = outputLines.mapNotNull { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val vout = parts[0].toIntOrNull() ?: return@mapNotNull null
            val sats = parts[1].toLongOrNull() ?: return@mapNotNull null
            val script = parts[2].hexToByteArray() ?: return@mapNotNull null
            ParsedOutput(vout, sats, script)
        }
        if (outputs.isEmpty()) return null

        // Locate the DigiAsset carrier among the OP_RETURN outputs (0x6A) and decode it.
        // DA-014-REF: an output line that cannot be read could be the carrier, so the
        // transaction is undecided (every readable owned output held), never "no asset".
        val scripts = outputs.map { it.script }
        val (carrierScript, header) = assetCarrierOfLines(outputLines, outputs.size, scripts) {
            nativeInputCount(txHashHex)
        }
            ?: return null

        // Asset-ID resolution:
        //  - ISSUANCE + locked: derive deterministically from first input outpoint.
        //    This covers assets we issue ourselves AND any issuance tx we observe
        //    directly. 100% sovereign — no network call.
        //  - TRANSFER (any) or ISSUANCE unlocked: fall back to placeholder for now;
        //    real resolution lands in M3 (SPV parent walk) and M1.2 unlocked path.
        val derivedAssetId: String? = when {
            header.operation == app.aroundtheblock.wallet.core.model.AssetOperation.ISSUANCE && header.locked -> {
                val inputs = NativeBridge.getTransactionInputsForHash(txHashHex)
                val firstInput = inputs?.firstOrNull()?.split("|", limit = 2)
                if (firstInput != null && firstInput.size == 2) {
                    val prevTxid = firstInput[0]
                    val prevVout = firstInput[1].toIntOrNull() ?: -1
                    if (prevVout >= 0) {
                        val aggregationCode = when (header.aggregation) {
                            Aggregation.AGGREGATABLE -> 0
                            Aggregation.HYBRID -> 1
                            Aggregation.DISPERSED -> 2
                        }
                        runCatching {
                            NativeBridge.deriveIssuanceAssetId(
                                firstInputTxidHex = prevTxid,
                                firstInputVout = prevVout,
                                locked = true,
                                aggregation = aggregationCode,
                                divisibility = header.divisibility,
                            )
                        }.getOrNull()
                    } else null
                } else null
            }
            else -> null
        }

        val placeholderAssetId = derivedAssetId ?: "unresolved:$txHashHex"

        // Insert non-OP_RETURN outputs as asset UTXOs. In practice only the
        // outputs we own (marker + change) end up here anyway because
        // BRWallet only tracks wallet-relevant outputs, but we also accept
        // the marker targets — they're the asset carriers by DA convention.
        //
        // Per-output quantity logic:
        //  - ISSUANCE: totalQuantity lands at the first non-OP_RETURN output
        //    (DigiAsset convention — the issuer's marker). Other outputs get 0.
        //  - TRANSFER: sum transfer instructions targeting this vout. Percent
        //    and range instructions are not resolvable without the per-input
        //    asset balances from parent txs (M3), so we skip them here —
        //    an underestimate is better than a fake number.
        //  - BURN: as TRANSFER, except a non-range instruction to output 31
        //    destroys its units; the burn's other instructions still deliver.
        val firstNonOpReturn = outputs.firstOrNull {
            it.script.isEmpty() || it.script[0] != 0x6A.toByte()
        }?.vout

        // Per-output quantity is the sovereign [AssetTxQuantity.forOutputTotal] rule
        // (ISSUANCE / FIXED + RANGE transfer / BURN; percent skipped) PLUS the implicit
        // change — the units the explicit instructions leave unassigned, which the
        // protocol credits to the transaction's LAST output. Resolving that needs the
        // input quantities, which we take from the rows we already hold.
        // Each call totals what it needs on its own, with no record shared across the sweep's
        // calls: detection WRITES rows as it goes, so a total carried over from an earlier call
        // could rest on a row that has since been raised, and a total that is too low reads a
        // remainder as nothing. The pass in front of a spend and the startup replay, which write
        // no row, each keep one record for the whole run.
        val zeroRowInputs = ZeroRowInputs()
        val inputLines = NativeBridge.getTransactionInputsForHash(txHashHex)
        val parsedInputs = (inputLines ?: emptyArray()).map { line ->
            val p = line.split("|", limit = 2)
            val prevVout = p.getOrNull(1)?.toIntOrNull()
            if (prevVout == null || p[0].length != 64 || prevVout < 0) null else p[0] to prevVout
        }
        val inputUnits = detectedInputUnits(
            txHashHex = txHashHex,
            header = header,
            inputs = if (inputLines == null || parsedInputs.any { it == null }) null else parsedInputs.filterNotNull(),
            resolved = if (inputLines == null) null else resolveInputAssetUnits(
                inputs = parsedInputs.filterNotNull(),
                rowQuantity = { txid, vout -> utxoDao.getAssetUtxoAt(txid, vout)?.assetQuantity },
                isAssetTx = { txid -> txHasAssetPayload(txid) },
                rowIsTargeted = { txid, vout ->
                    inputRowIsTargeted(txid, vout, ::heldOutputLines, ::heldInputLines) { txHasAssetPayload(it) }
                },
                unresolved = zeroRowInputs,
            ),
        )
        val outputCount = outputLines.size

        // Ownership gate. `outputs` comes from getTransactionOutputsForHash,
        // which returns ALL of the tx's outputs unfiltered — NOT just the ones
        // we own. For a transfer WE send, the recipient's marker output carries
        // the full sent quantity; inserting it here manufactures a phantom
        // is_asset/spent=0 row for an output we don't control, which then
        // inflates SUM(asset_quantity) (the displayed balance) and can even be
        // re-selected as an un-signable input on the next send. So skip any
        // output whose scriptPubKey isn't one of our own addresses.
        //
        // Both error directions self-heal: a false-positive (phantom slips in,
        // e.g. owned-set empty) is pruned by the sovereign ownership reconcile
        // in reconcileAssetRowsLocally; a false-negative (we drop one of our
        // own change markers) is re-derived by native detection / the backend
        // refresh over the same sovereign address set. If the owned set can't
        // be built we fall back to insert-everything and let the prune clean up
        // — never worse than before. Built ONCE by the caller (the 30s sweep)
        // and passed in, so we don't recompute it per tx.
        val owned = ownedScriptHexes ?: buildOwnedScriptHexes()

        // The wallet-owned, non-OP_RETURN outputs of this transaction. Outputs we don't own are
        // skipped (see ownership-gate note above) only when we actually have an owned set — an
        // empty set means the lookup failed, in which case we defer to the prune.
        val ownedOutputs = outputs.filter { out ->
            !(out.script.isNotEmpty() && out.script[0] == 0x6A.toByte()) &&
                (owned.isEmpty() || out.script.toHex() in owned)
        }

        // FAIL CLOSED, independent of whether we can display an amount: every owned output an
        // instruction targets — explicit target, range, percent, and the implicit-change
        // remainder — is held out of the spendable DGB set at once, so a detected asset output
        // can never be consumed by a plain DGB send before the next restart. An owned output no
        // instruction targets is ordinary DGB change and stays spendable. An unswept output is
        // recoverable; a destroyed asset is not.
        protectTargetedOutputs(
            txHashHex = txHashHex,
            header = header,
            ownedVouts = ownedOutputs.map { it.vout },
            firstNonOpReturnVout = firstNonOpReturn,
            inputUnits = inputUnits,
            outputCount = outputCount,
            onNewlyHeld = { vout ->
                logIfHeldForZeroRows(txHashHex, vout, header, firstNonOpReturn, outputCount, zeroRowInputs)
            },
        )

        // A carrier tagged "DA" that cannot be classified: the hold above took every owned output
        // (AssetTxQuantity.targetsOutput). There is no quantity, asset id or metadata to record,
        // so no row is written and the transaction is not reported as an asset transaction.
        if (header.operation == app.aroundtheblock.wallet.core.model.AssetOperation.UNCLASSIFIABLE) return null

        // What each owned output HOLDS, as opposed to what the instructions claim for it: DigiAsset
        // Core's distribution, computed on the device. An issuance distributes the units it
        // creates; a transfer distributes what its inputs carried, which the wallet can vouch for
        // only for its own backed rows and coins whose creating transaction has no data output.
        // Either needs the OP_RETURN read exactly as Core reads it. Anything undecided is Unknown
        // and waits for the indexer below. See AssetCredit.
        val isIssuance = header.operation == app.aroundtheblock.wallet.core.model.AssetOperation.ISSUANCE
        val payloadExact = AssetPayloadCheck.readsExactly(carrierScript, header)
        // Rows already settled are final (an unspent output's contents do not change), so a
        // transaction whose owned rows are all settled is not allocated again on every sweep.
        val allSettled = ownedOutputs.isNotEmpty() && ownedOutputs.all { out ->
            AssetCredit.isSettled(utxoDao.getAssetUtxoAt(txHashHex, out.vout)?.assetCredit)
        }
        val outputCredits: OutputCredits? = if (allSettled) null else if (isIssuance) {
            issuanceOutputCredits(header, placeholderAssetId, outputCount, ownedOutputs.map { it.vout }, payloadExact)
        } else runCatching {
            transferOutputCredits(
                header = header,
                inputs = if (inputLines == null || parsedInputs.any { it == null }) null else parsedInputs.filterNotNull(),
                outputCount = outputCount,
                vouts = ownedOutputs.map { it.vout },
                row = { txid, vout -> utxoDao.getAssetUtxoAt(txid, vout) },
                parentHasDataOutput = { txid -> (parentHasDataOutput ?: ::nativeParentHasDataOutput)(txid) },
                rowIsTargeted = { txid, vout ->
                    inputRowIsTargeted(txid, vout, ::heldOutputLines, ::heldInputLines) { txHasAssetPayload(it) }
                },
                ruleFree = { assetId -> transferRuleState(assetId) == TransferRuleState.NONE },
                payloadExact = payloadExact,
            )
        }.getOrNull()
        val credits: Map<Int, OutputCredit> = outputCredits?.credits.orEmpty()

        var anyStillUnresolved = false
        for (out in ownedOutputs) {
            val claimed = AssetTxQuantity.forOutputTotal(
                header, out.vout, firstNonOpReturn, inputUnits, outputCount,
            )
            val credit = credits[out.vout] ?: OutputCredit.Unknown
            val stillUnresolved = persistDetectedAssetOutput(
                txHashHex = txHashHex,
                vout = out.vout,
                scriptPubKey = out.script,
                sats = out.sats,
                blockHeight = blockHeight,
                placeholderAssetId = placeholderAssetId,
                computedQty = claimed,
                isOutgoingUnconfirmed = isOutgoingUnconfirmed,
                credit = credit,
            )
            if (stillUnresolved) anyStillUnresolved = true
            // Someone else's inputs: what this output holds is asked of the indexer the send path
            // already trusts, and the row counts only once it has answered.
            // Only an output known to be ours: with no owned set every output was taken above,
            // and the indexer is not told about outputs that belong to someone else.
            if (credit == OutputCredit.Unknown && !isOutgoingUnconfirmed && owned.isNotEmpty()) {
                runCatching {
                    settleFromIndexer(txHashHex, out.vout, placeholderAssetId,
                        maxUnits = AssetCreditRules.maxDeliverable(header, out.vout, outputCount))
                }
                    .onFailure { android.util.Log.d("AssetManager", "receipt check threw for ${LogTag.tx(txHashHex)}:${out.vout}", it) }
            }
        }
        // The per-asset history lists a transaction under the asset its backed rows name, or,
        // for one that left the wallet no output (a whole holding sent away), the one asset its
        // inputs provably moved — never the first input's walk. Once per session.
        if (!isOutgoingUnconfirmed && txHashHex !in labelledInSession) {
            val named = utxoDao.getAssetUtxosForTxNow(txHashHex)
                .filter { AssetCredit.counts(it.assetCredit) }
                .sortedByDescending { it.assetQuantity }
                .firstNotNullOfOrNull { r -> r.assetId?.takeIf { it.isNotEmpty() && !it.startsWith("unresolved:") } }
                ?: outputCredits?.movedAsset?.takeIf { ownedOutputs.isEmpty() && !it.startsWith("unresolved:") }
            if (named != null) {
                runCatching { transactionDao.updateAssetId(txHashHex, named) }
                labelledInSession.add(txHashHex)
            }
        }

        // Kick off metadata fetch if we have a CID (issuance only).
        // Keyed by the placeholder assetId so the UI can display a name
        // even before we resolve the real asset ID.
        header.metadataCid?.let { cid ->
            runCatching { metadataService.getMetadata(placeholderAssetId, cid) }
                .onFailure {
                    android.util.Log.d("AssetManager", "metadata fetch failed for $cid", it)
                }
        }

        // A transfer is never named by the parent walk: the walk follows the first input, which
        // need not be where the units came from (the sender chooses the input order). Its rows
        // are named by their credit above; the walk only fetches on-chain facts for an asset a
        // backed row of this transaction already names.
        if (!isIssuance) {
            runCatching { walkFactsForCreditedAssets(txHashHex) }
                .onFailure { android.util.Log.d("AssetManager", "M3 facts walk threw for ${LogTag.tx(txHashHex)}", it) }
        }

        if (isIssuance) {
            issuanceWalk(
                txHashHex = txHashHex,
                placeholderAssetId = placeholderAssetId,
                renameAllowed = issuanceRenameAllowed(
                    placeholderAssetId, derivedAssetId != null, carrierIsFirstOpReturn(scripts, carrierScript),
                ),
                anyStillUnresolved = anyStillUnresolved,
            )
        }

        val result = IncomingAssetInfo(header = header, assetId = placeholderAssetId)
        maybePersistAfterDetect(persistAfterDetect, result)
        return result
    }

    /**
     * M3 parent-walk for an issuance, when [issuanceWalkDue] says so: the first walk in this
     * process brings the issuance's facts (chain facts for rows resolved in a prior session), and
     * it repeats only while a row is unresolved that the rename can rename. On an answer the
     * transaction is marked walked, the rows under [placeholderAssetId] (and the history label)
     * take the answer's id when [renameAllowed] ([issuanceRenameAllowed]) and the id differs, and
     * the answer's facts are stored. [resolve] is [resolveTransferAssetId] in production.
     */
    internal suspend fun issuanceWalk(
        txHashHex: String,
        placeholderAssetId: String,
        renameAllowed: Boolean,
        anyStillUnresolved: Boolean,
        resolve: suspend (String) -> ResolvedAsset? = ::resolveTransferAssetId,
    ) {
        if (!issuanceWalkDue(true, walkedInSession.contains(txHashHex), anyStillUnresolved, renameAllowed)) return
        runCatching {
            val resolved = resolve(txHashHex)
            if (resolved != null) {
                walkedInSession.add(txHashHex)
                val rename = renameAllowed && resolved.assetId.isNotEmpty() && resolved.assetId != placeholderAssetId
                if (rename) {
                    utxoDao.replaceAssetId(placeholderAssetId, resolved.assetId)
                    // Also rewrite the TransactionEntity.assetId so the
                    // per-asset transfer history query picks this tx up
                    // under the real id instead of the placeholder.
                    transactionDao.updateAssetId(txHashHex, resolved.assetId)
                }

                applyChainFacts(resolved)
                android.util.Log.i("AssetManager",
                    "M3 resolved ${LogTag.tx(txHashHex)} → ${resolved.assetId} " +
                    "(supply=${resolved.totalSupply} div=${resolved.divisibility}; " +
                    "${if (rename) "placeholder rewritten" else "rows unchanged"})")
            }
        }.onFailure { android.util.Log.d("AssetManager", "M3 walk threw for ${LogTag.tx(txHashHex)}", it) }
    }

    /**
     * Persist on-chain facts from an issuance header the walk reached, and ask for the asset's
     * metadata and transfer rules. The facts are authoritative — totalSupply and decimals are
     * cryptographically tied to the issuance tx, whereas name/imageUrl depend on IPFS
     * reachability. Seed an empty row if needed, then merge the chain fields so we don't clobber
     * any existing IPFS-sourced metadata.
     */
    private suspend fun applyChainFacts(resolved: ResolvedAsset) {
        storeChainFacts(resolved)

        // Issuance-side metadata fetch — uses the CID we just
        // extracted from the issuance header (authoritative)
        // rather than waiting on backend getAssetData.
        runCatching {
            metadataService.getMetadata(resolved.assetId, resolved.metadataCid)
        }

        // Transfer-rule signal for the asset this walk just named. Without it the
        // rules column is only ever written by verifyTransferRulesForTx, so the
        // common path — an asset that arrives and is walked in the background —
        // reached the send screen with nothing stored and had to walk again.
        // Inside the once-per-walk branch, so at most one proxy call per newly
        // resolved asset.
        runCatching { metadataService.refreshRules(resolved.assetId) }
            .onFailure {
                android.util.Log.w(
                    "AssetManager", "refreshRules failed for ${resolved.assetId}", it,
                )
            }
    }

    /** The row half of [applyChainFacts]: the issuance's own fields, over whatever row is there. */
    private suspend fun storeChainFacts(resolved: ResolvedAsset) {
        metadataDao.insertChainFacts(
            app.aroundtheblock.wallet.core.db.entity.AssetMetadataEntity(
                assetId = resolved.assetId,
                totalSupply = resolved.totalSupply,
                decimals = resolved.divisibility,
                metadataCid = resolved.metadataCid,
                cachedAt = System.currentTimeMillis(),
            )
        )
        metadataDao.updateChainFacts(
            assetId = resolved.assetId,
            totalSupply = resolved.totalSupply,
            decimals = resolved.divisibility,
            metadataCid = resolved.metadataCid,
        )
    }

    /**
     * On-chain facts for the assets this transfer's backed rows name ([AssetCredit]).
     *
     * The walk resolves an asset by following a transaction's FIRST input back to an issuance.
     * That is the sender's choice, not where the units came from, so its answer is used only
     * when it is the asset the row already names: a walk that reaches the issuance of the named
     * asset yields that asset's own facts whichever input it started from, because the id is
     * derived from the issuance itself. When the first input's walk reaches another asset, the
     * walk is tried from each other input's transaction. Nothing here renames a row.
     *
     * At most one attempt per transaction per [FACTS_WALK_RETRY_MS] until every named asset has
     * its facts.
     */
    private suspend fun walkFactsForCreditedAssets(txHashHex: String) {
        if (walkedInSession.contains(txHashHex)) return
        val named = utxoDao.getAssetUtxosForTxNow(txHashHex)
            .filter { AssetCredit.counts(it.assetCredit) && it.assetQuantity > 0L }
            .mapNotNull { it.assetId }
            .filter { it.isNotEmpty() && !it.startsWith("unresolved:") }
            .distinct()
        if (named.isEmpty()) return
        val now = System.currentTimeMillis()
        val last = factsWalkAttemptAt[txHashHex]
        if (last != null && now - last < FACTS_WALK_RETRY_MS) return
        factsWalkAttemptAt[txHashHex] = now

        var allFound = true
        for (assetId in named) {
            val facts = walkFactsFor(txHashHex, assetId, forceToIssuance = false)
            if (facts == null) {
                allFound = false
                continue
            }
            applyChainFacts(
                ResolvedAsset(facts.assetId, facts.totalSupply, facts.divisibility, facts.metadataCid),
            )
            android.util.Log.i("AssetManager",
                "M3 facts for ${facts.assetId} via ${LogTag.tx(txHashHex)} " +
                    "(supply=${facts.totalSupply} div=${facts.divisibility}; row named by its credit)")
        }
        if (allFound) {
            walkedInSession.add(txHashHex)
            factsWalkAttemptAt.remove(txHashHex)
        }
    }

    /** [factsForNamedAsset] over the walker, starting from [txid] and then from the
     *  transactions its other inputs spend. */
    private suspend fun walkFactsFor(txid: String, assetId: String, forceToIssuance: Boolean): ResolvedAssetFacts? =
        factsForNamedAsset(
            assetId = assetId,
            startTxid = txid,
            otherParents = {
                val lines = heldInputLines(txid) ?: return@factsForNamedAsset emptyList()
                lines.drop(1).mapNotNull { it?.split("|", limit = 2)?.getOrNull(0)?.takeIf { p -> p.length == 64 } }
            },
            known = { if (forceToIssuance) null else provenanceStore.issuanceFactsFor(it) },
            resolve = { provenanceWalker.resolve(it, forceToIssuance) },
        )

    /**
     * Persist-on-detect decision (C6), extracted as its own seam so it's
     * testable without touching `NativeBridge` at all: [processIncomingAssetTx]
     * itself can't be driven directly from a host-JVM unit test (its own
     * prefix unconditionally calls the real `NativeBridge` singleton, whose
     * `init` block does `System.loadLibrary("core-lib")` — see the seam note
     * on [persistDetectedAssetOutput] for the same pre-existing constraint).
     *
     * Durability rationale: a freshly-received asset tx needs to survive an
     * app restart, or it's absent from the rebuilt native wallet tx set and
     * its NATIVE-provenance row looks phantom to the ownership prune — so the
     * receive path (SyncService.onTransactionReceived) snapshots the wallet's
     * tx set via [walletTxPersister] right after a detect. Only fires when
     * [persistAfterDetect] is true (the receive path; the periodic sweep
     * passes the default `false` and must never persist here) AND [detected]
     * is non-null (an asset tx was actually found — a non-asset received tx
     * must not trigger a snapshot).
     */
    internal fun maybePersistAfterDetect(persistAfterDetect: Boolean, detected: IncomingAssetInfo?) {
        if (persistAfterDetect && detected != null) runCatching { walletTxPersister?.persist() }
    }

    /**
     * The protection decision, extracted as its own seam so it is testable without
     * `NativeBridge` — the same constraint the other seams in this file are shaped around. Holds
     * every owned output an instruction targets out of the plain-DGB spendable set through the
     * injected [registerAssetOutpoint]. Targets are, via [AssetTxQuantity.targetsOutput], the
     * explicit instruction outputs, every output a range names, percent targets, and the
     * implicit-change remainder; an owned output nothing targets is ordinary DGB change and is
     * left spendable — protecting every `is_asset` row instead would lock ordinary change out of
     * spending. Returns the number of outpoints newly protected; [onNewlyHeld] hears each of them.
     */
    internal fun protectTargetedOutputs(
        txHashHex: String,
        header: DecodedAssetHeader,
        ownedVouts: List<Int>,
        firstNonOpReturnVout: Int?,
        inputUnits: Long?,
        outputCount: Int,
        onNewlyHeld: ((Int) -> Unit)? = null,
    ): Int {
        var protectedCount = 0
        for (vout in ownedVouts) {
            if (!AssetTxQuantity.targetsOutput(header, vout, firstNonOpReturnVout, inputUnits, outputCount)) continue
            val added = runCatching { registerAssetOutpoint(txHashHex, vout) }
                .onFailure { android.util.Log.d("AssetManager", "registerAssetOutpoint threw", it) }
                .getOrDefault(false)
            if (added) {
                protectedCount++
                onNewlyHeld?.invoke(vout)
            }
        }
        return protectedCount
    }

    /**
     * The per-output persistence decision (C5): given a candidate asset UTXO
     * detected at (txHashHex, vout), either non-destructively re-tag an
     * existing row's provenance or insert a genuinely new one tagged NATIVE.
     *
     * Never rewrites `spent` or `blockHeight` on an existing row (a REPLACE-
     * reinsert there would reset both and fight the native-spent-decrement
     * branch — the exact data-loss bug this task fixes), and never lowers an
     * already-resolved `asset_quantity` (native's per-output quantity is an
     * underestimate for percent/range TRANSFER instructions, so only a
     * strictly larger computed value is allowed to raise it).
     *
     * Returns true if this outpoint is still unresolved (no real asset id
     * yet) after the upsert, so the caller can fold it into the M3-walk
     * trigger `anyStillUnresolved`.
     *
     * `internal` rather than `private`: [processIncomingAssetTx]'s own prefix
     * (OP_RETURN decode + asset-id derivation) unavoidably calls through the
     * real `NativeBridge` singleton, whose `init` block does
     * `System.loadLibrary("core-lib")` — unavailable on the host JVM unit-
     * test runner (see WalletManagerSavedTransactionsDecodeTest / WalletWipe
     * Test for the same constraint elsewhere in this codebase). Extracting
     * this seam lets [AssetProvenanceTaggingTest] exercise the real
     * persistence branch directly, by mocking only [utxoDao]. [AssetSourceFixTest]
     * (source-fix / C2) reuses the same seam to drive [isOutgoingUnconfirmed]
     * without needing to mock `NativeBridge`.
     *
     * @param isOutgoingUnconfirmed Source-fix (C2): true when this tx is an
     *   OUTGOING send (`sent > 0`) that hasn't confirmed yet. An unconfirmed
     *   outgoing send's OWNED change-marker is not a settled holding — the
     *   spent input hasn't been decremented yet, so counting the change
     *   double-counts, and if the send strands, the change row becomes a
     *   permanent phantom the periodic sweep would re-insert every tick.
     *   When true, this call persists NOTHING (no insert, no re-tag) and
     *   returns `false`; it settles normally once the flag flips to `false`
     *   on confirmation. Does not affect metadata/asset-id detection — those
     *   still run in [processIncomingAssetTx] regardless of this flag.
     */
    internal suspend fun persistDetectedAssetOutput(
        txHashHex: String,
        vout: Int,
        scriptPubKey: ByteArray,
        sats: Long,
        blockHeight: Long,
        placeholderAssetId: String,
        computedQty: Long,
        isOutgoingUnconfirmed: Boolean = false,
        credit: OutputCredit = OutputCredit.Unknown,
    ): Boolean {
        if (isOutgoingUnconfirmed) return false
        val existingRow = utxoDao.getAssetUtxoAt(txHashHex, vout)
        // What the output holds, when the caller knows (see AssetCredit). Unknown keeps the
        // claimed quantity on an UNCHECKED row: the hold-out rules read it, the balance does not.
        val settled = settledRow(credit, placeholderAssetId, AssetCredit.BACKED)
        return if (existingRow != null) {
            // Re-detection of a row we already hold: re-tag provenance ONLY.
            utxoDao.markAssetSource(txHashHex, vout, AssetSource.NATIVE)
            var assetId = existingRow.assetId
            if (!AssetCredit.isSettled(existingRow.assetCredit)) {
                if (settled != null) {
                    utxoDao.settleAssetCredit(txHashHex, vout, settled.assetId, settled.quantity, settled.credit)
                    assetId = settled.assetId
                } else if (computedQty > existingRow.assetQuantity) {
                    utxoDao.updateAssetQuantity(txHashHex, vout, computedQty)
                }
            }
            assetId == null || assetId.startsWith("unresolved:")
        } else {
            // Genuinely new outpoint: insert as NATIVE.
            utxoDao.insertAll(
                listOf(
                    UtxoEntity(
                        txid = txHashHex,
                        vout = vout,
                        scriptPubKey = scriptPubKey,
                        satoshis = sats,
                        blockHeight = blockHeight,
                        isAsset = true,
                        assetId = settled?.assetId ?: placeholderAssetId,
                        assetQuantity = settled?.quantity ?: computedQty,
                        spent = false,
                        assetSource = AssetSource.NATIVE,
                        assetCredit = settled?.credit ?: AssetCredit.UNCHECKED,
                    )
                )
            )
            // A new native asset UTXO may sit at a freshly-derived (gap-limit-extended)
            // address absent from the cached owned-set; expire the cache so the deposit
            // surfaces in the display balance on the next recompute instead of waiting out
            // the TTL (the "my confirmed deposit didn't show up" glitch).
            invalidateOwnedScriptsCache()
            (settled?.assetId ?: placeholderAssetId).startsWith("unresolved:")
        }
    }

    /** Whether the indexer is asked about an output in this native [AssetSpentState]: not one the
     *  wallet knows is spent, was never created (its transaction was replaced), or is DigiDollar's. */
    internal fun indexerMayBeAsked(nativeSpentState: Int): Boolean = when (nativeSpentState) {
        AssetSpentState.SPENT, AssetSpentState.CONFLICTED, AssetSpentState.OTHER_FAMILY -> false
        else -> true
    }

    /** The row values a decided [OutputCredit] settles to; null for [OutputCredit.Unknown]. An
     *  output holding nothing keeps the transaction's one moved asset as its label (or the
     *  placeholder), with a zero quantity; a mixed output keeps the placeholder. */
    private class SettledRow(val assetId: String, val quantity: Long, val credit: String)

    private fun settledRow(credit: OutputCredit, placeholderAssetId: String, source: String): SettledRow? =
        when (credit) {
            is OutputCredit.Holds -> credit.units
                ?.let { SettledRow(it.assetId, it.count, source) }
                ?: SettledRow(credit.label ?: placeholderAssetId, 0L, source)
            OutputCredit.Mixed -> SettledRow(placeholderAssetId, 0L, AssetCredit.MIXED)
            OutputCredit.Unknown -> null
        }

    /**
     * Ask the DigiAsset indexer what an owned, unspent output of someone else's transfer holds,
     * and settle its row from the answer: the asset and the count are the indexer's, never the
     * transaction's instructions or the first input's history. This is the lookup an asset send
     * already makes for every input ([app.aroundtheblock.wallet.core.asset.send.AssetInputCheck]),
     * against the same pinned endpoint.
     *
     * No answer (offline, the indexer behind, the output not yet confirmed) leaves the row
     * UNCHECKED, which does not count; it is asked again at most every [RECEIPT_RECHECK_MS].
     * Nothing is credited on faith in the meantime. Returns the credit it settled, or null.
     */
    internal suspend fun settleFromIndexer(
        txHashHex: String,
        vout: Int,
        placeholderAssetId: String,
        /** [AssetCreditRules.maxDeliverable] for this output; null for no bound. */
        maxUnits: Long?,
        nowMs: Long = System.currentTimeMillis(),
        /** The native wallet's [AssetSpentState] for the output. */
        spentState: (String, Int) -> Int = ::nativeSpentState,
    ): OutputCredit? {
        val source = observedStackSource ?: return null
        val row = utxoDao.getAssetUtxoAt(txHashHex, vout) ?: return null
        if (row.spent || AssetCredit.isSettled(row.assetCredit)) return null
        val key = "${txHashHex.lowercase()}:$vout"
        if (key in receiptRefused) return null
        // The indexer is asked only about an output the wallet may still hold. The row's spent flag
        // follows the native wallet a pass later, and never follows it for an output of a
        // transaction that was replaced; the indexer answers 404 for both, every time it is asked.
        // An output native cannot place (not yet seen, or the probe failed) is still asked.
        if (!indexerMayBeAsked(spentState(txHashHex, vout))) return null
        waitingOnIndexer.incrementAndGet()
        receiptLedger.waiting(key)
        val last = receiptCheckAt[key]
        if (last != null && nowMs - last < RECEIPT_RECHECK_MS) return null
        receiptCheckAt[key] = nowMs

        val lookup = try {
            source.stackOf(txHashHex, vout)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable
        }
        receiptLedger.asked(key, answered = lookup != app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable)
        if (lookup == app.aroundtheblock.wallet.core.asset.send.StackLookup.Refused) {
            // Not an outpoint the indexer takes: the same request is not made again.
            receiptRefused.add(key)
            return null
        }
        val credit = AssetCreditRules.fromIndexer(lookup) ?: return null
        val reported = (credit as? OutputCredit.Holds)?.units?.count ?: 0L
        if (maxUnits != null && reported > maxUnits) {
            // More than this transaction's own instructions can deliver to a non-last output:
            // the answer is not plausible, so it is not believed. The row stays UNCHECKED.
            runCatching {
                android.util.Log.w("AssetManager",
                    "receipt ${LogTag.tx(txHashHex)}:$vout: indexer reports $reported, instructions deliver at most $maxUnits; not credited")
            }
            return null
        }
        val settled = settledRow(credit, placeholderAssetId, AssetCredit.VERIFIED) ?: return null
        utxoDao.settleAssetCredit(txHashHex, vout, settled.assetId, settled.quantity, settled.credit)
        receiptCheckAt.remove(key)
        if (AssetCredit.counts(settled.credit) && settled.quantity > 0L && !settled.assetId.startsWith("unresolved:")) {
            // The per-asset history lists this transaction under the asset it delivered.
            runCatching { transactionDao.updateAssetId(txHashHex, settled.assetId) }
        }
        runCatching {
            android.util.Log.i("AssetManager",
                "receipt ${LogTag.tx(txHashHex)}:$vout settled by the indexer: ${settled.credit} " +
                    "${settled.assetId.take(12)} x${settled.quantity} (claimed ${row.assetQuantity})")
        }
        return credit
    }

    /**
     * M3 parent-walk: resolve the real DigiAsset ID for a transfer by
     * recursing up the input chain until we find the issuance transaction.
     *
     * Algorithm:
     *  1. Walk inputs[0] of [startTxHashHex] backward. At each hop, fetch
     *     the parent tx (first via BRWallet if we happen to have it, else
     *     via [assetNetworkClient.getRawTransaction]), parse, look at its
     *     OP_RETURN.
     *  2. If the parent's OP_RETURN is a DigiAsset ISSUANCE → compute the
     *     asset ID via [NativeBridge.deriveIssuanceAssetId] using that
     *     parent's own first-input outpoint.
     *  3. If it's a TRANSFER → continue from the parent's first input.
     *  4. Bounded per attempt, NOT in total: an attempt that runs out of hops records where it
     *     stopped and the next one resumes there, so an arbitrarily deep chain still resolves.
     *     The old constant capped total reach at 12 hops and discarded partial progress, which
     *     left an asset transferred more than twelve times permanently nameless — and every
     *     send-and-receive round trip adds two hops, so testing transfers caused it.
     *
     * See [AssetProvenanceWalker] for the progress accounting and its tests.
     *
     * The walk is suspend-only, so callers decide whether to await or fire
     * it into a background scope. The caller ([issuanceWalk]) renames the
     * placeholder rows to the answer only as [issuanceRenameAllowed] says.
     * Metadata refresh is kicked off on the answer's id so names/icons
     * materialize if a CID is recoverable.
     *
     * Returns the resolved asset ID, or null if the walk hit a dead end
     * (no parent tx available, max depth, unlocked issuance not yet
     * supported, etc).
     */
    /** Outcome of a successful [resolveTransferAssetId] walk — carries both
     *  the derived asset id and the on-chain facts from the issuance header
     *  (totalSupply, divisibility, metadataCid) so callers can persist them
     *  independently of whether IPFS-hosted metadata is reachable. */
    data class ResolvedAsset(
        val assetId: String,
        val totalSupply: Long,
        val divisibility: Int,
        val metadataCid: String?,
    )

    suspend fun resolveTransferAssetId(startTxHashHex: String): ResolvedAsset? {
        val facts = provenanceWalker.resolve(startTxHashHex)
        if (facts == null) {
            android.util.Log.d("AssetManager", "M3 walk: no resolution yet for ${LogTag.tx(startTxHashHex)}")
            return null
        }
        // Say WHICH it was. A resolve served from the provenance cache and one that walked the
        // chain over the network look identical otherwise, and telling them apart on-device is
        // the only way to see whether the cache is actually earning its keep.
        val fromCache = provenanceStore.assetFor(startTxHashHex) != null
        android.util.Log.i("AssetManager",
            "M3 resolved ${LogTag.tx(startTxHashHex)} → ${facts.assetId} " +
            "(supply=${facts.totalSupply} div=${facts.divisibility}; " +
            "${if (fromCache) "cached" else "walked"})")
        return ResolvedAsset(
            assetId = facts.assetId,
            totalSupply = facts.totalSupply,
            divisibility = facts.divisibility,
            metadataCid = facts.metadataCid,
        )
    }

    /**
     * One hop of the parent walk: what kind of transaction is this?
     *
     * The distinction that matters is Unavailable vs DeadEnd. A transaction no endpoint could
     * serve right now is weather — the walk keeps its progress and tries again later. A burn, or
     * an issuance form we can't derive from, is a verdict, and retrying it forever is waste. The
     * predecessor collapsed both into "return null", which threw away proven ground every time
     * a request happened to fail.
     */
    private suspend fun classifyProvenanceHop(txid: String): AssetProvenanceWalker.Hop =
        classifyProvenanceHopFrom(
            txid,
            fetch = ::fetchRawTransactionBytes,
            outputScriptsOf = { DigiAssetCarrierRule.scriptsOfLines(NativeBridge.getRawTransactionOutputs(it)) },
            txShapeOf = {
                DigiAssetCarrierRule.shapeOf(NativeBridge.getRawTransactionOutputs(it)) { DigiAssetCarrierRule.inputCountOfRawTx(it) }
            },
            deriveIssuanceAssetId = { prevTxidHex, prevVout, aggregation, divisibility ->
                NativeBridge.deriveIssuanceAssetId(
                    firstInputTxidHex = prevTxidHex,
                    firstInputVout = prevVout,
                    locked = true,
                    aggregation = aggregation,
                    divisibility = divisibility,
                )
            },
        )

    /** [classifyProvenanceHop] with its three native reads passed in, so the hop runs on the
     *  JVM exactly as it does on a device. [fetch] is where the parent's bytes come from; in
     *  production that is [fetchRawTransactionBytes], whose remote half accepts a transaction
     *  only when its bytes hash to the id it was asked for. */
    internal suspend fun classifyProvenanceHopFrom(
        txid: String,
        fetch: suspend (String) -> ByteArray?,
        outputScriptsOf: (ByteArray) -> List<ByteArray>?,
        deriveIssuanceAssetId: (prevTxidHex: String, prevVout: Int, aggregation: Int, divisibility: Int) -> String?,
        // Input count and amounts for the encrypted-key shape; unknown fails closed.
        txShapeOf: (ByteArray) -> DigiAssetCarrierRule.TxShape = { DigiAssetCarrierRule.TxShape.UNKNOWN },
    ): AssetProvenanceWalker.Hop {
        val rawTx = fetch(txid)
            ?: return AssetProvenanceWalker.Hop.Unavailable

        // DA-014-REF: the carrier by the one rule detection and native code use, never the first
        // OP_RETURN. A transaction the rule cannot decide (or whose outputs could not be read)
        // names no asset: the walk stops, and nothing is renamed or recorded from it.
        val scripts = outputScriptsOf(rawTx)
            ?: return AssetProvenanceWalker.Hop.DeadEnd
        val header = (DigiAssetCarrierRule.verdict(scripts, decoder, txShapeOf(rawTx)) as? DigiAssetCarrierRule.Verdict.Carrier)?.header
            ?: return AssetProvenanceWalker.Hop.DeadEnd

        return when (header.operation) {
            app.aroundtheblock.wallet.core.model.AssetOperation.ISSUANCE -> {
                if (!header.locked) {
                    // M1.2b gap: an unlocked issuance needs the spent output's scriptPubKey.
                    android.util.Log.d("AssetManager", "M3 hop: unlocked issuance at ${LogTag.tx(txid)} — M1.2b gap")
                    return AssetProvenanceWalker.Hop.DeadEnd
                }
                val firstInput = firstInputOfRawTx(rawTx)
                    ?: return AssetProvenanceWalker.Hop.DeadEnd
                val aggregationCode = when (header.aggregation) {
                    Aggregation.AGGREGATABLE -> 0
                    Aggregation.HYBRID -> 1
                    Aggregation.DISPERSED -> 2
                }
                val derived = runCatching {
                    deriveIssuanceAssetId(
                        firstInput.prevTxidHex,
                        firstInput.prevVout,
                        aggregationCode,
                        header.divisibility,
                    )
                }.getOrNull() ?: return AssetProvenanceWalker.Hop.DeadEnd

                AssetProvenanceWalker.Hop.Issuance(
                    ResolvedAssetFacts(
                        assetId = derived,
                        totalSupply = header.totalQuantity ?: 0L,
                        divisibility = header.divisibility,
                        metadataCid = header.metadataCid,
                        issuanceOpcode = header.opcode,
                        issuanceLocked = header.locked,
                    )
                )
            }
            app.aroundtheblock.wallet.core.model.AssetOperation.TRANSFER -> {
                val firstInput = firstInputOfRawTx(rawTx)
                    ?: return AssetProvenanceWalker.Hop.DeadEnd
                AssetProvenanceWalker.Hop.Transfer(firstInput.prevTxidHex)
            }
            app.aroundtheblock.wallet.core.model.AssetOperation.BURN -> AssetProvenanceWalker.Hop.DeadEnd
            // A carrier that cannot be read names no parent to walk to.
            app.aroundtheblock.wallet.core.model.AssetOperation.UNCLASSIFIABLE -> AssetProvenanceWalker.Hop.DeadEnd
        }
    }

    private suspend fun fetchRawTransactionBytes(txHashHex: String): ByteArray? =
        fetchRawTransactionBytesFrom(
            txHashHex,
            walletCopy = { NativeBridge.getSerializedTransactionForHash(it) },
            client = assetNetworkClient,
        )

    /** A parent transaction's bytes: the wallet's own copy when it holds one (the native wallet
     *  keys its transactions by the id it computed itself), otherwise [client]'s answer. */
    internal suspend fun fetchRawTransactionBytesFrom(
        txHashHex: String,
        walletCopy: (String) -> ByteArray?,
        client: app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient?,
    ): ByteArray? {
        walletCopy(txHashHex)?.let { return it }
        client ?: return null
        return runCatching { client.getRawTransaction(txHashHex) }.getOrNull()
    }

    /** Parse a raw serialized DigiByte transaction and extract its first
     *  input's outpoint (prev txid + vout). Implemented in Kotlin to avoid
     *  another round-trip to JNI — bitcoin tx layout is stable and small. */
    private data class FirstInput(val prevTxidHex: String, val prevVout: Int)

    private fun firstInputOfRawTx(rawTx: ByteArray): FirstInput? {
        if (rawTx.size < 4 + 1 + 32 + 4) return null
        // Skip version (4 bytes)
        var p = 4
        // Optional segwit marker+flag (0x00, 0x01). Skip if present.
        if (rawTx.size > 5 && rawTx[p] == 0x00.toByte() && rawTx[p + 1] == 0x01.toByte()) {
            p += 2
        }
        // Input count varint (we only need the first, so parse one byte 0xfd/0xfe/0xff aware).
        val inputCount = readVarInt(rawTx, p) ?: return null
        p = inputCount.nextOffset
        if (inputCount.value < 1) return null

        // inputs[0]: 32-byte prev txid LE, 4-byte vout LE, varint scriptLen, script bytes, 4-byte sequence
        if (p + 36 > rawTx.size) return null
        val prevTxidLe = rawTx.sliceArray(p until p + 32)
        val prevVout = ((rawTx[p + 32].toInt() and 0xFF)) or
            ((rawTx[p + 33].toInt() and 0xFF) shl 8) or
            ((rawTx[p + 34].toInt() and 0xFF) shl 16) or
            ((rawTx[p + 35].toInt() and 0xFF) shl 24)

        // Convert internal-LE to display-BE hex.
        val prevTxidHex = buildString(64) {
            for (i in 31 downTo 0) append("%02x".format(prevTxidLe[i].toInt() and 0xFF))
        }
        return FirstInput(prevTxidHex = prevTxidHex, prevVout = prevVout)
    }

    private data class VarInt(val value: Long, val nextOffset: Int)
    private fun readVarInt(data: ByteArray, offset: Int): VarInt? {
        if (offset >= data.size) return null
        val b = data[offset].toInt() and 0xFF
        return when {
            b < 0xFD -> VarInt(b.toLong(), offset + 1)
            b == 0xFD -> if (offset + 3 <= data.size) {
                val v = ((data[offset + 1].toInt() and 0xFF)) or
                    ((data[offset + 2].toInt() and 0xFF) shl 8)
                VarInt(v.toLong(), offset + 3)
            } else null
            b == 0xFE -> if (offset + 5 <= data.size) {
                val v = ((data[offset + 1].toLong() and 0xFF)) or
                    ((data[offset + 2].toLong() and 0xFF) shl 8) or
                    ((data[offset + 3].toLong() and 0xFF) shl 16) or
                    ((data[offset + 4].toLong() and 0xFF) shl 24)
                VarInt(v, offset + 5)
            } else null
            else -> null  // 0xFF (8-byte) — not used for input/output counts in practice
        }
    }

    /**
     * Walk every wallet-known transaction through [processIncomingAssetTx].
     *
     * Because SPV [onTransactionReceived] only fires for txs delivered during
     * the current run, transactions that were persisted by a prior run get
     * silently rehydrated into BRWallet without the native detection path
     * ever firing. This method closes that gap: call it once after
     * sync-complete (or after a successful recovery) so asset rows appear
     * for historical holdings without depending on any backend.
     *
     * Returns the count of transactions that were identified as DigiAsset txs.
     *
     * Two-source design (source-fix / C2 + full sovereign re-scan coverage):
     *  - COVERAGE: the tx SET to re-scan comes from the UNCAPPED
     *    [NativeBridge.getAllTransactionHashes] — every wallet-known tx, so a
     *    long-history wallet's OLD asset holdings are re-detected as before.
     *    ([NativeBridge.getTransactionDetails] caps at the 100 most recent, so
     *    driving the sweep off it alone would silently drop older asset txs
     *    from the re-scan.)
     *  - UNCONFIRMED SIGNAL: the per-tx `isOutgoingUnconfirmed` flag is
     *    overlaid from [NativeBridge.getTransactionDetails] (the recent-100),
     *    which is the only source carrying `sent` + `blockHeight`. This is
     *    SUFFICIENT: `BRWalletTransactions` is oldest-first and unconfirmed
     *    txs sort NEWEST, so EVERY unconfirmed-outgoing send is guaranteed to
     *    be inside the recent-100 window. A txid absent from the overlay map
     *    is therefore necessarily an OLD (hence confirmed) tx, for which
     *    `false` is the correct flag (`overlay[txHash] ?: false`).
     * When the flag is true it's threaded into [processIncomingAssetTx] so its
     * owned-output persistence is skipped for this pass (see
     * [persistDetectedAssetOutput]); an incoming (`sent == 0`) unconfirmed
     * receive is unaffected and persists normally.
     */
    suspend fun sweepKnownTransactionsForAssets(): Int {
        // COVERAGE source: uncapped tx set (see method doc).
        val hashes = NativeBridge.getAllTransactionHashes() ?: return 0
        // UNCONFIRMED-SIGNAL source: recent-100 details rows carry sent+blockHeight.
        //   Row format (jni_wallet getTransactionDetails):
        //   txHash|amount|fee|blockHeight|timestamp|sent|received   (TX_UNCONFIRMED = Int.MAX_VALUE)
        val detailsRows = runCatching { NativeBridge.getTransactionDetails().trim().lines() }
            .getOrNull().orEmpty()
        val outgoingUnconfirmed = buildOutgoingUnconfirmedMap(detailsRows)
        // Compute the owned-script set ONCE for the whole sweep (it's the same
        // for every tx) instead of rebuilding it per tx — a long-history wallet
        // has hundreds of addresses, so a per-tx rebuild is hundreds of JNI
        // calls × every known tx, every 30s.
        val owned = buildOwnedScriptHexes()
        var detected = 0
        indexerWaitPass {
            for (txHash in hashes) {
                if (txHash.isBlank()) continue
                val isOutgoingUnconfirmed = outgoingUnconfirmed[txHash] ?: false
                val info = runCatching {
                    processIncomingAssetTx(txHash, blockHeight = 0L, ownedScriptHexes = owned,
                        isOutgoingUnconfirmed = isOutgoingUnconfirmed)
                }.onFailure {
                    android.util.Log.d("AssetManager", "sweep: processIncoming failed for ${LogTag.tx(txHash)}", it)
                }.getOrNull()
                if (info != null) detected++
            }
        }
        android.util.Log.i("AssetManager",
            "sweepKnownTransactions: ${hashes.size} txs scanned, $detected asset txs found")

        retryMissingAssetMetadata()
        return detected
    }

    /**
     * The pass that runs before a spend is built from the plain-coin set: by the time it returns,
     * every owned output the targeting rule names — in every transaction the wallet holds — is
     * held out of that set. It returns normally only if it looked at all of them; anything it
     * could not list, read or register is thrown, and the caller builds nothing
     * ([app.aroundtheblock.wallet.core.SpendPreflight.completed]).
     *
     * It is the holding-out half of [processIncomingAssetTx] and nothing else — the same header
     * decode, the same [resolveInputAssetUnits], the same [AssetTxQuantity.targetsOutput] — with no
     * row written, no metadata fetched and no parent walked, so it touches neither the network
     * nor the asset tables' contents and can sit in front of a send. Rows, names and ids remain
     * the periodic sweep's work.
     *
     * What a pass costs. A transaction shown to carry no asset payload is remembered and never
     * read again: that is a fact about its bytes and cannot change. So the first pass of a process
     * reads every transaction once, and a later pass reads only what has arrived since, plus the
     * asset transactions. Those are read on every pass, deliberately: whether an output is
     * targeted depends on the rows held for its inputs and on the owned-address set, both of which
     * move, and registering an outpoint again is free (native ignores one it already holds). It
     * also means the pass needs no signal when the native wallet is rebuilt and its registrations
     * start again from empty.
     *
     * Before the rows are there. The pass writes no rows, so where the periodic sweep has not yet
     * written the rows for a transaction's inputs (a first send made before the first sweep after
     * a restore), what those inputs carried is unknown, and the targeting rule then names the last
     * owned output as well. That output can be ordinary DGB change of one of the wallet's own
     * earlier asset sends; it stays out of the balance until the native wallet is next rebuilt.
     * This is the rule's conservative side, and nothing is lost by it.
     *
     * Off the caller's thread: the first pass reads every transaction through the bridge, and a
     * caller may be on the main thread ([sendAsset] is launched there).
     *
     * Returns the number of outpoints newly held out.
     */
    suspend fun holdAssetOutputsBeforeSpend(): Int = withContext(Dispatchers.IO) {
        holdAssetOutputsBeforeSpendImpl(
            txHashes = { NativeBridge.getAllTransactionHashes() },
            outputsOf = { NativeBridge.getTransactionOutputsForHash(it) },
            inputsOf = { NativeBridge.getTransactionInputsForHash(it) },
            ownedScriptHexes = { buildOwnedScriptHexes() },
        )
    }

    /**
     * Testable core of [holdAssetOutputsBeforeSpend]; same host-JVM constraint as the other seams
     * in this file. The arrays are typed as the bridge really fills them: a slot it could not
     * fill is null.
     */
    internal suspend fun holdAssetOutputsBeforeSpendImpl(
        txHashes: () -> Array<out String?>?,
        outputsOf: (String) -> Array<out String?>?,
        inputsOf: (String) -> Array<out String?>?,
        ownedScriptHexes: () -> Set<String>,
    ): Int = preSpendPass.withLock {
        val startedAt = System.nanoTime()
        var heldOut = 0
        var read = 0
        var owned: Set<String>? = null              // built once, and only if an asset transaction is met
        val assetTxsThisPass = HashSet<String>()
        // What each asset transaction's inputs carried, as answered during this pass, so that a
        // later transaction asking about an earlier one's remainder does not resolve it again.
        val inputUnitsThisPass = HashMap<String, Long?>()
        var listings = 0
        // Listed again after every round: the pass ends on a listing that shows nothing it has not
        // looked at, so what it returns is true of the wallet as it stands then.
        while (true) {
            val listed = txHashes()
                ?: throw IllegalStateException("the wallet's transactions could not be listed")
            val current = HashSet<String>(listed.size * 2)
            val pending = ArrayList<String>()
            for (hash in listed) {
                if (hash.isNullOrBlank()) throw IllegalStateException("a listed transaction has no id")
                if (current.add(hash) && hash !in plainTxs && hash !in assetTxsThisPass) pending.add(hash)
            }
            plainTxs.retainAll(current)             // memory only: a transaction native dropped
            if (pending.isEmpty()) break
            if (++listings > MAX_PRE_SPEND_LISTINGS) {
                throw IllegalStateException("the wallet's transaction set did not settle")
            }

            for (txHash in pending) {
                currentCoroutineContext().ensureActive()
                read++
                val outputLines = outputsOf(txHash)
                    ?: throw IllegalStateException("a listed transaction could not be read")
                val outputs = outputLines.map { parsePreSpendOutput(it) }
                // DA-014-REF: every output script in order (the rule is positional), with the
                // amounts and input count it needs; an unknown part fails closed.
                val header = outputs.map { out ->
                    out.scriptHex.hexToByteArray()
                        ?: throw IllegalStateException("an output script is not hex")
                }.let { assetCarrierHeader(it, DigiAssetCarrierRule.shapeOf(outputLines) { inputsOf(txHash)?.size }) }
                if (header == null) {
                    plainTxs.add(txHash)
                    continue
                }
                assetTxsThisPass.add(txHash)

                // Units the inputs carried. A line that does not parse is an input we know nothing
                // about, and "unknown" is an answer the targeting rule already has a side for.
                val inputLines = inputsOf(txHash)
                    ?: throw IllegalStateException("a listed transaction's inputs could not be read")
                val inputs = inputLines.map { line ->
                    val p = line?.split("|", limit = 2)
                    val prevVout = p?.getOrNull(1)?.toIntOrNull()
                    if (p == null || p[0].length != 64 || prevVout == null || prevVout < 0) null else p[0] to prevVout
                }
                val isAssetTx: suspend (String) -> Boolean? =
                    { txid -> if (txid in plainTxs) false else hasAssetPayload(outputsOf(txid)) }
                val zeroRowInputs = ZeroRowInputs()
                val readInputs = inputs.filterNotNull()
                val rowOf: suspend (String, Int) -> Long? = { txid, vout -> utxoDao.getAssetUtxoAt(txid, vout)?.assetQuantity }
                val inputUnits = inputUnitsOrRemainderProof(
                    resolved = if (inputs.any { it == null }) null else resolveInputAssetUnits(
                        inputs = readInputs,
                        rowQuantity = rowOf,
                        isAssetTx = isAssetTx,
                        rowIsTargeted = { txid, vout ->
                            inputRowIsTargeted(txid, vout, outputsOf, inputsOf, inputUnitsThisPass, isAssetTx)
                        },
                        unresolved = zeroRowInputs,
                    ),
                    inputs = if (inputs.any { it == null }) null else readInputs,
                    rowQuantity = rowOf,
                    proofUnits = { provenInputUnits(txHash, header) },
                )
                inputUnitsThisPass[txHash] = inputUnits

                // The same ownership rule detection applies: with an owned set, only what is ours;
                // with none (the lookup failed), every output, which registers some that are inert.
                val ownedNow = owned ?: ownedScriptHexes().also { owned = it }
                val firstNonOpReturn = outputs.firstOrNull { !it.isOpReturn }?.vout
                for (out in outputs) {
                    if (out.isOpReturn) continue
                    if (ownedNow.isNotEmpty() && out.scriptHex !in ownedNow) continue
                    if (!AssetTxQuantity.targetsOutput(header, out.vout, firstNonOpReturn, inputUnits, outputLines.size)) continue
                    // Not wrapped: a registration that did not happen is a pass that did not finish.
                    if (registerAssetOutpoint(txHash, out.vout)) {
                        heldOut++
                        logIfHeldForZeroRows(txHash, out.vout, header, firstNonOpReturn, outputLines.size, zeroRowInputs)
                    }
                }
            }
        }
        if (read > 0) {
            android.util.Log.i("AssetManager",
                "pre-spend pass: read $read transaction(s) in ${(System.nanoTime() - startedAt) / 1_000_000} ms, " +
                    "${plainTxs.size} remembered as carrying no asset, $heldOut outpoint(s) newly held out")
        }
        heldOut
    }

    private class PreSpendOutput(val vout: Int, val scriptHex: String) {
        val isOpReturn: Boolean get() = scriptHex.startsWith("6a")
    }

    /** One `"<vout>|<satoshis>|<scriptHex>"` line. A line that does not parse is thrown, not
     *  skipped: an output the pass could not read is an output it did not look at. Only the index
     *  and the script decide what is held out, so only they are read; the amount, which the
     *  bridge prints unsigned, is not judged here. */
    private fun parsePreSpendOutput(line: String?): PreSpendOutput {
        val parts = line?.split("|", limit = 3)
        val vout = parts?.getOrNull(0)?.toIntOrNull()
        val scriptHex = parts?.getOrNull(2)
        if (vout == null || vout < 0 || scriptHex == null) {
            throw IllegalStateException("an output line could not be parsed")
        }
        return PreSpendOutput(vout, scriptHex.lowercase())
    }

    /**
     * [txHasAssetPayload] over lines already fetched: null when there is nothing to judge from,
     * including a line that cannot be read (it could be the carrier). False only when the one
     * carrier rule ([DigiAssetCarrierRule], DA-014-REF) finds no output tagged "DA"; a transaction
     * it cannot decide is true, so a child's remainder from it stays held.
     */
    private fun hasAssetPayload(outputLines: Array<out String?>?): Boolean? {
        val scripts = DigiAssetCarrierRule.scriptsOfLines(outputLines) ?: return null
        return DigiAssetCarrierRule.verdict(scripts, decoder) != DigiAssetCarrierRule.Verdict.None
    }

    /**
     * Ask again about held assets that still have no metadata.
     *
     * Every other getMetadata call sits on a DETECTION path — a new incoming transaction, or the
     * moment a parent-walk resolves. So an asset whose metadata failed once had no way back:
     * its row existed, nothing new referenced it, and it stayed a bare `La4WAqZf…` with supply
     * and divisibility (read from the on-chain header) but no name, permanently.
     *
     * That was masked while the fallback provider was broken — digiscope answers its asset route
     * with `500 Invalid params`, so there was nothing to retry INTO. With digistamp in the
     * rotation there is, and this is what lets an already-failed asset benefit.
     *
     * Cheap by construction: only assets with no metadata row are asked about, and
     * AssetMetadataService's negative cache holds a failure for ten minutes, so a genuinely
     * unavailable asset is asked at most once per that window rather than every sweep.
     */
    private suspend fun retryMissingAssetMetadata() {
        val missing = runCatching {
            utxoDao.getAllAssetUtxosNow()
                .filter { AssetCredit.counts(it.assetCredit) }   // only assets the wallet shows
                .mapNotNull { it.assetId }
                .filter { it.isNotEmpty() && !it.startsWith("unresolved:") }
                .distinct()
                .also { shown ->
                    // ASSET-MEDIA-CLASSIFY: a named row written before schema 13 was never read for
                    // the files its document declares, and may hold an audio file as its image.
                    // Nothing else asks for an asset that already has a name, so it is asked for
                    // here. For a row already read this is one cache read and no request; a
                    // failure is held for ten minutes by the service like any other. (For an
                    // unnamed asset it is the same call the loop below makes, a moment earlier.)
                    for (assetId in shown) {
                        runCatching { metadataService.rereadForMedia(assetId) }
                            .onFailure { android.util.Log.d("AssetManager", "media re-read failed for $assetId", it) }
                    }
                }
                // "Unnamed" means what the UI means: no row, OR a row with no name. The
                // parent-walk writes a row carrying the on-chain supply and divisibility with a
                // NULL name, so a row-exists check matches everything and retries nothing —
                // which is exactly how this pass silently did nothing the first time.
                .filter { metadataDao.getMetadata(it)?.name.isNullOrBlank() }
        }.getOrElse { return }

        if (missing.isEmpty()) return
        // Log only when the set CHANGES. Some assets are permanently unnamed — their issuance
        // carried no metadata hash and no provider has a CID (confirmed live for
        // La4WAqZfAwtxb…: digistamp answers 200 with "cid":null). Those are not a fault to
        // report; logging them at INFO every sweep would be a line every 30s, forever, in a
        // shipped app.
        //
        // Named, not counted: "1 asset still unnamed" says a retry ran but not WHICH, and
        // without the id the next question — does any provider even know this asset — cannot be
        // asked without reading a truncated string off a screen.
        val signature = missing.sorted().joinToString()
        if (signature != lastUnnamedSignature) {
            lastUnnamedSignature = signature
            android.util.Log.i("AssetManager",
                "metadata retry: ${missing.size} asset(s) still unnamed: $signature")
        }

        for (assetId in missing) {
            // cid = null: the service takes the issuance's CID from the chain facts the parent walk
            // recorded, and asks a provider only when those facts show the issuance carried none; an
            // asset the walk has not reached yet waits for it (4.1.2 row 29, R6).
            runCatching { metadataService.getMetadata(assetId, null) }
                .onFailure { android.util.Log.d("AssetManager", "metadata retry failed for $assetId", it) }
        }
    }

    /**
     * Reconcile the local `utxos` asset rows against what WE can see, with no third party
     * involved: delete rows at addresses the native wallet doesn't own, and make every
     * remaining row's spent flag track the native wallet's authoritative view.
     *
     * Replaces `refreshAssetUtxosFromNetwork`, which POSTed the wallet's ENTIRE address set
     * to an indexer in 500-address chunks. That is the same disclosure the restore spec
     * exists to eliminate, and it sat on the ordinary path rather than only in restore. It
     * had also been dead for some time — the routes it called (`/api/assets/unspent` and
     * friends) return 404 because the backend serves `/api/digiassets/…` — and since it
     * bailed at the first failed chunk, the two genuinely useful things it did afterwards
     * never ran at all. They are what survives here.
     *
     * Ownership is judged against the native address set, never a backend, so a phantom
     * (chiefly the recipient marker of a send WE made) is removed while an unknowable row
     * is left alone. Returns the number of phantom rows deleted.
     */
    suspend fun reconcileAssetRowsLocally(pruneUnowned: Boolean): Int =
        reconcileAssetRowsLocallyImpl(
            if (pruneUnowned) buildOwnedScriptHexes() else emptySet(),
            spentState = { txid, vout ->
                runCatching { NativeBridge.outpointSpentState(txid, vout) }
                    .getOrDefault(AssetSpentState.PROBE_ERROR)
            },
            pruneUnowned = pruneUnowned,
        )

    /**
     * Testable core of [reconcileAssetRowsLocally]; same host-JVM constraint as the other
     * seams in this file (the public entry point calls NativeBridge, whose static
     * initializer loads `core-lib`).
     *
     * Guards, both deliberately conservative because this is the one asset path that
     * DELETES: an empty [ownedScriptHexes] means the lookup failed rather than that we own
     * nothing, so nothing is pruned; and a row with no scriptPubKey is a real holding we
     * cannot judge, never a phantom.
     *
     * [pruneUnowned] must be false while the wallet may still be re-deriving its history (a
     * rescan from a floor): its address set then covers only the fresh derivation window, and a
     * row at a higher index would read as unowned. SyncService passes its maintenance gate
     * (`assetPruneGateOpen`, synced this session); other callers pass false. The spent-state
     * pass always runs: it leaves a row unchanged while its funding tx is unknown (-1).
     */
    internal suspend fun reconcileAssetRowsLocallyImpl(
        ownedScriptHexes: Set<String>,
        spentState: suspend (String, Int) -> Int,
        pruneUnowned: Boolean = true,
    ): Int {
        var pruned = 0
        if (pruneUnowned && ownedScriptHexes.isNotEmpty()) {
            val phantoms = utxoDao.getAllAssetUtxosNow().filter {
                it.scriptPubKey.isNotEmpty() && it.scriptPubKey.toHex() !in ownedScriptHexes
            }
            // One at a time: their count is tiny, it sidesteps the SQLite bound-variable
            // limit an `IN (:keys)` delete would hit, and it keeps the blast radius minimal.
            for (row in phantoms) pruned += utxoDao.deleteAssetUtxo(row.txid, row.vout)
        }

        // Spent-state from the sovereign native view. This is the ONLY thing that can
        // un-set a stale spent flag, and a stale `spent = true` hides a real holding.
        for (row in utxoDao.getAllAssetUtxosNow()) {
            val newSpent = decideAssetSpent(spentState(row.txid, row.vout)) ?: continue
            if (row.spent != newSpent) utxoDao.setSpent(row.txid, row.vout, newSpent)
        }

        if (pruned > 0) {
            android.util.Log.i("AssetManager", "reconcileAssetRowsLocally: pruned $pruned phantom row(s)")
        }
        return pruned
    }

    /**
     * Delete the OWNED is_asset output rows a dead/failed send fabricated.
     *
     * A send that never confirms (e.g. dropped from mempool) leaves behind
     * local UTXO rows for outputs the transaction WOULD have created — most
     * notably the asset-change marker at one of our own addresses, inserted
     * optimistically before broadcast. If the send is dead, that row is a
     * phantom: it inflates the displayed balance and can be re-selected as
     * an un-signable input on a later send. This clears exactly those rows.
     *
     * [outputs] are the dead tx's outputs as `"vout|sats|scriptHex"` (the
     * same wire format [processIncomingAssetTx] parses, from
     * [NativeBridge.getTransactionOutputsForHash]), read BEFORE the caller
     * removes the transaction. [ownedScriptHexes] is the sovereign owned-
     * script set from [buildOwnedScriptHexes] — never a third party.
     *
     * Only deletes a row whose script is one of ours AND whose txid is
     * [txid] ([UtxoDao.deleteAssetUtxo] is itself txid+vout scoped, so this
     * can never touch a different transaction's rows). The non-owned
     * recipient marker is deliberately left alone here — it lives at an
     * address we don't control and isn't ours to delete.
     *
     * Skips malformed lines (fewer than 3 `|`-separated fields, a
     * non-numeric vout) and empty scripts. Returns the count of rows
     * deleted.
     */
    suspend fun clearDeadAssetSend(
        txid: String,
        ownedScriptHexes: Set<String>,
        outputs: List<String>,
    ): Int {
        val ownedLower = ownedScriptHexes.map { it.lowercase() }.toSet()
        var deleted = 0
        for (line in outputs) {
            val parts = line.split("|")
            if (parts.size < 3) continue
            val vout = parts[0].toIntOrNull() ?: continue
            val scriptHex = parts[2]
            if (scriptHex.isEmpty()) continue
            if (scriptHex.lowercase() !in ownedLower) continue
            deleted += utxoDao.deleteAssetUtxo(txid, vout)
        }
        return deleted
    }

    /**
     * Make each owned asset row's spent flag track the native BRWallet's
     * authoritative spentOutputs set (via [NativeBridge.outpointSpentState]) —
     * the sovereign, chain-derived source of spent-ness, with NO local flag to
     * strand or resurrect. Per row: SPENT -> spent=true, HELD -> spent=false,
     * UNDETECTED (funding tx not yet synced) -> left unchanged so a mid-sync
     * wallet never hides a real holding.
     * Because publishTransaction registers a send with BRWallet immediately,
     * calling this right after a broadcast decrements the balance at once; a
     * dropped send's removeTransaction takes its input back out of spentOutputs,
     * so a later reconcile un-spends it automatically — no manual recovery.
     */
    suspend fun reconcileAssetSpentFromNative() {
        for (row in utxoDao.getAllAssetUtxosNow()) {
            val newSpent = decideAssetSpent(
                NativeBridge.outpointSpentState(row.txid, row.vout)
            ) ?: continue
            if (row.spent != newSpent) utxoDao.setSpent(row.txid, row.vout, newSpent)
        }
    }

    /**
     * Does the transaction that created an input outpoint direct asset units to it? This is what
     * [resolveInputAssetUnits] asks about a row whose stored quantity is zero, answered by
     * [outputIsTargeted] from the transaction as the wallet holds it. Null is "no answer".
     * [settled] is a caller's record of input totals already resolved in the same pass.
     */
    private suspend fun inputRowIsTargeted(
        txid: String,
        vout: Int,
        outputsOf: (String) -> Array<out String?>?,
        inputsOf: (String) -> Array<out String?>?,
        settled: MutableMap<String, Long?>? = null,
        isAssetTx: suspend (String) -> Boolean?,
    ): Boolean? = outputIsTargeted(
        txid = txid,
        vout = vout,
        shapeOf = { funding -> assetTxShape(outputsOf(funding)) { inputsOf(funding) } },
        rowQuantity = { t, v -> utxoDao.getAssetUtxoAt(t, v)?.assetQuantity },
        isAssetTx = isAssetTx,
        settled = settled,
        provenInputUnits = ::provenInputUnits,
    )

    /**
     * What [txid]'s inputs carried, as far as its remainder is concerned, when a proof says its
     * last output carries no units: exactly what its instructions consume, so
     * [AssetTxQuantity.implicitChange] is zero. Null without a proof — the remainder stays
     * unknown and the hold rule keeps the last output out of the spendable set.
     */
    private fun provenInputUnits(txid: String, header: DecodedAssetHeader): Long? =
        if (runCatching { remainderProofs.isProven(txid) }.getOrDefault(false)) {
            AssetTxQuantity.assignedUnits(header)
        } else null

    /** Record [RemainderProofWalk]'s proof that [txid]'s last output carries no units. From the
     *  next time the wallet's spendable set is built (the next start), no hold path holds that
     *  output out: the native exclusion list only grows within a process. */
    fun recordRemainderProof(txid: String) {
        remainderProofs.markProven(txid)
        android.util.Log.i("AssetManager", "remainder proven zero for ${LogTag.tx(txid)}: last output leaves the hold from the next start")
    }

    /** Has [txid]'s last output been proven to carry no units? */
    fun hasRemainderProof(txid: String): Boolean =
        runCatching { remainderProofs.isProven(txid) }.getOrDefault(false)

    /**
     * Why the wallet holds output [vout] of [txHashHex] out of the spendable set, for a report: the
     * header as the hold rule reads it, the row's stored quantity, and the startup replay's own
     * answer for the output now ([defaultResolveRowTargets], which reads recorded proofs). Null
     * when the transaction cannot be read or carries no payload.
     */
    suspend fun heldOutputFacts(txHashHex: String, vout: Int): HeldOutputFacts? = withContext(Dispatchers.IO) {
        val outputLines = runCatching { NativeBridge.getTransactionOutputsForHash(txHashHex) }.getOrNull()
            ?: return@withContext null
        val shape = assetTxShape(outputLines) { heldInputLines(txHashHex) } ?: return@withContext null
        val heldNow = try {
            defaultResolveRowTargets(txHashHex, vout)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        HeldOutputFacts(
            header = shape.header,
            firstNonOpReturnVout = shape.firstNonOpReturnVout,
            outputCount = shape.outputCount,
            heldByRuleNow = heldNow,
            rowQuantity = utxoDao.getAssetUtxoAt(txHashHex, vout)?.assetQuantity,
        )
    }

    /** [AssetTxShape] from bridge lines. Null — no answer — for a transaction that is not held,
     *  carries no payload that decodes, or has an output line that cannot be read; an input line
     *  that cannot be read leaves [AssetTxShape.inputs] null. */
    private fun assetTxShape(
        outputLines: Array<out String?>?,
        inputLines: () -> Array<out String?>?,
    ): AssetTxShape? {
        if (outputLines == null || outputLines.isEmpty()) return null
        val scripts = ArrayList<ByteArray>(outputLines.size)
        var firstNonOpReturn: Int? = null
        for (line in outputLines) {
            val p = line?.split("|", limit = 3) ?: return null
            val v = p.getOrNull(0)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val script = p.getOrNull(2)?.hexToByteArray() ?: return null
            scripts += script
            if ((script.isEmpty() || script[0] != 0x6A.toByte()) && firstNonOpReturn == null) firstNonOpReturn = v
        }
        // DA-014-REF: the one carrier rule, not the first OP_RETURN.
        val header = assetCarrierHeader(scripts, DigiAssetCarrierRule.shapeOf(outputLines) { inputLines()?.size }) ?: return null
        return AssetTxShape(
            header = header,
            firstNonOpReturnVout = firstNonOpReturn,
            outputCount = outputLines.size,
            inputs = {
                inputLines()?.map { line ->
                    val p = line?.split("|", limit = 2)
                    val prevVout = p?.getOrNull(1)?.toIntOrNull()
                    if (p == null || p[0].length != 64 || prevVout == null || prevVout < 0) null else p[0] to prevVout
                }?.takeIf { lines -> lines.none { it == null } }?.filterNotNull()
            },
        )
    }

    /** A bridge read of a transaction the wallet may not hold: anything but a clean reply is
     *  "no lines", which every reader above treats as no answer. */
    private inline fun heldLines(read: () -> Array<out String?>?): Array<out String?>? =
        try { read() } catch (t: Throwable) { null }   // Throwable: a missing native library is an Error

    private fun heldOutputLines(txid: String): Array<out String?>? =
        heldLines { NativeBridge.getTransactionOutputsForHash(txid) }

    private fun heldInputLines(txid: String): Array<out String?>? =
        heldLines { NativeBridge.getTransactionInputsForHash(txid) }

    /** True when [vout] is held out for one reason only: [cause] lists input rows whose stored
     *  quantity is zero and cannot be read as "no units". With those rows counted as nothing,
     *  the targeting rule would not have named the output. */
    private fun heldOnlyForZeroRows(
        header: DecodedAssetHeader,
        vout: Int,
        firstNonOpReturnVout: Int?,
        outputCount: Int,
        cause: ZeroRowInputs,
    ): Boolean = cause.rows.isNotEmpty() &&
        !AssetTxQuantity.targetsOutput(header, vout, firstNonOpReturnVout, cause.otherUnits, outputCount)

    private fun logIfHeldForZeroRows(
        txid: String,
        vout: Int,
        header: DecodedAssetHeader,
        firstNonOpReturnVout: Int?,
        outputCount: Int,
        cause: ZeroRowInputs,
    ) {
        if (heldOnlyForZeroRows(header, vout, firstNonOpReturnVout, outputCount, cause)) {
            logHeldForZeroRows(txid, vout, cause.rows)
        }
    }

    /** The per-row record of an output newly held out because of [rows]: one line per output,
     *  naming the rows. Wrapped, so that writing the line can never undo the hold. */
    private fun logHeldForZeroRows(txid: String, vout: Int, rows: List<Pair<String, Int>>) {
        if (rows.isEmpty()) return
        runCatching {
            android.util.Log.i("AssetManager",
                "held ${LogTag.tx(txid)}:$vout (last output): what its inputs carried is not known — " +
                    rows.joinToString(", ") { "input row ${LogTag.tx(it.first)}:${it.second} qty=0, not shown to be plain change" })
        }
    }

    /**
     * Does this transaction carry a DigiAsset payload? Null when we cannot tell — the tx
     * isn't retrievable — which [resolveInputAssetUnits] treats as unknown rather than as
     * "no units".
     */
    private fun txHasAssetPayload(txHashHex: String): Boolean? =
        hasAssetPayload(runCatching { NativeBridge.getTransactionOutputsForHash(txHashHex) }.getOrNull())

    /**
     * Re-register every asset outpoint we hold units for, so plain-DGB coin selection
     * cannot reach it. Native's exclusion list is rebuilt from the transaction set on
     * every load and knows nothing about implicit change, so without this replay the
     * wallet spends the first minutes after each restart with asset-bearing outputs
     * looking like ordinary DGB.
     *
     * Covers every unspent row an instruction targets. A row with a positive quantity is a
     * resolved carrier. A row with a zero quantity is either ordinary DGB change or a carrier
     * whose units this layer cannot total (a percent target, an unknown remainder), so it is
     * put to the same targeting rule detection uses ([AssetTxQuantity.targetsOutput]) and held
     * out when targeted. `is_asset` alone is never the test: it is set on every owned output of
     * an asset transaction, plain change included.
     *
     * When the targeting question has no answer — the transaction is held but cannot be decoded,
     * or the resolver fails — the row is held out: that is recoverable, an asset spent as plain
     * DGB is not. A row whose transaction native positively does not hold is a different case and
     * is left alone ([replayAnswerForAbsentTransaction]): if the local rows outlive native's
     * transaction set (a sync-state reset), holding such rows out would keep the plain change of
     * an asset send out of the DGB balance until the first start after the transaction is back,
     * because an outpoint registered ahead of its transaction is never released.
     *
     * Returns the number of outpoints newly excluded.
     */
    suspend fun replayAssetOutpointExclusions(): Int {
        var registered = 0
        // One record for the whole replay: a transaction's input total is resolved once, however
        // many rows rest on it, so the replay costs one pass over the wallet's own history rather
        // than one per row. Sound here because the replay writes no row — every row every answer
        // rests on is the row this replay started from.
        val settledInputUnits = HashMap<String, Long?>()
        for (row in utxoDao.getAllAssetUtxosNow()) {
            if (row.spent) continue
            // Filled by the production resolver when stored-zero input rows are the whole reason
            // the row is held out; the line below is written from it.
            val zeroRowInputs = ArrayList<Pair<String, Int>>()
            val protect = if (row.assetQuantity > 0L) {
                // A resolved carrier: hold it out, as before.
                true
            } else {
                // A stored quantity of zero is ambiguous: ordinary DGB change (nothing targets
                // it) or a carrier whose units this layer cannot total (a percent target, or an
                // implicit remainder left unknown). Ask the same targeting rule detection uses.
                // A row with no answer — its transaction is held but cannot be decoded, or the
                // resolver failed — is held out: keeping an output out of a spend can be undone,
                // spending an asset cannot. A row whose transaction native positively does not
                // hold gets `false` instead (see replayAnswerForAbsentTransaction). The question
                // is asked per row: one row without an answer is held out and the replay goes on
                // to the next, so it never ends before the last row.
                val targeted = try {
                    val injected = resolveRowTargets
                    if (injected != null) injected(row.txid, row.vout)
                    else defaultResolveRowTargets(row.txid, row.vout, zeroRowInputs, settledInputUnits)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.d("AssetManager", "replay: no targeting answer for a row; holding it out", e)
                    null
                }
                targeted ?: true
            }
            if (!protect) continue
            val added = runCatching { registerAssetOutpoint(row.txid, row.vout) }
                .getOrDefault(false)
            if (added) {
                registered++
                logHeldForZeroRows(row.txid, row.vout, zeroRowInputs)
            }
        }
        if (registered > 0) {
            android.util.Log.i("AssetManager",
                "replayAssetOutpointExclusions: $registered outpoint(s) held out of the spendable set")
        }
        return registered
    }

    /**
     * Production targeting resolver for the startup replay: re-read the transaction through the
     * bridge, decode its OP_RETURN, resolve its input units, and apply
     * [AssetTxQuantity.targetsOutput]. Returns null — no answer, which the replay treats as "hold
     * it out" — when the transaction is held but cannot be decoded, or when the bridge gave no clean
     * reply. When native positively holds no such transaction the answer is `false`
     * ([replayAnswerForAbsentTransaction] says why). Never reached when a test injects
     * [resolveRowTargets], so the replay stays testable without the native library.
     */
    private suspend fun defaultResolveRowTargets(
        txHashHex: String,
        vout: Int,
        heldForZeroRows: MutableList<Pair<String, Int>>? = null,
        settled: MutableMap<String, Long?>? = null,
    ): Boolean? = resolveRowTargetsImpl(
        txHashHex = txHashHex,
        vout = vout,
        outputsOf = { NativeBridge.getTransactionOutputsForHash(it) },
        inputsOf = { NativeBridge.getTransactionInputsForHash(it) },
        walletLoaded = { NativeBridge.isWalletLoaded() },
        heldForZeroRows = heldForZeroRows,
        settled = settled,
    )

    /**
     * Testable core of [defaultResolveRowTargets], shaped like the other seams in this file: the
     * bridge reads are lambdas. [heldForZeroRows] receives the input rows when stored-zero rows
     * are the whole reason the answer is "targeted". [settled] is the caller's record of input
     * totals already resolved — one per replay, so each transaction is totalled once.
     */
    internal suspend fun resolveRowTargetsImpl(
        txHashHex: String,
        vout: Int,
        outputsOf: (String) -> Array<out String?>?,
        inputsOf: (String) -> Array<out String?>?,
        walletLoaded: () -> Boolean,
        heldForZeroRows: MutableList<Pair<String, Int>>? = null,
        settled: MutableMap<String, Long?>? = null,
    ): Boolean? {
        var bridgeAnsweredCleanly = true
        val outputLines = try {
            outputsOf(txHashHex)
        } catch (t: Throwable) {   // Throwable: a missing native library is an Error, not an Exception
            bridgeAnsweredCleanly = false
            null
        }
        if (outputLines == null) {
            return replayAnswerForAbsentTransaction(
                walletLoaded = bridgeAnsweredCleanly && runCatching { walletLoaded() }.getOrDefault(false),
                txidWellFormed = txHashHex.length == 64 && txHashHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' },
                bridgeAnsweredCleanly = bridgeAnsweredCleanly,
            )
        }
        if (outputLines.isEmpty()) return null
        val scripts = outputLines.mapNotNull { line ->
            val p = line?.split("|", limit = 3) ?: return@mapNotNull null
            val v = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val s = p.getOrNull(2)?.hexToByteArray() ?: return@mapNotNull null
            v to s
        }
        val header = assetCarrierOfLines(outputLines, scripts.size, scripts.map { it.second }) {
            try { inputsOf(txHashHex)?.size } catch (t: Throwable) { null }
        }?.second ?: return null
        val firstNonOpReturn = scripts.firstOrNull { it.second.isEmpty() || it.second[0] != 0x6A.toByte() }?.first
        // try/catch rather than runCatching: this is a suspend call, and a cancellation raised
        // inside it has to reach the replay loop, which rethrows it.
        val isAssetTx: suspend (String) -> Boolean? =
            { txid -> hasAssetPayload(runCatching { outputsOf(txid) }.getOrNull()) }
        val zeroRowInputs = ZeroRowInputs()
        val rowOf: suspend (String, Int) -> Long? = { txid, v -> utxoDao.getAssetUtxoAt(txid, v)?.assetQuantity }
        var replayInputs: List<Pair<String, Int>> = emptyList()
        var everyInputRead = false   // stays false when the list is absent or its read throws
        val resolved = try {
            val lines = inputsOf(txHashHex)
            replayInputs = (lines ?: emptyArray())
                .mapNotNull { line ->
                    val p = line?.split("|", limit = 2) ?: return@mapNotNull null
                    val prevVout = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
                    if (p[0].length != 64 || prevVout < 0) null else p[0] to prevVout
                }
            everyInputRead = lines != null && replayInputs.size == lines.size
            if (lines == null) null else resolveInputAssetUnits(
                inputs = replayInputs,
                rowQuantity = rowOf,
                isAssetTx = isAssetTx,
                rowIsTargeted = { txid, v ->
                    inputRowIsTargeted(
                        txid, v,
                        outputsOf = { funding -> heldLines { outputsOf(funding) } },
                        inputsOf = { funding -> heldLines { inputsOf(funding) } },
                        settled = settled,
                        isAssetTx = isAssetTx,
                    )
                },
                unresolved = zeroRowInputs,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        // A row that cannot be read while checking the proof against the rows is no answer: held.
        val inputUnits = try {
            inputUnitsOrRemainderProof(
                resolved = resolved,
                inputs = if (everyInputRead) replayInputs else null,
                rowQuantity = rowOf,
                proofUnits = { provenInputUnits(txHashHex, header) },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (heldOnlyForZeroRows(header, vout, firstNonOpReturn, outputLines.size, zeroRowInputs)) {
            heldForZeroRows?.addAll(zeroRowInputs.rows)
        }
        return AssetTxQuantity.targetsOutput(header, vout, firstNonOpReturn, inputUnits, outputLines.size)
    }

    /**
     * Detection's input total for [txHashHex]: [resolved] (its [resolveInputAssetUnits] answer),
     * else what a stored remainder proof says, read through [inputUnitsOrRemainderProof] against
     * the wallet's rows. [inputs] is null when any input could not be read. A row that cannot be
     * read while checking the proof is no answer: unknown. Touches no bridge, so it runs on the JVM.
     */
    internal suspend fun detectedInputUnits(
        txHashHex: String,
        header: DecodedAssetHeader,
        inputs: List<Pair<String, Int>>?,
        resolved: Long?,
    ): Long? = try {
        inputUnitsOrRemainderProof(
            resolved = resolved,
            inputs = inputs,
            rowQuantity = { txid, vout -> utxoDao.getAssetUtxoAt(txid, vout)?.assetQuantity },
            proofUnits = { provenInputUnits(txHashHex, header) },
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Distinct txids the wallet tracks an asset output for (spent + unspent) —
     *  used by the activity list to label a transaction row as DigiAsset. */
    suspend fun assetTxids(): Set<String> = utxoDao.getAssetTxids().toSet()

    /**
     * Token count MOVED in an asset tx, for the activity-row display ("20 Tokens"
     * instead of the ~0 on-chain DGB value). Direction-aware, bucketing the tx's
     * decoded outputs BY OWNERSHIP so it reflects what was actually sent/received,
     * not the asset change:
     *  - receive ([isSend]=false): sum of decoded quantities on outputs WE own
     *  - send    ([isSend]=true):  sum on outputs we DON'T own (the recipients)
     *
     * A DB `SUM(asset_quantity WHERE txid)` would return our CHANGE on a send —
     * wrong. (Confirmed against the RenzoDD digibyte-desktop reference: bucket by
     * ownership, never SUM-by-txid.) Percent/range transfer instructions are
     * skipped — unresolved without the M3 parent-input walk, an underestimate over
     * a fake number, matching detection. Sums across assetIds (v1: a mixed-asset tx
     * shows the combined count; per-assetId display awaits transfer asset-id
     * resolution). [ownedScriptHexes] is built once by the caller and passed in.
     * Returns null if not a resolvable asset tx — the row then falls back to DGB.
     */
    suspend fun assetTokenCountForTx(
        txHashHex: String,
        isSend: Boolean,
        ownedScriptHexes: Set<String>? = null,
    ): Long? {
        // A receive shows what the wallet's backed rows hold, never what the instructions claim:
        // the sender writes the instructions, and DigiAsset Core delivers only units the inputs
        // carried (see AssetCredit). Until a received output is backed or verified, the row shows
        // as the plain DGB it also is.
        if (!isSend) return receivedBackedUnits(utxoDao.getAssetUtxosForTxNow(txHashHex))
        val outputLines = NativeBridge.getTransactionOutputsForHash(txHashHex) ?: return null
        if (outputLines.isEmpty()) return null

        data class ParsedOut(val vout: Int, val script: ByteArray)
        val outputs = outputLines.mapNotNull { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val vout = parts[0].toIntOrNull() ?: return@mapNotNull null
            val script = parts[2].hexToByteArray() ?: return@mapNotNull null
            ParsedOut(vout, script)
        }
        val header = assetCarrierOfLines(outputLines, outputs.size, outputs.map { it.script }) { nativeInputCount(txHashHex) }?.second
            ?: return null
        val firstNonOpReturn = outputs.firstOrNull {
            it.script.isEmpty() || it.script[0] != 0x6A.toByte()
        }?.vout

        val owned = ownedScriptHexes ?: buildOwnedScriptHexes()
        var total = 0L
        for (out in outputs) {
            if (out.script.isNotEmpty() && out.script[0] == 0x6A.toByte()) continue
            val isOwned = owned.isNotEmpty() && out.script.toHex() in owned
            val wanted = if (isSend) !isOwned else isOwned
            if (wanted) total = AssetSums.add(total, AssetTxQuantity.forOutput(header, out.vout, firstNonOpReturn))
        }
        return if (total > 0L) total else null
    }

    /**
     * Whether [txHashHex] is seen to move more than one asset, from the resolved ids of the wallet's own asset outputs it
     * makes and spends. False also when that cannot be told: a send that keeps nothing of its second asset, whose spent
     * outputs the wallet no longer has rows for.
     */
    suspend fun movesSeveralAssets(txHashHex: String): Boolean =
        movesSeveralAssets(txHashHex, runCatching { NativeBridge.getTransactionInputsForHash(txHashHex)?.toList() }.getOrNull().orEmpty())

    /** [inputs] as the bridge lists them, "prevTxid|prevVout". */
    internal suspend fun movesSeveralAssets(txHashHex: String, inputs: List<String>): Boolean {
        val made = utxoDao.getAssetUtxosForTxNow(txHashHex).map { it.assetId }
        val spent = inputs.map { line ->
            val vout = line.substringAfter('|').toIntOrNull() ?: return@map null
            utxoDao.getAssetUtxoAt(line.substringBefore('|'), vout)?.assetId
        }
        return (made + spent).filterNotNull().filterNot { it.isBlank() || it.startsWith("unresolved:") }.distinct().size > 1
    }

    /** The units a receive delivered, as its backed rows record them; null when none are. */
    internal fun receivedBackedUnits(rows: List<UtxoEntity>): Long? {
        val total = AssetSums.saturating(rows.filter { AssetCredit.counts(it.assetCredit) }.map { it.assetQuantity })
        return if (total > 0L) total else null
    }

    /**
     * Activity-row asset amount: the token count moved ([assetTokenCountForTx]) with the asset's
     * divisibility, symbol and name from the already-resolved metadata cache the Assets screen
     * uses. Sovereign for the count (from the tx). Null when the tx has no resolvable token amount
     * (the row falls back to DGB). The UI words it ([AssetTxAmount]).
     */
    suspend fun assetAmountForTx(
        txHashHex: String,
        isSend: Boolean,
        ownedScriptHexes: Set<String>? = null,
    ): AssetTxAmount? {
        val count = assetTokenCountForTx(txHashHex, isSend, ownedScriptHexes) ?: return null
        val assetId = utxoDao.getResolvedAssetIdForTx(txHashHex)
        val meta = assetId?.let { metadataDao.getMetadata(it) }?.displaySafe()
        val name = meta?.name?.takeIf { it.isNotBlank() }
        return AssetTxAmount(
            units = count,
            decimals = meta?.decimals ?: 0,
            label = meta?.symbol?.takeIf { it.isNotBlank() } ?: name,
            name = name,
            assetId = assetId,
        )
    }

    /**
     * Store a confirmed asset UTXO in the database and queue an IPFS metadata fetch.
     *
     * @param txid         Transaction ID (hex).
     * @param vout         Output index within the transaction.
     * @param scriptPubKey Raw scriptPubKey bytes of the UTXO.
     * @param satoshis     Satoshi value (typically [DigiAssetDecoder.DA_ASSET_DUST_AMOUNT]).
     * @param blockHeight  Block height at which the UTXO was confirmed.
     * @param assetData    Decoded asset payload from [parseTransaction].
     */
    suspend fun processAssetUtxo(
        txid: String,
        vout: Int,
        scriptPubKey: ByteArray,
        satoshis: Long,
        blockHeight: Long,
        assetData: AssetData
    ) {
        utxoDao.insertAll(
            listOf(
                UtxoEntity(
                    txid = txid,
                    vout = vout,
                    scriptPubKey = scriptPubKey,
                    satoshis = satoshis,
                    blockHeight = blockHeight,
                    isAsset = true,
                    assetId = assetData.assetId,
                    assetQuantity = assetData.quantity
                )
            )
        )

        // Queue metadata fetch if we have a CID and haven't cached it yet
        assetData.metadataCid?.let { cid ->
            metadataService.getMetadata(assetData.assetId, cid)
        }
    }

    /** What planning a transfer came to: the plan [sendAsset] would sign, or the result it would
     *  return instead. */
    sealed class AssetTransferPlanning {
        data class Planned(val plan: app.aroundtheblock.wallet.core.asset.send.AssetTransferPlan) : AssetTransferPlanning()
        data class NotPlanned(val result: TxResult) : AssetTransferPlanning()
    }

    private fun notPlanned(result: TxResult) = AssetTransferPlanning.NotPlanned(result)

    /**
     * Plan a transfer exactly as [sendAsset] does — the same rule check, detection pass, coins and
     * planner — without signing anything. [sendAsset] signs what this returns; the confirmation
     * shows its fee ([previewAssetTransferFee]), so the fee on screen is the fee of this plan.
     */
    suspend fun planAssetTransfer(
        assetId: String,
        quantity: Long,
        toAddress: String,
        feePerKb: Long,
    ): AssetTransferPlanning {
        // Refuse before reading a UTXO or touching native. DigiAsset Core clears every output of
        // a transfer that breaks a rule; this wallet builds no rule outputs, so a rule-bearing
        // asset must never leave through here, and "don't know" is not "no rules".
        when (transferRuleState(assetId)) {
            TransferRuleState.RULE_BOUND -> return notPlanned(TxResult.Refused(SendRefusal.RULE_BOUND_ASSET))
            TransferRuleState.UNKNOWN -> return notPlanned(TxResult.Refused(SendRefusal.RULES_UNKNOWN))
            TransferRuleState.NONE -> Unit
        }

        // Detection first, to completion: the network fee below is paid from the plain-coin set,
        // and that set is right to select from once every transaction the wallet holds has been
        // looked at. A pass that did not finish means no coin is read and nothing is built.
        val pass: suspend () -> Unit = beforeSpend ?: { holdAssetOutputsBeforeSpend() }
        if (!SpendPreflight.completed(pass)) return notPlanned(heldBackOr(SpendPreflight.NOT_SENT))

        if (!isPayable(toAddress)) return notPlanned(TxResult.Error("Invalid DigiByte address"))
        if (quantity <= 0) return notPlanned(TxResult.Error("Quantity must be positive"))
        if (feePerKb < 0) return notPlanned(TxResult.Error("Fee rate must be non-negative"))

        // 1. Load spendable UTXOs.
        val assetUtxos = utxoDao.getAssetUtxosByIdNow(assetId)
        // Sovereign DGB fee source: the native wallet->utxos set, NOT the Room
        // is_asset=0 partition (empty on a normally-synced wallet whose DGB lives
        // in native → the "Not enough DGB for fee: have 0" failure).
        val dgbUtxos = parseNativeDgbUtxos(plainCoins())
        if (assetUtxos.isEmpty()) return notPlanned(TxResult.Error("No UTXOs for asset $assetId"))

        // 2-5. One source address, coins confirmed by the indexer to hold exactly this asset,
        //      then selection, transfer instructions, the size-aware fee and the output values.
        //      Every unit the transfer does not assign returns to the source address.
        val plan = when (
            val chosen = sendSelection.choose(
                assetId = assetId,
                assetUtxos = assetUtxos,
                dgbUtxos = dgbUtxos,
                quantity = quantity,
                feePerKb = feePerKb,
            )
        ) {
            is app.aroundtheblock.wallet.core.asset.send.AssetSendSelection.Outcome.Planned -> {
                android.util.Log.i("AssetManager", "asset send: ${chosen.plan.assetInputs.size} asset input(s) confirmed by the indexer; set aside ${sendSelection.setAsideOutpoints().size}")
                chosen.plan
            }
            is app.aroundtheblock.wallet.core.asset.send.AssetSendSelection.Outcome.Unverified -> {
                android.util.Log.w("AssetManager", "asset send: the indexer could not confirm the asset inputs")
                return notPlanned(TxResult.Refused(SendRefusal.ASSET_HOLDING_UNVERIFIED))
            }
            is app.aroundtheblock.wallet.core.asset.send.AssetSendSelection.Outcome.Unconfirmed -> {
                android.util.Log.w("AssetManager", "asset send: no confirmed coins cover it; set aside ${sendSelection.setAsideOutpoints().size}")
                return notPlanned(TxResult.Refused(SendRefusal.ASSET_HOLDING_UNCONFIRMED))
            }
            is app.aroundtheblock.wallet.core.asset.send.AssetSendSelection.Outcome.SpansAddresses ->
                return notPlanned(TxResult.Refused(SendRefusal.ASSET_SPANS_ADDRESSES, limit = chosen.largestSingleSource))
            is app.aroundtheblock.wallet.core.asset.send.AssetSendSelection.Outcome.NotPlanned ->
                return notPlanned(TxResult.Error(chosen.message))
        }
        return AssetTransferPlanning.Planned(plan)
    }

    /** Nothing was built or signed. TX-QUEUE PR 9: while the send gate holds sends back that is why, and the screen says
     *  so (and offers to wait), as a DGB and a DigiDollar send do ([TransactionBuilder]); otherwise [message]. */
    private fun heldBackOr(message: String): TxResult =
        if (SendGate.holdsBack(SendGate.read())) TxResult.Refused(SendRefusal.SEND_GATE) else TxResult.Error(message)

    /** The fee, in sats, the transfer would pay if sent now, or the result [sendAsset] would return
     *  instead of sending. Shown on the confirmation; [sendAsset] refuses to pay more than it. */
    suspend fun previewAssetTransferFee(
        assetId: String,
        quantity: Long,
        toAddress: String,
        feePerKb: Long,
    ): AssetTransferPlanning = planAssetTransfer(assetId, quantity, toAddress, feePerKb)

    /**
     * Build, sign, and broadcast a DigiAsset transfer transaction.
     *
     * Output layout (DA convention):
     *   [0] Recipient marker — 700 sats to [toAddress]
     *   [1] OP_RETURN       —   0 sats, carries the DA transfer payload
     *   [2] DGB change      —   0 or N sats to a change address (if > dust)
     *
     * @param assetId    The DigiAsset identifier to transfer.
     * @param quantity   Asset quantity in internal (smallest-unit) integers.
     *                   The caller must scale from user-entered decimals
     *                   using the asset's divisibility before calling.
     * @param approvedDecimals The decimals [quantity] was read and shown at when the user approved it. Required
     *                   (ASSET-SEND-SCALE): units are the quantity approved only at the scale the issuance fixes, so at
     *                   any other, or while none is known, nothing is planned or signed.
     * @param toAddress  Recipient DigiByte address.
     * @param feePerKb   DGB fee **rate** in sat/kB (100,000 = 100 sat/byte =
     *                   DGB min relay). The actual absolute fee is derived
     *                   size-aware from the concrete tx shape via
     *                   [AssetFeeEstimator.estimateAssetTxFeeSats] and is
     *                   always floored at min relay so the tx relays. A
     *                   custom TOTAL-fee override is expressed by the caller
     *                   as an equivalent feePerKb (see AssetViewModel).
     * @param maxFeeSats The fee the confirmation showed: the most this send may pay. Required
     *                   (ASSET-SIGN-GATE): native refuses to sign a plan whose fee is above it.
     * @param fromRequest TX-QUEUE PR 9: the waiting request this send is the review of, or null.
     */
    suspend fun sendAsset(
        assetId: String,
        quantity: Long,
        approvedDecimals: Int,
        toAddress: String,
        feePerKb: Long,
        maxFeeSats: Long,
        fromRequest: TransactionBuilder.RequestSlot? = null,
    ): TxResult {
        // ASSET-SEND-SCALE: read now, from the issuance, whatever the screen read when it opened. A waiting request's
        // units (PR 9) are what the user asked only at the scale they were asked at, too.
        if (provenDecimals(assetId) != approvedDecimals) return TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED)
        if (fromRequest != null && fromRequest.decimals != approvedDecimals) return TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED)
        val plan = when (val planned = planAssetTransfer(assetId, quantity, toAddress, feePerKb)) {
            is AssetTransferPlanning.NotPlanned -> return planned.result
            is AssetTransferPlanning.Planned -> planned.plan
        }
        // The fee approved on the confirmation is the most this send may pay (B231): the plan is
        // made again here from the coins as they are now, and if it would cost more than the user
        // saw, nothing is signed and they review it again.
        if (!app.aroundtheblock.wallet.core.asset.send.AssetTransferPlanner.feeWithinApproval(plan.paidFeeSats, maxFeeSats)) {
            return TxResult.Error(FEE_ABOVE_APPROVED)
        }
        val allInputs = plan.inputs
        if (!app.aroundtheblock.wallet.core.asset.send.AssetCoinSelector.outpointsDistinct(allInputs)) {
            return TxResult.Error("An input is listed more than once")
        }
        // The DGB change pays the wallet's first unused BIP84 internal (change) address, as a plain
        // send's change does (BRWalletInternalChangeAddress; the core's BRWalletBuildAssetTransfer
        // pays the same). It is never the last output, so no unit lands on it.
        val hasDgbChange = plan.outputs.any { it.role == app.aroundtheblock.wallet.core.asset.send.PlannedOutput.Role.DGB_CHANGE }
        val changeAddress = if (hasDgbChange) {
            dgbChangeAddress()?.takeIf { it.isNotBlank() }
                ?: return TxResult.Error("No change address")
        } else ""
        val outAddresses = mutableListOf<String>()
        val outAmounts = mutableListOf<Long>()
        val outScripts = mutableListOf<String>()

        for (out in plan.outputs) {
            when (out.role) {
                app.aroundtheblock.wallet.core.asset.send.PlannedOutput.Role.RECIPIENT_MARKER -> {
                    outAddresses += toAddress
                    outAmounts += out.sats
                    outScripts += ""
                }
                app.aroundtheblock.wallet.core.asset.send.PlannedOutput.Role.ASSET_DATA -> {
                    outAddresses += ""   // empty address = use raw script below (OP_RETURN)
                    outAmounts += out.sats
                    outScripts += plan.opReturnScript.toHex()
                }
                // The asset change pays the script the asset inputs came from (raw script, empty
                // address): the last output must be the source address so every unit the
                // instructions do not assign stays there.
                app.aroundtheblock.wallet.core.asset.send.PlannedOutput.Role.ASSET_CHANGE_MARKER -> {
                    outAddresses += ""
                    outAmounts += out.sats
                    outScripts += plan.sourceScript.toHex()
                }
                app.aroundtheblock.wallet.core.asset.send.PlannedOutput.Role.DGB_CHANGE -> {
                    outAddresses += changeAddress
                    outAmounts += out.sats
                    outScripts += ""
                }
            }
        }

        // 6. Native build + sign + broadcast.
        val signedHex = signAssetTransfer.sign(
            inputTxidsHex = allInputs.map { it.txid }.toTypedArray(),
            inputVouts = allInputs.map { it.vout }.toIntArray(),
            inputAmounts = allInputs.map { it.satoshis }.toLongArray(),
            inputScriptPubKeysHex = allInputs.map { it.scriptPubKey.toHex() }.toTypedArray(),
            outputAddresses = outAddresses.toTypedArray(),
            outputAmounts = outAmounts.toLongArray(),
            outputScriptsHex = outScripts.toTypedArray(),
            // ASSET-SIGN-GATE: native signs only one output to this recipient, at the marker amount,
            // paying this plan's fee, and only when that fee is within the one the user approved.
            approvedToAddress = toAddress,
            approvedRecipientSats = app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS,
            planFeeSats = plan.paidFeeSats,
            approvedMaxFeeSats = maxFeeSats,
        ) ?: return heldBackOr("Native build/sign failed")

        val signedBytes = signedHex.hexToByteArray() ?: return TxResult.Error("Bad signed-tx hex")
        return sendSignedAsset(
            quantity, toAddress, plan.paidFeeSats, fromRequest,
            txidOf = { NativeBridge.rawTransactionId(signedBytes) },
            // TX-QUEUE (design 5.6): registered and saved before it is published.
            order = { app.aroundtheblock.wallet.core.send.SendOrder.sendSaved(signedBytes, walletTxPersister) },
        )
    }

    /**
     * The signed transfer through the order of every send, and its record. [fromRequest] (PR 9): a waiting request's own
     * review: its signed txid goes into it before [order] runs, and it goes only once the send is recorded.
     */
    internal suspend fun sendSignedAsset(
        units: Long,
        toAddress: String,
        feeSats: Long,
        fromRequest: TransactionBuilder.RequestSlot?,
        txidOf: () -> String?,
        order: () -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome,
    ): TxResult {
        val requestTxid = fromRequest?.let { slot ->
            slot.write(txidOf, toAddress, units, feeSats) ?: return TxResult.Error(SpendPreflight.NOT_SENT)
        }
        val sent = order()
        assetSendStop(sent)?.let { stopped ->
            if (requestTxid != null) fromRequest.settle(requestTxid, sent)
            return stopped
        }
        val txid = (sent as app.aroundtheblock.wallet.core.send.SendOrder.Outcome.Sent).txid

        // Decrement the balance immediately: publishTransaction (in Broadcaster)
        // already called BRWalletRegisterTransaction, so the native wallet has
        // marked our asset input(s) spent and dropped them from its UTXO set.
        // Reconcile Room's spent-state from that sovereign set now (no local
        // markSpent flag to strand). If the send is later dropped, the input
        // returns to the UTXO set and a subsequent reconcile un-spends it.
        runCatching { reconcileAssetSpentFromNative() }

        // Durability: record + persist through the same path the normal send
        // uses so SyncService.rebroadcastStrandedSends() re-publishes this asset
        // transfer if a force-stop within ~1s of broadcast strands the stem.
        // Best-effort — never affects on-chain state. sentSats is the recipient
        // DGB marker (the asset quantity isn't a DGB amount); feeSats is what the
        // signed transaction pays: its inputs minus its outputs.
        outgoingTxStore?.record(
            txid = txid,
            sentSats = app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS,
            feeSats = feeSats,
            toAddress = toAddress,
            isAsset = true,
        )
        walletTxPersister?.persist()
        if (requestTxid != null) fromRequest.settle(requestTxid, sent)

        // As a plain send answers (ASSET-SAYS-BROADCAST): "broadcast" only when a peer took it. Saved and not
        // published is "not yet relayed", and nobody is asked. Everything is recorded before the wait.
        return sent.asTxResult().withDelivery(awaitDelivery)
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    private fun String.hexToByteArray(): ByteArray? {
        if (length % 2 != 0) return null
        return try {
            ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) { null }
    }

    /** Session-local cache of txids we've already processed through M3. On
     *  hit we skip both the walk AND the chain-facts backfill — both are
     *  idempotent, but we'd rather not redo them every 30s. Cleared on
     *  process restart; the walk then runs exactly once per session to
     *  refresh chain facts in case they ever go stale. */
    private val walkedInSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Transfers whose history row was labelled this session with the asset their backed rows name. */
    private val labelledInSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** When [walkFactsForCreditedAssets] last tried a transaction whose named assets it has not
     *  all found facts for. Process lifetime. */
    private val factsWalkAttemptAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** When [settleFromIndexer] last asked about an outpoint the indexer has not yet answered
     *  for. Process lifetime. */
    private val receiptCheckAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Outpoints the indexer refused to be asked about (its 400). Process lifetime. */
    private val receiptRefused = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Transactions [holdAssetOutputsBeforeSpend] has shown to carry no asset payload — a fact
     *  about their bytes, so it outlives rows, rescans and a rebuilt native wallet. Touched only
     *  under [preSpendPass]. One 64-character id per plain transaction the wallet holds. */
    private val plainTxs = HashSet<String>()

    /** One pre-spend pass at a time: a second caller waits, then finds little left to read. */
    private val preSpendPass = Mutex()

    /** Last set of unnamed assets logged, so a permanently-unnamed asset is reported once
     *  rather than on every sweep. See [retryMissingAssetMetadata]. */
    private var lastUnnamedSignature: String? = null

    /** Per-OUTPOINT (`"txid:vout"`) count of consecutive prune passes native
     *  has lacked the tx. Keyed by outpoint, not txid: a single txid can carry
     *  several NATIVE asset UTXOs (e.g. an asset payment + our owned asset
     *  change, or a batched receive), and deletion is per-outpoint — a txid-
     *  keyed counter would let sibling outpoints of the same tx accumulate the
     *  shared count within ONE sweep and delete on the first absent pass,
     *  defeating the [ABSENCE_DEBOUNCE_THRESHOLD] "a transient window can't
     *  mass-delete" guarantee. ConcurrentHashMap to match the sibling
     *  [walkedInSession] convention (Task 5 serializes the cycle, but this
     *  preempts a CME if it ever runs concurrently). */
    private val nativeAbsenceCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Sovereign replacement for the removed 30s backend refresh. Deletes a
     * NATIVE-tagged asset row once native has POSITIVELY removed its tx
     * (getTransactionOutputsForHash == null) across
     * [ABSENCE_DEBOUNCE_THRESHOLD] consecutive passes. BACKEND rows are never
     * touched — a real holding native never scanned is a BACKEND row with a
     * null tx and must survive. Caller must gate with [assetPruneGateOpen].
     * Returns the count deleted.
     *
     * Thin delegate onto [pruneRemovedNativeAssetRowsImpl], wrapping the real
     * NativeBridge JNI check as a lambda. NativeBridge is a JNI singleton
     * whose `init` block loads a native library, which the host JVM unit-test
     * runner can't do — merely referencing the object (e.g. via
     * `mockkObject(NativeBridge)`) throws `UnsatisfiedLinkError` before any
     * mocking takes effect (same constraint documented on
     * [persistDetectedAssetOutput] / `AssetProvenanceTaggingTest`). So the
     * debounce logic actually under test lives in the Impl overload, driven
     * by a fake `isTxGone` lambda + a mocked [UtxoDao] — no NativeBridge load
     * required.
     */
    suspend fun pruneRemovedNativeAssetRows(): Int =
        pruneRemovedNativeAssetRowsImpl { txid ->
            runCatching { NativeBridge.getTransactionOutputsForHash(txid) }.getOrNull() == null
        }

    /**
     * Testable debounce core of [pruneRemovedNativeAssetRows]. [isTxGone] is
     * the native tx-absence check, factored out as a suspend lambda so tests
     * can drive it deterministically instead of through the real JNI-backed
     * NativeBridge singleton.
     */
    /**
     * Delete asset rows left behind by a broadcast that never confirmed and has since been
     * dropped from the wallet's transaction set — whatever their provenance.
     *
     * This is the gap `clearDeadAssetSend` structurally cannot cover: that path reads the
     * dead tx's outputs BEFORE removing it ("once removed, NativeBridge can no longer look
     * it up"), so a tx the wallet lost on its own leaves nothing to enumerate. The row then
     * sits there permanently — counted by the display gate on BACKEND provenance, and
     * skipped by [pruneRemovedNativeAssetRowsImpl], which only inspects NATIVE rows.
     * Measured live: `eacb2f6de366c653…` held a supply-10 asset at 17 against a truth of 8.
     *
     * ONLY never-confirmed rows (`blockHeight == 0`) are eligible. A row with a real
     * confirming height that native cannot see is a below-scan-floor holding, and deleting
     * those would destroy the display of genuine assets. Same per-outpoint absence debounce
     * as the NATIVE prune, so a transient lookup failure can't delete anything.
     */
    suspend fun pruneDeadBroadcastRows(): Int =
        pruneDeadBroadcastRowsImpl { txid ->
            runCatching { NativeBridge.getTransactionOutputsForHash(txid).isNullOrEmpty() }
                .getOrDefault(false)
        }

    /** Testable core of [pruneDeadBroadcastRows]; same host-JVM constraint as the other
     *  seams in this file. */
    internal suspend fun pruneDeadBroadcastRowsImpl(isTxGone: suspend (String) -> Boolean): Int {
        var deleted = 0
        for (row in utxoDao.getAllAssetUtxosNow()) {
            if (row.txid.length != 64) continue      // never pass a malformed txid to native
            if (row.blockHeight > 0L) continue       // confirmed: a below-floor holding, not a corpse
            val key = "dead:${row.txid}:${row.vout}"
            if (!isTxGone(row.txid)) {
                nativeAbsenceCounts.remove(key)
                continue
            }
            val n = (nativeAbsenceCounts[key] ?: 0) + 1
            nativeAbsenceCounts[key] = n
            if (n >= ABSENCE_DEBOUNCE_THRESHOLD) {
                deleted += utxoDao.deleteAssetUtxo(row.txid, row.vout)
                nativeAbsenceCounts.remove(key)
                android.util.Log.i("AssetManager",
                    "pruneDeadBroadcastRows: removed ${LogTag.tx(row.txid)}:${row.vout} " +
                    "(never confirmed, tx absent from the wallet)")
            }
        }
        return deleted
    }

    internal suspend fun pruneRemovedNativeAssetRowsImpl(isTxGone: suspend (String) -> Boolean): Int {
        val rows = utxoDao.getAssetUtxosBySourceNow(AssetSource.NATIVE)
        val liveKeys = HashSet<String>(rows.size)
        var deleted = 0
        for (row in rows) {
            if (row.txid.length != 64) continue   // never pass a malformed txid to native
            // Debounce is keyed per-OUTPOINT, not per-txid: a single tx can
            // carry multiple NATIVE asset UTXOs (payment + owned change), and
            // deletion is per-outpoint. A txid-keyed counter would let sibling
            // outpoints share (and prematurely trip) the count in one sweep.
            val key = "${row.txid}:${row.vout}"
            liveKeys.add(key)
            val gone = isTxGone(row.txid)
            if (!gone) {
                nativeAbsenceCounts.remove(key)
                continue
            }
            val n = (nativeAbsenceCounts[key] ?: 0) + 1
            nativeAbsenceCounts[key] = n
            if (n >= ABSENCE_DEBOUNCE_THRESHOLD) {
                deleted += utxoDao.deleteAssetUtxo(row.txid, row.vout)
                nativeAbsenceCounts.remove(key)
            }
        }
        // Drop stale debounce entries for outpoints no longer NATIVE-tagged.
        nativeAbsenceCounts.keys.retainAll(liveKeys)
        return deleted
    }

    /**
     *  KNOWN LIMITATION — currently returns AT MOST the single current unused
     *  internal-change TIP script (a 1-element set), NOT the wallet's used /
     *  historical internal-change scripts.
     *
     *  `NativeBridge.getChangeAddress(index, format)` IGNORES both `index` and
     *  `format` — the JNI implementation casts `(void)index; (void)format;` and
     *  returns only `BRWalletInternalChangeAddress` (the current unused change
     *  tip); see `native/src/main/jni/bridge/jni_wallet.c`. So there is no way,
     *  through this accessor, to enumerate the wallet's used/below-the-tip
     *  internal-change addresses. The legacy Chang phantoms sit at exactly those
     *  USED historical change addresses, so the tip set does not contain them.
     *
     *  CONSEQUENCE: the legacy heal is currently NON-FUNCTIONAL for pre-existing
     *  phantoms — [healLegacyChangeAddressOrphans] will find ~0 candidates. This
     *  is data-safe (under-matches; only ever ships dry-run) but is DEFERRED
     *  pending a native internal-chain accessor that can list the used change
     *  scripts (e.g. a future `BRWalletInternalAddrs` submodule accessor). Wire
     *  that source in here and the existing candidate logic + dry-run safety
     *  (already unit-tested) become fully functional with no other change.
     *
     *  Kept as a single cheap call (a loop over indices/formats would just make
     *  hundreds of identical JNI calls returning the same tip). Untested on host
     *  (NativeBridge JNI) — thin public helper only; the tests drive
     *  [healLegacyChangeAddressOrphansImpl] with an injected change-set directly. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun buildChangeScriptHexes(maxIndex: Int = 200): Set<String> {
        // getChangeAddress ignores its args (returns only the current change
        // tip), so a single call is exhaustive of what this accessor can give.
        val addr = runCatching { NativeBridge.getChangeAddress(0, 0) }.getOrNull()
        if (addr.isNullOrBlank()) return emptySet()
        val script = runCatching { NativeBridge.addressToScriptPubKey(addr) }.getOrNull()
            ?: return emptySet()
        return setOf(script.toHex().lowercase())
    }

    /**
     * One-time heal of pre-existing owned-CHANGE-address asset orphans (dead-send
     * change markers from before the going-forward source-fix). Thin delegate onto
     * [healLegacyChangeAddressOrphansImpl], wrapping the real NativeBridge JNI
     * tx-absence check as a lambda — same NativeBridge/`mockkObject` host-JVM
     * constraint documented on [pruneRemovedNativeAssetRows]. Ships log-only
     * (dryRun) first; deletes only once the operator confirms the candidate set
     * on-device (see plan Rollout).
     */
    suspend fun healLegacyChangeAddressOrphans(
        changeScriptHexes: Set<String>,
        dryRun: Boolean,
    ): LegacyHealResult =
        healLegacyChangeAddressOrphansImpl(changeScriptHexes, dryRun) { txid ->
            // Gone iff the native call SUCCEEDED and returned null. Unlike the
            // prune, this one-shot heal has NO debounce and deletes on the first
            // gone==true, so a thrown/failed native call must be treated as
            // NOT-gone (conservative — never delete on a transient JNI error).
            // The prune can safely read an exception as gone because it self-heals
            // via re-detection + a consecutive-absence debounce; the heal cannot.
            val r = runCatching { NativeBridge.getTransactionOutputsForHash(txid) }
            r.isSuccess && r.getOrNull() == null
        }

    /**
     * Testable core of [healLegacyChangeAddressOrphans]. A row is a candidate
     * iff ALL hold: native no longer has its tx ([isTxGone] true), its
     * scriptPubKey is non-empty, its hex-lowercased scriptPubKey is a member of
     * [changeScriptHexes] (lowercased), and its txid is a well-formed 64-char
     * hash. A real EXTERNAL receive can never satisfy the change-script test —
     * that's the whole safety argument for allowing a delete here at all. This
     * is the ONLY place in the asset-maintenance path allowed to delete an
     * owned row, and only on this positive conjunction — never on
     * backend-absence, never on native-absence alone.
     *
     * NOTE: this INTENTIONALLY spans ALL sources ([UtxoDao.getAllAssetUtxosNow]),
     * unlike the NATIVE-only prune ([pruneRemovedNativeAssetRowsImpl]). The Chang
     * phantoms are BACKEND-tagged (they came from the now-retired 30s backend
     * refresh), so a NATIVE-only scope would skip every phantom and heal nothing.
     * What makes deletion safe here is the CHANGE-CHAIN scope, NOT the source
     * tag: a genuine still-valid change holding has its tx PRESENT in native
     * (isTxGone == false) and therefore survives. Do NOT narrow this to NATIVE.
     *
     * CURRENT STATE: in production [changeScriptHexes] comes from
     * [buildChangeScriptHexes], which today can only supply the current
     * change-TIP script (native `getChangeAddress` ignores index/format) — so
     * in practice this yields ~0 candidates for the used/historical phantoms.
     * The candidate LOGIC and dry-run safety below are correct and stay valid
     * as-is once a real used-change-script source is wired into that helper;
     * the tests here inject the set directly, so they already exercise it.
     */
    internal suspend fun healLegacyChangeAddressOrphansImpl(
        changeScriptHexes: Set<String>,
        dryRun: Boolean,
        isTxGone: suspend (String) -> Boolean,
    ): LegacyHealResult {
        val changeLower = changeScriptHexes.map { it.lowercase() }.toSet()
        val candidates = mutableListOf<String>()
        var deleted = 0
        for (row in utxoDao.getAllAssetUtxosNow()) {
            if (row.txid.length != 64) continue
            if (row.scriptPubKey.isEmpty()) continue
            if (row.scriptPubKey.toHex().lowercase() !in changeLower) continue
            if (!isTxGone(row.txid)) continue
            candidates.add("${row.txid}:${row.vout} qty=${row.assetQuantity} asset=${row.assetId}")
            android.util.Log.i("AssetManager",
                "legacyHeal ${if (dryRun) "DRYRUN candidate" else "DELETE"}: ${LogTag.tx(row.txid)}:${row.vout} qty=${row.assetQuantity}")
            if (!dryRun) deleted += utxoDao.deleteAssetUtxo(row.txid, row.vout)
        }
        android.util.Log.i("AssetManager",
            "legacyHeal: ${candidates.size} candidates, deleted=$deleted, dryRun=$dryRun")
        return LegacyHealResult(candidates, deleted)
    }

    /**
     * Sovereign heal for the DigiAsset over-count: deletes any asset UTXO row whose
     * scriptPubKey is NOT one of the wallet's own scripts — a not-owned recipient-
     * marker output from a transfer WE sent, which [UtxoDao.getAssetBalances]
     * (spent=0 rows, NO ownership filter) wrongly counts. This is the residue of a
     * regression: the identical prune once lived in the backend-refresh path, which
     * the sovereign redesign turned OFF, so the recipient phantoms it cleared now
     * accumulate. Re-homes that exact check onto the standing maintenance cycle.
     *
     * Ownership is the ONLY delete authority — a not-owned output can never be a
     * real holding of ours, so deleting it is safe regardless of sync state (the
     * owned-script set comes from the seed via [buildOwnedScriptHexes], not the
     * chain scan). OWNED rows are NEVER deleted here: a dropped NATIVE tx is the
     * debounced, NATIVE-scoped job of [pruneRemovedNativeAssetRows]; a backend-
     * reconciled holding that native never scans has a PERSISTENT
     * `outpointSpentState == -1` and is a REAL holding that MUST survive.
     *
     * (An earlier owned + `state==-1` "Rule B" was cut after adversarial review:
     * -1 is the steady state of a legitimate below-scan-floor backend holding —
     * indistinguishable from a dead phantom — and reported sync progress is
     * header-honest, not cfilter-scan-honest, so nothing here can safely gate the
     * deletion of an owned row on native tx-absence. Deleting them destroyed funds.)
     *
     * SAFETY: empty owned-script set (wallet not loaded) → skip entirely. [dryRun]
     * logs candidates without deleting. [spentState] is logged for diagnostics only.
     */
    suspend fun pruneUnownedAssetRows(dryRun: Boolean): LegacyHealResult =
        pruneUnownedAssetRowsImpl(buildOwnedScriptHexes(), dryRun) { txid, vout ->
            runCatching { NativeBridge.outpointSpentState(txid, vout) }.getOrDefault(-99)
        }

    /**
     * Testable core of [pruneUnownedAssetRows]. Same host-JVM/NativeBridge
     * constraint as [healLegacyChangeAddressOrphansImpl]: the owned-script set and
     * the native spent-state probe arrive as plain parameters so the logic can be
     * driven without loading `core-lib`. [spentState] (0 SPENT / 1 HELD / -1
     * UNDETECTED) is logged for diagnostics only — it never gates a delete.
     */
    internal suspend fun pruneUnownedAssetRowsImpl(
        ownedScriptHexes: Set<String>,
        dryRun: Boolean,
        spentState: suspend (String, Int) -> Int,
    ): LegacyHealResult {
        val owned = ownedScriptHexes.map { it.lowercase() }.toSet()
        if (owned.isEmpty()) {
            android.util.Log.i("AssetManager", "pruneUnowned: owned-script set empty — skipping (safety)")
            return LegacyHealResult(emptyList(), 0)
        }
        val candidates = mutableListOf<String>()
        var deleted = 0
        for (row in utxoDao.getAllAssetUtxosNow()) {
            val scriptHex = row.scriptPubKey.toHex().lowercase()
            val isOwned = scriptHex.isNotEmpty() && scriptHex in owned
            val state = spentState(row.txid, row.vout)  // diagnostic only — NEVER gates the delete
            android.util.Log.i("AssetManager",
                "assetRow ${LogTag.tx(row.txid)}:${row.vout} asset=${row.assetId} qty=${row.assetQuantity} " +
                    "spent=${row.spent} owned=$isOwned nativeSpentState=$state")
            // ONLY not-owned rows are phantoms we delete. Owned rows — including
            // dead-tx (state -1) and spent (state 0) — are left to the NATIVE-scoped
            // debounced prune / reconcile; an owned row is never destroyed on native
            // tx-absence here (that would delete real below-floor backend holdings).
            if (isOwned || scriptHex.isEmpty()) continue
            candidates.add("${row.txid}:${row.vout} qty=${row.assetQuantity} asset=${row.assetId}")
            android.util.Log.i("AssetManager",
                "pruneUnowned ${if (dryRun) "DRYRUN candidate" else "DELETE"}: " +
                    "${LogTag.tx(row.txid)}:${row.vout} qty=${row.assetQuantity} asset=${row.assetId}")
            if (!dryRun) deleted += utxoDao.deleteAssetUtxo(row.txid, row.vout)
        }
        android.util.Log.i("AssetManager",
            "pruneUnowned: ${candidates.size} candidates, deleted=$deleted, dryRun=$dryRun")
        return LegacyHealResult(candidates, deleted)
    }

    private companion object {
        /** The send would pay more than the fee on the confirmation (B231). */
        const val FEE_ABOVE_APPROVED =
            "The network fee is now higher than the one you approved. Review the send again."

        /** Consecutive prune passes native must positively lack a NATIVE
         *  row's tx before it's deleted (see [pruneRemovedNativeAssetRowsImpl]). */
        const val ABSENCE_DEBOUNCE_THRESHOLD = 2

        /** How long the cached owned-script set (see [ownedScriptHexesCached]) may be
         *  reused before a native rebuild. Long enough to spare the per-emission
         *  O(all-addresses) enumeration + BRWallet-lock contention during sync churn;
         *  short enough that a freshly-derived receive address surfaces promptly. */
        const val OWNED_SCRIPTS_TTL_MS = 30_000L

        /** Listings one pre-spend pass may take before it gives up on the transaction set
         *  settling. Each listing after the first exists only because something arrived during
         *  the round before it, so two or three is the most a real wallet shows. */
        const val MAX_PRE_SPEND_LISTINGS = 8

        /** How often an output still waiting for the indexer is asked about again. An unconfirmed
         *  output is not reported until it confirms, and a behind indexer catches up. */
        const val RECEIPT_RECHECK_MS = 60_000L

        /** How often a transfer whose named assets lack on-chain facts is walked again. A deep
         *  chain resumes from its frontier on each attempt, so this also paces how fast it resolves. */
        const val FACTS_WALK_RETRY_MS = 2 * 60_000L
    }
}

/**
 * Result of a successful native DigiAsset detection pass. Returned by
 * [AssetManager.processIncomingAssetTx] so the caller (SyncService) can
 * label the matching [TransactionEntity] with the same placeholder
 * asset-id that was stamped on the UTXO rows.
 */
data class IncomingAssetInfo(
    val header: DecodedAssetHeader,
    /** Placeholder until M1.2 / M3 replace with real derived id. */
    val assetId: String,
)

/**
 * Result of [AssetManager.healLegacyChangeAddressOrphans]. [candidates] is a
 * human-readable `"txid:vout qty=.. asset=.."` line per row matching the
 * change-address-scoped orphan rule, logged regardless of [dryRun]. [deleted]
 * is the actual delete count — always 0 on a dry-run pass.
 */
data class LegacyHealResult(val candidates: List<String>, val deleted: Int)

/**
 * Pure decision for the native asset spent-reconcile: map the native
 * [NativeBridge.outpointSpentState] tri-state to a new spent flag, or null to
 * LEAVE THE ROW UNCHANGED.
 *   - 0 SPENT       -> true
 *   - 1 HELD        -> false
 *   - -1 UNDETECTED -> null (funding tx not yet detected mid-sync; marking it
 *                     spent would hide a real holding the backend surfaced early)
 */
internal fun decideAssetSpent(state: Int): Boolean? = when (state) {
    0 -> true
    1 -> false
    else -> null
}

/**
 * The startup replay's answer for a zero-quantity row when the bridge returned no outputs for the
 * row's transaction. See [AssetManager.replayAssetOutpointExclusions].
 *
 * `false` — leave the row alone — only on a POSITIVE statement that native holds no such
 * transaction: the wallet is loaded, the txid is 64 hex characters, and the bridge replied without
 * throwing. There is then nothing to hold out yet: native cannot select an output of a transaction
 * it does not have. When the transaction arrives, the next detection sweep registers every owned
 * output an instruction targets — the same path, and the same timing, as any fresh receive.
 * Holding the row out anyway would keep what may be ordinary DGB change out of the balance until
 * the next start, because an outpoint registered ahead of its transaction has no path back.
 *
 * The two bridge reads behind this answer ("no outputs", then "wallet loaded") are separate calls.
 * If the native wallet is torn down and rebuilt between them, a row can be given `false` for a
 * transaction the rebuilt wallet does hold; the next detection sweep then registers it. Closing
 * that gap needs one bridge call that reports held / absent / no wallet from a single read.
 *
 * Every other reason for "no outputs" — wallet not loaded, a malformed txid, a bridge call that
 * threw — is not a statement about the transaction at all. Those stay `null`, no answer, and the
 * replay holds such a row out.
 */
internal fun replayAnswerForAbsentTransaction(
    walletLoaded: Boolean,
    txidWellFormed: Boolean,
    bridgeAnsweredCleanly: Boolean,
): Boolean? = if (walletLoaded && txidWellFormed && bridgeAnsweredCleanly) false else null
