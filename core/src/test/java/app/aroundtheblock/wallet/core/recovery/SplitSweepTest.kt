package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import app.aroundtheblock.wallet.core.send.SendFailure
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendOrder
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * A sweep of more coins than one transaction takes (KOMODO-PHRASE, for every profile): 1,612 synthetic coins on two
 * addresses, as a wallet that keeps everything under one key has them. The plan here is a stand-in with the core's
 * shape; the core's own is held by the host KAT sweep_plan_kat, which also signs such a sweep and verifies it.
 */
class SplitSweepTest {

    private val addresses = listOf("D-address", "dgb1q-address")
    private val scripts = listOf("76a914${"41".repeat(20)}88ac", "0014${"41".repeat(20)}")
    private val book = TxBook()

    private fun coins(n: Int): List<UtxoEntry> {
        val r = Random(2027)
        return (0 until n).map { i ->
            val x = r.nextDouble()
            val sats = when (i) { 417 -> 2_500_000_000_000L; 1203 -> 900_000_000_000L; else -> 260_000L + (x * x * 99_000_000).toLong() }
            val k = if (i >= n - 3) 1 else 0
            UtxoEntry("%064x".format(i / 2 + 1), i % 2, sats, addresses[k], 100L + i, scripts[k])
        }.also { book.honest(*it.toTypedArray()) }
    }

    private fun found(utxos: List<UtxoEntry>, profile: DerivationProfile = DerivationProfile.KOMODO) = RecoveryScanService.ProfileResult(
        profile, addresses, addresses.map { DerivedAddress(it, 0, 0) }, utxos, book.rawTxs(utxos),
    )

    private val inputFee = 16_000L

    /** Largest first, 624 to a transaction, coins at or under their own fee left: the core's shape. */
    private fun plan(amounts: LongArray, rate: Long): SweepPlan {
        assertEquals(LegacySweepService.FEE_PER_KB, rate)
        if (amounts.size <= 624 && amounts.sum() > 20 * (4_400L + inputFee * amounts.size)) {
            return SweepPlan(listOf(4_400L + inputFee * amounts.size), amounts.map { 0 })
        }
        val taken = amounts.indices.filter { amounts[it] > inputFee }.sortedByDescending { amounts[it] }.chunked(624)
        val txOf = MutableList(amounts.size) { SweepPlan.LEFT }
        taken.forEachIndexed { t, group -> group.forEach { txOf[it] = t } }
        return SweepPlan(taken.map { 4_400L + inputFee * it.size }, txOf)
    }

    private var planned: (LongArray, Long) -> SweepPlan = ::plan
    private val signed = mutableListOf<SweepInputs>()
    private val sent = mutableListOf<List<String>>()
    private var fetched = 0
    private val unsure = UnsureSends()
    private var failAt = -1
    private var gate: SendGate.State = SendGate.State.Open
    private var throwInSign = -1
    private var throwInSend = -1
    private val store: app.aroundtheblock.wallet.core.OutgoingTxStore = mockk(relaxed = true)
    private var hook: ((Int, Int) -> Boolean)? = null

    private fun service() = LegacySweepService(
        outgoingTxStore = store, walletTxPersister = mockk(relaxed = true),
        assetClassifier = ForeignUtxoAssetClassifier({ fetched++; null }, { false }, rawOutputScripts = { null }, txidOf = { String(it) }),
        parents = book.binding,
        signSweep = sign@{ _, _, inputs, _, _ ->
            if (gate != SendGate.State.Open) return@sign null
            if (signed.size == throwInSign) throw OutOfMemoryError("signing")
            signed += inputs
            val id = "signed-${signed.size}"
            book.add(id, listOf(RawTxBinding.Output(0, inputs.totalIn - 4_400L - inputFee * inputs.txids.size, "00")),
                inputs.txids.zip(inputs.vouts) { t, v -> "$t:$v" })
            book.hex(id)
        },
        broadcast = { raw ->
            if (sent.size == throwInSend) throw IllegalStateException("sending")
            if (sent.size == failAt) relay(null)
            else relay("tx-${sent.size + 1}").also { sent += signed.last().let { i -> i.txids.zip(i.vouts) { t, v -> "$t:$v" } } }
        },
        log = {}, plan = { a, r -> planned(a, r) }, gate = { gate }, failBroadcast = hook, unsure = unsure,
    )

