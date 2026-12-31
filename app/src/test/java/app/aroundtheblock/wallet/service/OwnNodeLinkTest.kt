package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.service.OwnNodeAddress.Result
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The own node's address over a session, with "Only my node" on and the node given by name. */
class OwnNodeLinkTest {

    private var settings = OwnNodeSettings(true, true, false, "node.example", 12024, underTor = false)
    private var answer: Result = Result.Unresolved("no network")
    private var clock = 0L
    private var lookups = 0
    private var dials = 0

    private val link = OwnNodeLink(Any(), { settings }, { _, _ -> lookups++; answer }, { _, _, _ -> }, { dials++ }, { clock })

    /** Passes 10 s apart, as the keepalive's; how many of them looked the name up. */
    private fun passes(n: Int): Int = runBlocking {
        val before = lookups
        repeat(n) { link.lookAgain(); clock += 10_000 }
        lookups - before
    }

    @Test fun `the pass that finds the address dials, and no pass before it`() = runBlocking {
        passes(3)
        assertEquals(0, dials)
        assertTrue(link.withheld())
        answer = Result.Address("10.0.0.5")
        clock += OwnNodeRetry.MAX_WAIT_MS
        link.lookAgain()
        assertEquals("dialled at once", 1, dials)
        assertEquals("10.0.0.5" to 12024, link.pinned)
    }

    @Test fun `a named node that was found and then drops is a fault, not a choice, so it is dialled again`() = runBlocking {
        answer = Result.Address("10.0.0.5")
        link.inject()
        assertFalse(link.withheld())
        answer = Result.Unresolved("gone")
        link.inject()
        assertTrue("with its address gone nobody can be dialled", link.withheld())
    }

    @Test fun `a second outage starts at the short wait`() = runBlocking {
        passes(40)   // at the two-minute wait
        assertEquals(0, passes(3))
        answer = Result.Address("10.0.0.5")
        link.inject()
        answer = Result.Unresolved("again")
        link.inject()
        assertEquals("asked at 0, 10 and 30 s", 3, passes(4))
    }

    @Test fun `the same network coming back asks at once, its changes of signal do not`() = runBlocking {
        link.networkUsable("wifi")
        passes(40)
        link.networkUsable("wifi")
        assertEquals("a change of signal", 0, passes(1))
        link.networkLost("cell")
        link.networkUsable("wifi")
        assertEquals("another network's loss", 0, passes(1))
        link.networkLost("wifi")
        link.networkUsable("wifi")
        assertEquals("lost and back", 1, passes(1))
        passes(40)
        link.networkUsable("cell")
        assertEquals("another network", 1, passes(1))
    }
}
