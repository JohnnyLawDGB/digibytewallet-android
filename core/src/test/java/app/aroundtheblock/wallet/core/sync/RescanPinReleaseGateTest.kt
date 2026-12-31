package app.aroundtheblock.wallet.core.sync

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source gate over the bridge: a rescan keeps only the own node's pin (RESCAN-KEEPS-PINNED-PEER).
 *
 * Since core #118 BRPeerManagerRescan keeps a pinned download peer. The core cannot tell the user's own node from
 * the stranger a watchdog pins from the seeder's pool, so the bridge releases any other pin first
 * (`_clearWatchdogPinBeforeRescan`, whose decision is `rescan_clears_pin` in `rescan_pin_policy.h`). The host KAT
 * `rescan_pinned_peer_kat` tests that decision and the core, but it MIRRORS the jni_peer.c wiring, which cannot be
 * host-compiled. This gate pins the wiring itself: every rescan comes straight after the release, the release passes
 * the bridge's pin state in the order the policy takes it, and each pin entry records who set the pin.
 *
 * The pin has a lock of its own, g_pinMutex (bridge_pin_state.h), because the release before the first-sync rescan
 * runs in a core callback without PEER_GUARD. The header's operations take it (rescan_pinned_peer_kat's [race] arm);
 * this gate checks that jni_peer.c reaches the pin only through them, with g_pinMutex.
 */
class RescanPinReleaseGateTest {

    private val bridgeDir: File by lazy {
        listOf("native/src/main/jni/bridge", "../native/src/main/jni/bridge", "../../native/src/main/jni/bridge")
            .map { File(it) }.firstOrNull { File(it, "jni_peer.c").isFile } ?: throw IllegalStateException("jni_peer.c not found")
    }
    private val peer: String by lazy { code(File(bridgeDir, "jni_peer.c").readText()) }
    private val pinState: String by lazy { code(File(bridgeDir, "bridge_pin_state.h").readText()) }

