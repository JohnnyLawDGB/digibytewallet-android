package app.aroundtheblock.wallet.core.asset.send

import app.aroundtheblock.wallet.core.asset.AssetCreditRules
import app.aroundtheblock.wallet.core.asset.AssetTransferAllocator
import app.aroundtheblock.wallet.core.asset.AssetUnits
import app.aroundtheblock.wallet.core.asset.DigiAssetCarrierRule
import app.aroundtheblock.wallet.core.asset.DigiAssetDecoder
import app.aroundtheblock.wallet.core.asset.OutputCredit
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** [AssetInputCheck] and [AssetSendSelection]: an asset send spends only outputs the indexer
 *  confirms hold exactly the asset at the recorded quantity, all from one address. */
class AssetSendSelectionTest {

    private val asset = "La2ih1bm2u4dVcWGNHKesrY132xTDtKShnYQch"
    private val other = "Ua7Q1otherAssetIdForTheTests0000000000"
    private val x = byteArrayOf(1, 1)
    private val y = byteArrayOf(2, 2)

    private fun row(txid: String, qty: Long, script: ByteArray = x) = UtxoEntity(
        txid = txid, vout = 0, scriptPubKey = script, satoshis = DA_MARKER_SATS, blockHeight = 1L,
        isAsset = true, assetId = asset, assetQuantity = qty,
    )

    private fun fee(txid: String, script: ByteArray = x) = UtxoEntity(
        txid = txid, vout = 0, scriptPubKey = script, satoshis = 1_000_000L, blockHeight = 1L,
    )

    private fun found(vararg e: Pair<String, Long>) = StackLookup.Found(e.map { StackEntry(it.first, it.second) })

    /** A source that answers from [stacks] and records what it was asked. */
    private class FakeSource(val stacks: Map<String, StackLookup>) : AssetStackSource {
        val asked = mutableListOf<String>()
        override suspend fun stackOf(txid: String, vout: Int): StackLookup {
            asked += txid
            return stacks[txid] ?: StackLookup.Unavailable
        }
    }

    private fun choose(
        source: AssetStackSource?, rows: List<UtxoEntity>, qty: Long,
        fees: List<UtxoEntity> = listOf(fee("f")), parentHasData: (String, Int) -> Boolean? = { _, _ -> false },
        otherFamily: (String, Int) -> Boolean? = { _, _ -> false },
    ) = runBlocking { AssetSendSelection(source, parentHasData, otherFamily).choose(asset, rows, fees, qty, 100_000L) }

    // ── AssetInputCheck ──────────────────────────────────────────────────────────────────────

