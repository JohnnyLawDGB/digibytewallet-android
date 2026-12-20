package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate (TX-QUEUE D5/D7, review 7 of PR #343): the sync loop's work for the history flag runs for a
 * wallet whose `has_synced` was already on at load.
 *
 * `hasReachedSynced` starts from the saved `has_synced`, so everything inside `if (!hasReachedSynced) { … }`
 * never runs for such a wallet. Three things sat there:
 *  - place 3 (`armSendHistoryOverLimitAtTip`), the only place a wallet above the checkpoint limit gets the flag:
 *    one that synced below the limit and then grew past it could never send again;
 *  - the in-flight record's tending (`tendInFlightSend`): never placed, never deleted after 3 confirmations;
 *  - the place-2 "ask again" check, which required `hasReachedSynced` inside a block that required its negation.
 */
class SendHistoryPollGateTest {

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())

    private val loop: IntRange by lazy {
        val start = sync.code.indexOf("while (isActive) {")
        assertTrue("the poll loop not found", start >= 0)
        sync.blockAt(sync.code.indexOf('{', start))!!
    }

    private fun body(fn: String): IntRange {
        val at = sync.code.indexOf("private fun $fn()")
        assertTrue("$fn not found", at >= 0)
        return sync.blockAt(sync.code.indexOf('{', at))!!
    }

    @Test fun `nothing for the history flag stands under !hasReachedSynced alone`() {
        val guarded = sync.branchesOn("!hasReachedSynced", loop)
        for (callee in listOf("tendInFlightSend", "armSendHistoryOverLimitAtTip", "armSendHistoryAtTip", "reaskSendHistoryAfterSync")) {
            for (call in sync.calls(callee, loop)) {
                assertTrue(
                    "$callee is called inside `if (!hasReachedSynced)`, which a wallet with has_synced on at load never runs",
                    guarded.none { call.range.first in it },
                )
            }
        }
    }

    @Test fun `the in-flight record is tended at every poll, under no condition on the sync state`() {
        val tends = sync.calls("tendInFlightSend", loop)
        assertEquals(1, tends.size)
        assertEquals("tendInFlightSend must stand directly in the poll's try block", sync.enclosingBlock(tends.single().range.first),
            sync.enclosingBlock(sync.calls("updateNotification", loop).single().range.first))
    }

    @Test fun `a synced wallet whose flag is off is asked again, for both places`() {
        val off = Regex("""val\s+sendHistoryOff\s*=\s*hasReachedSynced\s*&&""").find(sync.code)
        assertTrue("sendHistoryOff must be hasReachedSynced && (flag off)", off != null && off.range.first in loop)
        assertEquals("the loop's tip block runs for a synced wallet whose flag is off", 1,
            sync.branchesOn("!hasReachedSynced || sendHistoryOff", loop).size)
        val reask = sync.branchesOn("sendHistoryOff", loop)
        assertEquals(1, reask.size)
        assertEquals(1, sync.calls("reaskSendHistoryAfterSync", reask.single()).size)
        val fn = body("reaskSendHistoryAfterSync")
        assertEquals("place 2", 1, sync.calls("armSendHistoryAtTip", fn).size)
        assertEquals("place 3", 1, sync.calls("armSendHistoryOverLimitAtTip", fn).size)
        assertEquals("place 3 needs this session's writer answer", 1, sync.calls("persistWalletTransactionsCheckpoint", fn).size)
    }
}
