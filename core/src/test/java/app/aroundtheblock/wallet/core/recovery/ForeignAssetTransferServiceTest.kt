package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.asset.DigiAssetEncoder
import app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS
import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import kotlinx.coroutines.runBlocking
import app.aroundtheblock.wallet.core.send.SendOrder.Outcome as ReviewOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Driving the asset move: which asset got which money, and what is reported when one fails.
 *
 * The native touchpoints — parsing, signing, broadcasting — are injected, so what is under test
 * here is the orchestration, which is where the interesting failures live. A transfer that
 * fails to sign, fails to broadcast, or cannot be mapped to a signing key must all come back as
 * a NAMED asset that did not move. An asset that quietly disappears from the report reads to
 * the user as one that moved.
 */
class ForeignAssetTransferServiceTest {
    private val unsure = UnsureSends()

    private val dest = "dgb1qgapugthjpsqnh80jn7un0f34u2qusl8y7gg76f"
    private val assetAddr = "DAsset1111111111111111111111111111"
    private val feeAddr = "DFee2222222222222222222222222222222"
    private val script = "76a914aabbccddeeff00112233445566778899aabbccdd88ac"

    /** A transfer marker moving 10 units to vout 0 — what the parent tx looked like. */
    private val parentOutputs = listOf(
        ForeignAssetQuantity.Output(0, DA_MARKER_SATS, ByteArray(25) { 0x11 }),
        ForeignAssetQuantity.Output(
            1, 0L,
            DigiAssetEncoder.encodeTransferScript(
                version = 3,
                instructions = listOf(
                    DigiAssetEncoder.TransferInstruction(
                        skip = false, range = false, percent = false, outputIndex = 0, amount = 10L,
                    ),
                ),
            ),
        ),
    )

    /** Every UTXO made here gets a parent that states exactly what was reported for it. */
    private val book = TxBook()

    private fun utxo(txid: String, addr: String, sats: Long, vout: Int = 0) = UtxoEntry(
        txid = txid, vout = vout, amountSatoshi = sats, address = addr,
        blockHeight = 24_000_000L, scriptPubKeyHex = script,
    ).also { book.honest(it) }

    private val assetUtxo = utxo("a55e7", assetAddr, DA_MARKER_SATS)
    private val feeUtxo = utxo("feeee", feeAddr, 300_000L)

    private fun profileResult(
        utxos: List<UtxoEntry> = listOf(assetUtxo, feeUtxo),
        derived: List<DerivedAddress> = listOf(
            DerivedAddress(assetAddr, chain = 0, index = 4),
            DerivedAddress(feeAddr, chain = 1, index = 2),
        ),
    ) = RecoveryScanService.ProfileResult(
        profile = DerivationProfile(
            label = "BIP44", description = "legacy",
            hmacKey = DerivationProfile.HMAC_STANDARD,
            prefixPath = intArrayOf(44, 20, 0), addressFormat = 1, isNative = false,
        ),
        addresses = derived.map { it.address },
        derivedAddresses = derived,
        utxos = utxos,
        rawTxs = book.rawTxs(utxos),
        reachableBackend = true,
    )

    /** Only the asset UTXO's parent carries a marker; the fee UTXO's parent is plain. */
    private fun classifier(
        ruleState: app.aroundtheblock.wallet.core.asset.rules.TransferRuleState =
            app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE,
    ) = ForeignUtxoAssetClassifier(
        fetchRawTx = { txid -> if (txid == "a55e7") byteArrayOf(1) else byteArrayOf(2) },
        isAssetTx = { it.contentEquals(byteArrayOf(1)) },
        rawOutputScripts = { emptyList() }, txidOf = { null },  // the fake bytes carry no DigiDollar OP_RETURN
        resolveRuleState = { ruleState },
    )

    /** Everything handed to OutgoingTxStore, so the self-transfer flag can be asserted. */
    data class Recorded(
        val txid: String, val sentSats: Long, val feeSats: Long,
        val toAddress: String, val isSelfTransfer: Boolean,
    )

    private val recorded = mutableListOf<Recorded>()

