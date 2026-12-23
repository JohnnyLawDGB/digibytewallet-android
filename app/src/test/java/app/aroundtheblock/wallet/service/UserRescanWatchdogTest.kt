package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.core.send.UserRescan.State
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TX-QUEUE PR 7: the sync watchdogs and a rescan the user started. A rescan leaves the scan frontier where it was, so to
 * the watchdogs it looked frozen while the headers climbed, and their recoveries threw the rescan away. The two loops are
 * replayed here poll by poll with the real policy functions and the real [UserRescan], in the order SyncService runs them
 * (the source assertions at the end hold the service to that order):
 *  1. RUNNING: stand down, clocks at zero, nothing else;
 *  2. a rescan that ended since the last poll: the clocks start from now, once;
 *  3. a move off a slow download peer, when asked for (the tip-stall loop);
 *  4. the policies, the destructive ones only with no rescan running.
 */
class UserRescanWatchdogTest {

    private val minute = 60_000L
    private val floor = 22_000_000L                // where the rescan went back to
    private val top = 24_600_000L                  // where the headers stood, and where the peers are

    /** Headers a minute at minute [m] of the rescan. */
    private fun interface Rate { fun at(m: Int): Long }

    private class Run(val fired: List<String>, val endedAt: Int?, val rotations: Int)

