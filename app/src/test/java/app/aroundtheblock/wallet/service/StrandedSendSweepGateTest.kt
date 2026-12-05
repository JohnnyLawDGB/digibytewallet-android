package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.ProductionSources
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PEER-COUNT-FOLLOWUPS: a stranded send is not published again while the only peers are dials in
 * flight. NativeBridge cannot load in a JVM test, so the decision is tested through
 * [StrandedSendSweepGate] with scripted counts, and a source reading holds the wiring: every call
 * of `rebroadcastStrandedSends()` in SyncService is reached through that gate, and no guard in
 * front of it reads the in-flight count.
 */
class StrandedSendSweepGateTest {

    /** Three sockets open, none handshaken: the state over Tor for most of a bootstrap. */
    private val dialsOnly = PeerCounts(inFlight = { 3 }, handshaken = { 0 })

    @Test
    fun `no periodic sweep with only dials in flight`() {
        var storeRead = false
        val due = StrandedSendSweepGate.periodicDue(
            nowMs = 1_000_000L, lastMs = 0L, intervalMs = 90_000L, peers = dialsOnly,
        ) { storeRead = true; true }
        assertFalse("a sweep with only dials in flight would publish to no one", due)
        assertFalse("the store is not opened when no peer can carry a send", storeRead)
    }

    @Test
    fun `the periodic sweep runs once a peer is handshaken`() {
        val ready = PeerCounts(inFlight = { 3 }, handshaken = { 1 })
        assertTrue(StrandedSendSweepGate.periodicDue(1_000_000L, 0L, 90_000L, ready) { true })
        // The other conditions still hold it back.
        assertFalse(StrandedSendSweepGate.periodicDue(50_000L, 0L, 90_000L, ready) { true })
        assertFalse(StrandedSendSweepGate.periodicDue(1_000_000L, 0L, 90_000L, ready) { false })
    }

    @Test
    fun `the start-of-sync wait gives up while peers only dial`() = runTest {
        var paused = 0L
        val sweep = StrandedSendSweepGate.awaitPublishablePeer(dialsOnly, timeoutMs = 10_000L, pollMs = 2_000L) {
            paused += it
        }
        assertFalse("the start-of-sync sweep must not run on dials alone", sweep)
        assertEquals("it waited the whole window", 10_000L, paused)
    }

    @Test
    fun `the start-of-sync wait ends at the first handshake`() = runTest {
        var handshaken = 0
        var polls = 0
        val counts = PeerCounts(inFlight = { 4 }, handshaken = { handshaken })
        val sweep = StrandedSendSweepGate.awaitPublishablePeer(counts, timeoutMs = 150_000L, pollMs = 2_000L) {
            polls++
            if (polls == 3) handshaken = 1
        }
        assertTrue(sweep)
        assertEquals(3, polls)
    }

    // ── Wiring: SyncService reaches every publish through the gate ────────────────────────────

    private val syncService = "app/src/main/java/app/aroundtheblock/wallet/service/SyncService.kt"

    private fun source(): String =
        ProductionSources.files.firstOrNull { it.first == syncService }?.second
            ?: error("$syncService is not a production source; the gate would be reading nothing")

    /** For each call of rebroadcastStrandedSends(), the statements from the guard that leads to it. */
    private fun guardsOfEachCall(text: String): List<String> {
        val lines = text.lines()
        val calls = lines.indices.filter {
            lines[it].contains("rebroadcastStrandedSends()") && !lines[it].contains("fun rebroadcastStrandedSends")
        }
        return calls.map { at ->
            // The guard is the nearest preceding `if (`/`while (` block, read up to the call itself.
            val start = (at downTo maxOf(0, at - 12)).firstOrNull {
                lines[it].trimStart().startsWith("if (") || lines[it].trimStart().startsWith("while (") ||
                    lines[it].contains("serviceScope.launch {")
            } ?: at
            lines.subList(start, at + 1).joinToString("\n")
        }
    }

    @Test
    fun `every stranded-send publish in SyncService is gated on a handshaken peer`() {
        val guards = guardsOfEachCall(source())
        assertEquals("the sweep has two callers: the periodic tick and the start of sync", 2, guards.size)
        for (guard in guards) {
            assertTrue("a sweep call is not behind StrandedSendSweepGate:\n$guard", guard.contains("StrandedSendSweepGate."))
            assertFalse("a sweep call is guarded by the in-flight count:\n$guard", guard.contains("getPeerCount()"))
        }
        val counts = source().lines().filter { it.contains("PeerCounts(") }
        assertTrue("SyncService builds the counts the gate reads", counts.isNotEmpty())
        for (c in counts) {
            assertTrue("the handshaken count is the bridge's handshaken count: $c", c.contains("handshaken = { NativeBridge.getHandshakedPeerCount() }"))
        }
    }

    @Test
    fun `the wiring reader sees the in-flight guard as a failure`() {
        val unfixed = """
            if (now - lastStrandedRebroadcastMs >= STRANDED_REBROADCAST_INTERVAL_MS &&
                NativeBridge.getPeerCount() > 0 &&
                OutgoingTxStore(this@SyncService).pendingTxids().isNotEmpty()
            ) {
                lastStrandedRebroadcastMs = now
                rebroadcastStrandedSends()
            }
            serviceScope.launch {
                var waited = 0
                while (NativeBridge.getPeerCount() <= 0 && waited < 150_000) {
                    delay(2000L); waited += 2000
                }
                if (NativeBridge.getPeerCount() > 0) rebroadcastStrandedSends()
            }
        """.trimIndent()
        val guards = guardsOfEachCall(unfixed)
        assertEquals(2, guards.size)
        assertTrue(guards.all { it.contains("getPeerCount()") && !it.contains("StrandedSendSweepGate.") })
    }
}