    private fun service(
        sign: (ForeignAssetTransferPlan.Plan, ByteArray, DerivationProfile, Long) -> String? =
            { _, _, _, _ -> "00ff" },
        broadcast: (ByteArray) -> String? = { "txid-moved" },
        outcome: ((ByteArray) -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome)? = null,
        parse: (ByteArray) -> List<ForeignAssetQuantity.Output>? = { parentOutputs },
        assetClassifier: ForeignUtxoAssetClassifier = classifier(),
        stackOf: (suspend (String, Int) -> app.aroundtheblock.wallet.core.asset.send.StackLookup)? = { txid, _ ->
            if (txid == "a55e7") app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(listOf(app.aroundtheblock.wallet.core.asset.send.StackEntry("La-test", 1L)))
            else app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(emptyList())
        },
        ruleStateOf: suspend (String) -> app.aroundtheblock.wallet.core.asset.rules.TransferRuleState =
            { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
        session: UnsureSends = unsure,
    ) = ForeignAssetTransferService(
        assetClassifier = assetClassifier,
        stackOf = stackOf,
        ruleStateOf = ruleStateOf,
        parents = book.binding,
        parseOutputs = parse,
        sign = sign,
        broadcast = outcome ?: { relay(broadcast(it)) },
        // android.util.Log is an unmocked stub on the JVM and throws when called.
        log = { _, _ -> },
        recordOutgoing = { t, s, f, to, self -> recorded += Recorded(t, s, f, to, self) },
        unsure = session,
    )

    private fun run(svc: ForeignAssetTransferService, results: List<RecoveryScanService.ProfileResult>, destIsSelf: Boolean = true) =
        runBlocking { svc.moveAssets(ByteArray(64) { 7 }, results, dest, destIsSelf) }

    // ---- many coins, and a step that throws (KOMODO-PHRASE) -------------------------------------

    /** A wallet can hold thousands of coins; each fee coin asked about is a request of its own. */
    @Test fun `only the largest forty fee coins are asked about`() {
        val asset = profileResult().utxos.first { it.txid == "a55e7" }
        val fee = profileResult().utxos.first { it.txid != "a55e7" }
        val many = (0 until 1600).map { fee.copy(txid = "%064x".format(it + 1), amountSatoshi = 200_000L + it) }
        book.honest(*many.toTypedArray())
        val asked = mutableListOf<String>()
        val r = run(service(stackOf = { txid, _ ->
            asked += txid
            if (txid == "a55e7") app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(listOf(app.aroundtheblock.wallet.core.asset.send.StackEntry("La-test", 1L)))
            else app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(emptyList())
        }), listOf(profileResult(utxos = listOf(asset) + many)))
        assertTrue("$r", r.moves.single().moved)
        val feeAsked = asked.filter { it != "a55e7" }
        assertEquals(ForeignAssetTransferService.FEE_COINS_CHECKED, feeAsked.size)
        assertEquals(many.sortedByDescending { it.amountSatoshi }.take(40).map { it.txid }.toSet(), feeAsked.toSet())
    }

    @Test fun `a throw in the send is that asset's outcome, not the end of the recovery`() {
        val m = run(service(broadcast = { error("sending") }), listOf(profileResult())).moves.single()
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON, m.failureReason)
        assertTrue("its coins must stay out of the sweep", m.spentInputs.isNotEmpty())
        assertEquals("and out of the next scan", m.spentInputs.toSet(), unsure.outpoints())
        assertTrue("the next run plans nothing with them", run(service(), listOf(profileResult())).moves.isEmpty())
        val fresh = UnsureSends().also { u ->
            runCatching { u.sending(listOf("x:0"), walletHolds = true) { error("sending") } }
        }
        assertEquals(setOf("x:0"), fresh.outpoints())
        val s = run(service(sign = { _, _, _, _ -> error("signing") }, session = UnsureSends()), listOf(profileResult())).moves.single()
        assertEquals(LegacySweepService.NOT_BUILT_REASON, s.failureReason)
    }

    // ---- the happy path -----------------------------------------------------------------------

    @Test fun `an asset is moved and its txid reported`() {
        val r = run(service(), listOf(profileResult()))
        val move = r.moves.single()
        assertEquals("a55e7:0", move.outpoint)
        assertEquals(10L, move.units)
        assertEquals("txid-moved", move.txid)
        assertTrue(move.moved)
        assertTrue(r.allMoved)
    }

    // ── What the indexer says the outputs hold ─────────────────────────────────────────────

    private fun stack(vararg e: Pair<String, Long>) =
        app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(e.map { app.aroundtheblock.wallet.core.asset.send.StackEntry(it.first, it.second) })

    /** No source, or no answer: nothing moves, and the asset is named with the reason. */
    @Test fun `an asset whose holding cannot be checked stays where it is`() {
        val sources: List<(suspend (String, Int) -> app.aroundtheblock.wallet.core.asset.send.StackLookup)?> =
            listOf(null, { _, _ -> app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable })
        for (source in sources) {
            var signed = false
            val r = run(service(stackOf = source, sign = { _, _, _, _ -> signed = true; "00ff" }), listOf(profileResult()))
            val move = r.moves.single()
            assertEquals(MoveRefusal.HOLDING_UNVERIFIED, move.refusal)
            assertFalse(move.moved)
            assertFalse(signed)
        }
    }

    /** An output holding two assets, or none, or reported spent, is not moved. */
    @Test fun `an output that does not hold exactly one asset stays where it is`() {
        for (l in listOf(
            stack("La-test" to 1L, "Ua-other" to 2L),
            stack(),
            app.aroundtheblock.wallet.core.asset.send.StackLookup.NotUnspent,
        )) {
            val r = run(service(stackOf = { txid, _ -> if (txid == "a55e7") l else stack() }), listOf(profileResult()))
            assertEquals(MoveRefusal.HOLDING_MISMATCH, r.moves.single().refusal)
        }
    }

