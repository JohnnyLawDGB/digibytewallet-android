package app.aroundtheblock.wallet.core.send

import org.junit.Assert.assertEquals
import org.junit.Test

/** TX-QUEUE (PR 4): the platform's reading of the core's send gate, and the one admission question. */
class SendGateTest {

    private val txid = "ab".repeat(32)

    @Test fun `the native answer parses into the gate's three states`() {
        assertEquals(SendGate.State.Open, SendGate.parse("0:0:-"))
        assertEquals(SendGate.State.Waiting(txid, 2), SendGate.parse("1:2:$txid"))
        assertEquals(SendGate.State.HistoryIncomplete, SendGate.parse("2:0:-"))
    }

    @Test fun `anything unexpected is unknown, never open`() {
        for (raw in listOf(null, "", "0", "0:0", "3:0:-", "1:3:$txid", "1:-1:$txid", "1:1:-", "1:1:${"AB".repeat(32)}", "1:1:abc", "x:0:-")) {
            assertEquals("for $raw", SendGate.State.Unknown, SendGate.parse(raw))
        }
    }

    @Test fun `a native library that cannot answer is unknown`() {
        assertEquals(SendGate.State.Unknown, SendGate.read { throw UnsatisfiedLinkError("no core-lib") })
        assertEquals(SendGate.State.Unknown, SendGate.read { throw IllegalStateException("no wallet") })
        assertEquals(SendGate.State.Open, SendGate.read { "0:0:-" })
    }

    @Test fun `only an open gate and a settled account scan start a send`() {
        assertEquals(SendAdmission.Answer.Start, SendAdmission.answer(true, SendGate.State.Open))
        assertEquals(SendAdmission.Answer.Wait(txid, 1), SendAdmission.answer(true, SendGate.State.Waiting(txid, 1)))
        assertEquals(SendAdmission.Answer.HistoryIncomplete, SendAdmission.answer(true, SendGate.State.HistoryIncomplete))
        assertEquals("an unreadable gate refuses", SendAdmission.Answer.HistoryIncomplete, SendAdmission.answer(true, SendGate.State.Unknown))
        assertEquals("the account scan is asked first", SendAdmission.Answer.AccountScan, SendAdmission.answer(false, SendGate.State.Open))
    }

    @Test fun `a sweep waits for the history but not for the wallet's own last send`() {
        assertEquals(SendAdmission.Answer.Start, SendAdmission.answer(true, SendGate.State.Waiting(txid, 0), spendsWalletCoins = false))
        assertEquals(SendAdmission.Answer.HistoryIncomplete,
            SendAdmission.answer(true, SendGate.State.HistoryIncomplete, spendsWalletCoins = false))
        assertEquals(SendAdmission.Answer.HistoryIncomplete,
            SendAdmission.answer(true, SendGate.State.Unknown, spendsWalletCoins = false))
    }

    // ── review of PR 4: no count the wallet cannot stand behind (design 5.2, 6.6) ──

    @Test fun `a send with a height that reads 0 is catching up, not 0 of 3`() {
        val wait0 = SendAdmission.Answer.Wait(txid, 0)
        org.junit.Assert.assertTrue("a manager start or a rescan lowered the mark", SendAdmission.catchingUp(wait0) { 24_000_000L })
        org.junit.Assert.assertTrue("a height that cannot be read shows no count", SendAdmission.catchingUp(wait0) { throw UnsatisfiedLinkError("x") })
        org.junit.Assert.assertFalse("a send with no height yet: 0 of 3 is true", SendAdmission.catchingUp(wait0) { 0L })
        org.junit.Assert.assertFalse("1 of 3 is a count the wallet stands behind", SendAdmission.catchingUp(SendAdmission.Answer.Wait(txid, 1)) { 24_000_000L })
        org.junit.Assert.assertFalse(SendAdmission.catchingUp(SendAdmission.Answer.HistoryIncomplete) { 24_000_000L })
    }
}