    @Test fun only_exactly_the_asset_at_the_recorded_quantity_is_verified() {
        val j = { l: StackLookup, q: Long -> AssetInputCheck.judge(l, asset, q) }
        assertEquals(AssetInputCheck.Verdict.VERIFIED, j(found(asset to 5), 5))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(asset to 5), 4))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(asset to 5, other to 1), 5))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(other to 1, asset to 5), 5))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(other to 5), 5))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(), 5))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(found(asset to 0), 0))
        assertEquals(AssetInputCheck.Verdict.MISMATCH, j(StackLookup.NotUnspent, 5))
        assertEquals(AssetInputCheck.Verdict.UNAVAILABLE, j(StackLookup.Unavailable, 5))
    }

    /** An index that cannot say yet, or that refused the request, has vouched for nothing. */
    @Test fun a_syncing_index_verifies_no_input() {
        for (l in listOf(
            StackLookup.NotYet(indexSyncing = true, blocksBehind = 23_871),
            StackLookup.NotYet(indexSyncing = true, blocksBehind = 1, confirmations = 1),
            StackLookup.NotYet(indexSyncing = false, confirmations = 0),
            StackLookup.Refused,
        )) {
            assertEquals("$l", AssetInputCheck.Verdict.UNAVAILABLE, AssetInputCheck.judge(l, asset, 5))
        }
    }

    /** Nothing is planned on it, and the coin is not written off either: it is neither set aside
     *  (which is for a coin the index reports holding something else) nor read as spent. */
    @Test fun a_send_stops_while_the_index_cannot_say_yet() {
        for (l in listOf(StackLookup.NotYet(indexSyncing = true, blocksBehind = 23_871), StackLookup.Refused)) {
            val answers = HashMap<String, StackLookup>().apply { put("a", l) }
            val selection = AssetSendSelection(
                AssetStackSource { t, _ -> answers[t] ?: StackLookup.Unavailable }, { _, _ -> false }, { _, _ -> false },
            )
            val first = runBlocking { selection.choose(asset, listOf(row("a", 5)), listOf(fee("f")), 3, 100_000L) }
            assertEquals("$l", AssetSendSelection.Outcome.Unverified, first)
            assertEquals("$l", emptySet<String>(), selection.setAsideOutpoints())
            // The same coin is planned once the index answers.
            answers["a"] = found(asset to 5)
            val later = runBlocking { selection.choose(asset, listOf(row("a", 5)), listOf(fee("f")), 3, 100_000L) }
            assertTrue("$l", later is AssetSendSelection.Outcome.Planned)
        }
    }

    // ── AssetSendSelection ───────────────────────────────────────────────────────────────────

    /**
     * Mainnet be3120d9…1959, as the owner's 4.1.5 wallet held it on 2026-12-26: output 3 holds the 2 units left, and
     * output 2, 345.125457 DGB of change at the same address, is its only coin that could pay. Detection had settled output 2
     * as holding nothing, which is an asset row of quantity 0 labelled with the asset. The send answered "Not enough DGB
     * for fee: need 71300, have 0".
     */
    @Test fun a_change_coin_recorded_as_holding_nothing_pays_the_fee() {
        val change = 34_512_545_700L
        val holding = row("be31", 2).copy(vout = 3)
        val empty = row("be31", 0).copy(vout = 2, satoshis = change)
        val plain = fee("be31").copy(vout = 2, satoshis = change)
        val src = FakeSource(mapOf("be31" to found(asset to 2)))
        for (qty in listOf(1L, 2L)) for (parentMayCredit in listOf(true, false, null)) {
            val out = choose(src, listOf(empty, holding), qty, fees = listOf(plain), parentHasData = { _, _ -> parentMayCredit })
            assertTrue("$qty, $parentMayCredit: $out", out is AssetSendSelection.Outcome.Planned)
            val plan = (out as AssetSendSelection.Outcome.Planned).plan
            assertEquals(listOf(3), plan.assetInputs.map { it.vout })
            assertEquals(listOf(2), plan.dgbInputs.map { it.vout })
        }
    }

    /** The same, from the transaction's own scripts: what the credit rules record of its outputs is what is chosen from. */
    @Test fun the_real_change_output_is_recorded_as_empty_and_pays_the_fee() {
        fun hex(h: String) = h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val scripts = listOf(
            "001450bac435237ae2ab9b2b9a24e1dd07ef0eafec16", "6a084441031500010302",
            "00143a7cef5089ca734c0791b79b467cdb2bf2707963", "00143a7cef5089ca734c0791b79b467cdb2bf2707963",
        ).map(::hex)
        val sats = listOf(6_000L, 0L, 34_512_545_700L, 6_000L)
        val header = (DigiAssetCarrierRule.verdict(scripts, DigiAssetDecoder(), DigiAssetCarrierRule.TxShape.UNKNOWN)
            as DigiAssetCarrierRule.Verdict.Carrier).header
        val moved = AssetTransferAllocator.allocate(header, listOf(listOf(AssetUnits(asset, 3)), emptyList()), 4) { true }
        val rows = listOf(2, 3).map { vout ->
            val credit = AssetCreditRules.forOutput(moved, header, vout, 4) as OutputCredit.Holds
            assertEquals("output $vout is labelled with the asset", asset, credit.units?.assetId ?: credit.label)
            row("be31", credit.units?.count ?: 0L, scripts[vout]).copy(vout = vout, satoshis = sats[vout])
        }
        assertEquals(listOf(0L, 2L), rows.map { it.assetQuantity })
        val plain = fee("be31", scripts[2]).copy(vout = 2, satoshis = sats[2])
        val out = choose(FakeSource(mapOf("be31" to found(asset to 2))), rows, 2, fees = listOf(plain))
        assertTrue("$out", out is AssetSendSelection.Outcome.Planned)
        assertEquals(listOf(2), (out as AssetSendSelection.Outcome.Planned).plan.dgbInputs.map { it.vout })
    }

    /** Beside an empty coin, a holding the send does not need is still never taken for the fee. */
    @Test fun an_unpicked_holding_is_never_the_fee_coin() {
        val big = row("a", 5)
        val small = row("b", 1)
        val empty = row("c", 0).copy(satoshis = 1_000_000L)
        val offered = listOf(fee("b").copy(satoshis = 9_000_000L), fee("c"))
        val out = choose(FakeSource(mapOf("a" to found(asset to 5), "b" to found(asset to 1))), listOf(big, small, empty), 3, fees = offered)
        assertTrue("$out", out is AssetSendSelection.Outcome.Planned)
        val plan = (out as AssetSendSelection.Outcome.Planned).plan
        assertEquals(listOf("a"), plan.assetInputs.map { it.txid })
        assertEquals(listOf("c"), plan.dgbInputs.map { it.txid })
    }

    /** The rule is about a coin known to be empty: one that holds units never pays a fee, even when it is offered as one. */
    @Test fun a_coin_that_holds_units_never_pays_the_fee() {
        val holding = row("a", 2)
        val out = choose(FakeSource(mapOf("a" to found(asset to 2))), listOf(holding), 1, fees = listOf(fee("a")))
        assertTrue("$out", out is AssetSendSelection.Outcome.NotPlanned)
    }

    /** Rows that hold nothing are no holding: a wallet with only those has none of the asset to send. */
    @Test fun rows_that_hold_nothing_are_not_a_holding() {
        val out = choose(FakeSource(emptyMap()), listOf(row("a", 0), row("b", 0, y)), 1)
        assertEquals(AssetSendSelection.Outcome.NotPlanned("Not enough asset: need 1, have 0"), out)
    }

    @Test fun confirmed_inputs_are_planned() {
        val src = FakeSource(mapOf("a" to found(asset to 5)))
        val out = choose(src, listOf(row("a", 5)), 3)
        assertTrue(out is AssetSendSelection.Outcome.Planned)
        assertEquals(listOf("a"), (out as AssetSendSelection.Outcome.Planned).plan.assetInputs.map { it.txid })
    }

    /**
     * 4.1.2 row 27: two rows of 7e18 units made the total negative, and every send of the asset was
     * refused "not enough asset". The decision sums saturate, so the send is planned from one row.
     */
    @Test fun rows_whose_sum_overflows_do_not_block_the_send() {
        // 5e18 + 5e18 does not fit a Long. The instruction amounts are ones the encoder can carry
        // (exponent at most 15): send 4996e15, change 4e15.
        val big = 5_000_000_000_000_000_000L
        val src = FakeSource(mapOf("a" to found(asset to big), "b" to found(asset to big)))
        // At two addresses: each is its own source group, and either can pay.
        val out = choose(src, listOf(row("a", big), row("b", big, y)), 4_996_000_000_000_000_000L)
        assertTrue("the send was refused: $out", out is AssetSendSelection.Outcome.Planned)
    }

    /** The transfer's own totals are exact: inputs whose units do not fit a Long plan nothing. */
    @Test fun a_transfer_whose_inputs_overflow_is_never_planned() {
        val big = 5_000_000_000_000_000_000L
        val src = FakeSource(mapOf("a" to found(asset to big), "b" to found(asset to big)))
        // Both at one address: the group is spent whole, and its units do not fit a Long.
        val out = choose(src, listOf(row("a", big), row("b", big)), big + 1)
        assertTrue("an overflowing transfer was planned: $out", out !is AssetSendSelection.Outcome.Planned)
    }

    @Test fun an_input_holding_something_else_is_set_aside_and_the_send_uses_another() {
        val src = FakeSource(mapOf("big" to found(other to 9), "small" to found(asset to 4)))
        val out = choose(src, listOf(row("big", 9), row("small", 4)), 3)
        assertTrue(out is AssetSendSelection.Outcome.Planned)
        assertEquals(listOf("small"), (out as AssetSendSelection.Outcome.Planned).plan.assetInputs.map { it.txid })
    }

    @Test fun when_no_confirmed_inputs_cover_the_amount_nothing_is_planned() {
        val src = FakeSource(mapOf("a" to found(other to 5)))
        assertEquals(AssetSendSelection.Outcome.Unconfirmed, choose(src, listOf(row("a", 5)), 3))
    }

    @Test fun no_answer_stops_the_send() {
        val src = FakeSource(emptyMap())
        assertEquals(AssetSendSelection.Outcome.Unverified, choose(src, listOf(row("a", 5)), 3))
        assertEquals(AssetSendSelection.Outcome.Unverified, choose(null, listOf(row("a", 5)), 3))
    }

    @Test fun an_output_the_indexer_reports_spent_is_set_aside() {
        val src = FakeSource(mapOf("a" to StackLookup.NotUnspent, "b" to found(asset to 5)))
        val out = choose(src, listOf(row("a", 9), row("b", 5)), 3)
        assertEquals(listOf("b"), (out as AssetSendSelection.Outcome.Planned).plan.assetInputs.map { it.txid })
    }

    @Test fun an_amount_spread_over_two_addresses_is_refused_with_the_largest_single_amount() {
        val src = FakeSource(mapOf("a" to found(asset to 3), "b" to found(asset to 2)))
        val out = choose(src, listOf(row("a", 3, x), row("b", 2, y)), 4)
        assertEquals(AssetSendSelection.Outcome.SpansAddresses(3), out)
        assertTrue("nothing is asked before a plan exists", src.asked.isEmpty())
    }

    @Test fun inputs_come_from_one_address_and_change_returns_there() {
        val src = FakeSource(mapOf("a1" to found(asset to 2), "a2" to found(asset to 2), "b" to found(asset to 1)))
        val out = choose(src, listOf(row("a1", 2, x), row("a2", 2, x), row("b", 1, y)), 3)
        val plan = (out as AssetSendSelection.Outcome.Planned).plan
        assertTrue(plan.assetInputs.all { it.scriptPubKey.contentEquals(x) })
        assertTrue(plan.sourceScript.contentEquals(x))
    }

    @Test fun fee_coins_from_elsewhere_must_come_from_transactions_without_data() {
        val src = FakeSource(mapOf("a" to found(asset to 5)))
        val fees = listOf(fee("plain", y), fee("fromAssetTx", y))
        val out = choose(src, listOf(row("a", 5)), 3, fees, parentHasData = { t, _ -> t == "fromAssetTx" })
        val plan = (out as AssetSendSelection.Outcome.Planned).plan
        assertTrue(plan.dgbInputs.none { it.txid == "fromAssetTx" })
    }

    @Test fun a_shortfall_caused_by_the_fee_coin_rule_says_so() {
        val src = FakeSource(mapOf("a" to found(asset to 5)))
        val out = choose(src, listOf(row("a", 5)), 3, listOf(fee("fromAssetTx", y)), parentHasData = { _, _ -> true })
        assertTrue(out is AssetSendSelection.Outcome.NotPlanned)
        assertTrue((out as AssetSendSelection.Outcome.NotPlanned).message.contains("ordinary payments"))
    }

    @Test fun a_confirmed_output_is_not_asked_again_in_the_same_process() {
        val src = FakeSource(mapOf("a" to found(asset to 5)))
        val sel = AssetSendSelection(src, { _, _ -> false }) { _, _ -> false }
        runBlocking {
            sel.choose(asset, listOf(row("a", 5)), listOf(fee("f")), 3, 100_000L)
            sel.choose(asset, listOf(row("a", 5)), listOf(fee("f")), 2, 100_000L)
        }
        assertEquals(listOf("a"), src.asked)
    }

    /** An output the indexer has not seen yet (unconfirmed, or the indexer behind) is left out of
     *  this send only; once the indexer reports it, a later send may use it. An output the indexer
     *  reports holding something else stays set aside. */
    @Test fun an_output_the_indexer_has_not_seen_yet_is_asked_again_later() {
        var answer: StackLookup = StackLookup.NotUnspent
        val src = object : AssetStackSource {
            override suspend fun stackOf(txid: String, vout: Int) =
                if (txid == "new") answer else found(other to 9)
        }
        val sel = AssetSendSelection(src, { _, _ -> false }) { _, _ -> false }
        runBlocking {
            assertEquals(AssetSendSelection.Outcome.Unconfirmed, sel.choose(asset, listOf(row("new", 5)), listOf(fee("f")), 3, 100_000L))
            answer = found(asset to 5)
            val out = sel.choose(asset, listOf(row("new", 5)), listOf(fee("f")), 3, 100_000L)
            assertTrue(out is AssetSendSelection.Outcome.Planned)

            assertEquals(AssetSendSelection.Outcome.Unconfirmed, sel.choose(asset, listOf(row("wrong", 9)), listOf(fee("f")), 3, 100_000L))
            assertTrue("held as set aside", sel.setAsideOutpoints().any { it.startsWith("wrong:") })
            assertTrue("not held as set aside", sel.setAsideOutpoints().none { it.startsWith("new:") })
        }
    }
}
