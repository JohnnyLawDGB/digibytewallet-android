package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TX-QUEUE PR 7: the sync watchdogs leave a rescan the user started to run. A rescan leaves the scan frontier where it
 * was, so to the watchdogs it looked frozen while the headers climbed: the tip-stall watchdog re-requested headers and
 * pinned a peer every 3 minutes and recreated the manager near the saved tip at 40 minutes, and the BIP158 watchdog
 * deleted the filter headers and recreated it once the headers climbed. The two loops are replayed here poll by poll
 * with the real policy functions, as SyncService runs them, around the one question they now ask first.
 */
class UserRescanWatchdogTest {

    private val minute = 60_000L
    private val scan = 23_000_000L                 // the scan frontier: frozen throughout
    private val top = 24_600_000L                  // where the headers stood, and where the peers are

    /** What fired over [minutes] of tip-stall polls, from a scan frozen 20 minutes, a rescan, then headers at [perSecond]. */
    private fun tipStall(standDown: Boolean, minutes: Int, perSecond: Long = 80L): List<String> {
        val rescan = UserRescan()
        var now = 20 * minute
        var mark = top
        var state = initialTipStallState(tip = mark, scan = scan, nowMs = 0L).step(mark, scan, now)
        rescan.started(from = top, manager = 1L, nowMs = now)
        mark = 22_000_000L                         // where the rescan went back to
        var lastTier2 = 0L; var lastFast = 0L
        val fired = mutableListOf<String>()
        repeat(minutes) { i ->
            now += minute; mark = minOf(top, mark + perSecond * 60)
            if (standDown && rescan.look(now, mark, manager = 1L, atTip = false)) {
                state = initialTipStallState(tip = mark, scan = scan, nowMs = now)
                return@repeat
            }
            state = state.step(tipNow = mark, scanNow = scan, nowMs = now)
            val window = isConvoyWindowFull(mark, scan)
            when {
                (!standDown || destructiveRecoveryAllowed(rescan.from())) && shouldForceReconnectOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, state.tier1Fired, 0) &&
                    now - lastTier2 >= 60 * minute -> { fired += "recreate@$i"; lastTier2 = now; state = state.copy(tier1Fired = false) }
                shouldRerequestHeadersOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window) && !state.tier1Fired ->
                    { fired += "rerequest@$i"; state = state.copy(tier1Fired = true) }
                shouldFastRecoverOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, 3 * minute) &&
                    now - lastFast >= 3 * minute -> { fired += "pin@$i"; lastFast = now }
            }
        }
        return fired
    }

    @Test fun `the tip-stall watchdog does nothing for an hour of a rescan that climbs at 80 headers a second`() {
        assertEquals(emptyList<String>(), tipStall(standDown = true, minutes = 60))
        val without = tipStall(standDown = false, minutes = 60)
        assertTrue("the replay sees what the watchdog did before: $without", without.any { it.startsWith("recreate") } && without.any { it.startsWith("pin") })
    }

    /**
     * A hostile peer that sends headers just above the old floor, 21 a second, through a 2,000,000-header rescan (a
     * year-old wallet; at that rate it would take 26 hours). Every window is slow, so the light recoveries run from the
     * first, and four slow windows end the rescan: the manager is rebuilt on the watchdog's own schedule after that.
     */
    @Test fun `a peer that keeps a rescan just above the floor cannot hold the rebuild off for long`() {
        val fired = tipStall(standDown = true, minutes = 360, perSecond = 21L)
        val recreate = fired.firstOrNull { it.startsWith("recreate") }?.substringAfter('@')?.toInt()
        assertTrue("rebuilt within 90 minutes: $fired", recreate != null && recreate <= 90)
        assertTrue("light recoveries ran before it: $fired", fired.first().startsWith("pin") || fired.first().startsWith("rerequest"))
    }

    @Test fun `it resumes, with fresh clocks, when the rescan is over`() {
        // 2,600,000 headers at 300 a second: back in about 145 minutes. Its clocks then start again: its fast tier waits its own 3 minutes.
        val fired = tipStall(standDown = true, minutes = 200, perSecond = 300L)
        assertTrue(fired.toString(), fired.isNotEmpty() && fired.first().substringAfter('@').toInt() >= 144 + 3)
    }

    @Test fun `a rescan that stops climbing hands back to the watchdog within five minutes`() {
        val rescan = UserRescan()
        rescan.started(top, 1L, 0L)
        var now = 0L
        assertTrue(rescan.look(now, 22_000_100L, 1L, false))
        repeat(4) { now += minute; assertTrue(rescan.look(now, 22_000_100L, 1L, false)) }
        now += minute; assertEquals("a window with no climb", false, rescan.look(now, 22_000_100L, 1L, false))
        assertEquals("the rescan itself has not been given up yet", top, rescan.from())
        now += 1; rescan.look(now, 22_000_100L, 1L, false); assertEquals("five minutes without a header: it has stopped", null, rescan.from())
    }

    /** The BIP158 watchdog's destructive branch, which deletes the filter headers, over the same hour. */
    @Test fun `the BIP158 watchdog does not delete the filter headers while the rescan climbs`() {
        fun run(standDown: Boolean): Int {
            val rescan = UserRescan(); rescan.started(top, 1L, 0L)
            var now = 0L; var mark = 22_000_000L; var cfNetProgress = 0L; var scanProgress = 0L; var fired = 0
            repeat(240) {
                now += 15_000L; mark += 80 * 15
                if (standDown && rescan.look(now, mark, 1L, false)) { cfNetProgress = now; scanProgress = now; return@repeat }
                if (shouldRecoverFrozenCf(true, now - cfNetProgress, 22_000_000, false, now - scanProgress, 0)) { fired++; cfNetProgress = now; scanProgress = now }
            }
            return fired
        }
        assertEquals(0, run(standDown = true))
        assertTrue("the replay sees the deletion it stands down from", run(standDown = false) > 0)
    }

    /**
     * A peer that drips headers, below the rate the stand-down needs: the stand-down ends after its first window, but the
     * rescan runs on, and the BIP158 watchdog neither deletes the filter headers nor rebuilds the manager while it does.
     * When the drip stops the rescan ends five minutes later, and the deletion comes on the watchdog's own schedule, whose
     * clocks have run since the stand-down ended.
     */
    private fun bip158WithDrip(gate: Boolean): List<Int> {
        val rescan = UserRescan(); rescan.started(top, 1L, 0L)
        var now = 0L; var mark = 22_000_000L; var cfNetProgress = 0L; var scanProgress = 0L
        val fired = mutableListOf<Int>()
        dripEnded = 0
        for (poll in 1..480) {                                   // two hours of 15-second polls
            now += 15_000L
            if (poll <= 240 && poll % 16 == 0) mark += 1         // one header every four minutes, for an hour
            val standing = rescan.look(now, mark, 1L, false)
            if (dripEnded == 0 && rescan.from() == null) dripEnded = poll
            if (standing) { cfNetProgress = now; scanProgress = now; continue }
            val destructiveOk = !gate || destructiveRecoveryAllowed(rescan.from())
            if (destructiveOk && shouldRecoverFrozenCf(true, now - cfNetProgress, 22_000_000, false, now - scanProgress, 0)) {
                fired += poll; cfNetProgress = now; scanProgress = now
            }
            val tipStallDestructive = !gate || destructiveRecoveryAllowed(rescan.from())
            if (tipStallDestructive && shouldForceReconnectOnStall(8, now - scanProgress, now - scanProgress, false, true, 0)) fired += -poll
        }
        return fired
    }

    private var dripEnded = 0

    @Test fun `a dripping peer cannot steer the watchdogs into throwing the rescan away`() {
        val fired = bip158WithDrip(gate = true)
        val end = dripEnded
        // A drip makes every window slow: four of them end the rescan, about 20 minutes (80 polls) in.
        assertTrue("the rescan ended after four slow windows: poll $end", end in 75..90)
        assertTrue("nothing destructive while the rescan ran: $fired", fired.none { kotlin.math.abs(it) < end })
        // The stand-down ended in the first window, so the watchdog's clocks have run since: by the time the rescan is
        // over its 2-minute threshold is long past, and the deletion comes on that very poll.
        assertEquals("the deletion comes as the rescan is over", end, fired.filter { it > 0 }.minOrNull())
        val ungated = bip158WithDrip(gate = false)
        assertTrue("without the gate the drip lets it delete and rebuild during the rescan: $ungated", ungated.any { kotlin.math.abs(it) < dripEnded })
    }

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())
    private fun body(start: String): String = sync.code.substring(sync.code.indexOf(start)).let { it.substring(0, it.indexOf("\n    }\n")) }

    @Test fun `both loops ask first, and every recreate ends the rescan`() {
        for ((loop, first) in listOf("private fun startTipStallWatchdog()" to "state = state.step(", "private fun startBip158Watchdog(" to "val cfTipNow")) {
            val b = body(loop)
            val ask = b.indexOf("if (userRescanRunning()) {")
            assertTrue(loop, ask >= 0 && ask < b.indexOf(first))
            assertTrue(loop, b.substring(ask, b.indexOf(first)).contains("continue"))
        }
        assertTrue("a peer it pinned is let go", body("private fun startTipStallWatchdog()").let { it.substring(it.indexOf("if (userRescanRunning()) {")) }
            .substringBefore("state = initialTipStallState").contains("runCatching { NativeBridge.clearPinnedPeer() }"))
        // The BIP158 loop's own clocks start again on a stand-down (this file's replay keeps a copy of that line).
        assertTrue(body("private fun startBip158Watchdog(").contains(
            "cfNetProgressMs = standDownMs; scanProgressMs = standDownMs; lastBlockProgressMs = standDownMs\n                    continue"))
        val tip = body("private fun startTipStallWatchdog()")
        assertTrue("the tip-stall recreate waits for the rescan", tip.contains("if (destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from()) && shouldForceReconnectOnStall("))
        val bip = body("private fun startBip158Watchdog(")
        assertTrue(bip.contains("val destructiveOk = destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from())"))
        for (call in listOf("if (destructiveOk && shouldRecoverFrozenCf(", "if (destructiveOk && shouldHealCorruptFilterChain(", "when (if (!destructiveOk) PostTimeoutAction.STAY_ON_FILTERS else decidePostTimeoutAction("))
            assertTrue(call, bip.contains(call))
        assertEquals("every destructive branch is gated", 1, Regex("""shouldRecoverFrozenCf\(""").findAll(bip).count())
        val recreate = body("private suspend fun recreatePeerManagerResumingNearTip(")
        assertTrue(recreate.contains("UserRescan.PROCESS.end()"))
        assertTrue(body("private fun userRescanRunning()").contains("manager = runCatching { NativeBridge.peerManagerGeneration() }.getOrNull()"))
    }
}
