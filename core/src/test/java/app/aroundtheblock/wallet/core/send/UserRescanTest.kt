package app.aroundtheblock.wallet.core.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TX-QUEUE PR 7: how long a rescan the user started counts as running, for the screens and the sync watchdogs. */
class UserRescanTest {
    private val r = UserRescan()
    private var now = 0L
    private fun look(mark: Long, manager: Long? = 1L, atTip: Boolean = false, ms: Long = 60_000L): Boolean { now += ms; return r.look(now, mark, manager, atTip) }

    @Test fun `it runs while the headers climb, however long that takes`() {
        val top = 1_000_000L + 80L * 60 * 121
        r.started(top, 1L, now)
        var mark = 1_000_000L
        repeat(120) { mark += 80 * 60; assertTrue("minute $it", look(mark)) }
        assertEquals(top, r.from())
    }

    @Test fun `it ends when the headers are back, at the tip, on another manager, or with none to name`() {
        fun case(what: String, look: () -> Boolean) { r.started(10_000L, 1L, now); assertTrue(look(10L)); assertFalse(what, look()); assertNull(what, r.from()) }
        case("back where it stood") { look(10_000L) }
        case("at the tip") { look(20L, atTip = true) }
        case("another manager") { look(20L, manager = 2L) }
        case("no manager to name") { look(20L, manager = null) }
        r.started(10_000L, 1L, now); r.end(); assertFalse("ended by a recreate", look(10L))
    }

    @Test fun `five minutes without a header and it has stopped`() {
        r.started(10_000L, 1L, now)
        look(10L); look(10L, ms = UserRescan.STALL_MS - 60_000L); look(10L, ms = 60_000L)
        assertEquals("still running: five minutes", 10_000L, r.from())
        assertFalse(look(10L, ms = 1L)); assertNull(r.from())
    }

    /** A peer that sends one header every four minutes never trips the five-minute stop. */
    @Test fun `a peer that drips headers gets the watchdogs back within one window, and the rescan ends in four`() {
        r.started(2_000_000L, 1L, now)
        var mark = 1_000_000L
        assertTrue(look(mark))
        val standing = (1..12).map { mark += 1; look(mark, ms = 4 * 60_000L) to r.from() }
        assertEquals("the first window, and then never again", listOf(true), standing.map { it.first }.takeWhile { it })
        assertEquals("not thrown away at once", 2_000_000L, standing[3].second)
        val ended = standing.indexOfFirst { it.second == null }
        assertTrue("four slow windows in a row end it: $ended", ended in 6..9)
    }

    @Test fun `slow windows are counted in all, not only in a row`() {
        r.started(10_000_000L, 1L, now)
        var mark = 1_000_000L
        assertTrue(look(mark))
        var minutes = 0
        while (r.from() != null && minutes < 600) { minutes++; mark += if ((minutes - 1) / 5 % 2 == 0) 3_700L else 20L; look(mark) }
        assertTrue("six slow windows, one in two: an hour, not the cap's ${UserRescan.capMs(9_000_000L) / 3_600_000L} hours: $minutes", minutes in 55..65)
    }

    @Test fun `the cap is the time the healthy rate needs, and two windows`() {
        assertEquals(UserRescan.WINDOW_MS * (2_000_000L / UserRescan.HEALTHY_PER_WINDOW + 2), UserRescan.capMs(2_000_000L))
        assertEquals(2 * UserRescan.WINDOW_MS, UserRescan.capMs(-5L))
    }

    @Test fun `the last headers of a rescan are not too few to count`() {
        r.started(1_003_000L, 1L, now)
        assertTrue(look(1_000_000L)); assertTrue(look(1_002_000L, ms = 4 * 60_000L)); assertTrue(look(1_002_990L, ms = 60_000L))
    }

    @Test fun `a clock that went back ends it`() {
        r.started(10_000L, 1L, now); now = -10_000_000L
        assertFalse(r.look(now, 10L, 1L, false))
    }
}
