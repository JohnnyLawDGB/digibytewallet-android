package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.send.UserRescan.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TX-QUEUE PR 7: how a rescan the user started runs, for the screens and the sync watchdogs. */
class UserRescanTest {
    private val r = UserRescan()
    private var now = 0L
    private fun look(mark: Long, manager: Long? = 1L, atTip: Boolean = false, ms: Long = 60_000L, peer: String? = "p"): State {
        now += ms; return r.look(now, mark, manager, atTip, peer)
    }

    @Test fun `it runs while the headers climb, however long that takes`() {
        val top = 1_000_000L + 80L * 60 * 121
        r.started(top, 1L, now)
        var mark = 1_000_000L
        repeat(120) { mark += 80 * 60; assertEquals("minute $it", State.RUNNING, look(mark)) }
        assertEquals(top, r.from())
    }

    @Test fun `it ends when the headers are back, at the tip, on another manager, or with none to name, and counts each end`() {
        fun case(what: String, last: () -> State) {
            val before = r.ends()
            r.started(10_000L, 1L, now); assertEquals(State.RUNNING, look(10L))
            assertEquals(what, State.NONE, last()); assertNull(what, r.from()); assertEquals(what, before + 1, r.ends())
        }
        case("back where it stood") { look(10_000L) }
        case("at the tip") { look(20L, atTip = true) }
        case("another manager") { look(20L, manager = 2L) }
        case("no manager to name") { look(20L, manager = null) }
        case("a rebuild") { r.end(); State.NONE }
        val ends = r.ends(); r.end(); assertEquals("ending nothing counts nothing", ends, r.ends())
    }

    @Test fun `five minutes without a header and it has stopped`() {
        r.started(10_000L, 1L, now)
        look(10L); look(10L, ms = UserRescan.STALL_MS - 60_000L); look(10L, ms = 60_000L)
        assertEquals(10_000L, r.from())
        assertEquals(State.NONE, look(10L, ms = 1L)); assertNull(r.from())
    }

    /** No rate is measured: slow is a quarter of the rescan's own best; an honest steady rescan above the low band is never slow. */
    @Test fun `a steady rescan above the low band is never slow`() {
        for (perMinute in listOf(80L * 60, 40L * 60, 21L * 60)) {
            r.started(100_000_000L, 1L, now)
            var mark = 1_000_000L
            val states = (1..120).map { mark += perMinute; look(mark) }
            assertTrue("$perMinute a minute: ${states.toSet()}", states.all { it == State.RUNNING })
            assertFalse(r.takeRotation())
        }
    }

    @Test fun `a drop to a quarter of the best window is slow, and a move off that peer is asked for after two`() {
        r.started(100_000_000L, 1L, now)
        var mark = 1_000_000L
        repeat(10) { mark += 4_800; look(mark) }                  // 24,000 a window
        val slow = (1..12).map { mark += 1_100; look(mark) }       // 5,500 a window: under a quarter
        assertEquals(State.SLOW, slow.last())
        assertTrue(r.takeRotation()); assertFalse("asked once per peer", r.takeRotation())
        repeat(5) { mark += 4_800; look(mark, peer = "q") }
        assertEquals("a good peer: it stands down again", State.RUNNING, look(mark + 4_800, peer = "q"))
    }

    @Test fun `slow on three download peers ends it, and so do eight slow windows on one`() {
        r.started(100_000_000L, 1L, now)
        var mark = 1_000_000L
        var minute = 0
        while (r.from() != null && minute < 300) { minute++; mark += 200; look(mark, peer = "p${minute / 10}") }
        assertTrue("three peers: minute $minute", minute in 15..25)
        r.started(100_000_000L, 1L, now); minute = 0
        while (r.from() != null && minute < 300) { minute++; mark += 200; look(mark, peer = "same") }
        assertTrue("eight windows on one peer: minute $minute", minute in 38..45)
    }

    /** The fifth review's case: one steady peer at 5 a second, the only one there is. */
    @Test fun `a steady peer at 5 a second is moved off within two windows, and the rescan ends at the absolute cap`() {
        r.started(10_000_000L, 1L, now)
        var mark = 1_000_000L
        assertEquals(State.RUNNING, look(mark))
        val first = (1..10).map { mark += 300; look(mark) }
        assertEquals("the low band: the light recoveries run", State.SLOW, first.last())
        assertTrue("a move off the peer within two windows", r.takeRotation())
        var minutes = 11L
        while (minutes < 24 * 60 - 2) { minutes++; mark += 300; look(mark) }
        assertEquals("the band alone does not end it", 10_000_000L, r.from())
        repeat(3) { mark += 300; look(mark) }
        assertNull("at 24 hours it has ended", r.from())
        assertEquals(24 * 60 * 60 * 1000L, UserRescan.MAX_RESCAN_MS)
    }

    @Test fun `the same low rate on three peers is the device's own`() {
        r.started(100_000_000L, 1L, now)
        var mark = 1_000_000L
        var rotations = 0; var peer = 0; var last = State.NONE
        repeat(60) { mark += 900; last = look(mark, peer = "p$peer"); if (r.takeRotation()) { rotations++; peer++ } }
        assertEquals("moved off two peers, then the third is accepted", 2, rotations)
        assertEquals("and the stand-down is whole again", State.RUNNING, last)
        assertEquals(100_000_000L, r.from())
    }

