package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate: the sync service takes its two own-node decisions from the core (BROwnNode.h), as
 * iOS does, instead of deciding them in Kotlin.
 *
 *  - The health poll asks BROwnNodeHealthObserve (NativeBridge.ownNodeHealthObserve), which reads an
 *    own node that has gone 60 s without a connection as dark. The old Kotlin `when` over the raw
 *    status read it as connecting forever.
 *  - Outside injectCustomNode, nothing pins a peer or clears the pin slot unless
 *    BROwnNodeWatchdogMayPin (NativeBridge.ownNodeWatchdogMayPin) allows it, so the watchdogs never
 *    replace an own node's pin. The rule's values are checked by the host KAT (own_node_kat).
 */
class OwnNodeCoreRulesGateTest {

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())
    private val mayPin = "NativeBridge.ownNodeWatchdogMayPin(ownNodePinned)"

    private fun body(name: String): IntRange {
        val declared = Regex("""fun\s+$name\s*\(""").find(sync.code) ?: error("no fun $name")
        val open = sync.code.indexOf('{', declared.range.last)
        return sync.blockAt(open) ?: error("unbalanced body of $name")
    }

    private fun guarded(at: IntRange): Boolean = sync.branchesOn(mayPin).any { at.first in it && at.last in it }

    @Test fun `the health poll asks the core once per poll`() {
        val poll = body("refreshOwnNodeHealth")
        assertEquals(1, sync.calls("NativeBridge.ownNodeHealthObserve", poll).size)
        assertEquals(1, sync.calls("NativeBridge.compactFilterPeerStatus", poll).size)
    }

    @Test fun `no pin or clear outside the own node's own path skips the core rule`() {
        val own = body("injectCustomNode")
        val clears = sync.calls("NativeBridge.clearPinnedPeer").filter { it.range.first !in own }
        val pins = sync.calls("NativeBridge.setPinnedPeer").filter { it.range.first !in own }
        val picks = sync.calls("nextValidatedFilterPeer")
        assertTrue("the gate found no watchdog pin site; did a rename move them?", pins.isNotEmpty() && picks.isNotEmpty())
        for (c in clears) assertTrue("clearPinnedPeer outside injectCustomNode is not behind $mayPin: ${c.text}", guarded(c.range))
        for (p in picks) assertTrue("a canon peer is picked to pin without $mayPin: ${p.text}", guarded(p.range))
        for (p in pins) assertEquals("a watchdog pins something other than the peer picked behind $mayPin",
            "fp.first", p.arguments.first())
    }

    @Test fun `injectCustomNode records whether the own node holds the pin`() {
        val own = body("injectCustomNode")
        val writes = Regex("""(?<!\w)ownNodePinned\s*=(?!=)\s*([\w.]+)""").findAll(sync.code.substring(own)).toList()
        assertEquals("injectCustomNode must record the plan's holdsPinSlot, once (OwnNodePlanTest has its values)",
            listOf("plan.holdsPinSlot"), writes.map { it.groupValues[1] })
    }

    // OWN-NODE-EXCLUSIVE-UNRESOLVED: "Only my node" is said to the core apart from the pin, before any
    // peer is added or dialled, so a missing address leaves the wallet dialling nobody.
    @Test fun `only my node is said before the pin and whatever the address`() {
        val own = body("injectCustomNode")
        val says = sync.calls("NativeBridge.setOwnNodeOnly", own)
        assertEquals("injectCustomNode must say it exactly once", listOf(listOf("plan.only")), says.map { it.arguments })
        val at = says.single().range.first
        for (c in listOf("NativeBridge.clearPinnedPeer", "NativeBridge.setOwnNodePinnedPeer", "NativeBridge.injectPeerByIp")) {
            val calls = sync.calls(c, own)
            assertEquals("injectCustomNode calls $c once", 1, calls.size)
            assertTrue("$c comes before setOwnNodeOnly", at < calls.single().range.first)
        }
        val noAddress = sync.branchesOn("target == null", own)
        assertTrue("injectCustomNode has no branch for no address: update the gate", noAddress.isNotEmpty())
        assertTrue("setOwnNodeOnly must not depend on the pin", noAddress.none { at in it })
        assertTrue("injectCustomNode returns before it says so",
            !Regex("""(?<!\w)return(?!\w)""").containsMatchIn(sync.code.substring(own.first, at)))
        assertTrue("the own node must be pinned before it is added: the bridge adds no address but the pin",
            sync.calls("NativeBridge.setOwnNodePinnedPeer", own).single().range.first <
                sync.calls("NativeBridge.injectPeerByIp", own).single().range.first)
    }

    @Test fun `only my node is said before the creation gate opens and before peers are added`() {
        val start = body("startSyncWithTor")
        val says = sync.calls("stateOwnNodeOnly", start)
        assertEquals(1, says.size)
        assertTrue("startSyncWithTor may leave or wait before it says so",
            !Regex("""(?<!\w)(return|delay|torManager)(?!\w)""").containsMatchIn(sync.code.substring(start.first, says.single().range.first)))
        assertTrue(says.single().range.first < sync.calls("NativeBridge.markSavedBlocksLoadComplete", start).single().range.first)
        val inject = body("injectPeers")
        val first = sync.code.substring(inject).removePrefix("{").trim()
        assertTrue("injectPeers must say it first", first.startsWith("stateOwnNodeOnly()"))
        val worker = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncWorker.kt").readText())
        val said = worker.calls("NativeBridge.setOwnNodeOnly").single().range.first
        assertTrue("SyncWorker adds peers before it says so", said < worker.calls("injectCachedPeers").first().range.first)
        assertTrue("SyncWorker dials before it says so", said < worker.calls("NativeBridge.startSync").single().range.first)
    }

    /* RESCAN-KEEPS-PINNED-PEER: a rescan keeps a pinned download peer only when the bridge was told the pin is the
     * own node's (setOwnNodePinnedPeer); any other pin is released first (rescan_pin_policy.h, its values in
     * rescan_pinned_peer_kat). So the own node must be pinned through that call, and nothing else may use it: a
     * watchdog pin marked as the own node's would survive a rescan and hold the wallet on the peer it was stuck on. */
    @Test fun `only the own node's pin is marked as the own node's`() {
        val own = body("injectCustomNode")
        assertEquals("injectCustomNode pins the own node through setOwnNodePinnedPeer, once",
            1, sync.calls("NativeBridge.setOwnNodePinnedPeer", own).size)
        assertEquals("injectCustomNode must not pin through setPinnedPeer: a rescan would release the own node",
            0, sync.calls("NativeBridge.setPinnedPeer", own).size)
        assertEquals("setOwnNodePinnedPeer outside injectCustomNode would keep a watchdog's peer through a rescan",
            0, sync.calls("NativeBridge.setOwnNodePinnedPeer").count { it.range.first !in own })
    }
}
