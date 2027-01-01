package app.aroundtheblock.wallet.core.recovery

import kotlinx.coroutines.runBlocking
import app.aroundtheblock.wallet.core.send.SendOrder.Outcome as ReviewOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Driving the DigiDollar move: what is reported when each half succeeds or fails.
 *
 * The failures matter more than the success here. Dollars that are found and not moved must still
 * be REPORTED — silence about them is the exact bug this whole path exists to fix, and a recovery
 * that empties a wallet of DGB while saying nothing about its dollars is the worst outcome
 * available.
 */
class DigiDollarTransferServiceTest {

    private val xq = "076cc826d55b011a868ca89317d79db554ab248c9736b6c34a89f4e6ba1159e9"
    private val recipient = "bb".repeat(32)
    private val changeAddr = "dgb1qxv7ml0y2j4q8k7dgn3szrz883ldxjze0djz0dr"
    private val script = "76a914aabbccddeeff00112233445566778899aabbccdd88ac"

    private val profile = DerivationProfile(
        label = "BIP84", description = "native", hmacKey = DerivationProfile.HMAC_STANDARD,
        prefixPath = intArrayOf(84, 20, 0), addressFormat = 1, isNative = true,
    )

    private fun holding(index: Int = 0) = DigiDollarScan.Holding(
        address = DigiDollarAddress("DD1x", xq, chain = 0, index = index),
        txid = "40a78f13", vout = 0, scriptPubKeyHex = "5120$xq",
    )

    private fun feeInput(sats: Long = 26_000_000L) = ForeignAssetTransferPlan.Spend(
        txid = "fee", vout = 0, amountSat = sats, scriptPubKeyHex = script, chain = 0, index = 0,
    )

    private val recorded = mutableListOf<Boolean>()
    private val unsure = UnsureSends()

    private fun service(
        sign: (DigiDollarTransferPlan.Plan, ByteArray, Map<String, DerivationProfile>) -> String? =
            { _, _, _ -> "00ff" },
        broadcast: (ByteArray) -> String? = { "dd-txid" },
        relays: suspend () -> Boolean = { true },
        outcome: ((ByteArray) -> app.aroundtheblock.wallet.core.send.SendOrder.Outcome)? = null,
    ) = DigiDollarTransferService(
        sign = sign, broadcast = outcome ?: { relay(broadcast(it)) }, log = { _, _ -> },
        recordOutgoing = { _, _, _, _, self -> recorded += self },
        awaitRelay = { relays() },
        unsure = unsure,
    )

    private fun run(
        svc: DigiDollarTransferService,
        scan: DigiDollarScan.Result,
        fees: List<ForeignAssetTransferPlan.Spend> = listOf(feeInput()),
        profiles: List<DerivationProfile> = fees.map { profile },
    ) = runBlocking {
        svc.move(ByteArray(64) { 7 }, scan, fees, profiles, recipient, changeAddr)
    }

    private val legacy = DerivationProfile(
        label = "Legacy", description = "bread", hmacKey = DerivationProfile.HMAC_DIGIBYTE,
        prefixPath = intArrayOf(0), addressFormat = 0, isNative = false,
    )

    // ---- fee coins of two profiles --------------------------------------------------------------

    @Test fun `each fee input reaches the signer with the derivation it was found under`() {
        var seen: List<DerivationProfile>? = null
        val fees = listOf(
            ForeignAssetTransferPlan.Spend("feeA", 0, 6_000_000L, script, chain = 0, index = 4),
            ForeignAssetTransferPlan.Spend("feeB", 1, 5_000_000L, script, chain = 1, index = 7),
        )
        val result = run(
            service(sign = { plan, _, profileOf ->
                seen = DigiDollarTransferService.feeDerivations(plan, profileOf); "00ff"
            }),
            scanOf(100L), fees, profiles = listOf(profile, legacy),
        )

        assertEquals("dd-txid", result.txid)
        assertEquals("the signer was not handed each fee input's own derivation", listOf(profile, legacy), seen)
    }

    @Test fun `fee inputs without a derivation each are not signed`() {
        var signed = false
        val result = run(
            service(sign = { _, _, _ -> signed = true; "00ff" }),
            scanOf(100L), listOf(feeInput()), profiles = emptyList(),
        )

        assertFalse("a fee input with no derivation of its own was signed", signed)
        assertNull(result.txid)
    }

    private fun scanOf(cents: Long, holdings: List<DigiDollarScan.Holding> = listOf(holding()),
                       reachable: Boolean = true, unlocatable: Long = 0L) =
        DigiDollarScan.Result(cents, holdings, reachable, unlocatable)

