package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate: the stranded-send sweep decides what to re-publish through [StrandedSendSelector]
 * and settles, in the store, every recorded send the wallet holds at a confirmed height — so a
 * confirmed send is never re-published and leaves the sweep's working set. The sweep used to read
 * the wallet's recent-transaction window on its own and re-published every recorded send the
 * window did not list; a confirmed send that had aged out of the window was re-published every
 * 90 s for as long as the wallet ran (Note 8, 2026-09-26). The decision itself is covered by
 * [StrandedSendSelectorTest]; this pins that the sweep consults it, acts on its settlements, and
 * counts its attempts.
 */
class StrandedSweepSettlesConfirmedGateTest {

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())

    private val sweep: IntRange
        get() {
            val at = sync.code.indexOf("private suspend fun rebroadcastStrandedSends()")
            assertTrue("rebroadcastStrandedSends not found", at >= 0)
            return at until sync.code.indexOf("\n    }\n", at)
        }

    @Test fun `the sweep takes its selection from the selector, over the pending records`() {
        val selects = sync.calls("StrandedSendSelector.select", sweep)
        assertEquals("the sweep must ask the selector exactly once", 1, selects.size)
        assertEquals(
            listOf("sends", "{ NativeBridge.heldTransactionHeight(it) }", "store::sweepAttempts", "now", "canTellMissing", "store.missingTxids()", "waitsAbsent",
                // PR 8: what a cancel says decides a send; a marks file that cannot be read decides nothing.
                "cancelDecides = { cancels == null || cancels.cancelOf(it) != null || cancels.has(app.aroundtheblock.wallet.core.send.SendMarks.Kind.LATER, it) }",
                "isCancel = { cancels == null || cancels.cancelMadeBy(it) != null }"),
            selects.single().arguments,
        )
        assertEquals("the sweep asks for its sends once", 1, sync.calls("strandedSweepSends", sweep).size)
        assertTrue("the sweep reads the 100-row list again", sync.calls("NativeBridge.getTransactionDetails", sweep).isEmpty())
        assertTrue("the sweep still parses the transaction list on its own", sync.calls("split", sweep).isEmpty())
    }

    @Test fun `the sweep settles what the selector settles and counts every attempt`() {
        val settles = sync.calls("store.markSettled", sweep)
        assertEquals("the sweep must settle a decided send exactly once", 1, settles.size)
        assertEquals(listOf("txid"), settles.single().arguments)
        val notes = sync.calls("store.noteSweepAttempt", sweep)
        assertEquals("the sweep must count an attempt exactly once", 1, notes.size)
        assertEquals(listOf("txid", "now"), notes.single().arguments)
        val publishes = sync.calls("SendOrder.republishStranded", sweep)
        assertEquals(1, publishes.size)
        // PR 7: the group's turn is counted by the order itself, just before the first publish (SendOrderTest).
        assertTrue(publishes.single().arguments.contains("onTaken = { store.noteSweepAttempt(txid, now) }"))
        assertTrue("a send is settled before anything is published", settles.single().range.first < publishes.single().range.first)
    }

    /** TX-QUEUE PR 5 (design 6.7): a send the wallet lacks is decided only with the history complete and the wallet
     *  at the tip, is marked missing in the store and nothing else, and not for an order running or taken back. */
    @Test fun `the sweep marks a missing send only at the tip, and settles none for being absent`() {
        val body = sync.code.substring(sweep)
        assertTrue(Regex("""val canTellMissing = runCatching \{ NativeBridge\.isSendHistoryComplete\(\) \}\.getOrDefault\(false\) && atSendTip\(\)""").containsMatchIn(body))
        val branch = sync.branchesOn("decision.action == StrandedSendSelector.Action.MARK_MISSING", sweep).single()
        val code = sync.code.substring(branch)
        assertEquals(1, sync.calls("store.markMissing", sweep).size)
        assertEquals(1, sync.calls("store.markMissing", branch).size)
        assertTrue(code.contains("if (marked != null && txid !in marked && !app.aroundtheblock.wallet.core.send.SendOrder.inProgress(txid))"))
        assertTrue(code.trimEnd().removeSuffix("}").trimEnd().endsWith("continue"))
        assertTrue(branch.last < sync.calls("SendOrder.republishStranded", sweep).single().range.first)
    }

    /** Only [StrandedSendSelector.Action.REPUBLISH] reaches the publish: a send held as invalid is examined for
     *  removal and goes no further. */
    @Test fun `a send that is only examined is not published`() {
        val body = sync.code.substring(sweep)
        val stop = body.indexOf("if (decision.action != StrandedSendSelector.Action.REPUBLISH) continue")
        assertTrue(stop >= 0)
        assertTrue(stop > body.indexOf("InvalidSendRemoval.mayRemove"))
        assertTrue(stop < body.indexOf("SendOrder.republishStranded"))
    }

    /** The marks of confirmed sends go even when the sweep has nothing to sweep. */
    @Test fun `marks are pruned before the sweep can return for having no sends`() {
        val body = sync.code.substring(sweep)
        val prune = body.indexOf("SendNotices.prune(this, walletScope)")
        assertTrue(prune >= 0 && prune < body.indexOf("if (sends.isEmpty()) return"))
        assertTrue(body.indexOf("if (stoodDownForWipe) return") in 0 until prune)
        assertTrue(Regex("strandedSweepSends\\(\\)\\.isNotEmpty\\(\\) \\|\\|\\s+app\\.aroundtheblock\\.wallet\\.core\\.send\\.SendMarks\\(this@SyncService, walletScope\\)\\.namesSends\\(\\)").containsMatchIn(sync.code))
    }

    /** Every removal goes through the one that writes its "removed" mark first (design 6.5). */
    @Test fun `the sweep removes a send only through the marked removal`() {
        assertEquals(2, sync.calls("removeSendMarked", sweep).size)
        assertTrue(sync.calls("NativeBridge.removeTransaction", sweep).isEmpty())
        // The one direct removal left is the start's, of a send the user was told was never sent.
        assertEquals(1, sync.calls("NativeBridge.removeTransaction").size)
        // Records are dropped only for a removal that is saved, and a removal not saved is saved again at the end.
        assertEquals(2, sync.branchesOn("removed is app.aroundtheblock.wallet.core.send.SendRemoval.Outcome.Done", sweep).size)
        assertEquals(2, sync.calls("removed.txids.forEach", sweep).size)
        assertEquals(2, sync.code.substring(sweep).split("if (removed is app.aroundtheblock.wallet.core.send.SendRemoval.Outcome.NotSaved) dropped = true").size - 1)
        val helper = sync.range("private fun removeSendMarked(", "\n    }\n")!!
        assertTrue(sync.code.substring(helper).contains("SendRemoval.remove(this, walletScope, txid, stop = { stoodDownForWipe || app.aroundtheblock.wallet.core.WipeGuard.wiping })"))
        val manager = KotlinSourceGate.of(File("../core/src/main/java/app/aroundtheblock/wallet/core/WalletManager.kt").readText())
        assertTrue(manager.calls("NativeBridge.removeTransaction").isEmpty())
        assertEquals(1, manager.calls("SendRemoval.remove").size)
    }

    @Test fun `the sweep publishes a send once per sweep, under the store's count`() {
        // The retry is the next sweep, bounded by the persisted count — not a loop of publishes
        // fifteen seconds apart inside one sweep (Note 8, 2026-09-26: a pending send was
        // submitted at :23, :38 and :53 while its earlier publish still awaited a verdict).
        val body = sync.code.substring(sweep)
        assertTrue("the sweep still loops over publishes within one sweep", !body.contains("for (attempt"))
        assertEquals("the sweep publishes once", 1, sync.calls("SendOrder.republishStranded", sweep).size)
        assertEquals("the attempt the sweep logs is the store's", 1, sync.calls("store.sweepAttempts", sweep).size)
    }

    @Test fun `nothing in the service sweeps over settled records`() {
        assertTrue("SyncService still reads every recorded send, settled or not", sync.calls("allTxids").isEmpty())
        assertEquals("the timer gate and the sweep read one set", 1, sync.calls("pendingTxids").size)
        val one = sync.range("private fun strandedSweepSends(", "\n\n")!!
        assertTrue(sync.code.substring(one).contains("InFlightSend.sweepLooksAt(store.pendingTxids() + store.missingTxids(), inFlight)"))
        assertEquals("the timer gate and the sweep", 2, sync.calls("strandedSweepSends").count { it.range.first !in one })
    }

    /**
     * Review 3 (TX-QUEUE design 5.6): an intent of this process, and the send of a D7 in-flight record, wait for
     * the wallet instead of being settled on absence; and a send marked "rolled back" (the user was told nothing
     * was sent) is never published by the sweep, nor anything while the marks cannot be read.
     */
    @Test fun `the sweep keeps what the wallet may still hold and never publishes a rolled-back send`() {
        val body = sync.code.substring(sweep)
        // The wait is the core's one rule (InFlightSend.sweepWaits, tested there), handed the record as it was read
        // and the intent's own question.
        assertTrue("the intent's wait is asked", body.contains("InFlightSend.sweepWaits(inFlight, txid, store::intentWaits)"))
        assertTrue("the in-flight record's txid waits", body.contains("InFlightSend.load(this, walletScope)"))
        val marks = sync.calls("RolledBackSends", sweep)
        assertEquals("the marks are read once per sweep", 1, marks.size)
        val publish = sync.calls("SendOrder.republishStranded", sweep).single()
        assertTrue(marks.single().range.first < publish.range.first)
        assertTrue("an unreadable mark set publishes nothing",
            Regex("""if\s*\(\s*marked\s*==\s*null\s*\|\|\s*txid\s+in\s+marked\s*\)""").containsMatchIn(body))
        assertTrue("a waiting send is skipped", Regex("""Action\.WAIT""").containsMatchIn(body))
    }

    /**
     * Review 4 (TX-QUEUE design 5.6): the sweep's publish is the order's own guarded one (under the save lock, the
     * marks read inside it, never while the send's order runs), and the sweep skips a send whose order runs before
     * it counts an attempt. Its behaviour is pinned in SendOrderTest; this pins that the sweep uses it.
     */
    @Test fun `the sweep publishes only through the order's guarded republish`() {
        val body = sync.code.substring(sweep)
        assertTrue("the sweep publishes the bridge directly", sync.calls("NativeBridge.publishTransaction", sweep).isEmpty())
        val republish = sync.calls("SendOrder.republishStranded", sweep).single()
        // Asked twice: before a missing mark, and before the publish.
        assertEquals(2, sync.calls("SendOrder.inProgress", sweep).size)
        val running = sync.calls("SendOrder.inProgress", sweep).last()
        val note = sync.calls("store.noteSweepAttempt", sweep).single()
        assertTrue("a running order's send is counted as an attempt", running.range.first < note.range.first)
        assertTrue(note.range.first in republish.range)
    }

    /** PR 7 (design 6.1): one plan for the whole sweep, and one wait for each group that put something on the wire. */
    @Test fun `the sweep publishes parents first, nothing twice, and waits once for a group`() {
        val body = sync.code.substring(sweep)
        val args = sync.calls("SendOrder.republishStranded", sweep).single().arguments
        assertTrue(args.contains("planned = published"))
        assertTrue(args.contains("onPublished = { published += it }"))
        assertTrue("a missing send that came back would be resent by itself", args.contains("mayCarry = { it !in store.missingTxids() }"))
        assertTrue("the plan is the sweep's, not one send's", body.indexOf("val published = mutableListOf<String>()") in 0 until body.indexOf("for (decision in decisions)"))
        assertEquals(1, sync.calls("delay", sweep).size)
        val none = body.indexOf("if (published.size == before) continue")
        assertTrue(none in body.indexOf("SendOrder.republishStranded") until body.indexOf("delay(15_000L)"))
    }
}