    /** The tip-stall loop, one poll a minute, scan frozen at [scan], from a stall of 20 minutes when Rescan is tapped. */
    private fun tipStall(minutes: Int, rate: Rate, gate: Boolean = true, peerAt: ((Int) -> String)? = null): Run {
        val rescan = UserRescan()
        var now = 20 * minute
        var mark = floor
        val scan = 23_000_000L
        var state = initialTipStallState(tip = top, scan = scan, nowMs = 0L).step(top, scan, now)
        rescan.started(from = top, manager = 1L, nowMs = now)
        var seen = rescan.ends(); var lastTier2 = 0L; var lastFast = 0L; var endedAt: Int? = null; var rotations = 0
        val fired = mutableListOf<String>()
        for (i in 0 until minutes) {
            now += minute; mark = minOf(top, mark + rate.at(i))
            // A swap moves the download to the next peer, unless the test says who it is.
            val st = rescan.look(now, mark, 1L, atTip = false, downloadPeer = peerAt?.invoke(i) ?: "p$rotations")
            if (endedAt == null && rescan.from() == null) endedAt = i
            if (gate && st == State.RUNNING) { state = initialTipStallState(mark, scan, now); continue }
            if (gate && rescan.ends() != seen) { seen = rescan.ends(); state = initialTipStallState(mark, scan, now) }
            if (rescan.takeRotation()) rotations++
            state = state.step(tipNow = mark, scanNow = scan, nowMs = now)
            val window = isConvoyWindowFull(mark, scan)
            when {
                (!gate || destructiveRecoveryAllowed(rescan.from())) &&
                    shouldForceReconnectOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, state.tier1Fired, 0) &&
                    now - lastTier2 >= 60 * minute -> { fired += "recreate@$i"; lastTier2 = now; state = state.copy(tier1Fired = false) }
                shouldRerequestHeadersOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window) && !state.tier1Fired ->
                    { fired += "rerequest@$i"; state = state.copy(tier1Fired = true) }
                shouldFastRecoverOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, 3 * minute) &&
                    now - lastFast >= 3 * minute -> { fired += "pin@$i"; lastFast = now }
            }
        }
        return Run(fired, endedAt, rotations)
    }

    /**
     * The BIP158 loop's frozen-filter recovery (it deletes the filter headers and rebuilds), one poll each 15 seconds.
     * [cfTip]: the filter headers' tip, frozen. [resetOnEnd]: the clocks start again when the rescan ends.
     */
    private fun bip158(polls: Int, perPoll: (Int) -> Long, cfTip: Long, resetOnEnd: Boolean = true, precondition: Boolean = true): Run {
        val rescan = UserRescan(); rescan.started(top, 1L, 0L)
        var now = 0L; var mark = floor; var cfNetProgress = 0L; var scanProgress = 0L; var seen = rescan.ends(); var endedAt: Int? = null
        val fired = mutableListOf<String>()
        for (poll in 1..polls) {
            now += 15_000L
            val before = mark
            mark = minOf(top, mark + perPoll(poll))
            val st = rescan.look(now, mark, 1L, false, "p")
            if (endedAt == null && rescan.from() == null) endedAt = poll
            if (st == State.RUNNING) { cfNetProgress = now; scanProgress = now; continue }
            if (resetOnEnd && rescan.ends() != seen) { seen = rescan.ends(); cfNetProgress = now; scanProgress = now }
            val destructiveOk = destructiveRecoveryAllowed(rescan.from())
            if (destructiveOk && shouldRecoverFrozenCf(mark > before, now - cfNetProgress, cfTip.toInt(), false, now - scanProgress, 0,
                    blockTip = if (precondition) mark else Long.MAX_VALUE, cfTip = cfTip)) {
                fired += "delete@$poll"; cfNetProgress = now; scanProgress = now
            }
        }
        return Run(fired, endedAt, 0)
    }

    // ── a healthy rescan ──

    @Test fun `the tip-stall watchdog does nothing for an hour of a rescan that keeps its pace`() {
        assertEquals(emptyList<String>(), tipStall(60, { 80L * 60 }).fired)
        val without = tipStall(60, { 80L * 60 }, gate = false).fired
        assertTrue("the replay sees what the watchdog did before: $without", without.any { it.startsWith("recreate") } && without.any { it.startsWith("pin") })
    }

    /** No device rate has been measured. A weak phone with honest peers is slow throughout, and never slow by its own measure. */
    @Test fun `an honest weak phone keeps its rescan`() {
        val r = tipStall(90, { 40L * 60 })
        assertNull(r.endedAt); assertEquals(emptyList<String>(), r.fired); assertEquals(0, r.rotations)
        // In the low band: two moves, then the third peer's rate is the phone's own, and the stand-down is whole again.
        for (perSecond in listOf(15L, 6L, 5L)) {
            val low = tipStall(180, { perSecond * 60 })
            assertNull("$perSecond/s: not ended", low.endedAt)
            assertEquals("$perSecond/s: two peers moved off", 2, low.rotations)
            assertTrue("$perSecond/s: no rebuild: ${low.fired}", low.fired.none { it.startsWith("recreate") })
            assertTrue("$perSecond/s: light recoveries ran in the band: ${low.fired}", low.fired.isNotEmpty())
        }
    }

    // ── a peer that slows the rescan ──

    /** Fast first, then a trickle from one peer: a move off it is asked for, and the rebuild comes last. */
    @Test fun `a peer that drops to a trickle is moved off first, and the rebuild comes only after the rescan has ended`() {
        val r = tipStall(240, { m -> if (m < 30) 80L * 60 else 3L * 60 }, peerAt = { m -> "p${(m - 30).coerceAtLeast(0) / 15}" })
        assertTrue("a move off the slow peer was asked for: ${r.rotations}", r.rotations >= 1)
        val end = r.endedAt ?: error("the rescan did not end: ${r.fired}")
        val firstRebuild = r.fired.firstOrNull { it.startsWith("recreate") }?.substringAfter('@')?.toInt()
        assertTrue("light recoveries came first: ${r.fired}", r.fired.first().let { it.startsWith("pin") || it.startsWith("rerequest") })
        assertTrue("no rebuild while the rescan ran, and the rebuild earns its own 20 minutes after it ends ($end): ${r.fired}",
            firstRebuild != null && firstRebuild >= end + 20)
    }

    /** A hostile peer that trickles from the start: never fast, so never "slow" by its own measure; the floor catches it. */
    @Test fun `a peer that trickles below the floor from the start is moved off and the rescan ends within 45 minutes`() {
        val r = tipStall(120, { 4L * 60 })
        assertTrue(r.rotations >= 1)
        val end = r.endedAt ?: error("not ended: ${r.fired}")
        assertTrue("ended at minute $end", end <= 45)
    }

    @Test fun `it resumes, with fresh clocks, when the rescan is over`() {
        // 2,600,000 headers at 300 a second: back in about 145 minutes. Its fast tier then waits its own 3 minutes.
        val r = tipStall(200, { 300L * 60 })
        assertTrue(r.fired.toString(), r.fired.isNotEmpty() && r.fired.first().substringAfter('@').toInt() >= 144 + 3)
    }

    // ── the poll that ends a rescan ──

    /**
     * The fourth review's case: a rescan ended for slowness, and on that same BIP158 poll its clocks were 20 minutes stale,
     * so the frozen-filter recovery deleted the filter headers at once. Two guards, each shown alone: the clocks start
     * again when the rescan ends, and the headers must stand above the filter headers.
     */
    @Test fun `the poll that ends a rescan for slowness deletes nothing`() {
        val trickle: (Int) -> Long = { p -> if (p < 120) 80L * 15 else 1L }
        // The filter headers below the headers (a wedge of their own), so only the clock reset stands in the way.
        val low = bip158(480, trickle, cfTip = 21_000_000L)
        val end = low.endedAt ?: error("not ended")
        val first = low.fired.firstOrNull()?.substringAfter('@')?.toInt()
        assertTrue("ended for slowness: poll $end", end > 120)
        assertTrue("nothing on the ending poll; the 2-minute threshold is earned after it: ${low.fired}", first == null || first >= end + 8)
        val stale = bip158(480, trickle, cfTip = 21_000_000L, resetOnEnd = false)
        assertEquals("without the reset it deletes on the very poll that ends the rescan", "delete@${stale.endedAt}", stale.fired.firstOrNull())
        // The filter headers at the old tip, above the headers being fetched again: nothing, whatever the clocks say.
        assertEquals(emptyList<String>(), bip158(480, trickle, cfTip = top, resetOnEnd = false).fired)
        val noPrecondition = bip158(480, trickle, cfTip = top, resetOnEnd = false, precondition = false)
        assertTrue("without the precondition it deletes: ${noPrecondition.fired}", noPrecondition.fired.isNotEmpty())
    }

    // ── SyncService runs the loops in this order ──

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())
    private fun body(start: String): String = sync.code.substring(sync.code.indexOf(start)).let { it.substring(0, it.indexOf("\n    }\n")) }
    private fun at(b: String, s: String): Int = b.indexOf(s).also { assertTrue("not found: $s", it >= 0) }

    @Test fun `each loop stands down, then starts its clocks again once, before any policy`() {
        val tip = body("private fun startTipStallWatchdog()")
        val running = at(tip, "if (userRescanState() == app.aroundtheblock.wallet.core.send.UserRescan.State.RUNNING) {")
        val ends = at(tip, "if (rescanEndsNow != rescanEndsSeen) {")
        val reset = at(tip.substring(ends), "state = initialTipStallState(tip = tip, scan = scan, nowMs = nowMs)")
        val rotate = at(tip, "if (app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.takeRotation() &&\n" +
            "                    NativeBridge.ownNodeWatchdogMayPin(ownNodePinned)) {")
        val step = at(tip, "state = state.step(tipNow = tip, scanNow = scan, nowMs = nowMs)")
        assertTrue(running < ends && ends < rotate && rotate < step && reset < tip.substring(ends).indexOf("}"))
        assertTrue("the move off a slow peer is the core's swap", tip.substring(rotate, step).contains("runCatching { NativeBridge.swapDownloadPeer() }"))
        assertTrue("a swap that did not happen is asked for again",
            tip.substring(rotate, step).contains("if (!swapped) app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.rotationFailed()"))
        assertTrue(tip.contains("if (destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from()) && shouldForceReconnectOnStall("))
        assertTrue("a pinned peer is let go on a stand-down", tip.substring(running, ends).contains("runCatching { NativeBridge.clearPinnedPeer() }"))

        val bip = body("private fun startBip158Watchdog(")
        val bRunning = at(bip, "if (userRescanState() == app.aroundtheblock.wallet.core.send.UserRescan.State.RUNNING) {")
        assertTrue("its clocks start again on a stand-down", bip.substring(bRunning).startsWith("if (userRescanState() == app.aroundtheblock.wallet.core.send.UserRescan.State.RUNNING) {\n" +
            "                    val standDownMs = System.currentTimeMillis()\n" +
            "                    cfNetProgressMs = standDownMs; scanProgressMs = standDownMs; lastBlockProgressMs = standDownMs\n                    continue"))
        val bEnds = at(bip, "if (rescanEndsNow != rescanEndsSeen) {")
        assertTrue("and once when a rescan ends", bip.substring(bEnds).contains("cfNetProgressMs = endedMs; scanProgressMs = endedMs; lastBlockProgressMs = endedMs"))
        val ok = at(bip, "val destructiveOk = destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from())")
        for (call in listOf("if (destructiveOk && shouldRecoverFrozenCf(", "if (destructiveOk && shouldHealCorruptFilterChain(",
                "when (if (!destructiveOk) PostTimeoutAction.STAY_ON_FILTERS else decidePostTimeoutAction(")) {
            assertTrue(call, at(bip, call) > ok && ok > bEnds && bEnds > bRunning)
        }
        assertTrue("the frozen-filter recovery is handed both tips", bip.contains("blockTip = blockTip, cfTip = cfTipNow.toLong(),"))
        assertEquals("one frozen-filter recovery", 1, Regex("""shouldRecoverFrozenCf\(""").findAll(bip).count())

        assertTrue(body("private suspend fun recreatePeerManagerResumingNearTip(").contains("UserRescan.PROCESS.end()"))
        val state = body("private fun userRescanState()")
        assertTrue(state.contains("manager = runCatching { NativeBridge.peerManagerGeneration() }.getOrNull()"))
        assertTrue(state.contains("downloadPeer = runCatching { NativeBridge.getDownloadPeerName() }.getOrNull()?.takeIf { it.isNotEmpty() }"))
    }
}