    // ---- an error on the way: the coins of the plan stay out of every later step ------------------

    private val plan = setOf("40a78f13:0", "fee:0")

    @Test fun `a throw in the signer names the plan's coins and sends nothing`() {
        var handed = 0
        val r = run(service(sign = { _, _, _ -> error("signing") }, broadcast = { handed++; "x" }), scanOf(100))
        assertEquals(plan, r.spentInputs.toSet())
        assertEquals(LegacySweepService.NOT_BUILT_REASON, r.failureReason)
        assertEquals(0, handed)
        assertTrue("nothing was handed over, so the next scan shows them", unsure.outpoints().isEmpty())
    }

    @Test fun `a throw in the send leaves the coins out of this run and of the next scan`() {
        val r = run(service(broadcast = { error("sending") }), scanOf(100))
        assertNull(r.txid)
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON, r.failureReason)
        assertEquals(plan, r.spentInputs.toSet())
        assertEquals(plan, unsure.outpoints())
        // And the dollars it may be carrying are not offered again, nor called zero.
        val next = unsure.dollars(scanOf(100))!!
        assertFalse(next.hasDollars)
        assertFalse(next.reachable)
    }

    @Test fun `a throw while waiting for the relay is a sent transfer that is on record`() {
        recorded.clear()
        val r = run(service(relays = { error("waiting") }), scanOf(100))
        assertEquals("dd-txid", r.txid)
        assertTrue(r.sentUnrelayed)
        assertEquals(plan, r.spentInputs.toSet())
        assertEquals(listOf(true), recorded)
    }

    // ---- the happy path -------------------------------------------------------------------------

    @Test fun `dollars are moved and the txid reported`() {
        val r = run(service(), scanOf(100))
        assertEquals(100L, r.cents)
        assertEquals("dd-txid", r.txid)
        assertTrue(r.moved)
    }

    /** The destination is this wallet's own DigiDollar address, so the activity list must not
     *  override the C core's receive categorisation into "Sent". */
    @Test fun `the move is recorded as a self transfer`() {
        recorded.clear()
        run(service(), scanOf(100))
        assertEquals(listOf(true), recorded)
    }

    /** Its inputs must be excluded from the sweep, or the sweep double-spends them. */
    @Test fun `the spent inputs are reported for sweep exclusion`() {
        val r = run(service(), scanOf(100))
        assertTrue("the DD outpoint", r.spentInputs.contains("40a78f13:0"))
        assertTrue("the fee input", r.spentInputs.contains("fee:0"))
    }

    /**
     * DD-FEE-CEIL: the plan the signer is handed states the rate the move was asked for and the fee
     * its own inputs and change leave. DigiDollarSignerFeeSourceGateTest holds the native call to
     * passing exactly these two.
     */
    @Test fun `the signer is handed a plan with the rate of the move and the fee it pays`() {
        for (rate in listOf(DigiDollarTransferService.DEFAULT_FEE_PER_KB, 250_000L)) {
            var seen: DigiDollarTransferPlan.Plan? = null
            val svc = service(sign = { plan, _, _ -> seen = plan; "00ff" })
            runBlocking {
                svc.move(ByteArray(64) { 7 }, scanOf(100L), listOf(feeInput()), listOf(profile), recipient,
                    changeAddr, feePerKb = rate)
            }
            val plan = seen!!
            assertEquals(rate, plan.feePerKb)
            assertEquals(DigiDollarTransferPlan.DD_MIN_FEE_SATS, plan.feeSat)
            assertEquals(26_000_000L - plan.changeAmountSat, plan.feeSat)
        }
        var byDefault: DigiDollarTransferPlan.Plan? = null
        run(service(sign = { plan, _, _ -> byDefault = plan; "00ff" }), scanOf(100L))
        assertEquals("a move that names no rate is sized at the default", 100_000L, byDefault!!.feePerKb)
    }

    // ---- moved and left behind are separate figures -------------------------------------------

    /**
     * The moved figure is what the broadcast transfer carried — the amount it was planned for and
     * the signer was handed — and whatever else was found is reported as still where it was.
     * The two figures are reported separately.
     */
    @Test fun `two dollars found with one unlocatable reports one moved and one left behind`() {
        var signedCents = -1L
        val svc = service(sign = { plan, _, _ -> signedCents = plan.cents; "00ff" })

        val r = run(svc, scanOf(200, unlocatable = 100L))

        assertTrue(r.moved)
        assertEquals("everything found is still reported", 200L, r.cents)
        assertEquals("the moved figure is the amount that was signed", 100L, signedCents)
        assertEquals(signedCents, r.movedCents)
        assertEquals(100L, r.leftBehindCents)
        assertEquals(100L, r.unlocatableCents)
    }

    @Test fun `a full move leaves nothing behind`() {
        val r = run(service(), scanOf(100))
        assertEquals(100L, r.movedCents)
        assertEquals(0L, r.leftBehindCents)
    }

    /** No broadcast, no moved figure — whichever step stopped it. */
    @Test fun `nothing is reported as moved unless the transfer was broadcast`() {
        val stopped = listOf(
            run(service(), scanOf(200), fees = emptyList()),
            run(service(sign = { _, _, _ -> null }), scanOf(200)),
            run(service(sign = { _, _, _ -> "nothex" }), scanOf(200)),
            run(service(broadcast = { null }), scanOf(200)),
            run(service(), scanOf(200, holdings = emptyList(), unlocatable = 200L)),
        )
        for (r in stopped) {
            assertFalse(r.moved)
            assertEquals(0L, r.movedCents)
            assertEquals(200L, r.leftBehindCents)
        }
    }

    // ---- whether the fee inputs are enough ------------------------------------------------------

    private fun suffice(scan: DigiDollarScan.Result, fees: List<ForeignAssetTransferPlan.Spend>) =
        DigiDollarTransferService.feeInputsSuffice(scan, fees, recipient, changeAddr)

    @Test fun `fee inputs are enough exactly when they meet the fee floor for an ordinary transfer`() {
        assertFalse(suffice(scanOf(100), emptyList()))
        assertFalse(suffice(scanOf(100), listOf(feeInput(DigiDollarTransferPlan.DD_MIN_FEE_SATS - 1))))
        assertTrue(suffice(scanOf(100), listOf(feeInput(DigiDollarTransferPlan.DD_MIN_FEE_SATS))))
    }

    /**
     * The question is put to [DigiDollarTransferPlan] with what [DigiDollarTransferService.move]
     * hands it, so the two agree at every size: inputs that are not enough are refused for the fee, and inputs
     * that are enough move the dollars.
     */
    @Test fun `the fee check and the move agree on a transfer of many outpoints`() {
        val scan = scanOf(70_000, holdings = (0 until 700).map { holding(it).copy(txid = "dd$it") })
        val one = listOf(feeInput(10_000_000L))
        val two = one + feeInput(10_000_000L).copy(txid = "fee2")

        assertFalse(suffice(scan, one))
        assertEquals(DigiDollarTransferPlan.Reason.BELOW_FEE_FLOOR,
            run(service(), scan, fees = one).refusalReason)

        assertTrue(suffice(scan, two))
        assertTrue(run(service(), scan, fees = two).moved)
    }

    /** Only movable cents are planned, so the check is made on those too. */
    @Test fun `the fee check sizes what will be moved, not everything found`() {
        // $1.50 found with $1.00 unlocatable leaves $0.50 movable — under the per-output minimum,
        // which no amount of DGB changes.
        val scan = scanOf(150, unlocatable = 100L)
        assertTrue(suffice(scan, emptyList()))
        assertEquals(DigiDollarTransferPlan.Reason.BELOW_MIN_CENTS,
            run(service(), scan).refusalReason)
    }

    /** A refusal more DGB would not change is not a request for more DGB. */
    @Test fun `with no outpoint to move no further fee inputs are asked for`() {
        assertTrue(suffice(scanOf(500, holdings = emptyList(), unlocatable = 500L), emptyList()))
    }

    // ---- found but not moved: still reported ----------------------------------------------------

    /**
     * The case this wallet actually hits. 0.05 DGB is plenty for an asset transfer and nowhere
     * near the 0.1 DGB DigiDollar floor — and the user must be told the dollars are there.
     */
    @Test fun `dollars below the fee floor are still reported, with the reason`() {
        val r = run(service(), scanOf(100), fees = listOf(feeInput(5_000_000L)))
        assertEquals("the balance is reported even though nothing moved", 100L, r.cents)
        assertFalse(r.moved)
        assertTrue(r.failureReason!!.contains("BELOW_FEE_FLOOR"))
    }

    /**
     * A wallet swept clean of DGB that still holds dollars. The recovery UI used to return early
     * here — no funded profile meant no fee inputs meant nothing was said — so the dollars went
     * unmentioned entirely. Zero fee inputs must produce the same honest refusal as too-few.
     */
    @Test fun `dollars with no DGB at all are still reported, with the reason`() {
        val r = run(service(), scanOf(100), fees = emptyList())
        assertEquals("the balance is reported even with nothing to pay a fee with", 100L, r.cents)
        assertFalse(r.moved)
        assertTrue("a reason must be given", !r.failureReason.isNullOrBlank())
    }

    /**
     * The refusal must survive as DATA, not only as an English sentence. The screen showed the
     * raw detail string — "BELOW_FEE_FLOOR: a DigiDollar transfer needs 10000000 sats of DGB" —
     * to a user looking at their own money, in one language, in satoshis. Carrying the reason and
     * the shortfall lets the UI say it in the user's language and in DGB.
     */
    @Test fun `a fee-floor refusal carries the reason and the shortfall`() {
        val r = run(service(), scanOf(100), fees = emptyList())
        assertEquals(DigiDollarTransferPlan.Reason.BELOW_FEE_FLOOR, r.refusalReason)
        assertEquals("the whole floor is missing when there is no DGB at all",
            DigiDollarTransferPlan.DD_MIN_FEE_SATS, r.shortfallSat)
    }

    @Test fun `a signing refusal still reports the balance`() {
        val r = run(service(sign = { _, _, _ -> null }), scanOf(250))
        assertEquals(250L, r.cents)
        assertNull(r.txid)
        assertTrue(r.failureReason!!.contains("sign"))
    }

    @Test fun `a broadcast failure still reports the balance`() {
        val r = run(service(broadcast = { null }), scanOf(250))
        assertEquals(250L, r.cents)
        assertTrue(r.failureReason!!.contains("roadcast"))
    }

    /** PR 343 review 10: a gate refusal and a take-back keep their own reasons; neither is a peer problem. */
    @Test fun `a gate refusal or a take-back is not reported as a broadcast failure`() {
        val gate = run(service(outcome = { ReviewOrder.GateRefused }), scanOf(250))
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.SEND_GATE_REASON, gate.failureReason)
        val unsure = run(service(outcome = { ReviewOrder.TakenBack("t", durable = false, marked = false) }), scanOf(250))
        assertEquals(app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON, unsure.failureReason)
        val back = run(service(outcome = { ReviewOrder.TakenBack("t", durable = true) }), scanOf(250))
        assertFalse(back.failureReason!!.contains("roadcast"))
        for (r in listOf(gate, unsure, back)) { assertNull(r.txid); assertFalse(r.moved) }
    }

    @Test fun `malformed signed hex is not broadcast`() {
        var broadcasts = 0
        val r = run(service(sign = { _, _, _ -> "nothex" }, broadcast = { broadcasts++; "x" }), scanOf(100))
        assertEquals(0, broadcasts)
        assertFalse(r.moved)
    }

    // ---- nothing there, versus nothing knowable --------------------------------------------------

    @Test fun `a wallet with no dollars reports none and does nothing`() {
        val r = run(service(), scanOf(0, holdings = emptyList()))
        assertFalse(r.hasDollars)
        assertNull(r.failureReason)
        assertTrue(r.reachable)
    }

    /**
     * An unreachable lookup must not be reported as "no dollars". The wallet may hold plenty and
     * we simply could not ask.
     */
    @Test fun `an unreachable lookup is carried through, not flattened to zero`() {
        val r = run(service(), scanOf(0, holdings = emptyList(), reachable = false))
        assertFalse("the caller must know the answer is not final", r.reachable)
        assertFalse(r.hasDollars)
    }

    /** Dollars whose outpoint could not be located are real and unmovable — both facts survive. */
    @Test fun `unlocatable dollars survive into the result`() {
        val r = run(service(), scanOf(500, holdings = emptyList(), unlocatable = 500L))
        assertEquals(500L, r.cents)
        assertEquals(500L, r.unlocatableCents)
        assertFalse(r.moved)
    }

    // ── 4.1.2 row 20 ────────────────────────────────────────────────────────────────────────────

    /** A move whose broadcast failed still names the inputs it planned, so the sweep leaves the fee
     *  coins on the seed and a retry can pay its fee (it was refused BELOW_FEE_FLOOR). */
    @Test fun `a failed broadcast still names its planned inputs`() {
        val result = run(service(broadcast = { null }), scanOf(100L))
        org.junit.Assert.assertNull(result.txid)
        org.junit.Assert.assertTrue("the fee coin is not kept back for a retry: ${result.spentInputs}",
            result.spentInputs.any { it.startsWith("fee") })
    }

    /** A broadcast no peer has taken is not reported MOVED: the user may discard the old seed on it. */
    @Test fun `a transfer no peer took is sent, not moved`() {
        val result = run(service(relays = { false }), scanOf(100L))
        org.junit.Assert.assertFalse(result.moved)
        org.junit.Assert.assertTrue(result.sentUnrelayed)
        val relayed = run(service(relays = { true }), scanOf(100L))
        org.junit.Assert.assertTrue(relayed.moved)
    }
}
