package app.aroundtheblock.wallet.ui.digistamp

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate for MARKET-WEBVIEW-TOR: what `MarketTorChangeTest` proves of the reset is wired where
 * it must be, so a later change cannot take it out again.
 *
 *  - the process binds the reset to the Tor setting at start, after the launch isolation;
 *  - the Market screen opens nothing until the latest change is settled: the check comes before the
 *    Tor notice and before the web content, and the content is not in its refusing branch;
 *  - the reset ends the session through `MarketSessionEnd` (the routine that destroys the retained
 *    view and reads the cookie jar back), not through a call of its own.
 */
class MarketTorChangeGateTest {

    private fun read(rel: String) = File("src/main/java/app/aroundtheblock/wallet/$rel").readText()
    private val screen = KotlinSourceGate.of(read("ui/digistamp/DigistampScreen.kt"))

    private fun bodyOf(gate: KotlinSourceGate, name: String): IntRange {
        val declared = Regex("""fun\s+$name\s*\(""").find(gate.code) ?: error("no fun $name")
        var depth = 0
        var at = declared.range.last
        do {
            when (gate.code[at]) {
                '(' -> depth++
                ')' -> depth--
            }
            at++
        } while (depth > 0)
        return gate.blockAt(gate.code.indexOf('{', at)) ?: error("unbalanced body of $name")
    }

    @Test fun `the process binds the reset after the launch isolation`() {
        val app = KotlinSourceGate.of(read("DigiByteApp.kt"))
        val onCreate = bodyOf(app, "onCreate")
        val isolation = app.calls("WebSessionIsolation.isolateAtLaunch", onCreate)
        val bind = app.calls("MarketTorChange.bind", onCreate)
        assertEquals("onCreate does not bind the Market's Tor reset exactly once", 1, bind.size)
        assertEquals(1, isolation.size)
        assertTrue("the reset is bound before the launch isolation", isolation.single().range.first < bind.single().range.first)
    }

    @Test fun `the screen opens nothing until the Tor change is settled`() {
        val entry = bodyOf(screen, "DigistampScreen")
        val asked = screen.calls("MarketTorChange.stateNow", entry)
        assertEquals("DigistampScreen does not ask where the Tor change stands exactly once", 1, asked.size)
        assertTrue("the screen asks the gate through another call too", screen.calls("MarketTorChange.isSettledNow", entry).isEmpty())
        // Held whole: the remembered value is that call and nothing else (no `|| true`, no default).
        val held = Regex("""var\s+(\w+)\s+by\s+remember\s*\{""").findAll(screen.code)
            .mapNotNull { m -> screen.blockAt(m.range.last)?.let { m.groupValues[1] to it } }
            .singleOrNull { (_, block) -> asked.single().range.first in block }
            ?: error("the Tor change's state is not held in a remember of its own")
        val (name, block) = held
        assertEquals(
            "the held value is not exactly the gate's answer for the setting's own change count",
            "mutableStateOf(MarketTorChange.stateNow(tor.settingChanges.value))",
            KotlinSourceGate.squeeze(screen.code.substring(block.first + 1, block.last)),
        )
        val asks = screen.calls("MarketTorNotice.mustAsk", entry).single()
        assertTrue(
            "the notice's answer is read before the Tor change is checked (it may be one the change has not taken back)",
            asked.single().range.first < asks.range.first,
        )
        // The notice's answer is read again when the state changes (a retry that settles).
        val keyed = Regex("""remember\s*\(\s*$name\s*\)\s*\{""").findAll(screen.code)
            .mapNotNull { screen.blockAt(it.range.last) }.any { asks.range.first in it }
        assertTrue("the notice's answer is not read again when the Tor change's state changes", keyed)
        val refusing = screen.branchesOn("$name != MarketTorChange.State.SETTLED", entry)
        assertEquals("no branch refuses a change that is not settled", 1, refusing.size)
        val branch = refusing.single()
        assertTrue("the refusing branch does not leave", screen.calls("onCancel", branch).isNotEmpty())
        val notice = screen.calls("MarketTorNoticeDialog", entry).single()
        val content = screen.calls("DigistampWebContent", entry).single()
        assertTrue("the notice can show before the refusal", branch.first < notice.range.first)
        assertTrue("the web content can show before the refusal", branch.first < content.range.first)
        assertTrue("the web content is in the refusing branch", content.range.first !in branch)
        assertTrue("the notice is in the refusing branch", notice.range.first !in branch)
        // A FAILED reset is tried once more, and only a retry that also failed is explained.
        val retried = screen.calls("MarketTorChange.retryNow", branch)
        assertEquals("a failed reset is not tried again on entry", 1, retried.size)
        assertEquals(listOf("tor.settingChanges.value"), retried.single().arguments)
        assertTrue(
            "the retry is not limited to a FAILED reset",
            screen.branchesOn("$name == MarketTorChange.State.FAILED", branch).any { retried.single().range.first in it },
        )
        val outcome = Regex("""val\s+(\w+)\s*=\s*if\s*\(""").find(screen.code.substring(branch))?.groupValues?.get(1)
            ?: error("the retry's outcome is not held")
        val settledAfter = screen.branchesOn("$outcome == MarketTorChange.State.SETTLED", branch)
        assertEquals(1, settledAfter.size)
        assertTrue("a retry that settled does not open the Market", Regex("""$name\s*=\s*$outcome""").containsMatchIn(screen.code.substring(settledAfter.single())))
        assertTrue("a retry that settled still leaves", screen.calls("onCancel", settledAfter.single()).isEmpty())
        assertTrue(
            "a retry that settled goes on to the screen's leaving below it",
            KotlinSourceGate.squeeze(screen.code.substring(settledAfter.single())).endsWith("return@LaunchedEffect }"),
        )
        val told = screen.calls("Toast.makeText", branch)
        assertEquals("a reset that failed is not explained", 1, told.size)
        assertTrue(screen.written.substring(told.single().range).contains("R.string.market_unavailable_try_later"))
        assertTrue(
            "the message is not limited to a retry that failed too",
            screen.branchesOn("$outcome == MarketTorChange.State.FAILED", branch).any { told.single().range.first in it },
        )
    }

    /** Each seam of the process's reset is wired to the call that does the job, read from code only. */
    @Test fun `bind wires every step of the reset`() {
        val src = KotlinSourceGate.of(read("ui/digistamp/MarketTorChange.kt"))
        val bind = bodyOf(src, "bind")
        val made = src.calls("MarketTorChange", bind)
        assertEquals("bind does not build exactly one reset", 1, made.size)
        val ctor = made.single()
        fun wired(seam: String, callee: String) {
            val value = ctor.valueRange(seam) ?: error("bind passes no $seam")
            assertEquals("bind's $seam does not call $callee", 1, src.calls(callee, value).size)
        }
        wired("forgetNoticeAnswer", "MarketTorNotice.forget")
        wired("markWebDataTorChanged", "WebSessionIsolation.markTorChanged")
        wired("clearHttpCache", "DigistampWebViewHost.clearHttpCache")
        wired("endMarketSession", "MarketSessionEnd.onDevice")
        wired("restoreWebDataOwner", "WebSessionIsolation.restoreAfterTorChange")
        val initial = ctor.valueRange("initialChange") ?: error("bind passes no initialChange")
        assertEquals("torManager.settingChanges.value", KotlinSourceGate.squeeze(src.code.substring(initial)))
        val follows = src.calls("follow", bind)
        assertEquals("bind does not follow the setting", 1, follows.size)
        assertEquals(listOf("torManager.settingChanges"), follows.single().arguments)
    }
}
