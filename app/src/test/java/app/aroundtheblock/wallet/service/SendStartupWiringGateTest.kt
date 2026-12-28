package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate (TX-QUEUE design 5.2 / 5.6, review 8 of PR #343): how SyncService wires the pure functions the core
 * tests cover. Each rule below could be broken with every core test still green, because the core tests call the
 * functions with the arguments they choose, not the ones the service passes.
 *
 *  - At start, a "rolled back" mark goes only once a real checkpoint save lands (`settleAtLoad`'s `save` is the
 *    persister's WRITTEN answer). A `save` that answers true without writing deletes the mark while the checkpoint
 *    on disk still holds the send: the next start loads it unmarked and may publish a send the user was told was
 *    not sent.
 *  - A failure of that settle counts as "still held" (the refusing side), and its answer reaches `armAtLoad`.
 *  - The in-flight record's placement is noted at load (`noteLoaded`) before the load-time arm.
 *  - `atSendTip` passes the bridge's rescan state and the unrecovered compact-filter band, so the tip never reads
 *    "history complete" over a history not yet scanned.
 */
class SendStartupWiringGateTest {

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())

    private fun sq(r: IntRange) = KotlinSourceGate.squeeze(sync.code.substring(r))

    private fun statementFrom(marker: String): String {
        val at = sync.code.indexOf(marker)
        assertTrue("$marker not found", at >= 0)
        // The settle, the placement note and the load-time arm sit in one stretch of the loader.
        return KotlinSourceGate.squeeze(sync.code.substring(at, minOf(sync.code.length, at + 3_000)))
    }

    @Test fun `the start-up settle waits on a real checkpoint save and refuses on failure`() {
        val s = statementFrom("val rolledBackHeld = runCatching {")
        val settle = s.substringBefore("InFlightSend.noteLoaded(")
        assertTrue("settleAtLoad is what decides it", settle.contains("RolledBackSends(this@SyncService, walletScope).settleAtLoad("))
        assertTrue(
            "held is read from the wallet, and only \"not held\" counts as gone (a send held as invalid, or a wallet that cannot be asked, is held)",
            settle.contains("holds = { app.aroundtheblock.wallet.core.send.HeldTx.mayHold(NativeBridge.heldTransactionHeight(it)) }"),
        )
        assertTrue("each marked send is removed", settle.contains("remove = { NativeBridge.removeTransaction(it) }"))
        assertTrue(
            "the marks go only on a checkpoint WRITTEN by this wallet's persister",
            settle.contains(
                "save = { WalletTxPersister(this@SyncService, scope = walletScope).persistCheckpoint { stoodDownForWipe } == WalletTxPersister.Result.WRITTEN }",
            ),
        )
        assertTrue("a settle that throws counts as held", settle.contains("}.getOrDefault(true) runCatching {"))
        assertTrue("the answer is negated: settleAtLoad says 'none held'", settle.contains("val rolledBackHeld = runCatching { !app.aroundtheblock.wallet.core.RolledBackSends("))
    }

    @Test fun `the placement is noted, then the load-time arm is told what the settle found`() {
        val s = statementFrom("val rolledBackHeld = runCatching {")
        val note = s.indexOf("app.aroundtheblock.wallet.core.send.InFlightSend.noteLoaded(this@SyncService, walletScope)")
        val arm = s.indexOf("app.aroundtheblock.wallet.core.sync.SendHistory.armAtLoad(")
        assertTrue("noteLoaded runs at load", note >= 0)
        assertTrue("before the load-time arm", arm > note)
        val args = s.substring(arm)
        assertTrue("armAtLoad hears the settle's answer", args.contains("rolledBackHeld = rolledBackHeld,"))
        assertTrue(
            "and whether the wallet is above the limit",
            args.contains("overCheckpointLimit = app.aroundtheblock.wallet.core.sync.SendHistory.overCheckpointLimit(this@SyncService, walletScope)"),
        )
    }

    @Test fun `atSendTip passes the rescan state and the unrecovered band`() {
        assertTrue(sync.code.contains("private fun atSendTip(): Boolean = atSendTip(this, walletScope)"))
        val at = sync.code.indexOf("internal fun atSendTip(context: android.content.Context, scope: WalletScope): Boolean")
        assertTrue("atSendTip not found", at >= 0)
        val body = sq(at until minOf(sync.code.length, at + 1_200)).substringBefore("const val CHANNEL_ID")
        // The tip is the core's one function over live reads (a read that throws is "not at the tip", tested there):
        // nothing here catches, defaults or decides.
        assertTrue("atSendTip is exactly SyncTip.atTipNow", body.startsWith("internal fun atSendTip(context: android.content.Context, scope: WalletScope): Boolean = app.aroundtheblock.wallet.core.sync.SyncTip.atTipNow("))
        assertTrue("no default of its own", !body.contains("getOrDefault") && !body.contains("runCatching") && !body.contains("catch"))
        assertTrue("a rescan in progress is not the tip", body.contains("bridgeRescanning = { NativeBridge.isBridgeRescanning() },"))
        assertTrue(
            "an unrecovered compact-filter band is not the tip",
            body.contains("unrecoveredBand = { app.aroundtheblock.wallet.core.sync.CfAbandonmentStore.unrecoveredBand(context, scope) != null },"),
        )
        assertTrue("headers", body.contains("headerHeight = { NativeBridge.getLastBlockHeight() },"))
        assertTrue("the newest checkpoint", body.contains("newestCheckpoint = LATEST_CHECKPOINT_HEIGHT,"))
        assertTrue("peers", body.contains("peerHeight = { NativeBridge.getEstimatedBlockHeight() },"))
        assertTrue("scan frontier", body.contains("scanFrontier = { NativeBridge.getLowestNeededHeight() },"))
    }

    // ── PR 343 final review: each decision below lives in a pure function with its own test; the service only
    //    passes what it read. Forcing any of them to a constant here used to leave every test green. ──

    @Test fun `the load-time arm is told what the start found of the checkpoint, by the pure function`() {
        val s = statementFrom("val rolledBackHeld = runCatching {")
        val inputs = s.indexOf("val sendHistoryLoad = sendHistoryLoadInputs(shortRestoreDeclared, cfResetReason)")
        val arm = s.indexOf("app.aroundtheblock.wallet.core.sync.SendHistory.armAtLoad(")
        assertTrue("the inputs come from sendHistoryLoadInputs, with this start's own readings", inputs >= 0)
        assertTrue(inputs < arm)
        val args = s.substring(arm)
        assertTrue("whether the checkpoint loaded whole", args.contains("loadedWhole = sendHistoryLoad.loadedWhole,"))
        assertTrue(
            "whether the checkpoint was short or missing (the key is then removed)",
            args.contains("checkpointClearsHistory = sendHistoryLoad.checkpointClearsHistory,"),
        )
        assertTrue("the checkpoint's presence", args.contains("hasCheckpoint = hasTransactionCheckpoint,"))
        // The two readings are this start's: the short-restore record and the preflight's reason.
        assertTrue(sync.code.contains("val cfResetReason = transactionCheckpointResetReason(shortRestoreDeclared != null)"))
        assertEquals("one load-time arm", 1, Regex("""SendHistory\.armAtLoad\(""").findAll(sync.code).count())
    }

    @Test fun `places 2 and 3 go through the core's one order, with the tip and the writer's answer`() {
        val at = sync.code.indexOf("private fun armSendHistoryAtTipTended(writerRefusedOverLimit: Boolean)")
        assertTrue("armSendHistoryAtTipTended not found", at >= 0)
        val body = sq(sync.blockAt(sync.code.indexOf('{', at))!!)
        assertTrue(body.contains("app.aroundtheblock.wallet.core.sync.SendHistory.armAtTipTended("))
        assertTrue("the tip is read now", body.contains("atTip = atSendTip(),"))
        assertTrue("the writer's answer is passed, not decided here", body.contains("writerRefusedOverLimit = writerRefusedOverLimit,"))
        assertTrue("this wallet", body.contains("scope = walletScope,"))
        assertTrue("a wipe stands it down", body.contains("if (stoodDownForWipe) return"))
        // The two places differ only in what they say of the writer.
        val code = KotlinSourceGate.squeeze(sync.code)
        assertTrue(
            "place 3 passes this session's writer answer",
            code.contains(
                "private fun armSendHistoryOverLimitAtTip() = armSendHistoryAtTipTended(writerRefusedOverLimit = lastCheckpointResult == WalletTxPersister.Result.REFUSED_OVER_LIMIT)",
            ),
        )
        assertTrue(
            "place 2 passes false",
            code.contains("private fun armSendHistoryAtTip() = armSendHistoryAtTipTended(writerRefusedOverLimit = false)"),
        )
        // Nothing in the service asks a place, or tends "at the tip", around that order.
        assertEquals("place 2 is asked only inside the core's order", 0, Regex("""SendHistory\.armAtTip\(""").findAll(sync.code).count())
        assertEquals("place 3 is asked only inside the core's order", 0, Regex("""SendHistory\.armOverLimitAtTip\(""").findAll(sync.code).count())
        assertEquals("the at-the-tip tending pass is the core's", 0, Regex("""InFlightSend\.tend\([^)]*atTip\s*=\s*true""").findAll(sync.code).count())
        assertEquals(1, Regex("""SendHistory\.armAtTipTended\(""").findAll(sync.code).count())
    }

    @Test fun `the sweep's wait on an absent send is the core's rule, over the record as it was read`() {
        val at = sync.code.indexOf("val inFlight = runCatching { app.aroundtheblock.wallet.core.send.InFlightSend.load(this, walletScope) }")
        assertTrue("the sweep reads the in-flight record, keeping a failed read as a failure", at >= 0)
        val after = KotlinSourceGate.squeeze(sync.code.substring(at, minOf(sync.code.length, at + 600)))
        assertTrue(
            "an unreadable record makes every send wait: the rule is InFlightSend.sweepWaits, handed the Result itself",
            after.contains(
                "val waitsAbsent: (String) -> Boolean = { txid -> app.aroundtheblock.wallet.core.send.InFlightSend.sweepWaits(inFlight, txid, store::intentWaits) }",
            ),
        )
    }
}
