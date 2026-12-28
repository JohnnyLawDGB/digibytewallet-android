package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.sync.SendHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TX-QUEUE D5, place 1 (PR 343 final review): what a start found of the transaction checkpoint, as the load-time
 * arm is told it. Forcing `checkpointClearsHistory` to false in the service left every test green: the saved
 * "history complete" key would then survive a short or missing checkpoint, and a later start, in the middle of the
 * rebuild that follows, could arm the gate at load over a history that is not there. The rule is this pure
 * function now; `SendStartupWiringGateTest` holds that the service passes its two answers and nothing else.
 */
class SendHistoryLoadInputsTest {

    @Test fun `a short checkpoint and a missing one clear the history, and no other reset reason does`() {
        for (reason in CfRestoreResetReason.values()) {
            val clears = reason == CfRestoreResetReason.TRANSACTION_CHECKPOINT_SHORT ||
                reason == CfRestoreResetReason.MISSING_TRANSACTION_CHECKPOINT
            assertEquals("$reason", clears, sendHistoryLoadInputs(null, reason).checkpointClearsHistory)
        }
        assertFalse("no reset: the transactions are as they were saved", sendHistoryLoadInputs(null, null).checkpointClearsHistory)
        assertTrue(sendHistoryLoadInputs(null, CfRestoreResetReason.TRANSACTION_CHECKPOINT_SHORT).checkpointClearsHistory)
        assertTrue(sendHistoryLoadInputs(null, CfRestoreResetReason.MISSING_TRANSACTION_CHECKPOINT).checkpointClearsHistory)
    }

    @Test fun `a recorded short restore is a load that was not whole`() {
        assertTrue(sendHistoryLoadInputs(null, null).loadedWhole)
        assertFalse(sendHistoryLoadInputs(120_000L, CfRestoreResetReason.TRANSACTION_CHECKPOINT_SHORT).loadedWhole)
        assertFalse("an unreadable count is still a short restore", sendHistoryLoadInputs(-1L, null).loadedWhole)
    }

    /** As the service's loader computes the reason: a recorded short restore always gives TRANSACTION_CHECKPOINT_SHORT. */
    @Test fun `the loader's own readings - a short restore removes the saved key and arms nothing`() {
        val shortRestoreDeclared: Long? = 120_000L
        val reason = transactionCheckpointResetReason(shortRestoreDeclared != null)
        val inputs = sendHistoryLoadInputs(shortRestoreDeclared, reason)
        val d = SendHistory.atLoad(
            keyPresent = true, keyOn = true, hasSynced = true, hasCheckpoint = true,
            loadedWhole = inputs.loadedWhole, checkpointClearsHistory = inputs.checkpointClearsHistory, accountScanClear = true,
        )
        assertEquals(SendHistory.LoadDecision(arm = false, removeKey = true), d)
    }

    @Test fun `the loader's own readings - a synced wallet with no checkpoint removes the saved key`() {
        val reason = cfRestoreResetReason(ledger = null, savedBlocks = null, wasSynced = true, hasTransactionCheckpoint = false)
        assertEquals(CfRestoreResetReason.MISSING_TRANSACTION_CHECKPOINT, reason)
        val inputs = sendHistoryLoadInputs(null, reason)
        val d = SendHistory.atLoad(
            keyPresent = true, keyOn = true, hasSynced = true, hasCheckpoint = false,
            loadedWhole = inputs.loadedWhole, checkpointClearsHistory = inputs.checkpointClearsHistory, accountScanClear = true,
        )
        assertEquals(SendHistory.LoadDecision(arm = false, removeKey = true), d)
    }

    @Test fun `the loader's own readings - a whole checkpoint with a saved answer arms, and keeps the key`() {
        val inputs = sendHistoryLoadInputs(null, null)
        val d = SendHistory.atLoad(
            keyPresent = true, keyOn = true, hasSynced = true, hasCheckpoint = true,
            loadedWhole = inputs.loadedWhole, checkpointClearsHistory = inputs.checkpointClearsHistory, accountScanClear = true,
        )
        assertEquals(SendHistory.LoadDecision(arm = true), d)
    }
}
