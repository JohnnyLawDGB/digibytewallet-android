package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.settings.CustomNode
import app.aroundtheblock.wallet.service.OwnNodeAddress.Result
import app.aroundtheblock.wallet.service.OwnNodePlan.NotDialled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** OWN-NODE-EXCLUSIVE-UNRESOLVED: "Only my node" holds whatever is known of the node's address. */
class OwnNodePlanTest {

    private val node = CustomNode("node.example", 12024)
    private val address = Result.Address("10.0.0.5")
    private val unknown = listOf(
        Triple(node, Result.Unresolved("no network"), NotDialled.NAME_NOT_FOUND),
        Triple(node, Result.RefusedUnderTor, NotDialled.NAME_UNDER_TOR),
        Triple(null, null, NotDialled.NO_ADDRESS),
    )

    private fun plan(
        node: CustomNode? = this.node, found: Result? = address,
        enabled: Boolean = true, exclusive: Boolean = true, escape: Boolean = false,
    ) = OwnNodePlan.of(enabled, exclusive, escape, node, found)

    @Test fun `exclusive with no address stays exclusive, keeps the watchdogs off the slot and says why`() {
        for ((n, found, why) in unknown) {
            val p = plan(n, found)
            assertTrue("$found switched \"only my node\" off", p.only)
            assertNull(p.pin)
            assertTrue("$found would let a watchdog pin a public peer", p.holdsPinSlot)
            assertEquals(why, p.notDialled)
            assertTrue(p.nobodyDialled)
        }
    }

    @Test fun `exclusive with an address pins it`() {
        assertEquals(OwnNodePlan(only = true, pin = "10.0.0.5" to 12024, notDialled = null), plan())
    }

    @Test fun `use public peers lets the others in, with or without an address`() {
        for ((n, found, why) in unknown) {
            val p = plan(n, found, escape = true)
            assertEquals("the node was not tried, and that is still said", OwnNodePlan(false, null, why), p)
            assertFalse(p.nobodyDialled || p.holdsPinSlot)
        }
        assertEquals(OwnNodePlan(false, "10.0.0.5" to 12024, null), plan(escape = true))
    }

    @Test fun `not exclusive is as before, no address is no pin and no hold on the slot`() {
        for ((n, found, _) in unknown) {
            val p = plan(n, found, exclusive = false)
            assertEquals(OwnNodePlan(false, null, null), p)
            assertFalse(p.holdsPinSlot)
        }
        assertEquals(OwnNodePlan(false, "10.0.0.5" to 12024, null), plan(exclusive = false))
    }

    @Test fun `the own node off is nothing at all, even with exclusive still saved`() {
        assertEquals(OwnNodePlan(false, null, null), plan(enabled = false))
        assertEquals(OwnNodePlan(false, null, null), plan(null, null, enabled = false))
    }
}