    private fun sweep(result: RecoveryScanService.ProfileResult) =
        runBlocking { service().sweepFromSeed(ByteArray(96), listOf(result), "dgb1qdest", destIsSelf = true) }

    @Test fun `1612 coins go out in three transactions, the largest first, and no parent is fetched again`() {
        val all = coins(1612)
        val out = sweep(found(all)).outcomes

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), out.map { it.part to it.parts })
        assertEquals(listOf("tx-1", "tx-2", "tx-3"), out.map { it.txid })
        assertEquals(listOf(624, 624, 364), out.map { it.inputCount })
        assertEquals("a parent the scan had was asked for again", 0, fetched)
        assertEquals(all.sumOf { it.amountSatoshi }, out.sumOf { it.sweptSat })
        assertEquals("a coin is in two transactions", 1612, sent.flatten().toSet().size)
        assertTrue(signed.zipWithNext().all { (a, b) -> a.amounts.min() >= b.amounts.max() })
        assertEquals(signed.map { 4_400L + inputFee * it.txids.size }, out.map { it.feeSat })
    }

    @Test fun `a transaction that does not go out stops the rest, and each says what happened to it`() {
        failAt = 1
        val out = sweep(found(coins(1612))).outcomes

        assertEquals(listOf("tx-1", null, null), out.map { it.txid })
        assertNull(out[0].failureReason)
        assertTrue(out[1].failureReason!!.contains("broadcast failed"))
        assertEquals(LegacySweepService.NOT_TRIED_REASON, out[2].failureReason)
        assertEquals("the third was signed although the second did not go out", 2, signed.size)
        assertEquals(0L, out[2].sweptSat)
        assertEquals(LegacySweepService.BroadcastState.FAILED, out[2].broadcastState)
    }

    /** The server may still list what the first run spent: those coins are neither shown, counted nor planned. */
    @Test fun `running again moves exactly the rest, without counting the sent coins twice`() {
        failAt = 1
        val all = coins(1612)
        val first = sweep(found(all)).outcomes.sumOf { if (it.txid != null) it.sweptSat else 0L }
        val spent = sent.flatten().toSet()
        val listed = RecoveryScanService.State.Done(listOf(found(all)))
        val again = SpentByThisWallet.dropFrom(listed) { lines ->
            lines.map { if (it.replace('|', ':') in spent) 1 else 0 }.toIntArray()
        }
        assertEquals(988, again.results.single().utxos.size)
        assertEquals(all.sumOf { it.amountSatoshi } - first, again.totalBalanceSat)

        failAt = -1; signed.clear()
        val out = sweep(again.results.single()).outcomes
        assertEquals(listOf(624, 364), out.map { it.inputCount })
        assertEquals(1612, sent.flatten().size)
        assertEquals(1612, sent.flatten().toSet().size)
    }

    /** One transaction's failure is its own outcome: what went out before it is still said. */
    @Test fun `a throw while the second is made or sent keeps the first, and the third is not tried`() {
        throwInSign = 1
        var out = sweep(found(coins(1612))).outcomes
        assertEquals(listOf("tx-1", null, null), out.map { it.txid })
        assertEquals(LegacySweepService.NOT_BUILT_REASON, out[1].failureReason)
        assertEquals(LegacySweepService.NOT_TRIED_REASON, out[2].failureReason)

        assertTrue("nothing of the second was handed over", unsure.outpoints().isEmpty())

        throwInSign = -1; throwInSend = 1; signed.clear(); sent.clear()
        val all = coins(1612)
        out = sweep(found(all)).outcomes
        assertEquals(listOf("tx-1", null, null), out.map { it.txid })
        assertEquals("how far it got is not known, and it must not read as not sent", SendFailure.UNSURE_REASON, out[1].failureReason)
        assertEquals(LegacySweepService.NOT_TRIED_REASON, out[2].failureReason)
        assertEquals(listOf(2 to 3, 3 to 3), out.drop(1).map { it.part to it.parts })

        // The second may be out: its coins are in no later scan or sweep of this session. The third's are.
        val second = signed[1].let { i -> i.txids.zip(i.vouts) { t, v -> "$t:$v" } }.toSet()
        assertEquals(second, unsure.outpoints())
        val next = unsure.dropFrom(RecoveryScanService.State.Done(listOf(found(all))))
        assertEquals(624, next.leftAlone)
        assertEquals(988, next.results.single().utxos.size)
        throwInSend = -1; signed.clear()
        sweep(found(all.filterNot { "${it.txid}:${it.vout}" in sent.flatten() }))
        assertTrue("a sweep took a coin that may be spent", signed.none { i -> i.txids.zip(i.vouts) { t, v -> "$t:$v" }.any { it in second } })
    }

    /** Picking a transaction's coins is part of making it: a plan that does not fit them costs that one only. */
    @Test fun `a throw while the second's coins are picked keeps the first`() {
        planned = { amounts, rate -> plan(amounts, rate).let { it.copy(txOf = it.txOf + 1) } }   // names a coin that is not there
        val out = sweep(found(coins(1612))).outcomes
        assertEquals(listOf("tx-1", null, null), out.map { it.txid })
        assertEquals(listOf(null, LegacySweepService.NOT_BUILT_REASON, LegacySweepService.NOT_TRIED_REASON), out.map { it.failureReason })
    }

    @Test fun `a sent transaction stays sent when its record cannot be written`() {
        io.mockk.every { store.record(any(), any(), any(), any(), any()) } throws IllegalStateException("disk")
        val out = sweep(found(coins(1612))).outcomes
        assertEquals(listOf("tx-1", "tx-2", "tx-3"), out.map { it.txid })
        assertTrue(out.all { it.failureReason == null })
    }

    @Test fun `a path that fails before it starts takes nothing from the one before it`() {
        val first = found(coins(40))
        val broken = first.copy(profile = DerivationProfile.BUILT_INS[1], derivedAddresses = object : AbstractList<DerivedAddress>() {
            override val size get() = 1
            override fun get(index: Int): DerivedAddress = throw IllegalStateException("path")
        })
        val out = runBlocking { service().sweepFromSeed(ByteArray(96), listOf(first, broken), "dgb1qdest") }.outcomes
        assertEquals(listOf("tx-1", null), out.map { it.txid })
        assertEquals(LegacySweepService.NOT_BUILT_REASON, out[1].failureReason)
    }

    @Test fun `a wallet whose history is not complete is told to finish syncing`() {
        gate = SendGate.State.HistoryIncomplete
        assertEquals(SendFailure.SYNC_FIRST_REASON, sweep(found(coins(3))).outcomes.single().failureReason)
        gate = SendGate.State.Unknown
        assertTrue(sweep(found(coins(3))).outcomes.single().failureReason!!.startsWith("buildAndSignLegacySweep failed"))
    }

    /** This wallet does not hold a sweep to an outside address, so the session remembers what it spent. */
    @Test fun `what an outside sweep spent is left alone, what an own sweep spent is the wallet's to say`() {
        val all = coins(40)
        sweep(found(all))
        assertTrue(unsure.outpoints().isEmpty())
        runBlocking { service().sweepFromSeed(ByteArray(96), listOf(found(all)), "dgb1qoutside", destIsSelf = false) }
        assertEquals(40, unsure.outpoints().size)
    }

    /** Certain outcomes free the coins, the others keep them, and a coin noted earlier is not freed by a later send. */
    @Test fun `only a certain outcome frees the coins`() {
        fun left(o: SendOrder.Outcome, holds: Boolean = true) =
            UnsureSends().run { sending(listOf("AA:1"), holds) { o }; outpoints().isNotEmpty() }
        assertEquals(false, left(SendOrder.Outcome.NotSent))
        assertEquals(false, left(SendOrder.Outcome.GateRefused))
        assertEquals(false, left(SendOrder.Outcome.TakenBack("t", durable = true)))
        assertEquals(false, left(SendOrder.Outcome.Sent("t", true)))
        assertEquals(true, left(SendOrder.Outcome.Sent("t", true), holds = false))
        assertEquals(true, left(SendOrder.Outcome.TakenBack("t", durable = false, marked = false)))
        assertEquals(true, left(SendOrder.Outcome.KeptHeld("t")))

        val u = UnsureSends()
        u.sending(listOf("aa:1"), true) { SendOrder.Outcome.KeptHeld("t") }
        u.sending(listOf("aa:1", "bb:0"), true) { SendOrder.Outcome.NotSent }
        assertEquals(setOf("aa:1"), u.outpoints())
    }

    /** The trial hook: the named transaction is signed and not handed over; a sweep of one is never touched. */
    @Test fun `the trial hook fails the transaction it names and no other`() {
        hook = { part, _ -> part == 2 }
        val all = coins(1612)
        val out = sweep(found(all)).outcomes
        assertEquals(listOf("tx-1", null, null), out.map { it.txid })
        assertTrue(out[1].failureReason!!.contains("broadcast failed"))
        assertEquals(1, sent.size)
        hook = { _, _ -> true }
        assertEquals("tx-2", sweep(found(all.take(40))).outcomes.single().txid)
    }

    /** What production is wired with: the core's plan, the real gate, and no trial hook unless one is given. */
    @Test fun `the production constructor splits by the core's plan`() {
        val made = LegacySweepService(mockk(relaxed = true), mockk(relaxed = true), ForeignUtxoAssetClassifier({ null }, { false }, rawOutputScripts = { null }, txidOf = { null }))
        fun field(name: String) = LegacySweepService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(made)
        assertSame(SweepPlan.Core, field("plan"))
        assertNull(field("failBroadcast"))
    }

    // ---- two scans around a sweep --------------------------------------------------------------

    private class Counting(val answer: () -> List<UtxoEntry>, val book: TxBook) : UtxoSource {
        var requests = 0
        var during: () -> Unit = {}
        override suspend fun fetchUtxos(addresses: List<String>): app.aroundtheblock.wallet.core.reconcile.ReconcileResult {
            requests++; during()
            return answer().let { app.aroundtheblock.wallet.core.reconcile.ReconcileResult(it, book.rawTxs(it), 1L) }
        }
    }
    private object Finished : RecoveryGapRule {
        override fun next(chain: Int, count: Int, highestUsed: Int?) = count
        override fun outcome(externalCount: Int, internalCount: Int, nextExternal: Int, nextInternal: Int,
            usedExternal: Int?, usedInternal: Int?, round: Int, bound: Int) = RecoveryGapRule.FINISHED
        override fun roundBound(startExternal: Int, startInternal: Int) = 9
    }

    @Test fun `a scan after a sweep asks the server again and shows what is there now`() {
        var live = coins(1612)
        val source = Counting({ live }, book)
        val scan = RecoveryScanService(source, listOf(DerivationProfile.KOMODO), Finished)
        fun run() = runBlocking { scan.classifyWidening({ ps -> ps.associateWith { addresses.map { a -> DerivedAddress(a, 0, 0) } } }, { emptySet() }, { null }) }

        assertEquals(1612, run().results.single().utxos.size)
        run()
        assertEquals("nothing moved in between: one answer serves both", 1, source.requests)
        scan.forgetAnswers()
        live = live.drop(624)
        assertEquals(988, run().results.single().utxos.size)
        assertEquals(2, source.requests)
    }

    @Test fun `an answer asked for before the sweep is not kept after it`() {
        val source = Counting({ coins(3) }, book)
        val scan = RecoveryScanService(source, listOf(DerivationProfile.KOMODO), Finished)
        fun run() = runBlocking { scan.classifyWidening({ ps -> ps.associateWith { addresses.map { a -> DerivedAddress(a, 0, 0) } } }, { emptySet() }, { null }) }
        source.during = { scan.forgetAnswers() }   // the sweep starts while this scan is still asking
        run()
        source.during = {}
        run()
        assertEquals(2, source.requests)
    }

    @Test fun `a wallet that cannot be asked changes nothing`() {
        val done = RecoveryScanService.State.Done(listOf(found(coins(3))))
        assertSame(done, SpentByThisWallet.dropFrom(done) { null })
        assertSame(done, SpentByThisWallet.dropFrom(done) { error("no wallet") })
        assertSame(done, SpentByThisWallet.dropFrom(done) { IntArray(1) })
    }

    @Test fun `a sweep that fits one transaction is handed to the signer as it always was`() {
        val few = coins(40) + listOf(UtxoEntry("ee".repeat(32), 0, 900L, addresses[0], 1L, scripts[0])).also { book.honest(*it.toTypedArray()) }
        val result = found(few, DerivationProfile.BUILT_INS[3])
        val out = sweep(result).outcomes.single()
        assertEquals(1 to 1, out.part to out.parts)
        assertEquals(0, out.leftSmallCount)
        assertEquals("the inputs or their order changed", assembleSweepInputs(result), signed.single())
    }

    @Test fun `coins not worth their fee are left and counted once`() {
        val all = coins(1612).mapIndexed { i, c -> if (i % 400 == 1) c.copy(amountSatoshi = 9_000L) else c }
        val fresh = TxBook().apply { honest(*all.toTypedArray()) }
        val result = found(all).copy(rawTxs = fresh.rawTxs(all))
        all.groupBy { it.txid }.forEach { (id, g) -> book.add(id, g.map { RawTxBinding.Output(it.vout, it.amountSatoshi, it.scriptPubKeyHex!!) }) }
        val out = sweep(result).outcomes
        assertEquals(listOf(5, 0, 0), out.map { it.leftSmallCount })
        assertEquals(45_000L, out.sumOf { it.leftSmallSat })
        assertEquals(1607, sent.flatten().size)
    }

    @Test fun `nothing worth moving is said as that, and nothing is signed`() {
        val dust = (0 until 3).map { UtxoEntry("%064x".format(it + 9), 0, 9_000L, addresses[0], 1L, scripts[0]) }
        book.honest(*dust.toTypedArray())
        val out = sweep(found(dust)).outcomes.single()
        assertEquals(LegacySweepService.TOO_SMALL_REASON, out.failureReason)
        assertEquals(3, out.leftSmallCount)
        assertTrue(signed.isEmpty())
    }

    // ---- the review before the sweep -----------------------------------------------------------

    @Test fun `the review counts what the sweep then does`() {
        val all = coins(1612)
        val p = SweepPreview.of(listOf(found(all)), parents = book.binding, isAssetTx = { false }, plan = ::plan)!!
        val out = sweep(found(all)).outcomes
        assertEquals(out.size, p.transactions)
        assertEquals(out.sumOf { it.feeSat!! }, p.feeSat)
        assertEquals(out.sumOf { it.sweptSat - it.feeSat!! }, p.arrivingSat)
        assertEquals(0, p.leftSmallCount)
    }

    @Test fun `a coin of an asset transaction, or without its parent, is not in the review`() {
        val all = coins(8)
        val asset = all[0].txid
        val result = found(all).let { r -> r.copy(rawTxs = r.rawTxs - all[2].txid) }
        val p = SweepPreview.of(listOf(result), parents = book.binding, isAssetTx = { String(it) == asset }, plan = ::plan)!!
        assertEquals(all.drop(4).sumOf { it.amountSatoshi } - p.feeSat, p.arrivingSat)
    }

    @Test fun `the native plan is read strictly`() {
        assertEquals(SweepPlan(listOf(7L, 9L), listOf(1, 0, -1)), SweepPlan.parse(longArrayOf(2, 7, 9, 1, 0, -1), 3))
        assertEquals(SweepPlan(emptyList(), listOf(-1, -1)), SweepPlan.parse(longArrayOf(0, -1, -1), 2))
        for (bad in listOf(longArrayOf(), longArrayOf(2, 7, 9, 1, 0), longArrayOf(1, 7, 1, 0, 0), longArrayOf(-1, 0, 0, 0), longArrayOf(1, 7, -2, 0, 0))) {
            assertNull("${bad.toList()}", SweepPlan.parse(bad, 3))
        }
    }

    // ---- the asset check -----------------------------------------------------------------------

    @Test fun `bytes whose id is not the txid are not used, and the parent is fetched`() = runBlocking {
        val asked = mutableListOf<String>()
        val c = ForeignUtxoAssetClassifier({ asked += it; "fetched".toByteArray() }, { String(it) == "fetched" },
            rawOutputScripts = { emptyList() }, txidOf = { String(it) })
        val all = coins(4)
        val other = all[2].txid
        val supplied = book.rawTxs(all) + (all[0].txid to book.entry(other))   // filed under the wrong txid
        val v = c.classify(all, supplied)
        assertEquals(listOf(all[0].txid), asked)
        assertTrue(v.getValue(all[0]).carriesAsset)
        assertEquals(ForeignUtxoAssetClassifier.Verdict.PLAIN, v.getValue(all[2]))
    }

    @Test fun `bytes that bind to nothing are fetched`() = runBlocking {
        var n = 0
        val all = coins(6)
        ForeignUtxoAssetClassifier({ n++; byteArrayOf(1) }, { false }, rawOutputScripts = { null }, txidOf = { null }).classify(all, book.rawTxs(all))
        assertEquals(3, n)
    }
}