    /** Code only: comments and the insides of string and character literals blanked, offsets kept. */
    private fun code(text: String): String {
        val out = StringBuilder(text)
        fun blank(from: Int, until: Int) { for (k in from until until) if (out[k] != '\n') out.setCharAt(k, ' ') }
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                    blank(i, end); i = end
                }
                text.startsWith("//", i) -> {
                    val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                    blank(i, end); i = end
                }
                ch == '"' || ch == '\'' -> {
                    var k = i + 1
                    while (k < text.length && text[k] != ch && text[k] != '\n') { if (text[k] == '\\') k++; k++ }
                    blank(i + 1, minOf(k, text.length)); i = k + 1
                }
                else -> i++
            }
        }
        return out.toString()
    }

    /** The body of the function DEFINED as [name] (a declaration ends in `;` and is skipped). */
    private fun body(name: String, src: String = peer): String {
        val def = Regex("""\b$name\s*\([^;{]*\)\s*\{""").find(src) ?: error("no definition of $name")
        val open = def.range.last
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return src.substring(open, i + 1)
            }
        }
        error("unbalanced body of $name")
    }

    private fun squash(s: String) = s.replace(Regex("""\s+"""), "")

    @Test fun `every rescan comes straight after the release of a watchdog's pin`() {
        // Since TX-QUEUE PR 7 (#356) the bridge rescans through _rescanAndNoteTip, the one place that calls the core.
        val core = Regex("""\bBRPeerManagerRescan\s*\(""").findAll(peer).toList()
        assertEquals("BRPeerManagerRescan is called only from _rescanAndNoteTip", 1, core.size)
        assertTrue("_rescanAndNoteTip calls BRPeerManagerRescan",
            Regex("""\bBRPeerManagerRescan\s*\(""").containsMatchIn(body("_rescanAndNoteTip")))
        val def = Regex("""\b_rescanAndNoteTip\s*\([^;{]*\)\s*\{""").find(peer) ?: error("no definition of _rescanAndNoteTip")
        val rescans = Regex("""\b_rescanAndNoteTip\s*\(""").findAll(peer).filter { it.range.first != def.range.first }.toList()
        assertTrue("expected at least two rescans (NativeBridge_rescan and the first-sync rescan), found ${rescans.size}",
            rescans.size >= 2)
        for (r in rescans) {
            // The rescan's answer (did it start a sync) may be tested in the same statement: `if (!_rescanAndNoteTip(...)`.
            val before = squash(peer.substring(0, r.range.first)).removeSuffix("if(!")
            assertTrue("a rescan (_rescanAndNoteTip) at offset ${r.range.first} does not come straight after " +
                "_clearWatchdogPinBeforeRescan();", before.endsWith("_clearWatchdogPinBeforeRescan();"))
        }
    }

    @Test fun `the release decides and clears under the pin lock, asking the policy in its order`() {
        val calls = Regex("""\bbridge_pin_release_for_rescan\s*\(([^)]*)\)""").findAll(body("_clearWatchdogPinBeforeRescan")).toList()
        assertEquals("the release goes through bridge_pin_release_for_rescan once", 1, calls.size)
        assertEquals("bridge_pin_release_for_rescan(&g_pinMutex, &g_pin, apply, manager)",
            "&g_pinMutex,&g_pin,_applyPinToManager,g_peerManager", squash(calls[0].groupValues[1]))
        val release = squash(body("bridge_pin_release_for_rescan", pinState))
        assertTrue("bridge_pin_release_for_rescan takes the lock first",
            release.startsWith("{intreleased=0;bridge_pin_lock(lock);if(rescan_clears_pin("))
        assertTrue("bridge_pin_release_for_rescan asks rescan_clears_pin(pinnedPort, ownNode, exclusive)",
            release.contains("rescan_clears_pin(g->port,g->ownNode,g->exclusive)"))
        assertTrue("bridge_pin_release_for_rescan unlocks only after the clear",
            release.indexOf("bridge_pin_unlock(lock);") > release.indexOf("g->port=0;"))
    }

    @Test fun `jni_peer c reaches the pin only through the locked operations`() {
        val direct = Regex("""\bg_pin\s*\.""").findAll(peer).toList()
        assertEquals("g_pin's fields are read or written outside bridge_pin_state.h", 0, direct.size)
        val uses = Regex("""&g_pin\b(?!Mutex)""").findAll(peer).toList()
        assertTrue("expected the setter, clear, release, re-apply and the two readers to use g_pin, found ${uses.size}",
            uses.size >= 6)
        for (u in uses) {
            val call = peer.substring(0, u.range.first).trimEnd()
            assertTrue("&g_pin at offset ${u.range.first} is not passed with &g_pinMutex just before it",
                call.endsWith("&g_pinMutex,"))
        }
        for (op in listOf("bridge_pin_store", "bridge_pin_forget", "bridge_pin_forget_own", "bridge_pin_set_only", "bridge_pin_release_for_rescan", "bridge_pin_reapply",
                          "bridge_pin_snapshot")) {
            val b = squash(body(op, pinState))
            assertTrue("$op must take the pin lock", b.contains("bridge_pin_lock(lock);"))
            assertTrue("$op must release the pin lock", b.contains("bridge_pin_unlock(lock);"))
            val apply = b.indexOf("apply(ctx,")
            if (op != "bridge_pin_snapshot") assertTrue("$op must hand the pin to the manager while it holds the lock",
                apply > b.indexOf("bridge_pin_lock(lock);") && apply < b.lastIndexOf("bridge_pin_unlock(lock);"))
        }
    }

    // OWN-NODE-EXCLUSIVE-UNRESOLVED: own_node_only_kat mirrors _applyPinToManager, so the real one is held here.
    @Test fun `every pin handed to the manager comes with only my node, after the pin and with or without one`() {
        assertEquals("_applyPinToManager must end by handing pin->only to the core, outside the pin's if/else",
            "{BRPeerManager*manager=(BRPeerManager*)ctx;if(!manager)return;" +
                "if(pin->port!=0)BRPeerManagerSetPinnedPeer(manager,pin->addr,pin->port,pin->exclusive);" +
                "elseBRPeerManagerClearPinnedPeer(manager);BRPeerManagerSetPinnedOnly(manager,pin->only);}",
            squash(body("_applyPinToManager")))
        val set = Regex("""\bbridge_pin_set_only\s*\(([^;]*)\)\s*;""").findAll(body("NativeBridge_setOwnNodeOnly")).toList()
        assertEquals("setOwnNodeOnly goes through bridge_pin_set_only once", 1, set.size)
        assertEquals("&g_pinMutex,&g_pin,only?1:0,_applyPinToManager,g_peerManager", squash(set[0].groupValues[1]))
        val reapply = Regex("""\bbridge_pin_reapply\s*\(([^;{)]*)\)""").findAll(body("NativeBridge_startSync")).toList()
        assertEquals("a new manager is handed the pin and only my node once", 1, reapply.size)
        assertEquals("&g_pinMutex,&g_pin,_applyPinToManager,g_peerManager", squash(reapply[0].groupValues[1]))
    }

    @Test fun `both setters and the clear store under the pin lock`() {
        val store = Regex("""\bbridge_pin_store\s*\(([^;]*)\)\s*;""").findAll(body("_setPinnedPeerLocked")).toList()
        assertEquals("_setPinnedPeerLocked stores through bridge_pin_store once", 1, store.size)
        assertTrue("_setPinnedPeerLocked stores under g_pinMutex", squash(store[0].groupValues[1]).startsWith("&g_pinMutex,&g_pin,"))
        assertTrue("_setPinnedPeerLocked passes its ownNode through",
            squash(store[0].groupValues[1]).contains(",ownNode,_applyPinToManager,g_peerManager"))
        val forget = Regex("""\bbridge_pin_forget\s*\(([^)]*)\)""").findAll(body("NativeBridge_clearPinnedPeer")).toList()
        assertEquals("clearPinnedPeer forgets through bridge_pin_forget(&g_pinMutex, ...) once", 1, forget.size)
        assertTrue(squash(forget[0].groupValues[1]).startsWith("&g_pinMutex,&g_pin,"))
    }

    private fun ownNodeArgument(entry: String): String {
        val calls = Regex("""\b_setPinnedPeerLocked\s*\(([^)]*)\)""").findAll(body(entry)).toList()
        assertEquals("$entry pins through _setPinnedPeerLocked once", 1, calls.size)
        val args = squash(calls[0].groupValues[1]).split(',')
        assertEquals("_setPinnedPeerLocked(env, ipStr, port, exclusive, ownNode)", 5, args.size)
        assertEquals("$entry passes its own arguments through", listOf("env", "ipStr", "port", "exclusive"), args.take(4))
        return args[4]
    }

    @Test fun `setPinnedPeer records a pin the wallet chose`() {
        assertEquals("NativeBridge_setPinnedPeer (the watchdogs) must pass ownNode 0", "0",
            ownNodeArgument("NativeBridge_setPinnedPeer"))
    }

    @Test fun `setOwnNodePinnedPeer records the own node's pin`() {
        assertEquals("NativeBridge_setOwnNodePinnedPeer must pass ownNode 1", "1",
            ownNodeArgument("NativeBridge_setOwnNodePinnedPeer"))
    }
}