    /** The rule gate runs on the asset the indexer says is there, not on the classifier's guess:
     *  the classifier says rule-free, the output actually holds a rule-bound asset. */
    @Test fun `the rule gate judges the asset that is actually on the output`() {
        val r = run(
            service(
                stackOf = { txid, _ -> if (txid == "a55e7") stack("Ua-bound" to 10L) else stack() },
                ruleStateOf = { id ->
                    if (id == "Ua-bound") app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.RULE_BOUND
                    else app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE
                },
            ),
            listOf(profileResult()),
        )
        assertEquals(MoveRefusal.RULE_BOUND, r.moves.single().refusal)
    }

    /** A fee coin holding an asset is not used to pay for a move; one the indexer cannot answer
     *  for stops every move on the profile. */
    @Test fun `fee coins must hold no asset`() {
        var seen: ForeignAssetTransferPlan.Plan? = null
        val held = run(
            service(
                stackOf = { txid, _ -> if (txid == "a55e7") stack("La-test" to 10L) else stack("Ua-other" to 1L) },
                sign = { p, _, _, _ -> seen = p; "00ff" },
            ),
            listOf(profileResult()),
        )
        assertTrue("no plan spends the asset-holding fee coin", seen == null || seen!!.inputs.none { it.txid == "feeee" })
        assertFalse(held.moves.single().moved)

        val unanswered = run(
            service(stackOf = { txid, _ ->
                if (txid == "a55e7") stack("La-test" to 10L) else app.aroundtheblock.wallet.core.asset.send.StackLookup.Unavailable
            }),
            listOf(profileResult()),
        )
        assertEquals(MoveRefusal.HOLDING_UNVERIFIED, unanswered.moves.single().refusal)
    }

    /** Answers that vouch for nothing: the index cannot say yet (syncing, or the output is newer
     *  than its tip), or it refused the request. None is "holds no asset", none is "spent". */
    private val notVouched: List<app.aroundtheblock.wallet.core.asset.send.StackLookup> = listOf(
        app.aroundtheblock.wallet.core.asset.send.StackLookup.NotYet(indexSyncing = true, blocksBehind = 5_000),
        app.aroundtheblock.wallet.core.asset.send.StackLookup.NotYet(indexSyncing = true, blocksBehind = 0, confirmations = 0),
        app.aroundtheblock.wallet.core.asset.send.StackLookup.NotYet(indexSyncing = false, confirmations = 1),
        app.aroundtheblock.wallet.core.asset.send.StackLookup.Refused,
    )

    /** A coin the index cannot vouch for could carry an asset: spent as fee, its units would be
     *  destroyed or delivered from the wrong address. So it pays for nothing, and it is not
     *  skipped like a spent coin either: every move on the profile stops, unverified. */
    @Test fun `a fee coin the index cannot say about yet, or refuses, stops the move`() {
        for (answer in notVouched) {
            var signed = 0
            var broadcasts = 0
            val r = run(
                service(
                    stackOf = { txid, _ -> if (txid == "a55e7") stack("La-test" to 10L) else answer },
                    sign = { _, _, _, _ -> signed++; "00ff" },
                    broadcast = { broadcasts++; "txid-moved" },
                ),
                listOf(profileResult()),
            )
            val move = r.moves.single()
            assertEquals("$answer", MoveRefusal.HOLDING_UNVERIFIED, move.refusal)
            assertFalse("$answer", move.moved)
            assertNull("$answer", move.txid)
            assertEquals("$answer: nothing signed", 0, signed)
            assertEquals("$answer: nothing broadcast", 0, broadcasts)
            assertTrue("$answer: nothing recorded as sent", recorded.isEmpty())
        }
    }

    /** The same answers about the asset's own output: unverified, which is asked again later, and
     *  not a mismatch, which says the output holds something else. */
    @Test fun `a holding the index cannot say about yet, or refuses, is unverified, not a mismatch`() {
        for (answer in notVouched) {
            var signed = 0
            var broadcasts = 0
            val r = run(
                service(
                    stackOf = { txid, _ -> if (txid == "a55e7") answer else stack() },
                    sign = { _, _, _, _ -> signed++; "00ff" },
                    broadcast = { broadcasts++; "txid-moved" },
                ),
                listOf(profileResult()),
            )
            val move = r.moves.single()
            assertEquals("$answer", MoveRefusal.HOLDING_UNVERIFIED, move.refusal)
            assertFalse("$answer", move.moved)
            assertEquals("$answer: nothing signed", 0, signed)
            assertEquals("$answer: nothing broadcast", 0, broadcasts)
        }
    }

    /** The asset input must be spent, and every output must belong to the destination. */
    @Test fun `the signed plan spends the asset and pays everything to the destination`() {
        var seen: ForeignAssetTransferPlan.Plan? = null
        run(service(sign = { p, _, _, _ -> seen = p; "00ff" }), listOf(profileResult()))

        val plan = seen!!
        assertEquals("a55e7", plan.inputs.first().txid)
        assertTrue("the reserved fee UTXO paid for it", plan.inputs.any { it.txid == "feeee" })
        assertTrue(plan.outputs.filter { it.address.isNotEmpty() }.all { it.address == dest })
        assertEquals(dest, plan.outputs.last().address)
    }

