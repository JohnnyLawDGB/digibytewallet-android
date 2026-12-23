package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TX-QUEUE PR 7: the sync watchdogs and a rescan the user started. A rescan leaves the scan frontier where it was, so to
 * the watchdogs it looks frozen while the headers climb, and their destructive recoveries would throw the rescan away.
 * The two loops are replayed here poll by poll with the real policy functions and the real [UserRescan], in the order
 * SyncService runs them (the source assertions at the end hold the service to that order):
 *  1. the rescan is told what the wallet says, which ends it when it is over;
 *  2. a rescan that ended since the last poll, however it ended: the clocks start from now, once;
 *  3. the policies: the destructive ones only with no rescan running, the light ones as always.
 */
class UserRescanWatchdogTest {

    private val minute = 60_000L
    private val floor = 22_000_000L                // where the rescan went back to
    private val top = 24_600_000L                  // where the headers stood, and where the peers are

    private class Run(val fired: List<String>, val endedAt: Int?)

    /**
     * The tip-stall loop, one poll a minute, scan frozen, from a stall of 20 minutes when Rescan is tapped.
     * [perMinute]: headers a minute at minute m. [gate]: the destructive tier waits for the rescan.
     */
    private fun tipStall(minutes: Int, perMinute: (Int) -> Long, gate: Boolean = true): Run {
        val rescan = UserRescan()
        var now = 20 * minute
        var mark = floor
        val scan = 23_000_000L
        var state = initialTipStallState(tip = top, scan = scan, nowMs = 0L).step(top, scan, now)
        rescan.started(from = top, manager = 1L, nowMs = now)
        var seen = rescan.ends(); var lastTier2 = 0L; var lastFast = 0L; var endedAt: Int? = null
        val fired = mutableListOf<String>()
        for (i in 0 until minutes) {
            now += minute; mark = minOf(top, mark + perMinute(i))
            rescan.look(now, mark, 1L, atTip = false)
            if (endedAt == null && rescan.from() == null) endedAt = i
            if (rescan.ends() != seen) { seen = rescan.ends(); state = initialTipStallState(mark, scan, now) }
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
        return Run(fired, endedAt)
    }

    private fun at(event: String): Int = event.substringAfter('@').toInt()

    // ── the tip-stall loop ──

    /** A hostile peer drips a header every few minutes for the whole of the 24 hours. */
    @Test fun `a dripping peer gets no rebuild during the rescan, the light recoveries run, and the limit ends it`() {
        val r = tipStall(26 * 60, { m -> if (m % 4 == 0) 1L else 0L })
        val end = r.endedAt ?: error("the rescan did not end: ${r.fired.take(5)}")
        assertEquals("the 24-hour limit ended it", 24 * 60, end)
        assertTrue("no rebuild while it ran: ${r.fired.filter { it.startsWith("recreate") }}",
            r.fired.none { it.startsWith("recreate") && at(it) < end })
        assertTrue("the light recoveries ran during it", r.fired.any { (it.startsWith("pin") || it.startsWith("rerequest")) && at(it) < end })
        val firstRebuild = r.fired.firstOrNull { it.startsWith("recreate") }?.let(::at)
        assertTrue("the rebuild earns its own 20 minutes after the end ($end): $firstRebuild", firstRebuild != null && firstRebuild >= end + 20)
        val without = tipStall(60, { m -> if (m % 4 == 0) 1L else 0L }, gate = false).fired
        assertTrue("without the gate it rebuilds during the rescan: $without", without.any { it.startsWith("recreate") })
    }

    @Test fun `a healthy rescan is never rebuilt, and the light recoveries run as they always have`() {
        val r = tipStall(60, { 80L * 60 })
        assertNull(r.endedAt)
        assertTrue(r.fired.toString(), r.fired.none { it.startsWith("recreate") })
        val without = tipStall(60, { 80L * 60 }, gate = false).fired
        assertTrue("the replay sees what the watchdog did before: $without", without.any { it.startsWith("recreate") })
        assertEquals("the light ones are the same with or without a rescan",
            without.filter { it.startsWith("pin") && at(it) < at(without.first { w -> w.startsWith("recreate") }) },
            r.fired.filter { it.startsWith("pin") && at(it) < at(without.first { w -> w.startsWith("recreate") }) })
    }

    /** An honest 6 a second: 2,600,000 headers would take 120 hours. It runs to the limit, never rebuilt meanwhile. */
    @Test fun `an honest 6 a second rescan runs until the limit`() {
        val r = tipStall(25 * 60, { 6L * 60 })
        val end = r.endedAt ?: error("not ended")
        assertEquals(24 * 60, end)
        assertTrue(r.fired.none { it.startsWith("recreate") && at(it) < end })
    }

    // ── the BIP158 loop, and the poll after a rescan ends ──

    private enum class End { BACK, TIP, MANAGER, REBUILD, STALL, LIMIT }

    /**
     * The BIP158 loop's frozen-filter recovery (it deletes the filter headers and rebuilds), one poll each 15 seconds, the
     * filter headers frozen at [cfTip] throughout, the headers climbing 300 a poll (but for a stall). The rescan ends at
     * about poll [endPoll] for [why]. [resetOnEnd]: the clocks start again when it ends.
     */
    private fun bip158(why: End, cfTip: Long, endPoll: Int = 200, polls: Int = endPoll + 40, resetOnEnd: Boolean = true,
                       precondition: Boolean = true): Run {
        val rescan = UserRescan()
        val from = if (why == End.BACK) floor + 300L * endPoll else top
        var now = 0L
        rescan.started(from, 1L, if (why == End.LIMIT) UserRescan.MAX_RESCAN_MS * -1 + 15_000L * endPoll - 1 else 0L)
        var mark = floor; var cfNetProgress = 0L; var scanProgress = 0L; var seen = rescan.ends(); var endedAt: Int? = null
        val fired = mutableListOf<String>()
        for (poll in 1..polls) {
            now += 15_000L
            val before = mark
            val stalled = why == End.STALL && poll in (endPoll - 21) until endPoll
            if (!stalled) mark += 300
            if (why == End.REBUILD && poll == endPoll) rescan.end()
            rescan.look(now, mark, manager = if (why == End.MANAGER && poll >= endPoll) 2L else 1L, atTip = why == End.TIP && poll >= endPoll)
            if (endedAt == null && rescan.from() == null) endedAt = poll
            if (resetOnEnd && rescan.ends() != seen) { seen = rescan.ends(); cfNetProgress = now; scanProgress = now }
            val destructiveOk = destructiveRecoveryAllowed(rescan.from())
            if (destructiveOk && shouldRecoverFrozenCf(mark > before, now - cfNetProgress, cfTip.toInt(), false, now - scanProgress, 0,
                    blockTip = if (precondition) mark else Long.MAX_VALUE, cfTip = cfTip)) {
                fired += "delete@$poll"; cfNetProgress = now; scanProgress = now
            }
        }
        return Run(fired, endedAt)
    }

    /**
     * A rescan's end, for every reason, into the next BIP158 polls. With the headers above the filter headers (a wedge of
     * their own), the deletion earns its whole two minutes after the end, never on the ending poll. With them below, it
     * never fires. Each guard is shown alone.
     */
    @Test fun `the poll that ends a rescan deletes nothing, whatever ended it`() {
        val below = 21_000_000L   // the filter headers below the headers: blockTip > cfTip
        for (why in End.values()) {
            val r = bip158(why, cfTip = below)
            val end = r.endedAt ?: error("$why: not ended")
            assertTrue("$why ended near poll 200: $end", end in 199..201)
            val first = r.fired.firstOrNull()?.let(::at)
            assertTrue("$why: nothing on the ending poll; the two minutes are earned after it: ${r.fired}", first != null && first >= end + 8)
            assertEquals("$why: nothing during the rescan", emptyList<String>(), r.fired.filter { at(it) <= end })
            val stale = bip158(why, cfTip = below, resetOnEnd = false)
            if (why != End.STALL) {   // a stall stops the headers, and so the "climbing" a deletion needs, on its ending poll
                assertEquals("$why: without the reset it deletes on the very poll that ends the rescan", "delete@${stale.endedAt}", stale.fired.firstOrNull())
            } else {
                assertTrue("$why: without the reset it deletes at once: ${stale.fired}", stale.fired.first().let(::at) <= stale.endedAt!! + 1)
            }
            // The filter headers above the headers being fetched again (blockTip > cfTip false): nothing, whatever the clocks.
            assertEquals("$why: above", emptyList<String>(), bip158(why, cfTip = top + 100_000L, resetOnEnd = false).fired)
            assertTrue("$why: without the precondition it deletes",
                bip158(why, cfTip = top + 100_000L, resetOnEnd = false, precondition = false).fired.isNotEmpty())
        }
    }

    // ── SyncService runs the loops in this order ──

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())
    private fun body(start: String): String = sync.code.substring(sync.code.indexOf(start)).let { it.substring(0, it.indexOf("\n    }\n")) }
    private fun at(b: String, s: String): Int = b.indexOf(s).also { assertTrue("not found: $s", it >= 0) }

