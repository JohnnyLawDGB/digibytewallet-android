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
    @Test fun `a peer that drips headers gets the watchdogs back within one window, and the rescan goes on`() {
        r.started(2_000_000L, 1L, now)
        var mark = 1_000_000L
        assertTrue(look(mark))
        val standing = (1..30).map { mark += 1; look(mark, ms = 4 * 60_000L) }
        assertEquals("the first window, and then never again", listOf(true), standing.takeWhile { it })
        assertEquals("the rescan itself is not thrown away", 2_000_000L, r.from())
        repeat(5) { mark += 80 * 60; look(mark) }
        assertTrue("a good peer again: they stand down again", look(mark + 80 * 60))
    }

    /** Fast in one window, a drip in the next: every other window stands the watchdogs down, but not for longer than the cap. */
    @Test fun `a climb that is fast and slow in turn ends at the cap`() {
        val headers = 60_000L
        r.started(1_000_000L + headers, 1L, now)
        var mark = 1_000_000L
        assertTrue(look(mark))
        val capMinutes = (UserRescan.capMs(headers) / 60_000L).toInt()
        val answers = (1..capMinutes + 10).map { m -> mark += if ((m - 1) / 5 % 2 == 0) 1_300L else 20L; look(mark) }
        assertTrue("stood down in the fast windows", answers.take(capMinutes - 1).any { it })
        assertTrue("never after the cap", answers.drop(capMinutes).none { it })
        assertNull("and at the cap the rescan has ended, so the watchdogs' every recovery is back", r.from())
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
