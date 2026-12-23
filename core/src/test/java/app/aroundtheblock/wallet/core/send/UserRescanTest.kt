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

    /** No rate is measured: slow is a quarter of the rescan's own best, and never above the floor's 5 a second for an honest steady one. */
    @Test fun `a steady rescan is never slow, at any rate above the floor`() {
        for (perMinute in listOf(80L * 60, 40L * 60, 6L * 60)) {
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

    @Test fun `the cap ends a rescan that would outrun the floor's time`() {
        assertEquals(UserRescan.WINDOW_MS * (2_000_000L / UserRescan.FLOOR_PER_WINDOW + 2), UserRescan.capMs(2_000_000L))
        r.started(1_003_000L, 1L, now)
        var mark = 1_000_000L
        assertEquals(State.RUNNING, look(mark))
        repeat(25) { mark += 20; look(mark, ms = 60_000L) }
        assertEquals("a window of slow headers and the cap of 3,000 headers (3 windows) has passed", null, r.from())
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
}
