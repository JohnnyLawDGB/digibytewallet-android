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
 */
class RescanPinReleaseGateTest {

    private val peer: String by lazy {
        val file = listOf("native/src/main/jni/bridge", "../native/src/main/jni/bridge", "../../native/src/main/jni/bridge")
            .map { File(it, "jni_peer.c") }.firstOrNull { it.isFile } ?: throw IllegalStateException("jni_peer.c not found")
        code(file.readText())
    }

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
    private fun body(name: String): String {
        val def = Regex("""\b$name\s*\([^;{]*\)\s*\{""").find(peer) ?: error("no definition of $name in jni_peer.c")
        val open = def.range.last
        var depth = 0
        for (i in open until peer.length) {
            when (peer[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return peer.substring(open, i + 1)
            }
        }
        error("unbalanced body of $name")
    }

    private fun squash(s: String) = s.replace(Regex("""\s+"""), "")

    @Test fun `every rescan comes straight after the release of a watchdog's pin`() {
        val rescans = Regex("""\bBRPeerManagerRescan\s*\(""").findAll(peer).toList()
        assertTrue("expected at least two rescans (NativeBridge_rescan and the first-sync rescan), found ${rescans.size}",
            rescans.size >= 2)
        for (r in rescans) {
            val before = squash(peer.substring(0, r.range.first))
            assertTrue("a BRPeerManagerRescan at offset ${r.range.first} does not come straight after " +
                "_clearWatchdogPinBeforeRescan();", before.endsWith("_clearWatchdogPinBeforeRescan();"))
        }
    }

    @Test fun `the release asks the policy with the bridge's pin state in its order`() {
        val calls = Regex("""\brescan_clears_pin\s*\(([^)]*)\)""").findAll(body("_clearWatchdogPinBeforeRescan")).toList()
        assertEquals("the release asks rescan_clears_pin once", 1, calls.size)
        assertEquals("rescan_clears_pin(pinnedPort, ownNode, exclusive)",
            "g_pinnedPort,g_pinIsOwnNode,g_ownNodeExclusive", squash(calls[0].groupValues[1]))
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