    /** The signing key position comes from DerivedAddress, not from a list index. */
    @Test fun `each input carries its own derivation position`() {
        var seen: ForeignAssetTransferPlan.Plan? = null
        run(service(sign = { p, _, _, _ -> seen = p; "00ff" }), listOf(profileResult()))

        val asset = seen!!.inputs.first { it.txid == "a55e7" }
        assertEquals(0, asset.chain)
        assertEquals(4, asset.index)
        val fee = seen!!.inputs.first { it.txid == "feeee" }
        assertEquals(1, fee.chain)
        assertEquals(2, fee.index)
    }

    // ---- the failures, each of which must NAME the asset ---------------------------------------

    @Test fun `a native signing refusal is reported against the asset`() {
        val r = run(service(sign = { _, _, _, _ -> null }), listOf(profileResult()))
        val move = r.moves.single()
        assertNull(move.txid)
        assertFalse(move.moved)
        assertTrue(move.failureReason!!.contains("sign"))
    }

    /** PR 343 review 10: a gate refusal and a take-back keep their own reasons; neither is a peer problem. */
    @Test fun `a gate refusal or a take-back is not reported as a broadcast failure`() {
        val gate = run(service(outcome = { ReviewOrder.GateRefused }), listOf(profileResult())).moves.single()
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.SEND_GATE_REASON, gate.failureReason)
        val unsure = run(service(outcome = { ReviewOrder.TakenBack("t", durable = false, marked = false) }),
            listOf(profileResult())).moves.single()
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON, unsure.failureReason)
        val back = run(service(outcome = { ReviewOrder.TakenBack("t", durable = true) }, session = UnsureSends()), listOf(profileResult())).moves.single()
        assertFalse(back.failureReason!!.contains("roadcast"))
        for (m in listOf(gate, unsure, back)) assertFalse(m.moved)
    }

    @Test fun `a broadcast failure is reported against the asset`() {
        val r = run(service(broadcast = { null }), listOf(profileResult()))
        assertFalse(r.moves.single().moved)
        assertTrue(r.moves.single().failureReason!!.contains("roadcast"))
    }

    @Test fun `malformed signed hex is reported, not broadcast`() {
        var broadcasts = 0
        val r = run(
            service(sign = { _, _, _, _ -> "not-hex" }, broadcast = { broadcasts++; "x" }),
            listOf(profileResult()),
        )
        assertEquals("nothing was broadcast", 0, broadcasts)
        assertFalse(r.moves.single().moved)
    }

    /**
     * An asset whose address is missing from the derivation list cannot be signed for. Dropping
     * it from the report would show the user a clean run that left an asset behind.
     */
    @Test fun `an asset with no signing key is reported, not silently dropped`() {
        val r = run(
            service(),
            listOf(profileResult(derived = listOf(DerivedAddress(feeAddr, chain = 1, index = 2)))),
        )
        assertEquals("the asset is still accounted for", 1, r.moves.size)
        assertEquals("a55e7:0", r.moves.single().outpoint)
        assertFalse(r.moves.single().moved)
    }

    /**
     * A classifier-confirmed asset whose exact quantity we could not read (parent tx unparseable)
     * is no longer refused — it is moved via the remainder rule, with the units reported as the
     * honest 0 (unknown). The whole layout still pays the destination, so every unit lands with
     * the user (DGB-1007 fix).
     */
    @Test fun `an asset with an unreadable quantity is moved via the remainder rule`() {
        var seen: ForeignAssetTransferPlan.Plan? = null
        val r = run(
            service(parse = { null }, sign = { p, _, _, _ -> seen = p; "00ff" }),
            listOf(profileResult()),
        )
        val move = r.moves.single()
        assertTrue("the asset was moved, not refused", move.moved)
        assertEquals("units are honestly reported as unknown (0)", 0L, move.units)
        // The signed plan encodes a minimal 1-unit instruction; the remainder rides to the last
        // output, which is the destination.
        val opReturn = seen!!.outputs[1].scriptHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val inst = app.aroundtheblock.wallet.core.asset.DigiAssetDecoder().decode(opReturn)!!.transferInstructions.single()
        assertEquals(1L, inst.amount)
        assertEquals(dest, seen!!.outputs.last().address)
    }

    /**
     * The real DGB-1007 shape: the held asset sits on a transfer's IMPLICIT-REMAINDER output. The
     * parent's only instruction pays a DIFFERENT output, so [ForeignAssetQuantity] reads 0 units
     * on the held vout — yet the asset is real and must move. Before the fix this outpoint was
     * stranded; now it moves.
     */
    @Test fun `an asset held on a remainder output is moved, not stranded`() {
        // Held UTXO is vout 0; the parent's single instruction assigns to vout 1, so vout 0 reads 0.
        val remainderShaped = listOf(
            ForeignAssetQuantity.Output(0, DA_MARKER_SATS, ByteArray(25) { 0x11 }),
            ForeignAssetQuantity.Output(
                1, 0L,
                DigiAssetEncoder.encodeTransferScript(
                    version = 3,
                    instructions = listOf(
                        DigiAssetEncoder.TransferInstruction(
                            skip = false, range = false, percent = false, outputIndex = 1, amount = 7L,
                        ),
                    ),
                ),
            ),
        )
        val r = run(service(parse = { remainderShaped }), listOf(profileResult()))
        val move = r.moves.single()
        assertTrue("a remainder-held asset must move, not strand", move.moved)
        assertEquals(0L, move.units)
    }

    @Test fun `a profile with no assets produces no moves`() {
        val plainOnly = profileResult(
            utxos = listOf(feeUtxo),
            derived = listOf(DerivedAddress(feeAddr, chain = 1, index = 2)),
        )
        val r = run(service(), listOf(plainOnly))
        assertTrue(r.moves.isEmpty())
        assertFalse("an empty batch moved nothing, so it is not 'all moved'", r.allMoved)
    }

    /**
     * The move must be recorded as a SELF transfer.
     *
     * Observed on mainnet 2026-08-28: the asset arrived and the balance went 90 -> 91, and the
     * activity list showed it as "Sent". The destination is this wallet's own receive address, so
     * the C core categorizes the transaction as a receive; recording it as an ordinary outgoing
     * send makes the list override that categorization and show a balance-INCREASING transaction
     * as money leaving. The swept DGB rendered correctly in the same run because
     * LegacySweepService passes the flag and this did not.
     *
     * (The list's amount is now the core's row, BRTxRows.h, whatever the record says; the record
     * still tells the truth about the move.)
     */
    @Test fun `the move is recorded as a self transfer, not an outgoing send`() {
        run(service(), listOf(profileResult()))

        val rec = recorded.single()
        assertEquals("txid-moved", rec.txid)
        assertEquals(dest, rec.toAddress)
        assertTrue(
            "recorded as an external send — the activity list will render this " +
                "balance-increasing asset move as \"Sent\"",
            rec.isSelfTransfer,
        )
    }

    /** An address outside this wallet: the wallet never holds the move, so the session remembers what it spent, a
     *  second run plans nothing with it, and the record does not claim the coins came home. */
    @Test fun `what an outside move spent is left alone, and it is not recorded as a self transfer`() {
        val m = run(service(), listOf(profileResult()), destIsSelf = false).moves.single()
        assertTrue(m.moved)
        assertEquals(setOf("a55e7:0", "feeee:0"), unsure.outpoints())
        assertFalse(recorded.single().isSelfTransfer)
        assertTrue("a second run offered the same coins", run(service(), listOf(profileResult()), destIsSelf = false).moves.isEmpty())
    }

    @Test fun `what an own move spent is the wallet's to say`() {
        assertTrue(run(service(), listOf(profileResult())).moves.single().moved)
        assertTrue(unsure.outpoints().isEmpty())
    }

    /** The record of production, with a store: settled only when it certainly is not one of this wallet's sends. */
    @Test fun `an outside move's record is settled as an outside sweep's is`() {
        fun settled(destIsSelf: Boolean, held: Long): Boolean {
            val store = io.mockk.mockk<app.aroundtheblock.wallet.core.OutgoingTxStore>(relaxed = true)
            val svc = ForeignAssetTransferService(
                assetClassifier = classifier(), outgoingTxStore = store, walletTxPersister = io.mockk.mockk(relaxed = true),
                parents = book.binding, parseOutputs = { parentOutputs }, sign = { _, _, _, _ -> "00ff" },
                broadcast = { relay("txid-moved") }, log = { _, _ -> },
                stackOf = { txid, _ -> if (txid == "a55e7") stack("La-test" to 1L) else stack() },
                ruleStateOf = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
                unsure = UnsureSends(), held = { held },
            )
            assertTrue(run(svc, listOf(profileResult()), destIsSelf).moves.single().moved)
            io.mockk.verify(exactly = 1) { store.record(txid = "txid-moved", sentSats = any(), feeSats = any(), toAddress = dest, isSelfTransfer = destIsSelf, isAsset = true, settled = any()) }
            io.mockk.verify(exactly = 0) { store.markSettled(any()) }   // one commit, not two
            return runCatching { io.mockk.verify { store.record(any(), any(), any(), any(), any(), any(), any(), settled = true) } }.isSuccess
        }
        val notHeld = app.aroundtheblock.wallet.core.send.HeldTx.NOT_HELD
        assertTrue(settled(destIsSelf = false, held = notHeld))
        assertFalse("not known is not absent", settled(destIsSelf = false, held = app.aroundtheblock.wallet.core.send.HeldTx.UNKNOWN))
        assertFalse(settled(destIsSelf = true, held = notHeld))
    }

    // ---- the fan-out: more assets than spendable outputs ---------------------------------------

    /**
     * Three assets, one plain output. Each asset moves in its own transaction and two transactions
     * cannot spend the same UTXO, so without a fan-out exactly one asset moves and the other two
     * are stranded with no DGB behind them — needing a deposit into a wallet the user is leaving.
     *
     * The service must split the output FIRST and move nothing this round, because the split has
     * to confirm before its outputs can be spent.
     */
    @Test fun `more assets than outputs fans out instead of moving one and stranding the rest`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 5_000_000L)
        val svc = ForeignAssetTransferService(
            assetClassifier = ForeignUtxoAssetClassifier(
                fetchRawTx = { txid -> if (txid.startsWith("asset")) byteArrayOf(1) else byteArrayOf(2) },
                isAssetTx = { it.contentEquals(byteArrayOf(1)) },
                rawOutputScripts = { emptyList() }, txidOf = { null },  // the fake bytes carry no DigiDollar OP_RETURN
                // These assets MOVE. The classifier's default rule state is UNKNOWN, which the
                // gate refuses — and a fan-out for assets that are all going to be refused is
                // exactly the waste the movable-only count removes, so leaving it defaulted
                // would make this test assert the opposite of what it is named for.
                resolveRuleState = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
            ),
            stackOf = { txid, _ ->
                if (txid.startsWith("asset")) app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(listOf(app.aroundtheblock.wallet.core.asset.send.StackEntry("La-test", 1L)))
                else app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(emptyList())
            },
            ruleStateOf = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
            parents = book.binding,
            parseOutputs = { parentOutputs },
            sign = { _, _, _, _ -> "00ff" },
            broadcast = { relay("fanout-txid") },
            log = { _, _ -> },
            recordOutgoing = { _, _, _, _, _ -> },
            unsure = unsure,
        )
        val r = runBlocking {
            svc.moveAssets(ByteArray(64) { 7 }, listOf(profileResult(utxos = assets + plain)), dest, destIsSelf = true)
        }

        val fan = r.fanOut as? ForeignAssetTransferService.FanOut.Broadcast
        assertTrue("expected a fan-out, got ${r.fanOut}", fan != null)
        assertEquals("one fee output per asset", 3, fan!!.feeOutputCount)
        assertTrue("nothing moves until the split confirms", r.moves.isEmpty())
    }

    /** With an output per asset already, no fan-out — splitting would cost a fee and gain nothing. */
    @Test fun `enough outputs already means no fan-out`() {
        val r = run(service(), listOf(profileResult()))
        assertEquals(ForeignAssetTransferService.FanOut.NotNeeded, r.fanOut)
    }

    /**
     * A wallet too poor to fund the split must be told BEFORE anything is broadcast. Discovering
     * it after two assets have moved and the money has run out is the worst version.
     */
    @Test fun `too little DGB to split is refused with its figure, and nothing is broadcast`() {
        var broadcasts = 0
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 20_000L)
        val svc = ForeignAssetTransferService(
            assetClassifier = ForeignUtxoAssetClassifier(
                fetchRawTx = { txid -> if (txid.startsWith("asset")) byteArrayOf(1) else byteArrayOf(2) },
                isAssetTx = { it.contentEquals(byteArrayOf(1)) },
                rawOutputScripts = { emptyList() }, txidOf = { null },  // the fake bytes carry no DigiDollar OP_RETURN
                // These assets MOVE. The classifier's default rule state is UNKNOWN, which the
                // gate refuses — and a fan-out for assets that are all going to be refused is
                // exactly the waste the movable-only count removes, so leaving it defaulted
                // would make this test assert the opposite of what it is named for.
                resolveRuleState = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
            ),
            stackOf = { txid, _ ->
                if (txid.startsWith("asset")) app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(listOf(app.aroundtheblock.wallet.core.asset.send.StackEntry("La-test", 1L)))
                else app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(emptyList())
            },
            ruleStateOf = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
            parents = book.binding,
            parseOutputs = { parentOutputs },
            sign = { _, _, _, _ -> "00ff" },
            broadcast = { broadcasts++; relay("x") },
            log = { _, _ -> },
            recordOutgoing = { _, _, _, _, _ -> },
            unsure = unsure,
        )
        val r = runBlocking {
            svc.moveAssets(ByteArray(64) { 7 }, listOf(profileResult(utxos = assets + plain)), dest, destIsSelf = true)
        }
        val no = r.fanOut as? ForeignAssetTransferService.FanOut.Refused
        assertTrue("expected a refusal, got ${r.fanOut}", no != null)
        assertTrue("the shortfall must be stated", no!!.shortfallSat > 0)
        assertEquals("nothing may be broadcast", 0, broadcasts)
    }

    // ---- where the split pays ------------------------------------------------------------------

    /** A plain row at an address this seed did not derive. The lookup's answer names it; the
     *  wallet never derived it, so nothing the wallet signs may pay it. */
    private val otherAddr = "DOther333333333333333333333333333"

    private fun fanOutService(
        signed: MutableList<ForeignAssetTransferPlan.Plan>,
        send: () -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome = { relay("fanout-txid") },
        sign: () -> String? = { "00ff" },
        gate: app.aroundtheblock.wallet.core.send.SendGate.State = app.aroundtheblock.wallet.core.send.SendGate.State.Open,
    ) = ForeignAssetTransferService(
        assetClassifier = ForeignUtxoAssetClassifier(
            fetchRawTx = { txid -> if (txid.startsWith("asset")) byteArrayOf(1) else byteArrayOf(2) },
            isAssetTx = { it.contentEquals(byteArrayOf(1)) },
            rawOutputScripts = { emptyList() }, txidOf = { null },  // the fake bytes carry no DigiDollar OP_RETURN
            resolveRuleState = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
        ),
        stackOf = { txid, _ ->
            if (txid.startsWith("asset")) app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(listOf(app.aroundtheblock.wallet.core.asset.send.StackEntry("La-test", 1L)))
            else app.aroundtheblock.wallet.core.asset.send.StackLookup.Found(emptyList())
        },
        ruleStateOf = { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.NONE },
        parents = book.binding,
        parseOutputs = { parentOutputs },
        sign = { plan, _, _, _ -> signed += plan; sign() },
        gate = { gate },
        broadcast = { send() },
        log = { _, _ -> },
        recordOutgoing = { _, _, _, _, _ -> },
        unsure = unsure,
    )

    private fun derivedSet(r: RecoveryScanService.ProfileResult) = r.derivedAddresses.map { it.address }.toSet()

    /**
     * Every output of the split pays an address this seed derived, whatever order the lookup
     * lists its rows in. A row at an address the seed never derived, listed first, must not
     * become the split's destination.
     */
    @Test fun `every split output pays an address the seed derived, whatever the row order`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 5_000_000L)
        val notOurs = utxo("plainother", otherAddr, 1_000L)
        val result = profileResult(utxos = listOf(notOurs) + assets + plain)
        val signed = mutableListOf<ForeignAssetTransferPlan.Plan>()

        val r = runBlocking { fanOutService(signed).moveAssets(ByteArray(64) { 7 }, listOf(result), dest, destIsSelf = true) }

        assertTrue("expected a split, got ${r.fanOut}", r.fanOut is ForeignAssetTransferService.FanOut.Broadcast)
        assertEquals("one split signed", 1, signed.size)
        val paid = signed.single().outputs.map { it.address }
        assertTrue("split outputs $paid must all be in ${derivedSet(result)}",
            paid.isNotEmpty() && paid.all { it in derivedSet(result) })
    }

    /** The split pays the recovered wallet itself, so this wallet never holds it: the session remembers its coins. */
    @Test fun `the coins of a split that is out, or may be, are in no later step`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 5_000_000L)
        val result = profileResult(utxos = assets + plain)
        val spent = setOf("plain:${plain.vout}")

        val threw = runBlocking { fanOutService(mutableListOf(), send = { error("sending") }).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true) }
        assertEquals(ForeignAssetTransferService.FanOut.Failed(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON), threw.fanOut)
        assertEquals(spent, unsure.outpoints())

        val again = mutableListOf<ForeignAssetTransferPlan.Plan>()
        runBlocking { fanOutService(again).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true) }
        assertTrue("a second split took the same coin", again.isEmpty())
    }

    @Test fun `a split that went out is remembered, one that certainly did not is not`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val result = profileResult(utxos = assets + utxo("plain", feeAddr, 5_000_000L))
        runBlocking { fanOutService(mutableListOf(), send = { relay(null) }).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true) }
        assertTrue(unsure.outpoints().isEmpty())
        runBlocking { fanOutService(mutableListOf()).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true) }
        assertEquals(1, unsure.outpoints().size)
    }

    /** Certainly not sent is told apart from "may be out" and from a refusal by the send gate: only the first holds the sweep. */
    @Test fun `a split says when it certainly did not go out`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val result = profileResult(utxos = assets + utxo("plain", feeAddr, 5_000_000L))
        fun fan(
            gate: app.aroundtheblock.wallet.core.send.SendGate.State = app.aroundtheblock.wallet.core.send.SendGate.State.Open,
            send: () -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome = { error("handed over") },
            sign: () -> String?,
        ) = runBlocking {
            fanOutService(mutableListOf(), send, sign, gate).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true)
        }.fanOut
        val unmade = ForeignAssetTransferService.FanOut.Failed(LegacySweepService.NOT_BUILT_REASON, notSent = true)
        assertEquals(unmade, fan { null })
        assertEquals(unmade, fan { error("signing") })
        assertEquals(unmade, fan { "0g" })
        assertEquals(unmade.copy(reason = app.aroundtheblock.wallet.core.send.SendFailure.SYNC_FIRST_REASON),
            fan(gate = app.aroundtheblock.wallet.core.send.SendGate.State.HistoryIncomplete) { null })
        assertTrue(unsure.outpoints().isEmpty())
        fun after(outcome: app.aroundtheblock.wallet.core.send.SendOrder.Outcome?) =
            fan(send = { outcome ?: error("sending") }) { "00ff" } as ForeignAssetTransferService.FanOut.Failed
        assertTrue(after(ReviewOrder.NotSent).notSent)
        assertTrue(after(ReviewOrder.TakenBack("t", durable = true)).notSent)
        assertTrue("its coins are free again", unsure.outpoints().isEmpty())

        val gate = after(ReviewOrder.GateRefused)
        assertFalse(gate.notSent)
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.SEND_GATE_REASON, gate.reason)
        assertFalse(after(ReviewOrder.TakenBack("t", durable = false, marked = false)).notSent)
    }

    @Test fun `a split that may have gone out is not certainly unsent`() {
        for (outcome in listOf<app.aroundtheblock.wallet.core.send.SendOrder.Outcome?>(ReviewOrder.KeptHeld("t"), null)) {
            val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
            // A coin of its own: what an earlier round may have spent is in no later plan.
            val result = profileResult(utxos = assets + utxo("plain-$outcome", feeAddr, 5_000_000L))
            val fan = runBlocking {
                fanOutService(mutableListOf(), send = { outcome ?: error("sending") }).moveAssets(ByteArray(64), listOf(result), dest, destIsSelf = true)
            }.fanOut as ForeignAssetTransferService.FanOut.Failed
            assertFalse("$outcome", fan.notSent)
        }
    }

    /** The same holds when the only rows in front of the plain coin are ones the seed did not derive. */
    @Test fun `the split never pays an underived address even when several lead the list`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 5_000_000L)
        val notOurs = (1..2).map { utxo("plainother$it", otherAddr, 1_000L) }
        val result = profileResult(utxos = notOurs + assets + plain)
        val signed = mutableListOf<ForeignAssetTransferPlan.Plan>()

        runBlocking { fanOutService(signed).moveAssets(ByteArray(64) { 7 }, listOf(result), dest, destIsSelf = true) }

        val paid = signed.flatMap { p -> p.outputs.map { it.address } }
        assertTrue("split outputs $paid must all be in ${derivedSet(result)}", paid.all { it in derivedSet(result) })
    }

    /** Control: with the seed's own coin listed first the split pays it, before and after. */
    @Test fun `with the seed's own coin first the split pays that coin's address`() {
        val assets = (1..3).map { utxo("asset$it", assetAddr, DA_MARKER_SATS, vout = it) }
        val plain = utxo("plain", feeAddr, 5_000_000L)
        val result = profileResult(utxos = listOf(plain) + assets)
        val signed = mutableListOf<ForeignAssetTransferPlan.Plan>()

        runBlocking { fanOutService(signed).moveAssets(ByteArray(64) { 7 }, listOf(result), dest, destIsSelf = true) }

        assertEquals(setOf(feeAddr), signed.single().outputs.map { it.address }.toSet())
    }

    // ---- transfer rules ------------------------------------------------------------------------

    @Test fun `a rule-bound asset is not signed, not broadcast, and reported as refused`() {
        var signed = 0
        var broadcastCount = 0
        val svc = service(
            sign = { _, _, _, _ -> signed++; "00ff" },
            broadcast = { broadcastCount++; "txid-moved" },
            assetClassifier = classifier(app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.RULE_BOUND),
        )
        val r = run(svc, listOf(profileResult()))
        val move = r.moves.single()
        assertEquals("a55e7:0", move.outpoint)
        assertFalse(move.moved)
        assertEquals(MoveRefusal.RULE_BOUND, move.refusal)
        assertEquals(0, signed)
        assertEquals(0, broadcastCount)
        assertTrue(move.spentInputs.isEmpty())
    }

    /**
     * The fan-out exists to give every MOVABLE asset its own output, so it must count only the
     * assets that are actually going to move. Counting every asset-bearing outpoint counts ones
     * the rule gate has already refused — and a wallet whose only asset is rule-bound was then
     * told "not enough DGB to split" and shown ZERO rows, because the fan-out refusal returns
     * before the loop that records refusals. The one thing the user needed to read — WHICH asset
     * stayed behind and WHY — was exactly what went missing.
     *
     * Here the asset marker is the wallet's only output, so the fee pool is empty: the old code
     * could not afford a split it never needed.
     */
    @Test fun `a refused asset is not counted into the fan-out, so its refusal is reported`() {
        val r = run(
            service(assetClassifier = classifier(app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.RULE_BOUND)),
            listOf(profileResult(
                utxos = listOf(assetUtxo),
                derived = listOf(DerivedAddress(assetAddr, chain = 0, index = 4)),
            )),
        )
        assertEquals(
            "nothing movable, so there is nothing to split",
            ForeignAssetTransferService.FanOut.NotNeeded, r.fanOut,
        )
        val move = r.moves.single()
        assertEquals("a55e7:0", move.outpoint)
        assertEquals(MoveRefusal.RULE_BOUND, move.refusal)
        assertFalse(move.moved)
    }

    @Test fun `an asset whose rules are unknown is refused as unknown`() {
        val svc = service(assetClassifier = classifier(app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN))
        val move = run(svc, listOf(profileResult())).moves.single()
        assertFalse(move.moved)
        assertEquals(MoveRefusal.RULES_UNKNOWN, move.refusal)
    }

    @Test fun `a rule-free asset still moves`() {
        val move = run(service(), listOf(profileResult())).moves.single()
        assertTrue(move.moved)
        assertNull(move.refusal)
    }
}
