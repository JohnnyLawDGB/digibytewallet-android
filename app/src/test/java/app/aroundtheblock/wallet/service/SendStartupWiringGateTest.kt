package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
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
        assertTrue("held is read from the wallet", settle.contains("holds = { NativeBridge.heldTransactionHeight(it) >= 0L }"))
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
        val at = sync.code.indexOf("private fun atSendTip(): Boolean")
        assertTrue("atSendTip not found", at >= 0)
        val body = sq(at until minOf(sync.code.length, at + 1_200)).substringBefore("}.getOrDefault(false)")
        assertTrue(body.contains("SyncTip.atTip("))
        assertTrue("a rescan in progress is not the tip", body.contains("bridgeRescanning = NativeBridge.isBridgeRescanning(),"))
        assertTrue(
            "an unrecovered compact-filter band is not the tip",
            body.contains("unrecoveredBand = app.aroundtheblock.wallet.core.sync.CfAbandonmentStore.unrecoveredBand(this, walletScope) != null,"),
        )
        assertTrue("headers", body.contains("headerHeight = NativeBridge.getLastBlockHeight(),"))
        assertTrue("peers", body.contains("peerHeight = NativeBridge.getEstimatedBlockHeight(),"))
        assertTrue("scan frontier", body.contains("scanFrontier = NativeBridge.getLowestNeededHeight(),"))
    }
}
