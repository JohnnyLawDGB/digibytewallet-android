package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 0 peers by the user's choice is not a fault, and nothing in SyncService counts it as one. */
class WithheldPeersTest {

    private val named = OwnNodeSettings(true, true, false, "node.example", 12024, underTor = true)

    @Test fun `peers are withheld only while exclusive has no address to dial`() {
        assertTrue(OwnNodePlan.withheld(named, pinned = false))
        assertTrue(OwnNodePlan.withheld(named.copy(underTor = false), pinned = false))
        assertTrue(OwnNodePlan.withheld(named.copy(hostPort = null), pinned = false))
        assertFalse("a pinned node that does not answer is a fault", OwnNodePlan.withheld(named, pinned = true))
        assertFalse(OwnNodePlan.withheld(named.copy(publicPeersThisSession = true), pinned = false))
        assertFalse(OwnNodePlan.withheld(named.copy(exclusive = false), pinned = false))
        assertFalse(OwnNodePlan.withheld(named.copy(enabled = false), pinned = false))
        assertFalse("an IPv4 node waits for Tor alone, so a Tor that hangs must still be seen",
            OwnNodePlan.withheld(named.copy(hostPort = "10.0.0.5:12024"), pinned = false))
    }

    @Test fun `a count holds at zero while withheld and starts from zero after`() {
        var n = 0L
        repeat(14) { n = WithheldPeers.counted(n, 1, withheld = false) }
        assertEquals(14L, n)
        repeat(100) { n = WithheldPeers.counted(n, 1, withheld = true) }
        assertEquals(0L, n)
        assertEquals(1L, WithheldPeers.counted(n, 1, withheld = false))
        assertEquals(500L, WithheldPeers.since(100, 500, withheld = true))
        assertEquals(100L, WithheldPeers.since(100, 500, withheld = false))
    }

    @Test fun `the name is asked again at 10 s, doubling to two minutes, and at once for a new question`() {
        val retry = OwnNodeRetry()
        val asked = (0L..600L step 10).filter { retry.due(it * 1000, "a") }
        assertEquals(listOf(0L, 10, 30, 70, 150, 270, 390, 510), asked)
        assertTrue("another node or Tor setting", retry.due(601_000, "b"))
        assertFalse(retry.due(602_000, "b"))
        retry.reset()
        assertTrue("another network", retry.due(603_000, "b"))
        assertTrue("and the wait starts over", retry.due(613_000, "b"))
    }

    // ---- wiring ----

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())

    private fun body(name: String): IntRange {
        val declared = Regex("""fun\s+$name\s*\(""").find(sync.code) ?: error("no fun $name")
        return sync.blockAt(sync.code.indexOf('{', declared.range.last)) ?: error("unbalanced body of $name")
    }

    @Test fun `both Tor fallbacks count 0 peers through the one rule`() {
        val watchdog = sync.calls("WithheldPeers.counted", body("runTorFallbackWatchdog")).single()
        assertEquals("peersWithheld()", watchdog.arguments.last())
        val keepalive = body("runPeerKeepalive")
        val counted = sync.calls("WithheldPeers.counted", keepalive).single()
        assertEquals("withheld", counted.arguments.last())
        val text = sync.code
        assertTrue("withheld is not peersWithheld()",
            Regex("""val\s+withheld\s*=\s*peersWithheld\(\)""").containsMatchIn(text.substring(keepalive.first, counted.range.first)))
        // No other way for either count to grow.
        assertFalse("torReconnectFailures is counted outside the rule",
            Regex("""torReconnectFailures\s*(\+\+|\+=)""").containsMatchIn(text))
        assertTrue("the fallback comes before the count",
            watchdog.range.first < sync.calls("raiseTorFallback", body("runTorFallbackWatchdog")).single().range.first)
    }

    @Test fun `no rebuild while peers are withheld`() {
        val keepalive = body("runPeerKeepalive")
        val skip = sync.branchesOn("withheld", keepalive).single()
        assertEquals(1, sync.calls("lookForOwnNodeAgain", skip).size)
        assertTrue(sync.calls("NativeBridge.forceReconnect", skip).isEmpty())
        assertTrue("the rebuild must come after the withheld branch, in its else",
            sync.calls("NativeBridge.forceReconnect", keepalive).single().range.first > skip.last)
        val regained = body("onNetworkRegained")
        val leaves = sync.branchesOn("peersWithheld()", regained).single()
        assertTrue(sync.code.substring(leaves).contains("return"))
        assertTrue(leaves.last < sync.calls("NativeBridge.forceReconnect", regained).single().range.first)
        assertEquals("the re-kick must not rebuild either", 1,
            sync.calls("lookForOwnNodeAgain", sync.branchesOn("p == 0 && loaded && peersWithheld()").single()).size)
        assertTrue(sync.calls("NativeBridge.forceReconnect", sync.trailingOrArgs()).isEmpty())
    }

    /** Everything handed to [OwnNodeLink], its `dial` included. */
    private fun KotlinSourceGate.trailingOrArgs(): IntRange = calls("OwnNodeLink").single().range

    // OwnNodeLinkTest has the behaviour; here, that SyncService goes by it and hands it the real things.
    @Test fun `SyncService asks OwnNodeLink, and tells it of networks and their loss`() {
        val code = sync.code
        assertTrue(Regex("""fun\s+peersWithheld\(\)\s*:\s*Boolean\s*=\s*ownNode\.withheld\(\)""").containsMatchIn(code))
        assertTrue(Regex("""fun\s+lookForOwnNodeAgain\(\)\s*=\s*ownNode\.lookAgain\(\)""").containsMatchIn(code))
        val dial = sync.trailingOrArgs()
        assertEquals("dial must add the peers and start the sync", 1, sync.calls("injectPeers", dial).size)
        assertEquals(1, sync.calls("NativeBridge.startSync", dial).size)
        val callback = body("registerNetworkRegainedCallback")
        assertEquals(1, sync.calls("ownNode.networkUsable", callback).size)
        assertEquals("the loss of a network is not told", 1, sync.calls("ownNode.networkLost", body("onLost")).size)
    }

    @Test fun `beside public peers only the own node's pin is released`() {
        val commit = body("commitOwnNode")
        val own = sync.branchesOn("plan.notDialled != null && !plan.only", commit).single()
        assertEquals(1, sync.calls("NativeBridge.releaseOwnNodePin", own).size)
        assertTrue("clearPinnedPeer would release a watchdog's pin",
            sync.calls("NativeBridge.clearPinnedPeer", own).isEmpty())
    }

    @Test fun `the sync watchdogs' clocks do not run while peers are withheld`() {
        val tip = body("startTipStallWatchdog")
        val held = sync.branchesOn("peersWithheld()", tip).single()
        assertEquals(1, sync.calls("initialTipStallState", held).size)
        assertTrue("the clocks are set after the step that reads them",
            held.last < sync.code.indexOf("state = state.step(", tip.first))
        val filters = body("startBip158Watchdog")
        for (clock in listOf("startedAt", "cfNetProgressMs", "scanProgressMs", "lastBlockProgressMs", "reanchorAtMs")) {
            assertEquals("$clock keeps running", 1,
                sync.calls("WithheldPeers.since", filters).count { it.arguments == listOf(clock, "lookMs", "withheld") })
        }
        val last = sync.calls("WithheldPeers.since", filters).last().range.last
        assertTrue("a clock is read before it is held", last < sync.code.indexOf("val elapsedMs =", filters.first))
    }
}