    @Test fun `a drop to 40 percent of the best window is not slow`() {
        r.started(100_000_000L, 1L, now)
        var mark = 1_000_000L
        repeat(10) { mark += 4_800; look(mark) }
        val after = (1..12).map { mark += 1_920; look(mark) }   // 9,600 a window: over a quarter, under a half
        assertTrue(after.toString(), after.all { it == State.RUNNING })
    }

    @Test fun `the last headers of a rescan are not too few to count`() {
        r.started(1_003_000L, 1L, now)
        assertEquals(State.RUNNING, look(1_000_000L)); look(1_002_000L, ms = 4 * 60_000L)
        assertEquals(State.RUNNING, look(1_002_990L, ms = 60_000L))
    }

    @Test fun `a clock that went back ends it`() {
        r.started(10_000L, 1L, now); now = -10_000_000L
        assertEquals(State.NONE, r.look(now, 10L, 1L, false, "p"))
    }

    // ── The sixth review: the moves are asked for again, and the peers cannot buy the acceptance ──

    private var mk = 0L
    private fun begin() { r.started(100_000_000L, 1L, now); mk = 1_000_000L; look(mk) }
    /** One 5-minute window of [perWindow] headers from [peer]; the state at its end. */
    private fun window(perWindow: Long, peer: String): State { var st = State.NONE; repeat(5) { mk += perWindow / 5; st = look(mk, peer = peer) }; return st }

    @Test fun `a swap that did not happen is asked for again on the next window`() {
        begin()
        window(1_500, "p"); window(1_500, "p")
        assertTrue(r.takeRotation())
        r.rotationFailed()
        window(1_500, "p")
        assertTrue("asked again", r.takeRotation())
    }

    @Test fun `a peer is moved off again, whenever it comes back or stays`() {
        begin()
        var rotations = 0
        repeat(10) { window(1_500, "p"); if (r.takeRotation()) rotations++ }
        assertEquals("one peer that stays: a move every two windows", 5, rotations)
        begin()
        for (name in listOf("a", "b", "a")) { window(1_500, name); window(1_500, name); assertTrue("$name moved off", r.takeRotation()) }
    }

    @Test fun `one operator's peers are one group, and the rate is never taken as the device's for them`() {
        for (names in listOf(listOf("10.1.0.1:12024", "10.1.9.2:12024", "10.1.200.3:12024"),
                             listOf("1.2.3.4:12024", "1.2.3.4:12025", "1.2.3.4:12026"))) {
            begin()
            var last = State.NONE
            for (n in names) { window(4_500, n); last = window(4_500, n) }
            assertEquals("$names: still in the band", State.SLOW, last)
            assertTrue("$names: and still moved off", r.takeRotation())
        }
        begin()
        var last = State.NONE
        for (n in listOf("10.1.0.1:12024", "10.2.0.1:12024", "2001:db8::1:12024")) { window(4_500, n); last = window(4_500, n) }
        assertEquals("three groups: the device's own rate", State.RUNNING, last)
    }

    @Test fun `each counted peer needs its own two low windows`() {
        begin()
        window(4_500, "a"); window(4_500, "a"); r.takeRotation()
        window(4_500, "b"); window(4_500, "b"); r.takeRotation()
        assertEquals("one window on the third is not enough", State.SLOW, window(4_500, "c"))
        assertEquals(State.RUNNING, window(4_500, "c"))
    }

    @Test fun `a rescan that was faster is never taken as a slow device`() {
        begin()
        window(8_000, "a")
        var last = State.NONE
        for (n in listOf("a", "b", "c")) { window(4_500, n); last = window(4_500, n) }
        assertEquals(State.SLOW, last)
    }

    @Test fun `a window above the band clears the acceptance`() {
        begin()
        for (n in listOf("a", "b", "c")) { window(4_500, n); window(4_500, n) }
        assertEquals(State.RUNNING, window(4_500, "c"))
        assertEquals(State.RUNNING, window(6_000, "c"))
        assertEquals("in the band again", State.SLOW, window(4_500, "c"))
    }

    @Test fun `an end takes back a move not yet taken`() {
        begin()
        window(1_500, "p"); window(1_500, "p")
        assertEquals(State.NONE, look(mk, atTip = true))
        assertFalse(r.takeRotation())
    }

    @Test fun `the network group is the core's`() {
        assertEquals("4:10.1", UserRescan.netGroup("10.1.2.3:12024"))
        assertEquals(UserRescan.netGroup("2001:db8::1:12024"), UserRescan.netGroup("2001:db8:ffff::2:1"))
        assertEquals("6:8193:3512", UserRescan.netGroup("2001:db8::1:12024"))
        assertEquals("6:0:0", UserRescan.netGroup("::1:12024"))
        assertTrue(UserRescan.netGroup("2001:db8::1:1") != UserRescan.netGroup("2001:db9::1:1"))
    }
}
