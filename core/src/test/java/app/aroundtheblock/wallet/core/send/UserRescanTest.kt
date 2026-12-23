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
        r.started(10_000L, 1L, now)
        var mark = 0L
        repeat(120) { mark += 80; assertTrue(look(mark)) }
        assertEquals(10_000L, r.from())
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
        assertTrue(look(10L)); assertTrue(look(10L, ms = UserRescan.STALL_MS - 60_000L)); assertTrue(look(10L, ms = 60_000L))
        assertFalse(look(10L, ms = 1L))
    }

    @Test fun `a clock that went back ends it`() {
        r.started(10_000L, 1L, now); now = -10_000_000L
        assertFalse(r.look(now, 10L, 1L, false))
    }
}