    @Test fun `each loop looks at the rescan, starts its clocks again once when it ends, and gates only the destructive steps`() {
        val tip = body("private fun startTipStallWatchdog()")
        val look = at(tip, "lookAtUserRescan()")
        val ends = at(tip, "if (rescanEndsNow != rescanEndsSeen) {")
        val reset = at(tip.substring(ends), "state = initialTipStallState(tip = tip, scan = scan, nowMs = nowMs)")
        val step = at(tip, "state = state.step(tipNow = tip, scanNow = scan, nowMs = nowMs)")
        assertTrue(look < ends && ends < step && reset < tip.substring(ends).indexOf("}"))
        assertFalse("nothing between the look and the policies skips a poll (the light recoveries run)",
            tip.substring(look, step).contains("continue"))
        assertTrue(tip.contains("if (destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from()) && shouldForceReconnectOnStall("))
        for (light in listOf("} else if (shouldRerequestHeadersOnStall(", "} else if (shouldFastRecoverOnStall(")) {
            assertTrue("a light tier is not gated: $light", tip.contains(light))
        }
        assertEquals("one gate in the tip-stall loop", 1, Regex("""destructiveRecoveryAllowed\(""").findAll(tip).count())

        val bip = body("private fun startBip158Watchdog(")
        val bLook = at(bip, "lookAtUserRescan()")
        val bEnds = at(bip, "if (rescanEndsNow != rescanEndsSeen) {")
        assertTrue("its clocks start again once when a rescan ends",
            bip.substring(bEnds).contains("cfNetProgressMs = endedMs; scanProgressMs = endedMs; lastBlockProgressMs = endedMs"))
        val ok = at(bip, "val destructiveOk = destructiveRecoveryAllowed(app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.from())")
        assertFalse("no stand-down skips a poll", bip.substring(bLook, ok).contains("continue"))
        for (call in listOf("if (destructiveOk && shouldRecoverFrozenCf(", "if (destructiveOk && shouldHealCorruptFilterChain(",
                ".let { if (it == PostTimeoutAction.REANCHOR && !destructiveOk) PostTimeoutAction.STAY_ON_FILTERS else it }")) {
            assertTrue(call, at(bip, call) > ok && ok > bEnds && bEnds > bLook)
        }
        assertTrue("the frozen-filter recovery is handed both tips", bip.contains("blockTip = blockTip, cfTip = cfTipNow.toLong(),"))
        assertEquals("one frozen-filter recovery", 1, Regex("""shouldRecoverFrozenCf\(""").findAll(bip).count())

        assertTrue(body("private suspend fun recreatePeerManagerResumingNearTip(").contains("UserRescan.PROCESS.end()"))
        val looks = body("private fun lookAtUserRescan()")
        assertTrue(looks.contains("manager = runCatching { NativeBridge.peerManagerGeneration() }.getOrNull()"))
        assertTrue("a read that fails ends it", looks.contains(".onFailure { app.aroundtheblock.wallet.core.send.UserRescan.PROCESS.end() }"))
    }
}
