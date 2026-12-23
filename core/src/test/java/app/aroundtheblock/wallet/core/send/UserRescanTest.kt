package app.aroundtheblock.wallet.core.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TX-QUEUE PR 7: how a rescan the user started runs, for the screens and the sync watchdogs. */
class UserRescanTest {
    private val r = UserRescan()
    private var now = 0L
    private fun look(mark: Long, manager: Long? = 1L, atTip: Boolean = false, ms: Long = 60_000L): Boolean {
        now += ms; return r.look(now, mark, manager, atTip)
    }

    @Test fun `it runs while the headers climb`() {
        val top = 1_000_000L + 80L * 60 * 121
        r.started(top, 1L, now)
        var mark = 1_000_000L
        repeat(120) { mark += 80 * 60; assertTrue("minute $it", look(mark)) }
        assertEquals(top, r.from())
    }

    @Test fun `it ends when the headers are back, at the tip, on another manager, or with none to name, and counts each end`() {
        fun case(what: String, last: () -> Boolean) {
            val before = r.ends()
            r.started(10_000L, 1L, now); assertTrue(look(10L))
            assertFalse(what, last()); assertNull(what, r.from()); assertEquals(what, before + 1, r.ends())
        }
        case("back where it stood") { look(10_000L) }
        case("at the tip") { look(20L, atTip = true) }
        case("another manager") { look(20L, manager = 2L) }
        case("no manager to name") { look(20L, manager = null) }
        case("a rebuild") { r.end(); false }
        val ends = r.ends(); r.end(); assertEquals("ending nothing counts nothing", ends, r.ends())
        assertFalse("no rescan: nothing runs", look(20L)); assertEquals(ends, r.ends())
    }

    @Test fun `five minutes without a header and it has stopped`() {
        r.started(10_000L, 1L, now)
        look(10L); look(10L, ms = UserRescan.STALL_MS - 60_000L); look(10L, ms = 60_000L)
        assertEquals(10_000L, r.from())
        assertFalse(look(10L, ms = 1L)); assertNull(r.from())
    }

    /** A hostile peer drips one header every four minutes: the stall rule never fires, and the 24-hour limit ends it. */
    @Test fun `a dripping peer holds it no longer than the 24-hour limit`() {
        assertEquals(24 * 60 * 60 * 1000L, UserRescan.MAX_RESCAN_MS)
        r.started(10_000_000L, 1L, now)
        var mark = 1_000_000L
        var minutes = 0L
        while (r.from() != null && minutes < 48 * 60) { minutes += 4; mark += 1; look(mark, ms = 4 * 60_000L) }
        assertEquals("ended at the limit, not before: minute $minutes", 24 * 60L + 4, minutes)
        assertEquals(1, r.ends())
    }

    /** No device rate has been measured: an honest 6 headers a second runs until it is done, or until the limit. */
    @Test fun `an honest rescan at 6 a second runs until it is done or the limit`() {
        val perMinute = 6L * 60
        r.started(1_000_000L + 300_000L, 1L, now)
        var mark = 1_000_000L; var minutes = 0
        while (r.from() != null) { minutes++; mark += perMinute; look(mark) }
        assertEquals("done: its headers are back (300,000 at 360 a minute)", 834, minutes)

        r.started(1_000_000L + 2_600_000L, 1L, now)
        mark = 1_000_000L; minutes = 0
        while (r.from() != null) { minutes++; mark += perMinute; look(mark) }
        assertEquals("the limit: 2,600,000 would take 120 hours", 24 * 60 + 1, minutes)
    }

    @Test fun `the last headers of a rescan are not too few to count`() {
        r.started(1_003_000L, 1L, now)
        assertTrue(look(1_000_000L)); look(1_002_000L, ms = 4 * 60_000L)
        assertTrue(look(1_002_990L, ms = 60_000L))
    }

    /** Eighth review: two callers, the one that read its time first arriving last, must not end a healthy rescan. */
    @Test fun `a late look from another caller changes nothing`() {
        r.started(24_600_000L, 1L, 1000L)
        assertTrue(r.look(2001L, 22_000_500L, 1L, false))
        assertTrue("a look that read its time a moment earlier is late, not a stall",
            r.look(2000L, 22_000_500L, 1L, false))
        assertTrue("even with an older mark", r.look(1500L, 22_000_100L, 1L, false))
        assertEquals(24_600_000L, r.from()); assertEquals(0, r.ends())
        assertTrue("the climb is still judged from the latest look", r.look(2001L + 60_000L, 22_001_000L, 1L, false))
        assertTrue(r.look(2001L + 60_000L + UserRescan.STALL_MS, 22_001_000L, 1L, false))
        assertFalse("and five minutes with no new header still ends it",
            r.look(2001L + 60_000L + UserRescan.STALL_MS + 1L, 22_001_000L, 1L, false))
    }

    @Test fun `a clock that went back ends it`() {
        r.started(10_000L, 1L, now); now = -10_000_000L
        assertFalse(r.look(now, 10L, 1L, false))
    }
}
